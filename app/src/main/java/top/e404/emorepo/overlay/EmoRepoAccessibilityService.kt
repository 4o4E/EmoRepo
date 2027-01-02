package top.e404.emorepo.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.OverlayTriggerMode
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.TelemetryCategories
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.panel.LocalPanelBackend
import top.e404.emorepo.panel.SharedEmoticonPanelController
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotSettingsStore
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.UsageHistoryRepository
import top.e404.emorepo.protocol.version.VersionJsonCodec

/**
 * 无障碍服务的实时三态：
 * - RUNNING：服务已实际绑定并处于运行状态；
 * - MALFUNCTIONING：系统设置中开关仍为开启，但服务未连接（被系统强杀或异常后进入「此服务出现故障」）；
 * - DISABLED：系统设置中未开启。
 */
enum class AccessibilityServiceState {
    RUNNING,
    MALFUNCTIONING,
    DISABLED,
}

internal fun resolveAccessibilityServiceState(
    serviceRunning: Boolean,
    enabledInSettings: Boolean,
): AccessibilityServiceState = when {
    serviceRunning -> AccessibilityServiceState.RUNNING
    enabledInSettings -> AccessibilityServiceState.MALFUNCTIONING
    else -> AccessibilityServiceState.DISABLED
}

/**
 * 既不在目标聊天应用内、又无浮层展示或发送进行中时，无需为其他应用的窗口切换跨进程枚举全机窗口树。
 */
internal fun shouldSkipNonTargetWindowInspection(
    eventPackage: String,
    currentForegroundPackage: String?,
    floatingBallShowing: Boolean,
    panelOpen: Boolean,
    sendingInProgress: Boolean,
): Boolean {
    val eventIsTarget = eventPackage == WECHAT_PACKAGE_NAME || eventPackage == QQ_PACKAGE_NAME
    if (eventIsTarget) return false
    val currentIsTarget = currentForegroundPackage == WECHAT_PACKAGE_NAME ||
        currentForegroundPackage == QQ_PACKAGE_NAME
    return !currentIsTarget && !floatingBallShowing && !panelOpen && !sendingInProgress
}

/**
 * EmoRepo 无障碍与悬浮窗核心服务：
 * - 感知当前前台受支持应用（微信/QQ），按各应用独立配置展示/隐藏贴边悬浮球；
 * - 响应下拉控制中心快捷磁贴，无感收起下拉栏并展开一次共享表情面板；
 * - 驱动 QQ 跨应用拖放、微信静态图跨应用拖放与微信 GIF 优化版全自动相册发送；
 * - 发送确认后写入本设备最近使用记录 并调度 Git 同步。
 */
class EmoRepoAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usageWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-Overlay-Usage").apply { isDaemon = true }
    }
    private val gifConvertWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-Overlay-GifConvert").apply { isDaemon = true }
    }
    private val sendingInProgress = AtomicBoolean(false)

    private lateinit var settingsStore: SettingsStore
    private lateinit var floatingBall: FloatingBallOverlay
    private lateinit var statusBanner: OverlayStatusBanner
    private lateinit var dragSender: DragAndDropSender
    private lateinit var weChatGifSender: WeChatGifAutoSender
    private lateinit var qqInputSuggestionOverlay: QqInputSuggestionOverlay

    private var activePanelController: SharedEmoticonPanelController? = null
    private var activePanelView: View? = null
    private var currentForegroundPackage: String? = null
    private var lastTargetWindowClassByPackage: MutableMap<String, String> = mutableMapOf()
    private val windowClassById: MutableMap<Int, String> = mutableMapOf()
    private var pendingChatCheck: Runnable? = null
    private var pendingQqInputCheck: Runnable? = null
    private var qqInputMethodWasVisible = false
    private var panelOpenedFromTile: Boolean = false
    private var cachedImePackages: Set<String> = emptySet()
    private var imeCheckedAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        DiagnosticLogger.initialize(applicationContext)
        TelemetryReporter.initialize(applicationContext)
        settingsStore = SettingsStore(applicationContext)
        floatingBall = FloatingBallOverlay(this) { openPanel(fromQuickTile = false) }
        statusBanner = OverlayStatusBanner(this)
        dragSender = DragAndDropSender(this)
        weChatGifSender = WeChatGifAutoSender(this)
        qqInputSuggestionOverlay = QqInputSuggestionOverlay(
            context = this,
            onClearTriggerText = {
                ChatScreenDetector.findQqChatInputAnchor(
                    windows = windows,
                    windowClassById = windowClassById,
                    lastWindowClassName = lastTargetWindowClassByPackage[QQ_PACKAGE_NAME],
                    clearText = true,
                )
            },
            onSendSuggestedItem = { item, file ->
                handleItemSelection(QQ_PACKAGE_NAME, item, file) {}
            },
        )
        activeInstance = this
        mutableRunningState.value = true
        DiagnosticLogger.info("overlay_service", "connected")
        syncOverlayForCurrentForeground()
        if (QqBotSettingsStore(applicationContext).load().enabled) {
            QqBotRuntime.onAccessibilityConnected(applicationContext)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (activeInstance === this) {
            activeInstance = null
            mutableRunningState.value = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cancelPendingChatCheck()
        mainHandler.removeCallbacksAndMessages(null)
        QqBotRuntime.onAccessibilityDisconnected()
        if (activeInstance === this) {
            activeInstance = null
            mutableRunningState.value = false
        }
        dismissPanel(restoreBall = false)
        if (::floatingBall.isInitialized) floatingBall.hide()
        if (::statusBanner.isInitialized) statusBanner.hide()
        if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.shutdown()
        if (::dragSender.isInitialized) dragSender.shutdown()
        if (::weChatGifSender.isInitialized) weChatGifSender.shutdown()
        usageWorker.shutdownNow()
        gifConvertWorker.shutdownNow()
        DiagnosticLogger.info("overlay_service", "destroyed")
        super.onDestroy()
    }

    override fun onInterrupt() {
        cancelPendingChatCheck()
        dismissPanel(restoreBall = false)
        if (::floatingBall.isInitialized) floatingBall.hide()
        if (::statusBanner.isInitialized) statusBanner.hide()
        if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            if (qqInputMethodWasVisible) updateQqInputMethodVisibility(windows)
            return
        }
        val pkg = e.packageName?.toString() ?: return

        if (e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            if (pkg == QQ_PACKAGE_NAME) {
                handleQqInputTextChanged(e)
            }
            return
        }
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (pkg == WECHAT_PACKAGE_NAME || pkg == QQ_PACKAGE_NAME) {
                if (activePanelController == null && !sendingInProgress.get()) {
                    scheduleChatScreenRecheck(pkg)
                    if (pkg == QQ_PACKAGE_NAME) {
                        scheduleQqInputRecheck()
                    }
                }
            }
            return
        }
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val className = e.className?.toString().orEmpty()
        if (pkg == WECHAT_PACKAGE_NAME) {
            weChatGifSender.onWeChatWindowEvent(e.windowId, className)
        }
        if ((pkg == WECHAT_PACKAGE_NAME || pkg == QQ_PACKAGE_NAME) && className.isNotBlank()) {
            lastTargetWindowClassByPackage[pkg] = className
            val winId = e.windowId
            if (winId >= 0) {
                val isAppComponentClass = className.startsWith("com.tencent.") ||
                    ChatScreenDetector.isKnownNonChatActivity(className) ||
                    ChatScreenDetector.isKnownWeChatChatActivity(className)
                if (isAppComponentClass || winId !in windowClassById) {
                    windowClassById[winId] = className
                }
                if (windowClassById.size > MAX_TRACKED_WINDOWS) {
                    val activeIds = windows?.mapTo(HashSet()) { it.id }.orEmpty()
                    windowClassById.keys.retainAll(activeIds)
                }
            }
        }

        // 忽略系统栏、系统过渡/拖放浮层、输入法窗口以及本应用浮层自身回流事件；切换到本应用 Activity 时主动收起浮层。
        if (pkg == SYSTEM_UI_PACKAGE || pkg == ANDROID_SYSTEM_PACKAGE || isInputMethodPackage(pkg)) return
        if (pkg == packageName) {
            if (className.startsWith("$packageName.")) {
                cancelPendingChatCheck()
                currentForegroundPackage = pkg
                dismissPanel(restoreBall = false)
                floatingBall.hide()
                if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()
            }
            return
        }

        if (shouldSkipNonTargetWindowInspection(
                eventPackage = pkg,
                currentForegroundPackage = currentForegroundPackage,
                floatingBallShowing = ::floatingBall.isInitialized && floatingBall.isShowing,
                panelOpen = activePanelController != null,
                sendingInProgress = sendingInProgress.get(),
            )
        ) {
            currentForegroundPackage = pkg
            cancelPendingChatCheck()
            return
        }

        // 非目标应用事件（如系统临时浮层、权限提示或跨应用拖放收尾窗口）发生时，以当前真实顶层应用窗口为准，避免误藏悬浮球。
        val effectivePkg = if (pkg == WECHAT_PACKAGE_NAME || pkg == QQ_PACKAGE_NAME) {
            pkg
        } else {
            val topApp = resolveTopApplicationPackage()
            if (topApp == WECHAT_PACKAGE_NAME || topApp == QQ_PACKAGE_NAME) topApp else (topApp ?: pkg)
        }

        val previous = currentForegroundPackage
        currentForegroundPackage = effectivePkg
        if (previous != effectivePkg && activePanelController != null && !sendingInProgress.get()) {
            dismissPanel(restoreBall = false)
        }
        updateFloatingBallVisibility(effectivePkg)
        if (effectivePkg == WECHAT_PACKAGE_NAME || effectivePkg == QQ_PACKAGE_NAME) {
            // Fragment/双栏内容常在窗口状态事件后数帧才完成渲染，补一次轻量延迟复核。
            scheduleChatScreenRecheck(effectivePkg)
        } else {
            cancelPendingChatCheck()
        }
    }

    private fun scheduleChatScreenRecheck(targetPackage: String) {
        pendingChatCheck?.let(mainHandler::removeCallbacks)
        pendingChatCheck = null
        val task = Runnable {
            pendingChatCheck = null
            if (activePanelController != null || sendingInProgress.get()) return@Runnable
            val top = resolveForegroundTargetPackage()
            currentForegroundPackage = top
            updateFloatingBallVisibility(top)
        }
        pendingChatCheck = task
        mainHandler.postDelayed(task, CHAT_SCREEN_RECHECK_DEBOUNCE_MILLIS)
    }

    private fun cancelPendingChatCheck() {
        pendingChatCheck?.let(mainHandler::removeCallbacks)
        pendingChatCheck = null
        pendingQqInputCheck?.let(mainHandler::removeCallbacks)
        pendingQqInputCheck = null
    }

    private fun scheduleQqInputRecheck() {
        pendingQqInputCheck?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingQqInputCheck = null
            handleQqInputTextChanged(null)
        }
        pendingQqInputCheck = task
        mainHandler.postDelayed(task, QQ_INPUT_RECHECK_DEBOUNCE_MILLIS)
    }

    fun syncOverlayForCurrentForeground() {
        mainHandler.post {
            val resolved = resolveForegroundTargetPackage()
            currentForegroundPackage = resolved
            updateFloatingBallVisibility(resolved)
        }
    }

    /** 供下拉控制中心快捷磁贴调用：收起控制中心并在已启用目标应用前台展开一次表情面板。 */
    fun triggerFromQuickTile() {
        mainHandler.post {
            if (Build.VERSION.SDK_INT >= 31) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            }
            mainHandler.postDelayed({
                openPanel(fromQuickTile = true)
            }, SHADE_COLLAPSE_DELAY_MILLIS)
        }
    }

    private fun openPanel(fromQuickTile: Boolean) {
        if (sendingInProgress.get()) return
        if (activePanelController != null) return

        val targetPackage = resolveForegroundTargetPackage()
        val settings = settingsStore.load()
        val triggerMode = targetPackage?.let(settings::overlayTriggerForPackage)
        if (targetPackage == null || triggerMode == null) {
            if (fromQuickTile) {
                showToast("请在已开启无障碍模式的微信或 QQ 聊天页中使用")
            }
            return
        }
        if (!settings.setupComplete) {
            showToast("请先在 EmoRepo 中完成仓库配置")
            return
        }

        panelOpenedFromTile = fromQuickTile
        floatingBall.hide()
        if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()

        val backend = LocalPanelBackend(this) { item, file, _, dismissPanel ->
            handleItemSelection(targetPackage, item, file, dismissPanel)
        }
        val controller = SharedEmoticonPanelController(
            hostContext = this,
            backend = backend,
            onRequestDismiss = { dismissPanel(restoreBall = true) },
            dimBackdrop = true,
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        runCatching {
            windowManager.addView(controller.rootView, params)
            activePanelController = controller
            activePanelView = controller.rootView
            controller.rootView.requestFocus()
            controller.start()
            DiagnosticLogger.info(
                "overlay_panel",
                "opened",
                fields = mapOf("targetPackage" to targetPackage, "fromTile" to fromQuickTile),
            )
        }.onFailure { error ->
            controller.dispose()
            DiagnosticLogger.error("overlay_panel", "open_failed", "打开无障碍表情面板失败", error = error)
            TelemetryReporter.record(
                category = TelemetryCategories.OVERLAY_SEND,
                outcome = TelemetryOutcomes.FAILURE,
                channel = "overlay_panel_open",
                targetPackage = targetPackage,
                context = mapOf("fromTile" to fromQuickTile),
                error = error,
                errorCode = "PANEL_OPEN_FAILED",
            )
            showToast("无法打开表情悬浮面板")
            restoreBallIfNeeded()
        }
    }

    private fun handleItemSelection(
        targetPackage: String,
        item: SharedPanelItem,
        file: File,
        dismissPanel: () -> Unit,
    ) {
        if (!sendingInProgress.compareAndSet(false, true)) return
        val startedAtMs = SystemClock.elapsedRealtime()
        val settings = settingsStore.load()
        val convertStaticToGif = !item.animated && settings.shouldConvertStaticToGif(targetPackage)

        if (convertStaticToGif) {
            dismissPanel(restoreBall = false)
            gifConvertWorker.execute {
                val convertStart = SystemClock.elapsedRealtime()
                val converted = runCatching {
                    StaticGifSendCache.convertOrCached(applicationContext, file)
                }
                val convertMs = SystemClock.elapsedRealtime() - convertStart
                converted.onFailure { error ->
                    DiagnosticLogger.error(
                        "overlay_send",
                        "static_to_gif_failed",
                        "静图转 GIF 失败",
                        fields = mapOf("targetPackage" to targetPackage, "convertMs" to convertMs),
                        error = error,
                    )
                    val failedMetrics = OverlaySendMetrics(
                        channel = if (targetPackage == WECHAT_PACKAGE_NAME) "wechat_gif_gallery" else "qq_drag",
                        targetPackage = targetPackage,
                        animated = true,
                        totalMillis = SystemClock.elapsedRealtime() - startedAtMs,
                        detail = mapOf(
                            "convertedStaticToGif" to true,
                            "gifConvertMs" to convertMs,
                            "sourceMimeType" to item.mimeType,
                        ),
                        errorCode = "STATIC_TO_GIF_FAILED",
                        error = error,
                    )
                    mainHandler.post {
                        finishSend(targetPackage, item, false, failedMetrics, "静图转 GIF 失败，已取消发送")
                    }
                }.onSuccess { result ->
                    val convertDetail = mapOf(
                        "convertedStaticToGif" to true,
                        "gifConvertMs" to convertMs,
                        "gifCacheHit" to result.cacheHit,
                        "gifBytes" to result.outputBytes,
                    )
                    mainHandler.post {
                        dispatchPreparedFile(
                            targetPackage = targetPackage,
                            item = item,
                            file = result.gifFile,
                            mimeType = "image/gif",
                            animated = true,
                            startedAtMs = startedAtMs,
                            alreadyDismissed = true,
                            dismissPanel = dismissPanel,
                            extraDetail = convertDetail,
                        )
                    }
                }
            }
            return
        }

        dispatchPreparedFile(
            targetPackage = targetPackage,
            item = item,
            file = file,
            mimeType = item.mimeType,
            animated = item.animated,
            startedAtMs = startedAtMs,
            alreadyDismissed = false,
            dismissPanel = dismissPanel,
            extraDetail = emptyMap(),
        )
    }

    private fun dispatchPreparedFile(
        targetPackage: String,
        item: SharedPanelItem,
        file: File,
        mimeType: String,
        animated: Boolean,
        startedAtMs: Long,
        alreadyDismissed: Boolean,
        dismissPanel: () -> Unit,
        extraDetail: Map<String, Any?>,
    ) {
        val useWeChatGifAuto = targetPackage == WECHAT_PACKAGE_NAME &&
            animated &&
            Build.VERSION.SDK_INT >= 30

        if (useWeChatGifAuto) {
            if (!alreadyDismissed) dismissPanel(restoreBall = false)
            weChatGifSender.send(file = file, startedAtMs = startedAtMs) { success, metrics, errorMessage ->
                val merged = metrics?.copy(detail = metrics.detail + extraDetail)
                finishSend(targetPackage, item, success, merged, errorMessage)
            }
            return
        }

        dragSender.send(
            targetPackage = targetPackage,
            file = file,
            mimeType = mimeType,
            animated = animated,
            startedAtMs = startedAtMs,
            onBeforeDrag = { if (!alreadyDismissed) dismissPanel(restoreBall = false) },
        ) { success, metrics, errorMessage ->
            val merged = metrics?.copy(detail = metrics.detail + extraDetail)
            finishSend(targetPackage, item, success, merged, errorMessage)
        }
    }

    private fun finishSend(
        targetPackage: String,
        item: SharedPanelItem,
        success: Boolean,
        metrics: OverlaySendMetrics?,
        errorMessage: String?,
    ) {
        sendingInProgress.set(false)
        val channel = metrics?.channel ?: if (targetPackage == WECHAT_PACKAGE_NAME && item.animated) {
            "wechat_gif_gallery"
        } else if (targetPackage == QQ_PACKAGE_NAME) {
            "qq_drag"
        } else {
            "wechat_drag"
        }
        val telemetryContext = buildMap<String, Any?> {
            put("animated", item.animated)
            put("mimeType", item.mimeType)
            put("fromTile", panelOpenedFromTile)
            metrics?.detail?.let(::putAll)
        }
        val outcome = when {
            !success -> TelemetryOutcomes.FAILURE
            metrics?.fallbackUsed == true -> TelemetryOutcomes.FALLBACK_SUCCESS
            else -> TelemetryOutcomes.SUCCESS
        }
        TelemetryReporter.record(
            category = TelemetryCategories.OVERLAY_SEND,
            outcome = outcome,
            channel = channel,
            targetPackage = metrics?.targetPackage ?: targetPackage,
            totalMs = metrics?.totalMillis,
            stages = metrics?.stages.orEmpty(),
            context = telemetryContext,
            error = metrics?.error,
            errorCode = metrics?.errorCode ?: if (!success) "SEND_FAILED" else null,
            errorMessage = if (!success) errorMessage else null,
        )

        if (success) {
            recordRecentUsage(item)
            metrics?.let { m ->
                val fields = buildMap<String, Any?> {
                    put("channel", m.channel)
                    put("targetPackage", m.targetPackage)
                    put("animated", m.animated)
                    put("totalMillis", m.totalMillis)
                    putAll(m.detail)
                }
                DiagnosticLogger.info("overlay_send", "sent", fields = fields)
                Log.i(TAG, "SEND_SUCCESS channel=${m.channel} pkg=${m.targetPackage} totalMs=${m.totalMillis} detail=${m.detail}")
            }
        } else {
            DiagnosticLogger.warn(
                "overlay_send",
                "send_failed",
                message = errorMessage,
                fields = mapOf(
                    "channel" to channel,
                    "targetPackage" to (metrics?.targetPackage ?: targetPackage),
                    "errorCode" to metrics?.errorCode,
                ),
            )
            errorMessage?.let(::showToast)
        }
        restoreBallIfNeeded(preferredPackage = targetPackage)
        // 跨应用拖放结束后系统拖放浮层可能需要短暂退场，延迟复核一次避免悬浮球被误隐藏。
        mainHandler.postDelayed({ restoreBallIfNeeded() }, POST_SEND_BALL_RECHECK_MILLIS)
    }

    private fun recordRecentUsage(item: SharedPanelItem) {
        val usedAt = System.currentTimeMillis()
        usageWorker.execute {
            runCatching {
                val settings = settingsStore.load()
                val repositoryRoot = File(applicationContext.filesDir, "repository")
                if (settings.recordUsageHistory) {
                    val repository = EmoticonRepository(repositoryRoot)
                    if (repository.readProtocolVersion() < VersionJsonCodec.CURRENT_PROTOCOL_VERSION) {
                        repository.upgradeProtocolIfNeeded()
                    }
                }
                RecentUsageRepository(repositoryRoot, settings.deviceId, settings.recentMaximumRecords)
                    .recordUse(item.packId, item.fileName, usedAt)
                if (settings.recordUsageHistory) {
                    UsageHistoryRepository(repositoryRoot, settings.deviceId)
                        .recordUse(item.packId, item.fileName, usedAt)
                }
                LocalPanelBackend.sharedCacheStore.recordSentInCache(item)
                GitSyncScheduler.requestRecentUsage(applicationContext, settings.recentSyncDelayMinutes)
            }.onFailure { error ->
                DiagnosticLogger.error("overlay_send", "record_use_failed", "无障碍发送后记录最近使用失败", error = error)
            }
        }
    }

    private fun dismissPanel(restoreBall: Boolean) {
        val controller = activePanelController
        val view = activePanelView
        activePanelController = null
        activePanelView = null
        controller?.dispose()
        if (view != null) {
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            runCatching { windowManager.removeView(view) }
        }
        if (restoreBall) restoreBallIfNeeded()
    }

    private fun restoreBallIfNeeded(preferredPackage: String? = null) {
        val pkg = resolveForegroundTargetPackage() ?: preferredPackage
        currentForegroundPackage = pkg
        updateFloatingBallVisibility(pkg)
    }

    private fun updateFloatingBallVisibility(foregroundPackage: String?) {
        if (activePanelController != null || sendingInProgress.get()) {
            floatingBall.hide()
            if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()
            return
        }
        val settings = settingsStore.load()
        if (foregroundPackage != QQ_PACKAGE_NAME || !settings.isQqInputSuggestionEnabledFor(QqIntegrationMode.ACCESSIBILITY)) {
            if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()
        }
        val trigger = foregroundPackage?.let(settings::overlayTriggerForPackage)
        if (foregroundPackage != null && trigger == OverlayTriggerMode.FLOATING_BALL) {
            val inChat = ChatScreenDetector.isInChatScreen(
                windows = windows,
                targetPackage = foregroundPackage,
                windowClassById = windowClassById,
                lastWindowClassName = lastTargetWindowClassByPackage[foregroundPackage],
                displayWidthPx = resources.displayMetrics.widthPixels,
            )
            if (inChat) {
                floatingBall.show(settings.floatingBallLabel)
            } else {
                floatingBall.hide()
                if (::qqInputSuggestionOverlay.isInitialized) qqInputSuggestionOverlay.hide()
            }
        } else {
            floatingBall.hide()
        }
    }

    private fun handleQqInputTextChanged(event: AccessibilityEvent?) {
        if (!::qqInputSuggestionOverlay.isInitialized) return
        if (activePanelController != null || sendingInProgress.get()) {
            qqInputSuggestionOverlay.hide()
            return
        }
        val settings = settingsStore.load()
        if (!settings.setupComplete || !settings.isQqInputSuggestionEnabledFor(QqIntegrationMode.ACCESSIBILITY)) {
            qqInputSuggestionOverlay.hide()
            return
        }
        val currentWindows = windows
        val directAnchor = event?.let { extractAnchorFromTextEvent(it, currentWindows) }
        val anchor = directAnchor ?: ChatScreenDetector.findQqChatInputAnchor(
            windows = currentWindows,
            windowClassById = windowClassById,
            lastWindowClassName = lastTargetWindowClassByPackage[QQ_PACKAGE_NAME],
            clearText = false,
        )
        if (anchor == null) {
            qqInputSuggestionOverlay.hide()
            return
        }
        updateQqInputMethodVisibility(currentWindows)
        qqInputSuggestionOverlay.onInputTextChanged(anchor)
    }

    private fun updateQqInputMethodVisibility(currentWindows: List<AccessibilityWindowInfo>?) {
        val wasVisible = qqInputMethodWasVisible
        qqInputMethodWasVisible = currentWindows.orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        if (wasVisible && !qqInputMethodWasVisible) qqInputSuggestionOverlay.dismissCurrentQuery()
    }

    /** 优先直接从 TYPE_VIEW_TEXT_CHANGED 的 source 节点读取文本与坐标，避免长聊天列表遍历截断。 */
    private fun extractAnchorFromTextEvent(
        event: AccessibilityEvent,
        currentWindows: List<AccessibilityWindowInfo>?,
    ): QqChatInputAnchor? {
        val source = runCatching { event.source }.getOrNull() ?: return null
        try {
            val cls = source.className?.toString().orEmpty()
            if (!source.isEditable && !cls.endsWith("EditText")) return null
            val inputRect = android.graphics.Rect()
            source.getBoundsInScreen(inputRect)
            if (inputRect.width() <= 0 || inputRect.height() <= 0) return null
            val candidates = TargetWindowLocator.fromAccessibilityWindows(currentWindows)
            val chatWindow = TargetWindowLocator.selectChatWindow(candidates, QQ_PACKAGE_NAME) ?: return null
            val minInputTop = chatWindow.top + (chatWindow.height * 0.25f).toInt()
            if (inputRect.bottom <= minInputTop) return null
            val text = source.text?.toString()
                ?: event.text?.joinToString("")
                ?: ""
            return QqChatInputAnchor(
                chatWindowBounds = android.graphics.Rect(
                    chatWindow.left,
                    chatWindow.top,
                    chatWindow.right,
                    chatWindow.bottom,
                ),
                inputBounds = inputRect,
                text = text,
            )
        } finally {
            runCatching { @Suppress("DEPRECATION") source.recycle() }
        }
    }

    private fun resolveTopApplicationPackage(): String? =
        TargetWindowLocator.selectTopApplicationPackage(
            TargetWindowLocator.fromAccessibilityWindows(windows),
        )

    private fun resolveForegroundTargetPackage(): String? {
        val topApp = resolveTopApplicationPackage()
        if (topApp == WECHAT_PACKAGE_NAME || topApp == QQ_PACKAGE_NAME) return topApp
        if (topApp != null) return null
        return currentForegroundPackage?.takeIf { it == WECHAT_PACKAGE_NAME || it == QQ_PACKAGE_NAME }
    }

    private fun isInputMethodPackage(pkg: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - imeCheckedAtMs > IME_CACHE_MILLIS) {
            imeCheckedAtMs = now
            cachedImePackages = runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.enabledInputMethodList.mapNotNull { it.packageName }.toSet()
            }.getOrDefault(emptySet())
        }
        return pkg in cachedImePackages
    }

    private fun showToast(text: String) {
        if (::statusBanner.isInitialized) {
            statusBanner.show(text)
        }
    }

    companion object {
        private const val TAG = "EmoRepo-Overlay"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val ANDROID_SYSTEM_PACKAGE = "android"
        private const val IME_CACHE_MILLIS = 5_000L
        private const val SHADE_COLLAPSE_DELAY_MILLIS = 180L
        private const val POST_SEND_BALL_RECHECK_MILLIS = 200L
        private const val CHAT_SCREEN_RECHECK_DEBOUNCE_MILLIS = 120L
        private const val QQ_INPUT_RECHECK_DEBOUNCE_MILLIS = 100L
        private const val MAX_TRACKED_WINDOWS = 32

        @Volatile
        private var activeInstance: EmoRepoAccessibilityService? = null

        private val mutableRunningState = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = mutableRunningState.asStateFlow()

        fun isRunning(): Boolean = activeInstance != null

        fun currentState(context: Context): AccessibilityServiceState = resolveAccessibilityServiceState(
            serviceRunning = isRunning(),
            enabledInSettings = isEnabledInSettings(context),
        )

        fun isIgnoringBatteryOptimizations(context: Context): Boolean {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return powerManager.isIgnoringBatteryOptimizations(context.packageName)
        }

        fun isEnabledInSettings(context: Context): Boolean {
            val expected = "${context.packageName}/${EmoRepoAccessibilityService::class.java.name}"
            val shortExpected = "${context.packageName}/.overlay.EmoRepoAccessibilityService"
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val entry = splitter.next()
                if (entry.equals(expected, ignoreCase = true) || entry.equals(shortExpected, ignoreCase = true)) {
                    return true
                }
            }
            return false
        }

        fun refreshFromSettings() {
            activeInstance?.syncOverlayForCurrentForeground()
        }

        fun openPanelFromQuickTile(): Boolean {
            val service = activeInstance ?: return false
            service.triggerFromQuickTile()
            return true
        }
    }
}
