package top.e404.emorepo.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryStage
import top.e404.emorepo.diagnostics.TelemetryStageRecorder

data class OverlaySendMetrics(
    val channel: String,
    val targetPackage: String,
    val animated: Boolean,
    val totalMillis: Long,
    val detail: Map<String, Any?> = emptyMap(),
    val stages: List<TelemetryStage> = emptyList(),
    val fallbackUsed: Boolean = false,
    val errorCode: String? = null,
    val error: Throwable? = null,
)

/**
 * 跨应用拖放发送器（QQ 静图/GIF 零相册写入直发 + 微信静态图经 MediaStore 临时直发）。
 * 使用透明无感拖放源与无障碍专属浮层，在按下事件瞬间触发 startDragAndDrop，
 * 实现约 0.5–0.6 秒原地发送。
 */
internal class DragAndDropSender(
    private val service: AccessibilityService,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-DragSender").apply { isDaemon = true }
    }

    fun shutdown() {
        mainHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
    }

    fun send(
        targetPackage: String,
        file: File,
        mimeType: String,
        animated: Boolean,
        startedAtMs: Long,
        onBeforeDrag: () -> Unit,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val channel = if (targetPackage == QQ_PACKAGE_NAME) "qq_drag" else "wechat_drag"
        val recorder = TelemetryStageRecorder(startedAtMs)
        val display = service.resources.displayMetrics
        val baseContext = mutableMapOf<String, Any?>(
            "screen" to "${display.widthPixels}x${display.heightPixels}",
            "density" to display.density,
            "mimeType" to mimeType,
            "fileBytes" to file.length(),
        )
        fun failEarly(code: String, message: String, error: Throwable? = null) {
            onFinished(
                false,
                OverlaySendMetrics(
                    channel = channel,
                    targetPackage = targetPackage,
                    animated = animated,
                    totalMillis = recorder.totalElapsedMs(),
                    detail = baseContext.toMap(),
                    stages = recorder.snapshot(),
                    errorCode = code,
                    error = error,
                ),
                message,
            )
        }

        val candidates = TargetWindowLocator.fromAccessibilityWindows(service.windows)
        val chatWindow = TargetWindowLocator.selectChatWindow(candidates, targetPackage)
        if (chatWindow == null) {
            recorder.record("resolve_window", TelemetryOutcomes.FAILURE, detail = mapOf("candidateCount" to candidates.size))
            failEarly("CHAT_WINDOW_NOT_FOUND", "未找到目标聊天窗口")
            return
        }
        val (dropX, dropY) = TargetWindowLocator.computeDropPoint(chatWindow)
        baseContext["win"] = "${chatWindow.left},${chatWindow.top},${chatWindow.right},${chatWindow.bottom}"
        baseContext["dropPoint"] = "${dropX.toInt()},${dropY.toInt()}"
        recorder.record(
            "resolve_window",
            detail = mapOf("win" to baseContext["win"], "dropPoint" to baseContext["dropPoint"]),
        )

        worker.execute {
            val useMediaStore = targetPackage != QQ_PACKAGE_NAME
            val stagedUri: Uri?
            var stageError: Throwable? = null
            val payloadUri: Uri? = if (useMediaStore) {
                stagedUri = MediaStoreStager.stageToPictures(service, file, mimeType)
                stagedUri
            } else {
                stagedUri = null
                runCatching {
                    FileProvider.getUriForFile(
                        service,
                        "${BuildConfig.APPLICATION_ID}.files",
                        file,
                    )
                }.onFailure { error ->
                    stageError = error
                    DiagnosticLogger.error("overlay_send", "fileprovider_uri_failed", "生成 FileProvider 链接失败", error = error)
                }.getOrNull()
            }

            if (payloadUri == null) {
                recorder.record("stage_payload", TelemetryOutcomes.FAILURE, detail = mapOf("useMediaStore" to useMediaStore))
                mainHandler.post { failEarly("STAGE_PAYLOAD_FAILED", "准备待发送图片失败", stageError) }
                return@execute
            }

            val stageMillis = SystemClock.elapsedRealtime() - startedAtMs
            baseContext["stageMs"] = stageMillis
            recorder.record("stage_payload", detail = mapOf("useMediaStore" to useMediaStore))
            mainHandler.post {
                onBeforeDrag()
                performOverlayDrag(
                    channel = channel,
                    targetPackage = targetPackage,
                    payloadUri = payloadUri,
                    stagedUri = stagedUri,
                    animated = animated,
                    dropX = dropX,
                    dropY = dropY,
                    startedAtMs = startedAtMs,
                    stageMillis = stageMillis,
                    recorder = recorder,
                    baseContext = baseContext,
                    onFinished = onFinished,
                )
            }
        }
    }

    private fun performOverlayDrag(
        channel: String,
        targetPackage: String,
        payloadUri: Uri,
        stagedUri: Uri?,
        animated: Boolean,
        dropX: Float,
        dropY: Float,
        startedAtMs: Long,
        stageMillis: Long,
        recorder: TelemetryStageRecorder,
        baseContext: MutableMap<String, Any?>,
        onFinished: (Boolean, OverlaySendMetrics?, String?) -> Unit,
    ) {
        val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = service.resources.displayMetrics.density
        val boxSize = (96f * density).toInt()
        val dragStarted = AtomicBoolean(false)
        val completed = AtomicBoolean(false)

        val anchor = FrameLayout(service).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val params = WindowManager.LayoutParams(
            boxSize,
            boxSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (48f * density).toInt()
        }

        fun finishOnce(success: Boolean, errorCode: String?, reason: String?, error: Throwable? = null) {
            if (!completed.compareAndSet(false, true)) return
            runCatching { windowManager.removeView(anchor) }
            if (stagedUri != null) {
                if (success) MediaStoreStager.scheduleCleanup(service, stagedUri)
                else MediaStoreStager.deleteNow(service, stagedUri)
            }
            recorder.record(
                "drag_result",
                outcome = if (success) TelemetryOutcomes.SUCCESS else TelemetryOutcomes.FAILURE,
                detail = mapOf("dragStarted" to dragStarted.get(), "errorCode" to errorCode),
            )
            val totalMillis = SystemClock.elapsedRealtime() - startedAtMs
            val metrics = OverlaySendMetrics(
                channel = channel,
                targetPackage = targetPackage,
                animated = animated,
                totalMillis = totalMillis,
                detail = baseContext.toMap(),
                stages = recorder.snapshot(),
                errorCode = errorCode,
                error = error,
            )
            Log.i(
                TAG,
                "DRAG finished: pkg=$targetPackage success=$success totalMs=$totalMillis stageMs=$stageMillis reason=${reason.orEmpty()}",
            )
            onFinished(success, metrics, reason)
        }

        anchor.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN && dragStarted.compareAndSet(false, true)) {
                val clip = ClipData.newUri(service.contentResolver, "emoticon", payloadUri)
                val emptyShadow = object : View.DragShadowBuilder(view) {
                    override fun onProvideShadowMetrics(outShadowSize: Point, outShadowTouchPoint: Point) {
                        outShadowSize.set(1, 1)
                        outShadowTouchPoint.set(0, 0)
                    }
                    override fun onDrawShadow(canvas: Canvas) = Unit
                }
                val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
                val ok = view.startDragAndDrop(clip, emptyShadow, null, flags)
                recorder.record(
                    "start_drag",
                    outcome = if (ok) TelemetryOutcomes.SUCCESS else TelemetryOutcomes.FAILURE,
                )
                if (!ok) {
                    finishOnce(false, "START_DRAG_REJECTED", "系统拒绝启动跨应用拖放")
                }
                true
            } else {
                false
            }
        }

        anchor.setOnDragListener { _, event ->
            if (event.action == DragEvent.ACTION_DRAG_ENDED) {
                finishOnce(
                    event.result,
                    if (event.result) null else "TARGET_REJECTED_DROP",
                    if (event.result) null else "目标窗口未接收拖放",
                )
            }
            true
        }

        try {
            windowManager.addView(anchor, params)
            recorder.record("add_anchor")
        } catch (error: Throwable) {
            DiagnosticLogger.error("overlay_send", "drag_anchor_add_failed", "添加拖放锚点失败", error = error)
            if (stagedUri != null) MediaStoreStager.deleteNow(service, stagedUri)
            recorder.record("add_anchor", TelemetryOutcomes.FAILURE)
            onFinished(
                false,
                OverlaySendMetrics(
                    channel = channel,
                    targetPackage = targetPackage,
                    animated = animated,
                    totalMillis = recorder.totalElapsedMs(),
                    detail = baseContext.toMap(),
                    stages = recorder.snapshot(),
                    errorCode = "DRAG_ANCHOR_ADD_FAILED",
                    error = error,
                ),
                "无法显示无障碍浮层",
            )
            return
        }

        // 等待无障碍锚点窗口完成首帧布局绘制并注册输入通道后再派发拖放手势；若首轮按下落空则立即补发一次。
        fun dispatchDragGesture(attempt: Int) {
            if (completed.get()) return
            val location = IntArray(2).also(anchor::getLocationOnScreen)
            val fromX = location[0] + anchor.width / 2f
            val fromY = location[1] + anchor.height / 2f
            val path = Path().apply {
                moveTo(fromX, fromY)
                lineTo(fromX + 1f, fromY)
                lineTo(dropX, dropY)
                lineTo(dropX, dropY + 1f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, DRAG_GESTURE_MILLIS, false)
            val dispatched = service.dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (!dragStarted.get() && attempt == 0 && !completed.get()) {
                            recorder.record(
                                "gesture_missed_anchor",
                                TelemetryOutcomes.FALLBACK_SUCCESS,
                                detail = mapOf("retry" to 1),
                            )
                            mainHandler.postDelayed({ dispatchDragGesture(attempt = 1) }, ANCHOR_RETRY_DELAY_MILLIS)
                            return
                        }
                        recorder.record("gesture_completed", detail = mapOf("attempt" to attempt))
                        mainHandler.postDelayed({
                            finishOnce(false, "DRAG_END_TIMEOUT", "等待拖放回执超时")
                        }, DRAG_END_TIMEOUT_MILLIS)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        recorder.record("gesture_cancelled", TelemetryOutcomes.FAILURE, detail = mapOf("attempt" to attempt))
                        finishOnce(false, "DRAG_GESTURE_CANCELLED", "拖放手势被中断")
                    }
                },
                null,
            )
            if (!dispatched) {
                recorder.record("dispatch_gesture", TelemetryOutcomes.FAILURE, detail = mapOf("attempt" to attempt))
                finishOnce(false, "DISPATCH_GESTURE_FAILED", "无法派发无障碍手势")
            }
        }

        anchor.postOnAnimation {
            anchor.postDelayed({ dispatchDragGesture(attempt = 0) }, ANCHOR_READY_DELAY_MILLIS)
        }
    }

    private companion object {
        const val TAG = "EmoRepo-Overlay"
        const val ANCHOR_READY_DELAY_MILLIS = 100L
        const val ANCHOR_RETRY_DELAY_MILLIS = 80L
        const val DRAG_GESTURE_MILLIS = 460L
        const val DRAG_END_TIMEOUT_MILLIS = 700L
    }
}
