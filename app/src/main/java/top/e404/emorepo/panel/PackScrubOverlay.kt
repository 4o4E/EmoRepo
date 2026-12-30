package top.e404.emorepo.panel

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import coil3.request.Disposable
import top.e404.emorepo.ipc.EmoRepoIpcContract

/**
 * 共享表情面板底栏拖动快选时的 Dock 鱼眼浮层：
 * - 顶部悬浮包名胶囊（随手指 X 水平居中跟随）；
 * - 底部鱼眼表情包图标带（当前包最大、左右包次大、更远渐进缩小，超屏数量在两侧折叠计数收拢）；
 * - 折叠区表情包封面叠加灰色半透明覆盖层清晰标记。
 */
internal class PackScrubOverlay(
    private val context: Context,
    private val dark: Boolean,
    private val surfaceColor: Int,
    private val selectedColor: Int,
    private val foregroundColor: Int,
    private val secondaryColor: Int,
    private val loadCover: (ImageView, SharedPanelPack) -> Disposable?,
) {
    private val container = FrameLayout(context)
    private val nameChip = TextView(context)
    private val dockBackground = LinearLayout(context)
    private val leftFoldBadge = TextView(context)
    private val rightFoldBadge = TextView(context)
    private val slotViews = mutableListOf<DockSlotView>()

    val view: View
        get() = container

    init {
        container.visibility = View.GONE
        container.isClickable = false
        container.clipChildren = false
        container.clipToPadding = false
        container.elevation = dp(12).toFloat()

        nameChip.apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(foregroundColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(if (dark) Color.rgb(52, 52, 58) else Color.WHITE)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), if (dark) Color.argb(90, 255, 255, 255) else Color.argb(40, 0, 0, 0))
            }
            elevation = dp(6).toFloat()
        }

        dockBackground.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadii = floatArrayOf(
                    dp(18).toFloat(), dp(18).toFloat(),
                    dp(18).toFloat(), dp(18).toFloat(),
                    0f, 0f, 0f, 0f,
                )
            }
            elevation = dp(8).toFloat()
        }

        configureFoldBadge(leftFoldBadge)
        configureFoldBadge(rightFoldBadge)

        container.addView(
            dockBackground,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(DOCK_BAR_HEIGHT_DP),
                Gravity.BOTTOM,
            ),
        )
        container.addView(
            nameChip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                bottomMargin = dp(DOCK_BAR_HEIGHT_DP + 10)
            },
        )
    }

    fun show(
        packs: List<SharedPanelPack>,
        selectedIndex: Int,
        fingerLocalX: Float,
        barWidth: Float,
    ) {
        if (packs.isEmpty()) return
        container.visibility = View.VISIBLE
        val maxSlots = computeMaxSlotsForWidth(barWidth)
        val window = computeDockFisheyeWindow(
            packCount = packs.size,
            selectedIndex = selectedIndex,
            maxVisibleSlots = maxSlots,
        )
        val selectedPack = packs[window.selectedIndex]
        nameChip.text = if (selectedPack.collapsed) {
            "${selectedPack.displayName} · 折叠"
        } else {
            selectedPack.displayName
        }

        dockBackground.removeAllViews()
        if (window.leftHiddenCount > 0) {
            leftFoldBadge.text = "+${window.leftHiddenCount}"
            dockBackground.addView(leftFoldBadge)
        }

        ensureSlotPool(window.slots.size)
        for (i in window.slots.indices) {
            val spec = window.slots[i]
            val slotView = slotViews[i]
            val pack = packs[spec.packIndex]
            slotView.bind(pack, spec)
            dockBackground.addView(slotView.root)
        }

        // 释放本帧未使用的槽位加载任务
        for (i in window.slots.size until slotViews.size) {
            slotViews[i].clear()
        }

        if (window.rightHiddenCount > 0) {
            rightFoldBadge.text = "+${window.rightHiddenCount}"
            dockBackground.addView(rightFoldBadge)
        }

        val selectedSlotIndex = window.slots.indexOfFirst { it.packIndex == window.selectedIndex }
        val selectedSlotView = selectedSlotIndex.takeIf { it >= 0 }?.let { slotViews[it].root }
        positionNameChip(selectedSlotView, fingerLocalX, barWidth)
    }

    fun hide() {
        if (container.visibility == View.GONE) return
        container.visibility = View.GONE
        slotViews.forEach(DockSlotView::clear)
        dockBackground.removeAllViews()
    }

    fun dispose() {
        hide()
        slotViews.clear()
    }

    private fun positionNameChip(selectedSlotView: View?, fallbackX: Float, barWidth: Float) {
        nameChip.measure(
            View.MeasureSpec.makeMeasureSpec(barWidth.toInt().coerceAtLeast(1), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(40), View.MeasureSpec.AT_MOST),
        )
        val chipWidth = nameChip.measuredWidth
        val margin = dp(12).toFloat()
        val maxLeft = (barWidth - chipWidth - margin).coerceAtLeast(margin)
        val anchorX = if (selectedSlotView != null && selectedSlotView.width > 0) {
            selectedSlotView.x + selectedSlotView.width / 2f
        } else {
            fallbackX
        }
        nameChip.translationX = (anchorX - chipWidth / 2f).coerceIn(margin, maxLeft)
        // 首帧布局完成后再精确对齐一次选中槽位的真实水平中心
        if (selectedSlotView != null) {
            dockBackground.post {
                if (container.visibility != View.VISIBLE || selectedSlotView.width <= 0) return@post
                val realCenterX = selectedSlotView.x + selectedSlotView.width / 2f
                nameChip.translationX = (realCenterX - nameChip.measuredWidth / 2f).coerceIn(margin, maxLeft)
            }
        }
    }

    private fun computeMaxSlotsForWidth(barWidth: Float): Int {
        val widthDp = if (barWidth > 0f) {
            barWidth / context.resources.displayMetrics.density
        } else {
            360f
        }
        return when {
            widthDp >= 560f -> 11
            widthDp >= 400f -> 9
            else -> 7
        }
    }

    private fun ensureSlotPool(required: Int) {
        while (slotViews.size < required) {
            slotViews += DockSlotView()
        }
    }

    private fun configureFoldBadge(view: TextView) {
        view.textSize = 11f
        view.setTextColor(secondaryColor)
        view.gravity = Gravity.CENTER
        view.setPadding(dp(5), dp(3), dp(5), dp(3))
        view.background = GradientDrawable().apply {
            setColor(if (dark) Color.argb(90, 255, 255, 255) else Color.argb(26, 0, 0, 0))
            cornerRadius = dp(10).toFloat()
        }
        view.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
            bottomMargin = dp(12)
        }
    }

    private inner class DockSlotView {
        val root = FrameLayout(context)
        private val card = FrameLayout(context)
        private val cover = ImageView(context)
        private val collapsedScrim = View(context)
        private var boundPackKey: String? = null
        private var disposable: Disposable? = null

        init {
            if (Build.VERSION.SDK_INT >= 29) {
                root.isForceDarkAllowed = false
                cover.isForceDarkAllowed = false
            }
            root.clipChildren = false
            root.clipToPadding = false

            cover.scaleType = ImageView.ScaleType.FIT_CENTER
            cover.setBackgroundColor(Color.TRANSPARENT)

            collapsedScrim.background = GradientDrawable().apply {
                setColor(COLLAPSED_COVER_SCRIM_COLOR)
                cornerRadius = dp(10).toFloat()
            }
            collapsedScrim.visibility = View.GONE

            card.addView(
                cover,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            card.addView(
                collapsedScrim,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            root.addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER,
                ),
            )
        }

        fun bind(pack: SharedPanelPack, spec: DockSlotSpec) {
            val basePx = dp(BASE_SLOT_DP)
            val sizePx = (basePx * spec.scale).toInt().coerceAtLeast(dp(24))
            val marginPx = if (spec.distanceFromSelected <= 1) dp(3) else dp(1)
            val liftPx = (dp(MAX_LIFT_DP) * spec.liftFactor).toInt()

            root.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginStart = marginPx
                marginEnd = marginPx
                bottomMargin = dp(4) + liftPx
            }
            root.alpha = spec.alpha
            root.z = when (spec.distanceFromSelected) {
                0 -> dp(8).toFloat()
                1 -> dp(4).toFloat()
                else -> 0f
            }

            val pad = if (spec.distanceFromSelected == 0) dp(4) else dp(2)
            card.setPadding(pad, pad, pad, pad)
            card.background = GradientDrawable().apply {
                setColor(if (spec.distanceFromSelected == 0) selectedColor else Color.TRANSPARENT)
                cornerRadius = dp(12).toFloat()
                if (spec.distanceFromSelected == 0) {
                    setStroke(dp(1), if (dark) Color.argb(140, 255, 255, 255) else Color.argb(90, 45, 105, 175))
                }
            }

            collapsedScrim.visibility = if (pack.collapsed) View.VISIBLE else View.GONE

            val nextKey = "${pack.id}:${pack.coverPackId}:${pack.coverItemId}"
            if (boundPackKey != nextKey) {
                disposable?.dispose()
                disposable = null
                cover.setImageDrawable(null)
                boundPackKey = nextKey
                disposable = loadCover(cover, pack)
                if (disposable == null && pack.id == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID) {
                    cover.setImageResource(android.R.drawable.ic_menu_recent_history)
                }
            }
        }

        fun clear() {
            disposable?.dispose()
            disposable = null
            boundPackKey = null
            cover.setImageDrawable(null)
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val BASE_SLOT_DP = 38
        private const val MAX_LIFT_DP = 14
        private const val DOCK_BAR_HEIGHT_DP = 82
        internal val COLLAPSED_COVER_SCRIM_COLOR: Int = Color.argb(128, 128, 128, 128)
    }
}
