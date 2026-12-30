package top.e404.emorepo.panel

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil3.request.Disposable
import top.e404.emorepo.ipc.EmoRepoIpcContract

/**
 * 零重建高性能悬浮鱼眼快选层：
 * - 不固定贴在底部正中，直接悬浮在表情列表上方，手指滑到哪儿，放大表情就跟随显示在哪儿；
 * - 中心高亮表情无边框、无背景框、放得更大、抬得更高；左右相邻次大，更远缩小淡出，无任何数字计数；
 * - 折叠包封面叠加灰色半透明遮罩；
 * - 预分配固定槽位，拖动期间仅更新 translationX/translationY/scaleX/scaleY/alpha（纯 GPU 属性，零 layout），
 *   并按 packId 缓存已加载封面与优先直读 PanelFirstFrameCache 首帧，彻底消除滑动卡顿。
 */
internal class PackScrubOverlay(
    private val context: Context,
    private val dark: Boolean,
    private val foregroundColor: Int,
    private val loadStaticCover: (ImageView, SharedPanelPack, onDrawableReady: (Drawable) -> Unit) -> Disposable?,
) {
    private val container = FrameLayout(context)
    private val nameChip = TextView(context)
    private val slotViews: List<FloatingSlotView>
    private val coverDrawableCache = LinkedHashMap<String, Drawable>(64, 0.75f, true)
    private var lastSelectedPackId: String? = null
    private var cachedNameChipWidth: Int = 0

    val view: View
        get() = container

    init {
        container.visibility = View.GONE
        container.isClickable = false
        container.clipChildren = false
        container.clipToPadding = false
        container.elevation = dp(14).toFloat()

        val slotSizePx = dp(SELECTED_SLOT_SIZE_DP)
        slotViews = List(MAX_SLOT_COUNT) {
            FloatingSlotView(slotSizePx).also { slot ->
                container.addView(
                    slot.root,
                    FrameLayout.LayoutParams(slotSizePx, slotSizePx, Gravity.BOTTOM or Gravity.START),
                )
            }
        }

        nameChip.apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(foregroundColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(if (dark) Color.argb(232, 42, 42, 48) else Color.argb(240, 255, 255, 255))
                cornerRadius = dp(14).toFloat()
            }
            elevation = dp(16).toFloat()
        }
        container.addView(
            nameChip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ),
        )
    }

    /**
     * 更新悬浮鱼眼位置与缩放：每帧只改 GPU 变换属性，不调用 removeAllViews / addView / requestLayout。
     */
    fun update(
        packs: List<SharedPanelPack>,
        selectedIndex: Int,
        fingerLocalX: Float,
        barWidth: Float,
    ) {
        if (packs.isEmpty()) return
        if (container.visibility != View.VISIBLE) {
            container.visibility = View.VISIBLE
        }

        val slots = computeFloatingFisheyeSlots(
            packCount = packs.size,
            selectedIndex = selectedIndex,
            halfRadius = DEFAULT_FISHEYE_HALF_RADIUS,
        )
        val slotSizePx = dp(SELECTED_SLOT_SIZE_DP).toFloat()
        val halfSlot = slotSizePx / 2f
        val edgeClamp = dp(10).toFloat() + halfSlot
        val maxCenterX = (barWidth - edgeClamp).coerceAtLeast(edgeClamp)
        val anchorCenterX = fingerLocalX.coerceIn(edgeClamp, maxCenterX)

        // 悬浮在表情列表上方（抬高避开拇指与底栏），当前选中项位置更高
        val baseBottomOffset = -dp(FLOATING_BASE_ELEVATION_DP).toFloat()
        val maxLiftPx = dp(SELECTED_EXTRA_LIFT_DP).toFloat()

        // 计算相对中心槽位的紧凑水平排布偏移，保持左右无缝衔接且不遮挡
        val xOffsets = computeHorizontalOffsets(slots, slotSizePx)

        for (i in slotViews.indices) {
            val slotView = slotViews[i]
            if (i < slots.size) {
                val spec = slots[i]
                val pack = packs[spec.packIndex]
                slotView.bindPack(pack)
                slotView.root.visibility = View.VISIBLE
                slotView.root.scaleX = spec.scale
                slotView.root.scaleY = spec.scale
                slotView.root.alpha = spec.alpha
                slotView.root.translationX = anchorCenterX + xOffsets[i] - halfSlot
                slotView.root.translationY = baseBottomOffset - maxLiftPx * spec.liftFactor
                slotView.root.z = when (kotlin.math.abs(spec.offsetFromSelected)) {
                    0 -> dp(12).toFloat()
                    1 -> dp(8).toFloat()
                    2 -> dp(4).toFloat()
                    else -> 0f
                }
            } else {
                slotView.root.visibility = View.GONE
            }
        }

        val selectedPack = packs[selectedIndex.coerceIn(0, packs.lastIndex)]
        if (lastSelectedPackId != selectedPack.id) {
            lastSelectedPackId = selectedPack.id
            nameChip.text = if (selectedPack.collapsed) {
                "${selectedPack.displayName} · 折叠"
            } else {
                selectedPack.displayName
            }
            nameChip.measure(
                View.MeasureSpec.makeMeasureSpec(barWidth.toInt().coerceAtLeast(1), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(dp(36), View.MeasureSpec.AT_MOST),
            )
            cachedNameChipWidth = nameChip.measuredWidth
        }

        val chipMargin = dp(10).toFloat()
        val maxChipLeft = (barWidth - cachedNameChipWidth - chipMargin).coerceAtLeast(chipMargin)
        nameChip.translationX = (anchorCenterX - cachedNameChipWidth / 2f).coerceIn(chipMargin, maxChipLeft)
        nameChip.translationY = baseBottomOffset - maxLiftPx - slotSizePx - dp(10).toFloat()
    }

    fun hide() {
        if (container.visibility == View.GONE) return
        container.visibility = View.GONE
        lastSelectedPackId = null
        slotViews.forEach { slot ->
            slot.root.visibility = View.GONE
        }
    }

    fun dispose() {
        hide()
        slotViews.forEach(FloatingSlotView::dispose)
        coverDrawableCache.clear()
    }

    private fun computeHorizontalOffsets(slots: List<DockSlotSpec>, baseSizePx: Float): FloatArray {
        val offsets = FloatArray(slots.size)
        val centerPos = slots.indexOfFirst { it.offsetFromSelected == 0 }
        if (centerPos < 0) return offsets

        val gapPx = dp(SLOT_GAP_DP).toFloat()
        offsets[centerPos] = 0f

        var prevOffset = 0f
        var prevHalf = baseSizePx * slots[centerPos].scale / 2f
        for (i in centerPos - 1 downTo 0) {
            val curHalf = baseSizePx * slots[i].scale / 2f
            val curOffset = prevOffset - prevHalf - gapPx - curHalf
            offsets[i] = curOffset
            prevOffset = curOffset
            prevHalf = curHalf
        }

        prevOffset = 0f
        prevHalf = baseSizePx * slots[centerPos].scale / 2f
        for (i in centerPos + 1 until slots.size) {
            val curHalf = baseSizePx * slots[i].scale / 2f
            val curOffset = prevOffset + prevHalf + gapPx + curHalf
            offsets[i] = curOffset
            prevOffset = curOffset
            prevHalf = curHalf
        }
        return offsets
    }

    private fun rememberCover(key: String, drawable: Drawable) {
        coverDrawableCache[key] = drawable
        if (coverDrawableCache.size > MAX_COVER_CACHE_ENTRIES) {
            val oldest = coverDrawableCache.entries.iterator().next().key
            coverDrawableCache.remove(oldest)
        }
    }

    private inner class FloatingSlotView(sizePx: Int) {
        val root = FrameLayout(context)
        private val cover = ImageView(context)
        private val collapsedScrim = View(context)
        private var boundKey: String? = null
        private var disposable: Disposable? = null

        init {
            if (Build.VERSION.SDK_INT >= 29) {
                root.isForceDarkAllowed = false
                cover.isForceDarkAllowed = false
            }
            root.visibility = View.GONE
            root.pivotX = sizePx / 2f
            root.pivotY = sizePx.toFloat()

            cover.scaleType = ImageView.ScaleType.FIT_CENTER
            cover.setBackgroundColor(Color.TRANSPARENT)

            collapsedScrim.background = GradientDrawable().apply {
                setColor(COLLAPSED_COVER_SCRIM_COLOR)
                cornerRadius = dp(12).toFloat()
            }
            collapsedScrim.visibility = View.GONE

            root.addView(
                cover,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            root.addView(
                collapsedScrim,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        fun bindPack(pack: SharedPanelPack) {
            collapsedScrim.visibility = if (pack.collapsed) View.VISIBLE else View.GONE
            val key = "${pack.id}:${pack.coverPackId}:${pack.coverItemId}"
            if (boundKey == key) return

            disposable?.dispose()
            disposable = null
            boundKey = key

            // 1. 优先命中进程内封面 Drawable 缓存（0ms 同步渲染）
            coverDrawableCache[key]?.let { cached ->
                cover.setImageDrawable(cached)
                return
            }

            // 2. 其次直读 PanelFirstFrameCache 内存首帧位图（0ms 同步渲染，避免动图慢解码）
            val coverItemId = pack.coverItemId
            if (coverItemId != null) {
                PanelFirstFrameCache.get(coverItemId)?.let { bitmap ->
                    val drawable = BitmapDrawable(context.resources, bitmap)
                    rememberCover(key, drawable)
                    cover.setImageDrawable(drawable)
                    return
                }
            }

            cover.setImageDrawable(null)
            disposable = loadStaticCover(cover, pack) { loaded ->
                rememberCover(key, loaded)
            }
            if (disposable == null && pack.id == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID) {
                cover.setImageResource(android.R.drawable.ic_menu_recent_history)
            }
        }

        fun dispose() {
            disposable?.dispose()
            disposable = null
            boundKey = null
            cover.setImageDrawable(null)
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val MAX_SLOT_COUNT = DEFAULT_FISHEYE_HALF_RADIUS * 2 + 1
        private const val SELECTED_SLOT_SIZE_DP = 82
        private const val FLOATING_BASE_ELEVATION_DP = 84
        private const val SELECTED_EXTRA_LIFT_DP = 20
        private const val SLOT_GAP_DP = 6
        private const val MAX_COVER_CACHE_ENTRIES = 96
        internal val COLLAPSED_COVER_SCRIM_COLOR: Int = Color.argb(128, 128, 128, 128)
    }
}
