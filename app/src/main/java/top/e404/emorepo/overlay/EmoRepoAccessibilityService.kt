package top.e404.emorepo.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.OverlayTriggerMode
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.panel.LocalPanelBackend
import top.e404.emorepo.panel.SharedEmoticonPanelController
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.repository.RecentUsageRepository

/**
 * EmoRepo 无障碍与悬浮窗核心服务：
 * - 感知当前前台受支持应用（微信/QQ），按各应用独立配置展示/隐藏贴边悬浮球；
 * - 响应下拉控制中心快捷磁贴，无感收起下拉栏并展开一次共享表情面板；
 * - 驱动 QQ 跨应用拖放、微信静态图跨应用拖放与微信 GIF 优化版全自动相册发送；
 * - 发送确认后写入本设备 recent/<deviceId>.csv 并调度 Git 同步。
 */
class EmoRepoAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val usageWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-Overlay-Usage").apply { isDaemon = true }
    }
    private val sendingInProgress = AtomicBoolean(false)

    private lateinit var settingsStore: SettingsStore
    private lateinit var floatingBall: FloatingBallOverlay
    private lateinit var statusBanner: OverlayStatusBanner
    private lateinit var dragSender: DragAndDropSender
    private lateinit var weChatGifSender: WeChatGifAutoSender

    private var activePanelController: SharedEmoticonPanelController? = null
    private var activePanelView: View? = null
    private var currentForegroundPackage: String? = null
    private var panelOpenedFromTile: Boolean = false
    private var cachedImePackages: Set<String> = emptySet()
    private var imeCheckedAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        DiagnosticLogger.initialize(applicationContext)
        settingsStore = SettingsStore(applicationContext)
        floatingBall = FloatingBallOverlay(this) { openPanel(fromQuickTile = false) }
        statusBanner = OverlayStatusBanner(this)
        dragSender = DragAndDropSender(this)
        weChatGifSender = WeChatGifAutoSender(this)
        activeInstance = this
        DiagnosticLogger.info("overlay_service", "connected")
        syncOverlayForCurrentForeground()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        dismissPanel(restoreBall = false)
        if (::floatingBall.isInitialized) floatingBall.hide()
        if (::statusBanner.isInitialized) statusBanner.hide()
        DiagnosticLogger.info("overlay_service", "destroyed")
        super.onDestroy()
    }

    override fun onInterrupt() {
        dismissPanel(restoreBall = false)
        if (::floatingBall.isInitialized) floatingBall.hide()
        if (::statusBanner.isInitialized) statusBanner.hide()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return

        if (pkg == WECHAT_PACKAGE_NAME) {
            weChatGifSender.onWeChatWindowEvent(e.windowId, e.className?.toString().orEmpty())
        }

        // 忽略系统栏、输入法窗口以及本应用浮层自身回流事件；切换到本应用 Activity 时主动收起浮层。
        if (pkg == SYSTEM_UI_PACKAGE || isInputMethodPackage(pkg)) return
        if (pkg == packageName) {
            val cls = e.className?.toString().orEmpty()
            if (cls.startsWith("$packageName.")) {
                currentForegroundPackage = pkg
                dismissPanel(restoreBall = false)
                floatingBall.hide()
            }
            return
        }

        val previous = currentForegroundPackage
        currentForegroundPackage = pkg
        if (previous != pkg && activePanelController != null && !sendingInProgress.get()) {
            dismissPanel(restoreBall = false)
        }
        updateFloatingBallVisibility(pkg)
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

        val metrics = resources.displayMetrics
        val maxDrawerWidth = if (metrics.widthPixels > metrics.heightPixels) {
            (metrics.heightPixels * 0.92f).toInt()
        } else {
            null
        }

        val backend = LocalPanelBackend(this) { item, file, _, dismissPanel ->
            handleItemSelection(targetPackage, item, file, dismissPanel)
        }
        val controller = SharedEmoticonPanelController(
            hostContext = this,
            backend = backend,
            onRequestDismiss = { dismissPanel(restoreBall = true) },
            dimBackdrop = true,
            maxDrawerWidthPx = maxDrawerWidth,
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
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
        val useWeChatGifAuto = targetPackage == WECHAT_PACKAGE_NAME &&
            item.animated &&
            Build.VERSION.SDK_INT >= 30

        if (useWeChatGifAuto) {
            dismissPanel(restoreBall = false)
            weChatGifSender.send(file = file, startedAtMs = startedAtMs) { success, metrics, errorMessage ->
                finishSend(item, success, metrics, errorMessage)
            }
            return
        }

        dragSender.send(
            targetPackage = targetPackage,
            file = file,
            mimeType = item.mimeType,
            animated = item.animated,
            startedAtMs = startedAtMs,
            onBeforeDrag = { dismissPanel(restoreBall = false) },
        ) { success, metrics, errorMessage ->
            finishSend(item, success, metrics, errorMessage)
        }
    }

    private fun finishSend(
        item: SharedPanelItem,
        success: Boolean,
        metrics: OverlaySendMetrics?,
        errorMessage: String?,
    ) {
        sendingInProgress.set(false)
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
                fields = mapOf("channel" to metrics?.channel, "targetPackage" to metrics?.targetPackage),
            )
            errorMessage?.let(::showToast)
        }
        restoreBallIfNeeded()
    }

    private fun recordRecentUsage(item: SharedPanelItem) {
        val usedAt = System.currentTimeMillis()
        usageWorker.execute {
            runCatching {
                val settings = settingsStore.load()
                val repositoryRoot = File(applicationContext.filesDir, "repository")
                RecentUsageRepository(repositoryRoot, settings.deviceId, settings.recentMaximumRecords)
                    .recordUse(item.packId, item.fileName, usedAt)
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

    private fun restoreBallIfNeeded() {
        val pkg = resolveForegroundTargetPackage()
        currentForegroundPackage = pkg
        updateFloatingBallVisibility(pkg)
    }

    private fun updateFloatingBallVisibility(foregroundPackage: String?) {
        if (activePanelController != null || sendingInProgress.get()) {
            floatingBall.hide()
            return
        }
        val settings = settingsStore.load()
        val trigger = foregroundPackage?.let(settings::overlayTriggerForPackage)
        if (trigger == OverlayTriggerMode.FLOATING_BALL) {
            floatingBall.show(settings.floatingBallLabel)
        } else {
            floatingBall.hide()
        }
    }

    private fun resolveForegroundTargetPackage(): String? {
        val candidates = TargetWindowLocator.fromAccessibilityWindows(windows)
        val fromWindows = candidates
            .asSequence()
            .filter { it.isApplicationWindow && it.packageName != packageName && it.packageName != SYSTEM_UI_PACKAGE }
            .sortedWith(
                compareByDescending<WindowCandidate> { it.focused || it.active }
                    .thenByDescending { it.area },
            )
            .map(WindowCandidate::packageName)
            .firstOrNull { pkg -> pkg == WECHAT_PACKAGE_NAME || pkg == QQ_PACKAGE_NAME }
        if (fromWindows != null) return fromWindows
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
        private const val IME_CACHE_MILLIS = 5_000L
        private const val SHADE_COLLAPSE_DELAY_MILLIS = 180L

        @Volatile
        private var activeInstance: EmoRepoAccessibilityService? = null

        fun isRunning(): Boolean = activeInstance != null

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
