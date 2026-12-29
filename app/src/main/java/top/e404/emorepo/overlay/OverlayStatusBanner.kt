package top.e404.emorepo.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 基于 TYPE_ACCESSIBILITY_OVERLAY 的轻量短时提示条：
 * 替代后台 Toast，避免 Android 13+ 未授予通知权限时草稿拦截或失败提示被系统静默屏蔽。
 */
internal class OverlayStatusBanner(
    private val context: Context,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bannerView: TextView? = null
    private val dismissTask = Runnable { hide() }

    fun show(text: String) {
        mainHandler.post {
            mainHandler.removeCallbacks(dismissTask)
            val existing = bannerView
            if (existing != null) {
                existing.text = text
                mainHandler.postDelayed(dismissTask, DISPLAY_DURATION_MILLIS)
                return@post
            }
            val view = TextView(context).apply {
                this.text = text
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                val padH = dp(18)
                val padV = dp(10)
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.argb(232, 32, 34, 40))
                }
                elevation = dp(8).toFloat()
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(108)
            }
            runCatching {
                windowManager.addView(view, params)
                bannerView = view
                mainHandler.postDelayed(dismissTask, DISPLAY_DURATION_MILLIS)
            }
        }
    }

    fun hide() {
        mainHandler.removeCallbacks(dismissTask)
        val view = bannerView ?: return
        bannerView = null
        runCatching { windowManager.removeView(view) }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val DISPLAY_DURATION_MILLIS = 2_200L
    }
}
