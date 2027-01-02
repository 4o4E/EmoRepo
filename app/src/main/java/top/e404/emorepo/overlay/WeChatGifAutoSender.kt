package top.e404.emorepo.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.TargetApi
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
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
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryStageRecorder

/**
 * 微信 GIF 优化版全自动发送器（Android 11+）：
 * 1. 并行准备：写临时 GIF 到 Pictures/EmoRepoSend/ 与收起面板同步执行；
 * 2. 截屏 1：检查底栏右下角是否为微信绿「发送」（有草稿则立即拦截提示清空）或「+」并点击；
 * 3. 相册坐标按窗口尺寸缓存：命中时免截屏 2 直接点击，未命中则截屏定位并缓存；
 * 4. 窗口切换事件驱动进相册页：等待网格渲染后跳过首帧比对，按真实系统栏 WindowInsets 直接勾选第一格；
 * 5. 勾选第一格后直接点已知右下角发送按钮（免截屏），仅窗口切回原聊天页时才确认成功，未切回时补截屏找绿按钮或实测网格顶边自校准补点。
 */
internal class WeChatGifAutoSender(
    private val service: AccessibilityService,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "EmoRepo-WeChatGif").apply { isDaemon = true }
    }
    private val activeWindowSignal = AtomicReference<((Int, String) -> Unit)?>(null)
    private val albumCenterByWindow = ConcurrentHashMap<String, Pair<Float, Float>>()
    private val galleryLayoutByKey = ConcurrentHashMap<String, CachedGalleryLayout>()

    fun onWeChatWindowEvent(windowId: Int, className: String = "") {
        activeWindowSignal.get()?.invoke(windowId, className)
    }

    fun shutdown() {
        activeWindowSignal.set(null)
        mainHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }

    fun send(
        file: File,
        startedAtMs: Long,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val display = service.resources.displayMetrics
        val recorder = TelemetryStageRecorder(startedAtMs)
        val debugContext = ConcurrentHashMap<String, Any?>()
        debugContext["screen"] = "${display.widthPixels}x${display.heightPixels}"
        debugContext["density"] = display.density
        debugContext["fileBytes"] = file.length()

        fun failBeforeSession(errorCode: String, message: String) {
            onFinished(
                false,
                OverlaySendMetrics(
                    channel = CHANNEL_WECHAT_GIF,
                    targetPackage = WECHAT_PACKAGE_NAME,
                    animated = true,
                    totalMillis = recorder.totalElapsedMs(),
                    detail = debugContext.toMap(),
                    stages = recorder.snapshot(),
                    errorCode = errorCode,
                ),
                message,
            )
        }

        if (Build.VERSION.SDK_INT < 30) {
            recorder.record("sdk_check", TelemetryOutcomes.FAILURE, detail = mapOf("sdk" to Build.VERSION.SDK_INT))
            failBeforeSession("SDK_UNSUPPORTED", "Android 10 及以下不支持微信动图截屏自动发送")
            return
        }
        val candidates = TargetWindowLocator.fromAccessibilityWindows(service.windows)
        val chatWindow = TargetWindowLocator.selectChatWindow(candidates, WECHAT_PACKAGE_NAME)
        if (chatWindow == null) {
            recorder.record("resolve_window", TelemetryOutcomes.FAILURE, detail = mapOf("candidateCount" to candidates.size))
            failBeforeSession("CHAT_WINDOW_NOT_FOUND", "未找到微信聊天窗口")
            return
        }
        val winBox = IntBox(chatWindow.left, chatWindow.top, chatWindow.right, chatWindow.bottom)
        val density = display.density
        val cacheKey = "${winBox.left},${winBox.top},${winBox.right},${winBox.bottom}@$density"
        val (statusBarTopPx, navBarBottomPx) = readSystemBarInsets()
        debugContext["win"] = "${winBox.left},${winBox.top},${winBox.right},${winBox.bottom}"
        debugContext["statusTop"] = statusBarTopPx
        debugContext["navBottom"] = navBarBottomPx

        val imeVisible = isImeVisible()
        debugContext["imeVisible"] = imeVisible
        recorder.record(
            "init",
            detail = mapOf(
                "win" to debugContext["win"],
                "statusTop" to statusBarTopPx,
                "navBottom" to navBarBottomPx,
                "imeVisible" to imeVisible,
            ),
        )

        val session = GifSendSession(
            chatWindowId = chatWindow.windowId,
            win = winBox,
            density = density,
            statusBarTopPx = statusBarTopPx,
            navBarBottomPx = navBarBottomPx,
            cacheKey = cacheKey,
            startedAtMs = startedAtMs,
            recorder = recorder,
            debugContext = debugContext,
            onFinished = onFinished,
        )

        // 与收起悬浮窗并行写入 MediaStore，不解码首帧样本。
        val prepFuture: Future<PreparedGif?> = worker.submit<PreparedGif?> {
            val uri = MediaStoreStager.stageToPictures(service, file, "image/gif") ?: return@submit null
            PreparedGif(uri = uri, readyAtMs = SystemClock.elapsedRealtime())
        }

        if (imeVisible) {
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
        val initialDelay = if (imeVisible) IME_HIDE_WAIT_MILLIS else OVERLAY_DISMISS_WAIT_MILLIS
        mainHandler.postDelayed({ runStep1CheckPlus(session, prepFuture) }, initialDelay)
    }

    @TargetApi(30)
    private fun runStep1CheckPlus(
        session: GifSendSession,
        prepFuture: Future<PreparedGif?>,
    ) {
        captureScreen(session, "step1_screenshot") { shot ->
            if (shot == null) {
                session.recorder.record("step1_check_plus", TelemetryOutcomes.FAILURE, detail = mapOf("reason" to "screenshot_null"))
                abortWithCleanup(session, prepFuture, "STEP1_SCREENSHOT_FAILED", "无法截取屏幕校验微信输入框状态")
                return@captureScreen
            }
            val detection = try {
                WeChatVisualDetector.analyzeBottomRightAction(BitmapPixelSource(shot), session.win, session.density)
            } finally {
                shot.recycle()
            }
            session.step1Ms = SystemClock.elapsedRealtime() - session.startedAtMs
            session.debugContext["step1PlusMs"] = session.step1Ms
            when (detection) {
                is BottomActionDetection.InputNotEmpty -> {
                    session.debugContext["greenRatio"] = detection.greenRatio
                    session.recorder.record(
                        "step1_check_plus",
                        TelemetryOutcomes.FAILURE,
                        detail = mapOf("result" to "input_not_empty", "greenRatio" to detection.greenRatio),
                    )
                    Log.i(TAG, "WECHAT_GIF step1=${session.step1Ms}ms INPUT_NOT_EMPTY greenRatio=${detection.greenRatio}")
                    abortWithCleanup(session, prepFuture, "INPUT_NOT_EMPTY", "请先清空输入框后再发送动图")
                }
                is BottomActionDetection.NotFound -> {
                    session.recorder.record(
                        "step1_check_plus",
                        TelemetryOutcomes.FAILURE,
                        detail = mapOf("result" to "not_found", "reason" to detection.reason),
                    )
                    Log.w(TAG, "WECHAT_GIF step1=${session.step1Ms}ms PLUS_NOT_FOUND reason=${detection.reason}")
                    abortWithCleanup(session, prepFuture, "PLUS_NOT_FOUND", "请先打开微信聊天页再发送动图")
                }
                is BottomActionDetection.PlusButton -> {
                    val plusPoint = "${detection.centerX.toInt()},${detection.centerY.toInt()}"
                    session.debugContext["plusPoint"] = plusPoint
                    session.recorder.record("step1_check_plus", detail = mapOf("plusPoint" to plusPoint))
                    Log.i(TAG, "WECHAT_GIF step1=${session.step1Ms}ms PLUS_FOUND (${detection.centerX},${detection.centerY})")
                    val prepared = runCatching { prepFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrNull()
                    if (prepared == null) {
                        session.recorder.record("stage_gif", TelemetryOutcomes.FAILURE)
                        session.reportFailure("STAGE_GIF_FAILED", "准备微信动图文件失败")
                        return@captureScreen
                    }
                    session.stageMs = prepared.readyAtMs - session.startedAtMs
                    session.debugContext["stageMs"] = session.stageMs
                    session.recorder.record("stage_gif", durationMs = session.stageMs)
                    tap(detection.centerX, detection.centerY) { tapped ->
                        if (!tapped) {
                            session.recorder.record("tap_plus", TelemetryOutcomes.FAILURE)
                            MediaStoreStager.deleteNow(service, prepared.uri)
                            session.reportFailure("TAP_PLUS_FAILED", "点击微信加号失败")
                            return@tap
                        }
                        runStep2OpenAlbum(session, prepared, allowCachedAlbum = true)
                    }
                }
            }
        }
    }

    @TargetApi(30)
    private fun runStep2OpenAlbum(
        session: GifSendSession,
        prepared: PreparedGif,
        allowCachedAlbum: Boolean,
    ) {
        val cached = if (allowCachedAlbum) albumCenterByWindow[session.cacheKey] else null
        if (cached != null) {
            val cachedDelay = if (session.win.height > session.win.width) {
                PLUS_PANEL_EXPAND_CACHED_PORTRAIT_MILLIS
            } else {
                PLUS_PANEL_EXPAND_CACHED_LANDSCAPE_MILLIS
            }
            mainHandler.postDelayed({
                session.step2Ms = SystemClock.elapsedRealtime() - session.startedAtMs
                session.albumCacheHit = true
                session.debugContext["step2AlbumMs"] = session.step2Ms
                session.debugContext["albumCacheHit"] = true
                session.debugContext["albumPoint"] = "${cached.first.toInt()},${cached.second.toInt()}"
                session.recorder.record(
                    "step2_open_album",
                    detail = mapOf("cacheHit" to true, "albumPoint" to session.debugContext["albumPoint"]),
                )
                Log.i(TAG, "WECHAT_GIF step2=${session.step2Ms}ms ALBUM_CACHED (${cached.first},${cached.second})")
                clickAlbumAndWaitGallery(session, cached.first, cached.second, prepared)
            }, cachedDelay)
            return
        }

        mainHandler.postDelayed({
            captureScreen(session, "step2_screenshot") { shot ->
                if (shot == null) {
                    session.recorder.record("step2_open_album", TelemetryOutcomes.FAILURE, detail = mapOf("reason" to "screenshot_null"))
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    session.reportFailure("STEP2_SCREENSHOT_FAILED", "截取微信功能面板失败")
                    return@captureScreen
                }
                val albumBox = try {
                    WeChatVisualDetector.findAlbumCard(BitmapPixelSource(shot), session.win, session.density)
                } finally {
                    shot.recycle()
                }
                session.step2Ms = SystemClock.elapsedRealtime() - session.startedAtMs
                session.debugContext["step2AlbumMs"] = session.step2Ms
                if (albumBox == null) {
                    session.recorder.record("step2_open_album", TelemetryOutcomes.FAILURE, detail = mapOf("reason" to "album_not_found"))
                    Log.w(TAG, "WECHAT_GIF step2=${session.step2Ms}ms ALBUM_NOT_FOUND")
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    session.reportFailure("ALBUM_NOT_FOUND", "未识别到微信相册入口")
                    return@captureScreen
                }
                val center = albumBox.centerX to albumBox.centerY
                albumCenterByWindow[session.cacheKey] = center
                session.albumCacheHit = false
                session.debugContext["albumCacheHit"] = false
                session.debugContext["albumPoint"] = "${center.first.toInt()},${center.second.toInt()}"
                session.recorder.record(
                    "step2_open_album",
                    detail = mapOf("cacheHit" to false, "albumPoint" to session.debugContext["albumPoint"]),
                )
                Log.i(TAG, "WECHAT_GIF step2=${session.step2Ms}ms ALBUM_DETECTED (${center.first},${center.second})")
                clickAlbumAndWaitGallery(session, center.first, center.second, prepared)
            }
        }, PLUS_PANEL_EXPAND_SCAN_MILLIS)
    }

    @TargetApi(30)
    private fun clickAlbumAndWaitGallery(
        session: GifSendSession,
        albumX: Float,
        albumY: Float,
        prepared: PreparedGif,
    ) {
        val triggered = AtomicBoolean(false)
        val fallbackTask = Runnable {
            if (triggered.compareAndSet(false, true)) {
                activeWindowSignal.set(null)
                session.recorder.record("wait_gallery", detail = mapOf("trigger" to "timeout_fallback"))
                runStep3SelectFirstCell(session, prepared)
            }
        }
        activeWindowSignal.set { changedWindowId, className ->
            if (changedWindowId != session.chatWindowId && triggered.compareAndSet(false, true)) {
                activeWindowSignal.set(null)
                mainHandler.removeCallbacks(fallbackTask)
                if (isNonGalleryWeChatActivity(className)) {
                    session.debugContext["unexpectedActivity"] = className
                    session.recorder.record(
                        "wait_gallery",
                        TelemetryOutcomes.FAILURE,
                        detail = mapOf("unexpectedActivity" to className),
                    )
                    Log.w(TAG, "WECHAT_GIF UNEXPECTED_ACTIVITY class=$className backing out safely")
                    albumCenterByWindow.remove(session.cacheKey)
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    session.reportFailure("UNEXPECTED_WECHAT_ACTIVITY", "未进入微信相册页，已安全取消")
                    return@set
                }
                session.isBottomSheetPicker = WeChatVisualDetector.isBottomSheetPickerClass(className)
                session.debugContext["galleryClass"] = className
                session.debugContext["isBottomSheetPicker"] = session.isBottomSheetPicker
                session.recorder.record(
                    "wait_gallery",
                    detail = mapOf(
                        "trigger" to "window_event",
                        "class" to className,
                        "isBottomSheetPicker" to session.isBottomSheetPicker,
                    ),
                )
                val settleMs = if (session.isBottomSheetPicker) {
                    BOTTOM_SHEET_GALLERY_SETTLE_MILLIS
                } else {
                    GALLERY_RENDER_SETTLE_MILLIS
                }
                mainHandler.postDelayed({ runStep3SelectFirstCell(session, prepared) }, settleMs)
            }
        }

        tap(albumX, albumY) { tapped ->
            if (!tapped) {
                activeWindowSignal.set(null)
                session.recorder.record("tap_album", TelemetryOutcomes.FAILURE)
                MediaStoreStager.deleteNow(service, prepared.uri)
                session.reportFailure("TAP_ALBUM_FAILED", "点击微信相册失败")
                return@tap
            }
            mainHandler.postDelayed(fallbackTask, GALLERY_OPEN_FALLBACK_MILLIS)
        }
    }

    @TargetApi(30)
    private fun runStep3SelectFirstCell(
        session: GifSendSession,
        prepared: PreparedGif,
    ) {
        val currentWinId = currentWeChatWindowId()
        if (currentWinId == session.chatWindowId) {
            // 仍停留在聊天窗口说明未进入相册：若使用了缓存坐标则清缓存重扫，否则直接中止。
            if (session.albumCacheHit) {
                session.recorder.record("step3_gallery_check", TelemetryOutcomes.FALLBACK_SUCCESS, detail = mapOf("action" to "invalidate_album_cache"))
                albumCenterByWindow.remove(session.cacheKey)
                runStep2OpenAlbum(session, prepared, allowCachedAlbum = false)
            } else {
                session.recorder.record("step3_gallery_check", TelemetryOutcomes.FAILURE, detail = mapOf("reason" to "stayed_in_chat"))
                MediaStoreStager.deleteNow(service, prepared.uri)
                session.reportFailure("GALLERY_NOT_OPENED", "未能打开微信相册，已取消发送")
            }
            return
        }

        val cached = galleryLayoutByKey[session.galleryCacheKey()]
        val layout = WeChatVisualDetector.estimateGalleryQuickLayout(
            win = session.win,
            density = session.density,
            statusBarTopPx = session.statusBarTopPx,
            navigationBarBottomPx = session.navBarBottomPx,
            calibratedGridTopPx = cached?.gridTop,
            isBottomSheetPicker = session.isBottomSheetPicker,
        )
        val sendCenter = cached?.sendCenter ?: layout.sendButtonCenter
        session.step3Ms = SystemClock.elapsedRealtime() - session.startedAtMs
        session.debugContext["step3SelectMs"] = session.step3Ms
        session.debugContext["gridTop"] = layout.gridTop
        session.debugContext["gridTopCached"] = cached?.gridTop != null
        session.debugContext["checkboxPoint"] = "${layout.checkboxX.toInt()},${layout.checkboxY.toInt()}"
        session.debugContext["sendPoint"] = "${sendCenter.first.toInt()},${sendCenter.second.toInt()}"
        session.recorder.record(
            "step3_select_first_cell",
            detail = mapOf(
                "gridTop" to layout.gridTop,
                "isBottomSheetPicker" to session.isBottomSheetPicker,
                "checkbox" to session.debugContext["checkboxPoint"],
                "send" to session.debugContext["sendPoint"],
            ),
        )
        Log.i(
            TAG,
            "WECHAT_GIF step3=${session.step3Ms}ms FAST_SELECT sheet=${session.isBottomSheetPicker} " +
                "statusTop=${session.statusBarTopPx} navBottom=${session.navBarBottomPx} " +
                "gridTop=${layout.gridTop} checkbox=(${layout.checkboxX},${layout.checkboxY}) send=$sendCenter",
        )
        tap(layout.checkboxX, layout.checkboxY) { tapped ->
            if (!tapped) {
                session.recorder.record("tap_checkbox", TelemetryOutcomes.FAILURE)
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                session.reportFailure("TAP_CHECKBOX_FAILED", "勾选微信相册动图失败")
                return@tap
            }
            mainHandler.postDelayed({
                runStep4ClickSend(
                    session = session,
                    checkboxPoint = layout.checkboxX to layout.checkboxY,
                    sendCenter = sendCenter,
                    checkboxRetried = false,
                    prepared = prepared,
                )
            }, CHECKBOX_SETTLE_MILLIS)
        }
    }

    @TargetApi(30)
    private fun runStep4ClickSend(
        session: GifSendSession,
        checkboxPoint: Pair<Float, Float>,
        sendCenter: Pair<Float, Float>,
        checkboxRetried: Boolean,
        prepared: PreparedGif,
    ) {
        // 勾选后尚未点发送就已经退回聊天窗口，说明勾选误触关闭了相册（例如底部弹层遮罩），严禁误判为发送成功。
        if (currentWeChatWindowId() == session.chatWindowId) {
            galleryLayoutByKey.remove(session.galleryCacheKey())
            session.recorder.record(
                "step4_pre_send_check",
                TelemetryOutcomes.FAILURE,
                detail = mapOf("reason" to "picker_dismissed_before_send", "retried" to checkboxRetried),
            )
            Log.w(TAG, "WECHAT_GIF GALLERY_DISMISSED_BEFORE_SEND retried=$checkboxRetried")
            MediaStoreStager.deleteNow(service, prepared.uri)
            session.reportFailure("GALLERY_DISMISSED_BEFORE_SEND", "微信相册意外关闭，未发送动图")
            return
        }

        val confirmed = AtomicBoolean(false)
        var clickSendMs = 0L

        val fallbackTask = Runnable {
            if (!confirmed.compareAndSet(false, true)) return@Runnable
            activeWindowSignal.set(null)
            val afterWinId = currentWeChatWindowId()
            if (afterWinId == session.chatWindowId) {
                galleryLayoutByKey.compute(session.galleryCacheKey()) { _, old ->
                    (old ?: CachedGalleryLayout()).copy(sendCenter = sendCenter)
                }
                session.recorder.record("step4_confirm", detail = mapOf("via" to "poll_after_wait", "retried" to checkboxRetried))
                reportSuccess(session, clickSendMs, fallbackScreenshotUsed = checkboxRetried, prepared = prepared)
            } else {
                fallbackDetectAndClickGreenSend(session, checkboxPoint, sendCenter, checkboxRetried, prepared)
            }
        }

        // 仅当真正切回原聊天窗口 chatWindowId 时才判定发送成功，避免相册内下拉或子弹窗造成假成功。
        activeWindowSignal.set { changedWindowId, _ ->
            if (changedWindowId == session.chatWindowId && confirmed.compareAndSet(false, true)) {
                activeWindowSignal.set(null)
                mainHandler.removeCallbacks(fallbackTask)
                galleryLayoutByKey.compute(session.galleryCacheKey()) { _, old ->
                    (old ?: CachedGalleryLayout()).copy(sendCenter = sendCenter)
                }
                session.recorder.record("step4_confirm", detail = mapOf("via" to "window_event", "retried" to checkboxRetried))
                reportSuccess(session, clickSendMs, fallbackScreenshotUsed = checkboxRetried, prepared = prepared)
            }
        }

        tap(sendCenter.first, sendCenter.second) { tapped ->
            if (!tapped) {
                activeWindowSignal.set(null)
                confirmed.set(true)
                session.recorder.record("step4_tap_send", TelemetryOutcomes.FAILURE)
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                session.reportFailure("TAP_SEND_FAILED", "点击微信发送按钮失败")
                return@tap
            }
            clickSendMs = SystemClock.elapsedRealtime() - session.startedAtMs
            mainHandler.postDelayed(fallbackTask, SEND_CONFIRM_WAIT_MILLIS)
        }
    }

    @TargetApi(30)
    private fun fallbackDetectAndClickGreenSend(
        session: GifSendSession,
        checkboxPoint: Pair<Float, Float>,
        sendCenter: Pair<Float, Float>,
        checkboxRetried: Boolean,
        prepared: PreparedGif,
    ) {
        captureScreen(session, "fallback_screenshot") { shot ->
            if (shot == null) {
                session.recorder.record("fallback_detect", TelemetryOutcomes.FAILURE, detail = mapOf("reason" to "screenshot_null"))
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                MediaStoreStager.deleteNow(service, prepared.uri)
                session.reportFailure("FALLBACK_SCREENSHOT_FAILED", "无法确认微信发送状态")
                return@captureScreen
            }
            val pixels = BitmapPixelSource(shot)
            val greenBox: IntBox?
            val detectedGridTop: Int?
            try {
                greenBox = WeChatVisualDetector.findGreenSendButton(pixels, session.win, session.density, session.navBarBottomPx)
                detectedGridTop = if (greenBox == null && !checkboxRetried) {
                    WeChatVisualDetector.detectGalleryGridTop(
                        source = pixels,
                        win = session.win,
                        density = session.density,
                        statusBarTopPx = session.statusBarTopPx,
                        isBottomSheetPicker = session.isBottomSheetPicker,
                    )
                } else {
                    null
                }
            } finally {
                shot.recycle()
            }
            if (greenBox == null) {
                val nowWinId = currentWeChatWindowId()
                if (nowWinId == session.chatWindowId) {
                    session.recorder.record("fallback_detect", detail = mapOf("result" to "already_returned_chat"))
                    reportSuccess(
                        session = session,
                        clickSendMs = SystemClock.elapsedRealtime() - session.startedAtMs,
                        fallbackScreenshotUsed = true,
                        prepared = prepared,
                    )
                } else if (!checkboxRetried) {
                    // 未检测到绿色发送按钮：用本张兜底截屏实测到的相册真实顶边自校准并补点一次勾选。
                    session.debugContext["detectedGridTop"] = detectedGridTop
                    val retryPoint = if (detectedGridTop != null) {
                        galleryLayoutByKey.compute(session.galleryCacheKey()) { _, old ->
                            (old ?: CachedGalleryLayout()).copy(gridTop = detectedGridTop)
                        }
                        val calibrated = WeChatVisualDetector.estimateGalleryQuickLayout(
                            win = session.win,
                            density = session.density,
                            statusBarTopPx = session.statusBarTopPx,
                            navigationBarBottomPx = session.navBarBottomPx,
                            calibratedGridTopPx = detectedGridTop,
                            isBottomSheetPicker = session.isBottomSheetPicker,
                        )
                        calibrated.checkboxX to calibrated.checkboxY
                    } else {
                        checkboxPoint
                    }
                    session.debugContext["retryCheckboxPoint"] = "${retryPoint.first.toInt()},${retryPoint.second.toInt()}"
                    session.recorder.record(
                        "fallback_checkbox_retry",
                        TelemetryOutcomes.FALLBACK_SUCCESS,
                        detail = mapOf(
                            "detectedGridTop" to detectedGridTop,
                            "retryCheckbox" to session.debugContext["retryCheckboxPoint"],
                        ),
                    )
                    Log.w(
                        TAG,
                        "WECHAT_GIF CHECKBOX_RETRY detectedGridTop=$detectedGridTop tapping (${retryPoint.first},${retryPoint.second})",
                    )
                    tap(retryPoint.first, retryPoint.second) { retapped ->
                        if (!retapped) {
                            session.recorder.record("fallback_tap_checkbox", TelemetryOutcomes.FAILURE)
                            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            MediaStoreStager.deleteNow(service, prepared.uri)
                            session.reportFailure("RETRY_CHECKBOX_TAP_FAILED", "补点勾选微信动图失败")
                            return@tap
                        }
                        mainHandler.postDelayed({
                            runStep4ClickSend(
                                session = session,
                                checkboxPoint = retryPoint,
                                sendCenter = sendCenter,
                                checkboxRetried = true,
                                prepared = prepared,
                            )
                        }, CHECKBOX_SETTLE_MILLIS)
                    }
                } else {
                    session.recorder.record(
                        "fallback_detect",
                        TelemetryOutcomes.FAILURE,
                        detail = mapOf("result" to "green_send_not_found_after_retry"),
                    )
                    DiagnosticLogger.warn(
                        "overlay_send",
                        "wechat_gallery_send_not_found",
                        fields = mapOf(
                            "win" to "${session.win.left},${session.win.top},${session.win.right},${session.win.bottom}",
                            "density" to session.density,
                            "statusTop" to session.statusBarTopPx,
                            "navBottom" to session.navBarBottomPx,
                            "checkbox" to "${checkboxPoint.first.toInt()},${checkboxPoint.second.toInt()}",
                        ),
                    )
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    session.reportFailure("GALLERY_SEND_NOT_FOUND", "未找到微信相册发送按钮，已安全返回")
                }
                return@captureScreen
            }
            val center = greenBox.centerX to greenBox.centerY
            galleryLayoutByKey.compute(session.galleryCacheKey()) { _, old ->
                (old ?: CachedGalleryLayout()).copy(sendCenter = center)
            }
            session.debugContext["fallbackSendPoint"] = "${center.first.toInt()},${center.second.toInt()}"
            session.recorder.record(
                "fallback_detect",
                TelemetryOutcomes.FALLBACK_SUCCESS,
                detail = mapOf("greenSend" to session.debugContext["fallbackSendPoint"]),
            )
            tap(center.first, center.second) { tapped ->
                if (!tapped) {
                    session.recorder.record("fallback_tap_send", TelemetryOutcomes.FAILURE)
                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    MediaStoreStager.deleteNow(service, prepared.uri)
                    session.reportFailure("FALLBACK_SEND_TAP_FAILED", "补点微信发送按钮失败")
                } else {
                    reportSuccess(
                        session = session,
                        clickSendMs = SystemClock.elapsedRealtime() - session.startedAtMs,
                        fallbackScreenshotUsed = true,
                        prepared = prepared,
                    )
                }
            }
        }
    }

    private fun reportSuccess(
        session: GifSendSession,
        clickSendMs: Long,
        fallbackScreenshotUsed: Boolean,
        prepared: PreparedGif,
    ) {
        MediaStoreStager.scheduleCleanup(service, prepared.uri)
        session.debugContext["fallbackSendShot"] = fallbackScreenshotUsed
        val metrics = OverlaySendMetrics(
            channel = CHANNEL_WECHAT_GIF,
            targetPackage = WECHAT_PACKAGE_NAME,
            animated = true,
            totalMillis = clickSendMs,
            detail = session.debugContext.toMap(),
            stages = session.recorder.snapshot(),
            fallbackUsed = fallbackScreenshotUsed,
        )
        Log.i(
            TAG,
            "WECHAT_GIF SENT_OK totalMs=$clickSendMs stageMs=${session.stageMs} step1=${session.step1Ms} " +
                "step2=${session.step2Ms} step3=${session.step3Ms} albumCacheHit=${session.albumCacheHit} fallbackShot=$fallbackScreenshotUsed",
        )
        session.onFinished(true, metrics, null)
    }

    private fun abortWithCleanup(
        session: GifSendSession,
        prepFuture: Future<PreparedGif?>,
        errorCode: String,
        message: String,
    ) {
        worker.execute {
            runCatching { prepFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrNull()?.let { prepared ->
                MediaStoreStager.deleteNow(service, prepared.uri)
            }
        }
        session.reportFailure(errorCode, message)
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

    @TargetApi(30)
    private fun readSystemBarInsets(): Pair<Int, Int> = runCatching {
        val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val insets = windowManager.currentWindowMetrics.windowInsets
        val top = insets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
        ).top
        val bottom = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
        top to bottom
    }.getOrDefault(0 to 0)

    private fun currentWeChatWindowId(): Int? {
        val candidates = TargetWindowLocator.fromAccessibilityWindows(service.windows)
        return TargetWindowLocator.selectChatWindow(candidates, WECHAT_PACKAGE_NAME)?.windowId
    }

    private fun isImeVisible(): Boolean = service.windows.orEmpty().any { window ->
        window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }

    @TargetApi(30)
    private fun captureScreen(
        session: GifSendSession,
        stageName: String,
        retry: Int = 0,
        callback: (Bitmap?) -> Unit,
    ) {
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
                        mainHandler.postDelayed(
                            { captureScreen(session, stageName, retry + 1, callback) },
                            SCREENSHOT_COOLDOWN_RETRY_MILLIS,
                        )
                    } else {
                        session.debugContext["screenshotErrorCode"] = errorCode
                        session.debugContext["screenshotRetry"] = retry
                        session.recorder.record(
                            stageName,
                            TelemetryOutcomes.FAILURE,
                            detail = mapOf("errorCode" to errorCode, "retry" to retry),
                        )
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

    private class GifSendSession(
        val chatWindowId: Int,
        val win: IntBox,
        val density: Float,
        val statusBarTopPx: Int,
        val navBarBottomPx: Int,
        val cacheKey: String,
        val startedAtMs: Long,
        val recorder: TelemetryStageRecorder,
        val debugContext: ConcurrentHashMap<String, Any?>,
        val onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        var stageMs: Long = 0L
        var step1Ms: Long = 0L
        var step2Ms: Long = 0L
        var step3Ms: Long = 0L
        var albumCacheHit: Boolean = false
        var isBottomSheetPicker: Boolean = false

        fun galleryCacheKey(): String = "$cacheKey|${if (isBottomSheetPicker) "sheet" else "full"}"

        fun reportFailure(errorCode: String, message: String) {
            onFinished(
                false,
                OverlaySendMetrics(
                    channel = CHANNEL_WECHAT_GIF,
                    targetPackage = WECHAT_PACKAGE_NAME,
                    animated = true,
                    totalMillis = recorder.totalElapsedMs(),
                    detail = debugContext.toMap(),
                    stages = recorder.snapshot(),
                    errorCode = errorCode,
                ),
                message,
            )
        }
    }

    private data class PreparedGif(
        val uri: Uri,
        val readyAtMs: Long,
    )

    private data class CachedGalleryLayout(
        val gridTop: Int? = null,
        val sendCenter: Pair<Float, Float>? = null,
    )

    private companion object {
        const val TAG = "EmoRepo-Overlay"
        const val CHANNEL_WECHAT_GIF = "wechat_gif_gallery"
        const val OVERLAY_DISMISS_WAIT_MILLIS = 70L
        const val IME_HIDE_WAIT_MILLIS = 190L
        const val PLUS_PANEL_EXPAND_CACHED_LANDSCAPE_MILLIS = 260L
        const val PLUS_PANEL_EXPAND_CACHED_PORTRAIT_MILLIS = 320L
        const val PLUS_PANEL_EXPAND_SCAN_MILLIS = 380L
        const val GALLERY_RENDER_SETTLE_MILLIS = 260L
        const val BOTTOM_SHEET_GALLERY_SETTLE_MILLIS = 340L
        const val GALLERY_OPEN_FALLBACK_MILLIS = 750L
        const val CHECKBOX_SETTLE_MILLIS = 130L
        const val SEND_CONFIRM_WAIT_MILLIS = 480L
        const val SCREENSHOT_COOLDOWN_RETRY_MILLIS = 180L
        const val TAP_DURATION_MILLIS = 30L
    }
}
