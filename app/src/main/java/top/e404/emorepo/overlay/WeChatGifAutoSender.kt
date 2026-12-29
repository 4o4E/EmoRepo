package top.e404.emorepo.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.diagnostics.DiagnosticLogger

/**
 * 微信 GIF 优化版全自动发送器（Android 11+）：
 * 1. 并行准备：写临时 GIF 到 Pictures/EmoRepoSend/ 与收起面板同步执行；
 * 2. 截屏 1：检查底栏右下角是否为微信绿「发送」（有草稿则立即拦截提示清空）或「+」并点击；
 * 3. 相册坐标按窗口尺寸缓存：命中时免截屏 2 直接点击，未命中则截屏定位并缓存；
 * 4. 窗口切换事件驱动进相册页：等待网格渲染后跳过首帧比对，直接勾选第一格；
 * 5. 勾选第一格后直接点已知右下角发送按钮（免截屏），窗口切回聊天页即确认成功，未切回时补截屏找绿按钮兜底。
 */
internal class WeChatGifAutoSender(
    private val service: AccessibilityService,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "EmoRepo-WeChatGif").apply { isDaemon = true }
    }
    private val activeWindowSignal = AtomicReference<((Int, String) -> Unit)?>(null)
    private val cachedLayoutByWindow = ConcurrentHashMap<String, CachedWeChatLayout>()

    fun onWeChatWindowEvent(windowId: Int, className: String = "") {
        activeWindowSignal.get()?.invoke(windowId, className)
    }

    fun send(
        file: File,
        startedAtMs: Long,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < 30) {
            onFinished(false, null, "Android 10 及以下不支持微信动图截屏自动发送")
            return
        }
        val candidates = TargetWindowLocator.fromAccessibilityWindows(service.windows)
        val chatWindow = TargetWindowLocator.selectChatWindow(candidates, WECHAT_PACKAGE_NAME)
        if (chatWindow == null) {
            onFinished(false, null, "未找到微信聊天窗口")
            return
        }
        val winBox = IntBox(chatWindow.left, chatWindow.top, chatWindow.right, chatWindow.bottom)
        val density = service.resources.displayMetrics.density
        val cacheKey = "${winBox.left},${winBox.top},${winBox.right},${winBox.bottom}@$density"

        // 与收起悬浮窗并行写入 MediaStore，不解码首帧样本。
        val prepFuture: Future<PreparedGif?> = worker.submit<PreparedGif?> {
            val uri = MediaStoreStager.stageToPictures(service, file, "image/gif") ?: return@submit null
            PreparedGif(uri = uri, readyAtMs = SystemClock.elapsedRealtime())
        }

        val imeVisible = isImeVisible()
        if (imeVisible) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
        val initialDelay = if (imeVisible) IME_HIDE_WAIT_MILLIS else OVERLAY_DISMISS_WAIT_MILLIS
        mainHandler.postDelayed({
            runStep1CheckPlus(
                chatWindowId = chatWindow.windowId,
                win = winBox,
                density = density,
                cacheKey = cacheKey,
                startedAtMs = startedAtMs,
                prepFuture = prepFuture,
                onFinished = onFinished,
            )
        }, initialDelay)
    }

    @TargetApi(30)
    private fun runStep1CheckPlus(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        prepFuture: Future<PreparedGif?>,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        captureScreen { shot ->
            if (shot == null) {
                abortWithCleanup(prepFuture, "无法截取屏幕校验微信输入框状态", onFinished)
                return@captureScreen
            }
            val detection = try {
                WeChatVisualDetector.analyzeBottomRightAction(BitmapPixelSource(shot), win, density)
            } finally {
                shot.recycle()
            }
            val step1Ms = SystemClock.elapsedRealtime() - startedAtMs
            when (detection) {
                is BottomActionDetection.InputNotEmpty -> {
                    Log.i(TAG, "WECHAT_GIF step1=${step1Ms}ms INPUT_NOT_EMPTY greenRatio=${detection.greenRatio}")
                    abortWithCleanup(prepFuture, "请先清空输入框后再发送动图", onFinished)
                }
                is BottomActionDetection.NotFound -> {
                    Log.w(TAG, "WECHAT_GIF step1=${step1Ms}ms PLUS_NOT_FOUND reason=${detection.reason}")
                    abortWithCleanup(prepFuture, "请先打开微信聊天页再发送动图", onFinished)
                }
                is BottomActionDetection.PlusButton -> {
                    Log.i(TAG, "WECHAT_GIF step1=${step1Ms}ms PLUS_FOUND (${detection.centerX},${detection.centerY})")
                    val prepared = runCatching { prepFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (prepared == null) {
                        onFinished(false, null, "准备微信动图文件失败")
                        return@captureScreen
                    }
                    val stageMs = prepared.readyAtMs - startedAtMs
                    tap(detection.centerX, detection.centerY) { tapped ->
                        if (!tapped) {
                            MediaStoreStager.deleteNow(service, prepared.uri)
                            onFinished(false, null, "点击微信加号失败")
                            return@tap
                        }
                        runStep2OpenAlbum(
                            chatWindowId = chatWindowId,
                            win = win,
                            density = density,
                            cacheKey = cacheKey,
                            startedAtMs = startedAtMs,
                            stageMs = stageMs,
                            step1Ms = step1Ms,
                            prepared = prepared,
                            allowCachedAlbum = true,
                            onFinished = onFinished,
                        )
                    }
                }
            }
        }
    }

    @TargetApi(30)
    private fun runStep2OpenAlbum(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        stageMs: Long,
        step1Ms: Long,
        prepared: PreparedGif,
        allowCachedAlbum: Boolean,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val cached = if (allowCachedAlbum) cachedLayoutByWindow[cacheKey]?.albumCenter else null
        if (cached != null) {
            val cachedDelay = if (win.height > win.width) {
                PLUS_PANEL_EXPAND_CACHED_PORTRAIT_MILLIS
            } else {
                PLUS_PANEL_EXPAND_CACHED_LANDSCAPE_MILLIS
            }
            mainHandler.postDelayed({
                val step2Ms = SystemClock.elapsedRealtime() - startedAtMs
                Log.i(TAG, "WECHAT_GIF step2=${step2Ms}ms ALBUM_CACHED (${cached.first},${cached.second})")
                clickAlbumAndWaitGallery(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    albumCacheHit = true,
                    albumX = cached.first,
                    albumY = cached.second,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }, cachedDelay)
            return
        }

        mainHandler.postDelayed({
            captureScreen { shot ->
                if (shot == null) {
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    onFinished(false, null, "截取微信功能面板失败")
                    return@captureScreen
                }
                val albumBox = try {
                    WeChatVisualDetector.findAlbumCard(BitmapPixelSource(shot), win, density)
                } finally {
                    shot.recycle()
                }
                val step2Ms = SystemClock.elapsedRealtime() - startedAtMs
                if (albumBox == null) {
                    Log.w(TAG, "WECHAT_GIF step2=${step2Ms}ms ALBUM_NOT_FOUND")
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    onFinished(false, null, "未识别到微信相册入口")
                    return@captureScreen
                }
                val center = albumBox.centerX to albumBox.centerY
                cachedLayoutByWindow.compute(cacheKey) { _, old ->
                    (old ?: CachedWeChatLayout()).copy(albumCenter = center)
                }
                Log.i(TAG, "WECHAT_GIF step2=${step2Ms}ms ALBUM_DETECTED (${center.first},${center.second})")
                clickAlbumAndWaitGallery(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    albumCacheHit = false,
                    albumX = center.first,
                    albumY = center.second,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }
        }, PLUS_PANEL_EXPAND_SCAN_MILLIS)
    }

    @TargetApi(30)
    private fun clickAlbumAndWaitGallery(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        stageMs: Long,
        step1Ms: Long,
        step2Ms: Long,
        albumCacheHit: Boolean,
        albumX: Float,
        albumY: Float,
        prepared: PreparedGif,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val triggered = AtomicBoolean(false)
        val fallbackTask = Runnable {
            if (triggered.compareAndSet(false, true)) {
                activeWindowSignal.set(null)
                runStep3SelectFirstCell(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    albumCacheHit = albumCacheHit,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }
        }
        activeWindowSignal.set { changedWindowId, className ->
            if (changedWindowId != chatWindowId && triggered.compareAndSet(false, true)) {
                activeWindowSignal.set(null)
                mainHandler.removeCallbacks(fallbackTask)
                if (isNonGalleryWeChatActivity(className)) {
                    Log.w(TAG, "WECHAT_GIF UNEXPECTED_ACTIVITY class=$className backing out safely")
                    cachedLayoutByWindow.remove(cacheKey)
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    onFinished(false, null, "未进入微信相册页，已安全取消")
                    return@set
                }
                mainHandler.postDelayed({
                    runStep3SelectFirstCell(
                        chatWindowId = chatWindowId,
                        win = win,
                        density = density,
                        cacheKey = cacheKey,
                        startedAtMs = startedAtMs,
                        stageMs = stageMs,
                        step1Ms = step1Ms,
                        step2Ms = step2Ms,
                        albumCacheHit = albumCacheHit,
                        prepared = prepared,
                        onFinished = onFinished,
                    )
                }, GALLERY_RENDER_SETTLE_MILLIS)
            }
        }

        tap(albumX, albumY) { tapped ->
            if (!tapped) {
                activeWindowSignal.set(null)
                MediaStoreStager.deleteNow(service, prepared.uri)
                onFinished(false, null, "点击微信相册失败")
                return@tap
            }
            mainHandler.postDelayed(fallbackTask, GALLERY_OPEN_FALLBACK_MILLIS)
        }
    }

    @TargetApi(30)
    private fun runStep3SelectFirstCell(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        stageMs: Long,
        step1Ms: Long,
        step2Ms: Long,
        albumCacheHit: Boolean,
        prepared: PreparedGif,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val currentWinId = currentWeChatWindowId()
        if (currentWinId == chatWindowId) {
            // 仍停留在聊天窗口说明未进入相册：若使用了缓存坐标则清缓存重扫，否则直接中止。
            if (albumCacheHit) {
                cachedLayoutByWindow.remove(cacheKey)
                runStep2OpenAlbum(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    prepared = prepared,
                    allowCachedAlbum = false,
                    onFinished = onFinished,
                )
            } else {
                MediaStoreStager.deleteNow(service, prepared.uri)
                onFinished(false, null, "未能打开微信相册，已取消发送")
            }
            return
        }

        val layout = WeChatVisualDetector.estimateGalleryQuickLayout(win, density)
        val sendCenter = cachedLayoutByWindow[cacheKey]?.gallerySendCenter ?: layout.sendButtonCenter
        val step3Ms = SystemClock.elapsedRealtime() - startedAtMs
        Log.i(
            TAG,
            "WECHAT_GIF step3=${step3Ms}ms FAST_SELECT checkbox=(${layout.checkboxX},${layout.checkboxY}) send=$sendCenter",
        )
        tap(layout.checkboxX, layout.checkboxY) { tapped ->
            if (!tapped) {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                onFinished(false, null, "勾选微信相册动图失败")
                return@tap
            }
            mainHandler.postDelayed({
                runStep4ClickSend(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    step3Ms = step3Ms,
                    albumCacheHit = albumCacheHit,
                    checkboxPoint = layout.checkboxX to layout.checkboxY,
                    sendCenter = sendCenter,
                    checkboxRetried = false,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }, CHECKBOX_SETTLE_MILLIS)
        }
    }

    @TargetApi(30)
    private fun runStep4ClickSend(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        stageMs: Long,
        step1Ms: Long,
        step2Ms: Long,
        step3Ms: Long,
        albumCacheHit: Boolean,
        checkboxPoint: Pair<Float, Float>,
        sendCenter: Pair<Float, Float>,
        checkboxRetried: Boolean,
        prepared: PreparedGif,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val galleryWindowId = currentWeChatWindowId()
        val confirmed = AtomicBoolean(false)
        var clickSendMs = 0L

        val fallbackTask = Runnable {
            if (!confirmed.compareAndSet(false, true)) return@Runnable
            activeWindowSignal.set(null)
            val afterWinId = currentWeChatWindowId()
            if (afterWinId == chatWindowId || (galleryWindowId != null && afterWinId != galleryWindowId)) {
                cachedLayoutByWindow.compute(cacheKey) { _, old ->
                    (old ?: CachedWeChatLayout()).copy(gallerySendCenter = sendCenter)
                }
                reportSuccess(
                    clickSendMs = clickSendMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    step3Ms = step3Ms,
                    albumCacheHit = albumCacheHit,
                    fallbackScreenshotUsed = checkboxRetried,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            } else {
                fallbackDetectAndClickGreenSend(
                    chatWindowId = chatWindowId,
                    win = win,
                    density = density,
                    cacheKey = cacheKey,
                    startedAtMs = startedAtMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    step3Ms = step3Ms,
                    albumCacheHit = albumCacheHit,
                    checkboxPoint = checkboxPoint,
                    sendCenter = sendCenter,
                    checkboxRetried = checkboxRetried,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }
        }

        activeWindowSignal.set { changedWindowId, _ ->
            if (
                (changedWindowId == chatWindowId || (galleryWindowId != null && changedWindowId != galleryWindowId)) &&
                confirmed.compareAndSet(false, true)
            ) {
                activeWindowSignal.set(null)
                mainHandler.removeCallbacks(fallbackTask)
                cachedLayoutByWindow.compute(cacheKey) { _, old ->
                    (old ?: CachedWeChatLayout()).copy(gallerySendCenter = sendCenter)
                }
                reportSuccess(
                    clickSendMs = clickSendMs,
                    stageMs = stageMs,
                    step1Ms = step1Ms,
                    step2Ms = step2Ms,
                    step3Ms = step3Ms,
                    albumCacheHit = albumCacheHit,
                    fallbackScreenshotUsed = checkboxRetried,
                    prepared = prepared,
                    onFinished = onFinished,
                )
            }
        }

        tap(sendCenter.first, sendCenter.second) { tapped ->
            if (!tapped) {
                activeWindowSignal.set(null)
                confirmed.set(true)
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                onFinished(false, null, "点击微信发送按钮失败")
                return@tap
            }
            clickSendMs = SystemClock.elapsedRealtime() - startedAtMs
            mainHandler.postDelayed(fallbackTask, SEND_CONFIRM_WAIT_MILLIS)
        }
    }

    @TargetApi(30)
    private fun fallbackDetectAndClickGreenSend(
        chatWindowId: Int,
        win: IntBox,
        density: Float,
        cacheKey: String,
        startedAtMs: Long,
        stageMs: Long,
        step1Ms: Long,
        step2Ms: Long,
        step3Ms: Long,
        albumCacheHit: Boolean,
        checkboxPoint: Pair<Float, Float>,
        sendCenter: Pair<Float, Float>,
        checkboxRetried: Boolean,
        prepared: PreparedGif,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        captureScreen { shot ->
            if (shot == null) {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                onFinished(false, null, "无法确认微信发送状态")
                return@captureScreen
            }
            val greenBox = try {
                WeChatVisualDetector.findGreenSendButton(BitmapPixelSource(shot), win, density)
            } finally {
                shot.recycle()
            }
            if (greenBox == null) {
                val nowWinId = currentWeChatWindowId()
                if (nowWinId == chatWindowId) {
                    reportSuccess(
                        clickSendMs = SystemClock.elapsedRealtime() - startedAtMs,
                        stageMs = stageMs,
                        step1Ms = step1Ms,
                        step2Ms = step2Ms,
                        step3Ms = step3Ms,
                        albumCacheHit = albumCacheHit,
                        fallbackScreenshotUsed = true,
                        prepared = prepared,
                        onFinished = onFinished,
                    )
                } else if (!checkboxRetried) {
                    // 若仍停留在相册页且按钮未变绿，说明首次勾选被慢转场动画吞掉：自动补点一次勾选再发送。
                    Log.w(TAG, "WECHAT_GIF CHECKBOX_RETRY tapping (${checkboxPoint.first},${checkboxPoint.second})")
                    tap(checkboxPoint.first, checkboxPoint.second) { retapped ->
                        if (!retapped) {
                            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            MediaStoreStager.deleteNow(service, prepared.uri)
                            onFinished(false, null, "补点勾选微信动图失败")
                            return@tap
                        }
                        mainHandler.postDelayed({
                            runStep4ClickSend(
                                chatWindowId = chatWindowId,
                                win = win,
                                density = density,
                                cacheKey = cacheKey,
                                startedAtMs = startedAtMs,
                                stageMs = stageMs,
                                step1Ms = step1Ms,
                                step2Ms = step2Ms,
                                step3Ms = step3Ms,
                                albumCacheHit = albumCacheHit,
                                checkboxPoint = checkboxPoint,
                                sendCenter = sendCenter,
                                checkboxRetried = true,
                                prepared = prepared,
                                onFinished = onFinished,
                            )
                        }, CHECKBOX_SETTLE_MILLIS)
                    }
                } else {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    onFinished(false, null, "未找到微信相册发送按钮，已安全返回")
                }
                return@captureScreen
            }
            val center = greenBox.centerX to greenBox.centerY
            cachedLayoutByWindow.compute(cacheKey) { _, old ->
                (old ?: CachedWeChatLayout()).copy(gallerySendCenter = center)
            }
            tap(center.first, center.second) { tapped ->
                if (!tapped) {
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    onFinished(false, null, "补点微信发送按钮失败")
                } else {
                    reportSuccess(
                        clickSendMs = SystemClock.elapsedRealtime() - startedAtMs,
                        stageMs = stageMs,
                        step1Ms = step1Ms,
                        step2Ms = step2Ms,
                        step3Ms = step3Ms,
                        albumCacheHit = albumCacheHit,
                        fallbackScreenshotUsed = true,
                        prepared = prepared,
                        onFinished = onFinished,
                    )
                }
            }
        }
    }

    private fun reportSuccess(
        clickSendMs: Long,
        stageMs: Long,
        step1Ms: Long,
        step2Ms: Long,
        step3Ms: Long,
        albumCacheHit: Boolean,
        fallbackScreenshotUsed: Boolean,
        prepared: PreparedGif,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        MediaStoreStager.scheduleCleanup(service, prepared.uri)
        val metrics = OverlaySendMetrics(
            channel = "wechat_gif_gallery",
            targetPackage = WECHAT_PACKAGE_NAME,
            animated = true,
            totalMillis = clickSendMs,
            detail = mapOf(
                "stageMs" to stageMs,
                "step1PlusMs" to step1Ms,
                "step2AlbumMs" to step2Ms,
                "step3SelectMs" to step3Ms,
                "albumCacheHit" to albumCacheHit,
                "fallbackSendShot" to fallbackScreenshotUsed,
            ),
        )
        Log.i(
            TAG,
            "WECHAT_GIF SENT_OK totalMs=$clickSendMs stageMs=$stageMs step1=$step1Ms step2=$step2Ms " +
                "step3=$step3Ms albumCacheHit=$albumCacheHit fallbackShot=$fallbackScreenshotUsed",
        )
        onFinished(true, metrics, null)
    }

    private fun abortWithCleanup(
        prepFuture: Future<PreparedGif?>,
        message: String,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        worker.execute {
            runCatching { prepFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrNull()?.let { prepared ->
                MediaStoreStager.deleteNow(service, prepared.uri)
            }
        }
        onFinished(false, null, message)
    }

    private fun isNonGalleryWeChatActivity(className: String): Boolean {
        if (className.isBlank()) return false
        val lower = className.lowercase()
        return lower.contains("luckymoney") ||
            lower.contains("wallet") ||
            lower.contains("remittance") ||
            lower.contains("voip") ||
            lower.contains("location") ||
            lower.contains("sight")
    }

    private fun currentWeChatWindowId(): Int? {
        val candidates = TargetWindowLocator.fromAccessibilityWindows(service.windows)
        return TargetWindowLocator.selectChatWindow(candidates, WECHAT_PACKAGE_NAME)?.windowId
    }

    private fun isImeVisible(): Boolean = service.windows.orEmpty().any { window ->
        window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }

    @TargetApi(30)
    private fun captureScreen(retry: Int = 0, callback: (Bitmap?) -> Unit) {
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            worker,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val software = try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        try {
                            hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                        }
                    } finally {
                        buffer.close()
                    }
                    mainHandler.post { callback(software) }
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && retry < 4) {
                        mainHandler.postDelayed({ captureScreen(retry + 1, callback) }, SCREENSHOT_COOLDOWN_RETRY_MILLIS)
                    } else {
                        DiagnosticLogger.warn(
                            "overlay_send",
                            "screenshot_failed",
                            fields = mapOf("errorCode" to errorCode, "retry" to retry),
                        )
                        mainHandler.post { callback(null) }
                    }
                }
            },
        )
    }

    private fun tap(x: Float, y: Float, callback: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MILLIS)
        val dispatched = service.dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = callback(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = callback(false)
            },
            null,
        )
        if (!dispatched) callback(false)
    }

    private data class PreparedGif(
        val uri: Uri,
        val readyAtMs: Long,
    )

    private data class CachedWeChatLayout(
        val albumCenter: Pair<Float, Float>? = null,
        val gallerySendCenter: Pair<Float, Float>? = null,
    )

    private companion object {
        const val TAG = "EmoRepo-Overlay"
        const val OVERLAY_DISMISS_WAIT_MILLIS = 70L
        const val IME_HIDE_WAIT_MILLIS = 190L
        const val PLUS_PANEL_EXPAND_CACHED_LANDSCAPE_MILLIS = 260L
        const val PLUS_PANEL_EXPAND_CACHED_PORTRAIT_MILLIS = 320L
        const val PLUS_PANEL_EXPAND_SCAN_MILLIS = 380L
        const val GALLERY_RENDER_SETTLE_MILLIS = 260L
        const val GALLERY_OPEN_FALLBACK_MILLIS = 750L
        const val CHECKBOX_SETTLE_MILLIS = 130L
        const val SEND_CONFIRM_WAIT_MILLIS = 480L
        const val SCREENSHOT_COOLDOWN_RETRY_MILLIS = 180L
        const val TAP_DURATION_MILLIS = 30L
    }
}
