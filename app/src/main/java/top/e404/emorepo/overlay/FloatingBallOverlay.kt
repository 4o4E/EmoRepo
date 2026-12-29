package top.e404.emorepo.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import androidx.emoji2.text.EmojiCompat
import kotlin.math.abs
import top.e404.emorepo.config.DEFAULT_FLOATING_BALL_LABEL
import top.e404.emorepo.config.FloatingBallPosition
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.config.countGraphemeClusters
import top.e404.emorepo.config.isEmojiFloatingBallLabel
import top.e404.emorepo.config.validateFloatingBallLabel

/**
 * 屏幕边缘贴边悬浮球（基于 TYPE_ACCESSIBILITY_OVERLAY）：
 * 仅在已启用常驻悬浮球模式的目标应用前台展示，支持拖动贴边并记忆位置。
 */
internal class FloatingBallOverlay(
    private val context: Context,
    private val onTap: () -> Unit,
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val settingsStore = SettingsStore(context)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var ballView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentLabel: String = DEFAULT_FLOATING_BALL_LABEL
    private var pendingEmojiCallback: EmojiCompat.InitCallback? = null

    val isShowing: Boolean
        get() = ballView != null

    @SuppressLint("ClickableViewAccessibility")
    fun show(label: String = DEFAULT_FLOATING_BALL_LABEL) {
        val resolvedLabel = runCatching { validateFloatingBallLabel(label) }
            .getOrDefault(DEFAULT_FLOATING_BALL_LABEL)
        ballView?.let { existing ->
            applyLabel(existing, resolvedLabel)
            return
        }
        val metrics = context.resources.displayMetrics
        val sizePx = dp(BALL_SIZE_DP)
        val edgeMarginPx = dp(EDGE_MARGIN_DP)
        val saved = settingsStore.loadFloatingBallPosition()
        val dark = context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

        val view = TextView(context).apply {
            gravity = Gravity.CENTER
            includeFontPadding = false
            contentDescription = "打开 EmoRepo 表情面板"
            setTextColor(if (dark) Color.WHITE else Color.rgb(30, 30, 34))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (dark) Color.argb(210, 44, 46, 54) else Color.argb(225, 252, 252, 255))
                setStroke(dp(1), if (dark) Color.argb(140, 120, 150, 210) else Color.argb(130, 60, 110, 190))
            }
            elevation = dp(6).toFloat()
            applyLabel(this, resolvedLabel)
        }

        val initialX = if (saved.snapRight) metrics.widthPixels - sizePx - edgeMarginPx else edgeMarginPx
        val initialY = (metrics.heightPixels * saved.verticalFraction).toInt()
            .coerceIn(dp(48), (metrics.heightPixels - sizePx - dp(48)).coerceAtLeast(dp(48)))

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        view.setOnTouchListener { _, event ->
            val currentMetrics = context.resources.displayMetrics
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = (startX + dx.toInt()).coerceIn(0, currentMetrics.widthPixels - sizePx)
                        params.y = (startY + dy.toInt()).coerceIn(
                            dp(36),
                            (currentMetrics.heightPixels - sizePx - dp(36)).coerceAtLeast(dp(36)),
                        )
                        runCatching { windowManager.updateViewLayout(view, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        val snapRight = params.x + sizePx / 2 >= currentMetrics.widthPixels / 2
                        params.x = if (snapRight) {
                            currentMetrics.widthPixels - sizePx - edgeMarginPx
                        } else {
                            edgeMarginPx
                        }
                        runCatching { windowManager.updateViewLayout(view, params) }
                        val fraction = (params.y.toFloat() / currentMetrics.heightPixels.coerceAtLeast(1))
                            .coerceIn(0.08f, 0.90f)
                        settingsStore.saveFloatingBallPosition(FloatingBallPosition(snapRight, fraction))
                    } else {
                        onTap()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }

        runCatching {
            windowManager.addView(view, params)
            ballView = view
            layoutParams = params
        }
    }

    fun hide() {
        unregisterEmojiCallback()
        val view = ballView ?: return
        ballView = null
        layoutParams = null
        runCatching { windowManager.removeView(view) }
    }

    private fun applyLabel(view: TextView, label: String) {
        currentLabel = label
        val graphemeCount = countGraphemeClusters(label)
        val emoji = isEmojiFloatingBallLabel(label)
        view.typeface = if (emoji) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
        view.textSize = when {
            emoji && graphemeCount <= 1 -> 22f
            emoji -> 14f
            graphemeCount <= 1 -> 17f
            else -> 13f
        }
        view.text = renderEmojiIfReady(label)
    }

    private fun renderEmojiIfReady(label: String): CharSequence {
        if (!EmojiCompat.isConfigured()) return label
        val emojiCompat = EmojiCompat.get()
        return when (emojiCompat.loadState) {
            EmojiCompat.LOAD_STATE_SUCCEEDED -> emojiCompat.process(label) ?: label
            EmojiCompat.LOAD_STATE_LOADING, EmojiCompat.LOAD_STATE_DEFAULT -> {
                unregisterEmojiCallback()
                val callback = object : EmojiCompat.InitCallback() {
                    override fun onInitialized() {
                        pendingEmojiCallback = null
                        ballView?.let { activeView ->
                            activeView.text = emojiCompat.process(currentLabel) ?: currentLabel
                        }
                    }
                }
                pendingEmojiCallback = callback
                emojiCompat.registerInitCallback(callback)
                label
            }
            else -> label
        }
    }

    private fun unregisterEmojiCallback() {
        val callback = pendingEmojiCallback ?: return
        pendingEmojiCallback = null
        if (EmojiCompat.isConfigured()) {
            EmojiCompat.get().unregisterInitCallback(callback)
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val BALL_SIZE_DP = 46
        const val EDGE_MARGIN_DP = 8
    }
}
