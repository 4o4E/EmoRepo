package top.e404.emorepo.panel

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import coil3.request.Disposable
import kotlin.math.roundToInt
import top.e404.emorepo.ipc.EmoRepoIpcContract

/**
 * 居中悬浮视差波浪表情包预览条（macOS Dock + 悬浮游标风格）：
 * - 开启快选模式时完全替代原底部横滑列表，水平严格居中、不偏向任何惯用手；
 * - 平时态以圆角半透明胶囊舒适展示约 7 个清晰缩略图（点击直接切换，列表滚动平滑跟随）；
 * - 按住或拖动时，胶囊本体固定在底部正中不动，槽位按连续距离曲线（余弦波峰）平滑缩放与上浮，
 *   并在多包场景下以几何闭环视差平滑流过全部表情包（含折叠包灰罩），松手平滑回落并停在当前位置；
 * - 槽位按 packId 稳定复用 + 纯 GPU 属性更新（零 addView/removeView/requestLayout），保证 60-120fps 顺滑。
 */
internal class PackScrubOverlay(
    private val context: Context,
    private val dark: Boolean,
    private val foregroundColor: Int,
    private val selectedColor: Int,
    private val loadStaticCover: (ImageView, SharedPanelPack, onDrawableReady: (Drawable) -> Unit) -> Disposable?,
) {
    private val container = FrameLayout(context)
    private val capsuleView = View(context)
    private val selectionPill = View(context)
    private val nameChip = TextView(context)
    private val slotPool: List<DockSlotView>
    private val coverDrawableCache = LinkedHashMap<String, Drawable>(96, 0.75f, true)

    private var packs: List<SharedPanelPack> = emptyList()
    private var selectedIndex: Int = 0
    private var widthRatio: Float = CENTERED_DOCK_WIDTH_RATIO
    private var visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT
    private var windowCenterFloat: Float = 0f
    private var focusFloat: Float = 0f
    private var scrubAmount: Float = 0f
    private var scrubbing: Boolean = false
    private var modeVisible: Boolean = false

    private var lastGeometry: CenteredDockGeometry? = null
    private var lastSlots: List<ParallaxDockSlot> = emptyList()
    private var lastChipPackId: String? = null
    private var cachedChipWidth: Int = 0

    private var scrubAnimator: ValueAnimator? = null
    private var idleWindowAnimator: ValueAnimator? = null

    val view: View
        get() = container

    init {
        container.visibility = View.GONE
        container.isClickable = false
        container.clipChildren = false
        container.clipToPadding = false
        container.elevation = dp(12).toFloat()

        capsuleView.background = GradientDrawable().apply {
            setColor(if (dark) Color.argb(232, 34, 34, 42) else Color.argb(242, 248, 249, 252))
            cornerRadius = dp(CAPSULE_HEIGHT_DP / 2).toFloat()
            setStroke(
                dp(1),
                if (dark) Color.argb(46, 255, 255, 255) else Color.argb(28, 0, 0, 0),
            )
        }
        capsuleView.elevation = dp(8).toFloat()
        container.addView(
            capsuleView,
            FrameLayout.LayoutParams(
                dp(MAX_CAPSULE_WIDTH_DP),
                dp(CAPSULE_HEIGHT_DP),
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                bottomMargin = dp(CAPSULE_BOTTOM_MARGIN_DP)
            },
        )

        val pillSizePx = dp(BASE_SLOT_SIZE_DP + 8)
        selectionPill.background = GradientDrawable().apply {
            setColor(
                if (dark) {
                    Color.argb(120, Color.red(selectedColor), Color.green(selectedColor), Color.blue(selectedColor))
                } else {
                    Color.argb(180, Color.red(selectedColor), Color.green(selectedColor), Color.blue(selectedColor))
                },
            )
            cornerRadius = dp(12).toFloat()
        }
        selectionPill.elevation = dp(9).toFloat()
        selectionPill.visibility = View.GONE
        container.addView(
            selectionPill,
            FrameLayout.LayoutParams(pillSizePx, pillSizePx, Gravity.BOTTOM or Gravity.START),
        )

        val maxSlotPx = dp(MAX_SLOT_SIZE_DP)
        slotPool = List(SLOT_POOL_SIZE) {
            DockSlotView(maxSlotPx).also { slot ->
                container.addView(
                    slot.root,
                    FrameLayout.LayoutParams(maxSlotPx, maxSlotPx, Gravity.BOTTOM or Gravity.START),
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
                setColor(if (dark) Color.argb(236, 42, 42, 50) else Color.argb(244, 255, 255, 255))
                cornerRadius = dp(14).toFloat()
                setStroke(
                    dp(1),
                    if (dark) Color.argb(36, 255, 255, 255) else Color.argb(22, 0, 0, 0),
                )
            }
            elevation = dp(16).toFloat()
            visibility = View.GONE
        }
        container.addView(
            nameChip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ),
        )

        container.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            val newWidth = right - left
            val oldWidth = oldRight - oldLeft
            if (newWidth > 0 && newWidth != oldWidth && modeVisible && packs.isNotEmpty()) {
                renderCurrentFrame()
            }
        }
    }

    fun setModeVisible(visible: Boolean) {
        modeVisible = visible
        if (!visible) {
            cancelAnimations()
            scrubbing = false
            scrubAmount = 0f
            container.visibility = View.GONE
            nameChip.visibility = View.GONE
            selectionPill.visibility = View.GONE
            slotPool.forEach { it.hide() }
            return
        }
        if (packs.isNotEmpty()) {
            container.visibility = View.VISIBLE
            container.post {
                if (modeVisible && packs.isNotEmpty()) renderCurrentFrame()
            }
        }
    }

    fun setWidthPercent(percent: Int) {
        val nextRatio = (percent.coerceIn(50, 100) / 100f)
        if (kotlin.math.abs(nextRatio - widthRatio) < 0.001f) return
        widthRatio = nextRatio
        if (modeVisible && packs.isNotEmpty() && container.width > 0) {
            refreshVisibleCount(container.width.toFloat())
            windowCenterFloat = clampIdleWindowCenter(selectedIndex.toFloat(), packs.size, visibleCount)
            renderCurrentFrame()
        }
    }

    fun setPacks(newPacks: List<SharedPanelPack>, initialSelectedIndex: Int) {
        packs = newPacks
        val safeSelected = initialSelectedIndex.coerceIn(0, (newPacks.size - 1).coerceAtLeast(0))
        selectedIndex = safeSelected
        focusFloat = safeSelected.toFloat()
        if (container.width > 0) refreshVisibleCount(container.width.toFloat())
        windowCenterFloat = clampIdleWindowCenter(safeSelected.toFloat(), newPacks.size, visibleCount)
        lastChipPackId = null
        if (!modeVisible || newPacks.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        if (container.width > 0) {
            renderCurrentFrame()
        } else {
            container.post {
                if (modeVisible && packs.isNotEmpty()) renderCurrentFrame()
            }
        }
    }

    /**
     * 平时态响应列表滚动或点击切换：平滑移动视差窗口并高亮新选中的表情包。
     */
    fun selectIdlePack(packIndex: Int, animate: Boolean = true) {
        if (packs.isEmpty() || scrubbing) return
        val safeIndex = packIndex.coerceIn(0, packs.lastIndex)
        selectedIndex = safeIndex
        focusFloat = safeIndex.toFloat()
        val targetCenter = clampIdleWindowCenter(safeIndex.toFloat(), packs.size, visibleCount)
        idleWindowAnimator?.cancel()
        if (!animate || kotlin.math.abs(targetCenter - windowCenterFloat) < 0.01f) {
            windowCenterFloat = targetCenter
            if (modeVisible) renderCurrentFrame()
            return
        }
        val startCenter = windowCenterFloat
        idleWindowAnimator = ValueAnimator.ofFloat(startCenter, targetCenter).apply {
            duration = IDLE_SCROLL_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (!scrubbing) {
                    windowCenterFloat = anim.animatedValue as Float
                    renderCurrentFrame()
                }
            }
            start()
        }
    }

    /**
     * 开始连续拖动快选：平滑展开波浪放大态，并返回当前手指映射到的目标包索引。
     */
    fun beginScrub(rawX: Float): Int {
        if (packs.isEmpty()) return 0
        idleWindowAnimator?.cancel()
        scrubbing = true
        val targetIndex = applyScrubFingerX(rawX)
        animateScrubAmount(1f, SCRUB_EXPAND_DURATION_MS)
        return targetIndex
    }

    /**
     * 拖动过程中每帧更新手指横坐标，返回当前命中的最近整数包索引。
     */
    fun updateScrub(rawX: Float): Int {
        if (packs.isEmpty()) return 0
        return applyScrubFingerX(rawX)
    }

    /**
     * 松手结束拖动：波浪平滑回落到平时态，视差窗口停在松手位置不回跳。
     */
    fun endScrub(finalSelectedIndex: Int) {
        scrubbing = false
        if (packs.isNotEmpty()) {
            val safeIndex = finalSelectedIndex.coerceIn(0, packs.lastIndex)
            selectedIndex = safeIndex
            focusFloat = safeIndex.toFloat()
        }
        animateScrubAmount(0f, SCRUB_COLLAPSE_DURATION_MS)
    }

    /**
     * 平时态判断屏幕坐标是否落在悬浮胶囊交互区（含底部与上方适度拇指容错边距，左右严格对称）。
     */
    fun isPointInInteractionArea(rawX: Float, rawY: Float): Boolean {
        if (!modeVisible || container.visibility != View.VISIBLE || container.width <= 0) return false
        val location = IntArray(2)
        container.getLocationOnScreen(location)
        val geometry = currentGeometry() ?: return false
        val left = location[0] + geometry.capsuleLeft - dp(TOUCH_SLOP_HORIZONTAL_DP)
        val right = location[0] + geometry.capsuleRight + dp(TOUCH_SLOP_HORIZONTAL_DP)
        val capsuleBottomY = location[1] + container.height - dp(CAPSULE_BOTTOM_MARGIN_DP)
        val top = capsuleBottomY - dp(CAPSULE_HEIGHT_DP) - dp(TOUCH_SLOP_TOP_DP)
        val bottom = location[1] + container.height + dp(TOUCH_SLOP_BOTTOM_DP)
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
    }

    /**
     * 平时态轻点悬浮胶囊时，命中当前可见的某个表情包槽位。
     */
    fun hitTestPack(rawX: Float): Int? {
        if (!modeVisible || packs.isEmpty() || lastSlots.isEmpty()) return null
        val location = IntArray(2)
        container.getLocationOnScreen(location)
        val localX = rawX - location[0]
        val geometry = lastGeometry ?: currentGeometry() ?: return null
        val step = computeDockBaseStep(geometry, packs.size, visibleCount)
        val maxHitDistance = maxOf(step * 0.62f, dp(BASE_SLOT_SIZE_DP).toFloat() * 0.65f)
        return hitTestParallaxDockSlot(localX, lastSlots, maxHitDistance)
    }

    fun dispose() {
        cancelAnimations()
        modeVisible = false
        scrubbing = false
        scrubAmount = 0f
        container.visibility = View.GONE
        slotPool.forEach(DockSlotView::dispose)
        coverDrawableCache.clear()
        lastSlots = emptyList()
        lastGeometry = null
    }

    private fun applyScrubFingerX(rawX: Float): Int {
        val barWidth = container.width.toFloat().coerceAtLeast(1f)
        val location = IntArray(2)
        container.getLocationOnScreen(location)
        val localX = (rawX - location[0]).coerceIn(0f, barWidth)
        val geometry = currentGeometry() ?: return selectedIndex
        focusFloat = mapFingerXToFocusFloat(
            localX = localX,
            geometry = geometry,
            packCount = packs.size,
        )
        windowCenterFloat = computeParallaxWindowCenter(
            focusFloat = focusFloat,
            packCount = packs.size,
            visibleCount = visibleCount,
        )
        val nearest = focusFloat.roundToInt().coerceIn(0, packs.lastIndex)
        selectedIndex = nearest
        renderCurrentFrame()
        return nearest
    }

    private fun animateScrubAmount(target: Float, durationMs: Long) {
        scrubAnimator?.cancel()
        if (kotlin.math.abs(scrubAmount - target) < 0.005f) {
            scrubAmount = target
            renderCurrentFrame()
            return
        }
        scrubAnimator = ValueAnimator.ofFloat(scrubAmount, target).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                scrubAmount = anim.animatedValue as Float
                renderCurrentFrame()
            }
            start()
        }
    }

    private fun cancelAnimations() {
        scrubAnimator?.cancel()
        scrubAnimator = null
        idleWindowAnimator?.cancel()
        idleWindowAnimator = null
    }

    private fun refreshVisibleCount(barWidth: Float) {
        visibleCount = resolveDockVisibleCount(
            barWidth = barWidth,
            widthRatio = widthRatio,
            horizontalMarginPx = dp(CAPSULE_MIN_SIDE_MARGIN_DP).toFloat(),
            innerTrackPaddingPx = dp(CAPSULE_INNER_TRACK_PADDING_DP).toFloat(),
            preferredSlotSpacingPx = dp(PREFERRED_SLOT_SPACING_DP).toFloat(),
        )
    }

    private fun currentGeometry(): CenteredDockGeometry? {
        val barWidth = container.width.toFloat()
        if (barWidth <= 0f) return null
        refreshVisibleCount(barWidth)
        return resolveCenteredDockGeometry(
            barWidth = barWidth,
            maxCapsuleWidthPx = barWidth,
            horizontalMarginPx = dp(CAPSULE_MIN_SIDE_MARGIN_DP).toFloat(),
            innerTrackPaddingPx = dp(CAPSULE_INNER_TRACK_PADDING_DP).toFloat(),
            packCount = packs.size.coerceAtLeast(1),
            visibleCount = visibleCount,
            widthRatio = widthRatio,
        )
    }

    /**
     * 核心 60-120fps 渲染帧：
     * 1. 胶囊本体牢牢居中不动；
     * 2. 槽位按 packId 稳定复用（滑过时已加载槽位零重绑），仅更新 GPU translationX/Y、scale、alpha、z；
     * 3. 名称气泡仅在波浪展开时淡入并跟随波峰中心。
     */
    private fun renderCurrentFrame() {
        if (!modeVisible || packs.isEmpty()) return
        val barWidth = container.width.toFloat()
        if (barWidth <= 0f) return
        val geometry = currentGeometry() ?: return
        lastGeometry = geometry

        val targetCapsuleWidth = geometry.capsuleWidth.roundToInt().coerceAtLeast(1)
        val capsuleParams = capsuleView.layoutParams as FrameLayout.LayoutParams
        if (capsuleParams.width != targetCapsuleWidth) {
            capsuleParams.width = targetCapsuleWidth
            capsuleView.layoutParams = capsuleParams
        }
        capsuleView.translationX = geometry.capsuleLeft
        capsuleView.scaleY = 1f + 0.04f * scrubAmount

        val maxSlotPx = dp(MAX_SLOT_SIZE_DP).toFloat()
        val baseSlotPx = dp(BASE_SLOT_SIZE_DP).toFloat()
        val slots = computeParallaxDockSlots(
            packCount = packs.size,
            windowCenterFloat = windowCenterFloat,
            focusFloat = focusFloat,
            scrubAmount = scrubAmount,
            selectedIndex = selectedIndex,
            geometry = geometry,
            maxSlotSizePx = maxSlotPx,
            baseSlotSizePx = baseSlotPx,
            visibleCount = visibleCount,
        )
        lastSlots = slots

        // 按 packId 稳定复用池槽，避免平移一格导致全部槽位重新绑定与闪烁。
        val neededPackIds = slots.mapTo(HashSet<String>(slots.size * 2)) { packs[it.packIndex].id }
        val activeByPackId = HashMap<String, DockSlotView>(slots.size * 2)
        val freeSlots = ArrayDeque<DockSlotView>(slotPool.size)
        for (slotView in slotPool) {
            val id = slotView.boundPackId
            if (id != null && id in neededPackIds && id !in activeByPackId) {
                activeByPackId[id] = slotView
            } else {
                freeSlots.addLast(slotView)
            }
        }

        val halfSlotPx = maxSlotPx / 2f
        // 平时态槽位视觉底部对齐胶囊内垂直居中位置（pivotY = maxSlotPx，底部向上缩放）
        val idleBottomOffsetY = -(dp(CAPSULE_BOTTOM_MARGIN_DP) + (dp(CAPSULE_HEIGHT_DP) - baseSlotPx) / 2f)
        val maxLiftPx = dp(WAVE_MAX_LIFT_DP).toFloat()

        var selectedSlotSpec: ParallaxDockSlot? = null
        var peakSlotSpec: ParallaxDockSlot? = null

        for (spec in slots) {
            val pack = packs[spec.packIndex]
            val slotView = activeByPackId[pack.id] ?: freeSlots.removeFirstOrNull() ?: continue
            slotView.bindPack(pack)
            slotView.root.visibility = View.VISIBLE
            slotView.root.scaleX = spec.scale
            slotView.root.scaleY = spec.scale
            slotView.root.alpha = spec.alpha
            slotView.root.translationX = spec.centerX - halfSlotPx
            slotView.root.translationY = idleBottomOffsetY - maxLiftPx * spec.liftFactor
            slotView.root.z = dp(10).toFloat() + spec.zOrder

            if (spec.isSelected) selectedSlotSpec = spec
            if (peakSlotSpec == null || spec.liftFactor > peakSlotSpec.liftFactor) {
                peakSlotSpec = spec
            }
        }

        for (unused in freeSlots) {
            unused.hide()
        }

        // 平时态选中指示小底托，仅在图标完全回落进胶囊后才浮现，拖动与回落途中绝不提前露出。
        val pillAlpha = ((0.22f - scrubAmount) / 0.22f).coerceIn(0f, 1f)
        if (selectedSlotSpec != null && pillAlpha > 0.02f) {
            val pillSize = dp(BASE_SLOT_SIZE_DP + 8).toFloat()
            val pillBottomOffsetY = -(dp(CAPSULE_BOTTOM_MARGIN_DP) + (dp(CAPSULE_HEIGHT_DP) - pillSize) / 2f)
            selectionPill.visibility = View.VISIBLE
            selectionPill.alpha = pillAlpha * selectedSlotSpec.alpha
            selectionPill.translationX = selectedSlotSpec.centerX - pillSize / 2f
            selectionPill.translationY = pillBottomOffsetY
        } else {
            selectionPill.visibility = View.GONE
        }

        // 名称气泡仅在波浪展开时浮现在波峰大图标上方，平滑淡入淡出。
        val chipAlpha = ((scrubAmount - 0.15f) / 0.85f).coerceIn(0f, 1f)
        val chipAnchor = peakSlotSpec ?: selectedSlotSpec
        if (chipAlpha > 0.02f && chipAnchor != null && selectedIndex in packs.indices) {
            val selectedPack = packs[selectedIndex]
            if (lastChipPackId != selectedPack.id) {
                lastChipPackId = selectedPack.id
                nameChip.text = if (selectedPack.collapsed) {
                    "${selectedPack.displayName} · 折叠"
                } else {
                    selectedPack.displayName
                }
                nameChip.measure(
                    View.MeasureSpec.makeMeasureSpec(barWidth.toInt().coerceAtLeast(1), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(dp(36), View.MeasureSpec.AT_MOST),
                )
                cachedChipWidth = nameChip.measuredWidth
            }
            val chipMargin = dp(12).toFloat()
            val maxChipLeft = (barWidth - cachedChipWidth - chipMargin).coerceAtLeast(chipMargin)
            nameChip.visibility = View.VISIBLE
            nameChip.alpha = chipAlpha
            nameChip.translationX = (chipAnchor.centerX - cachedChipWidth / 2f).coerceIn(chipMargin, maxChipLeft)
            nameChip.translationY = idleBottomOffsetY - maxLiftPx * chipAnchor.liftFactor -
                maxSlotPx * chipAnchor.scale - dp(10).toFloat()
        } else {
            nameChip.visibility = View.GONE
        }
    }

    private fun rememberCover(key: String, drawable: Drawable) {
        coverDrawableCache[key] = drawable
        if (coverDrawableCache.size > MAX_COVER_CACHE_ENTRIES) {
            val oldest = coverDrawableCache.entries.iterator().next().key
            coverDrawableCache.remove(oldest)
        }
    }

    private inner class DockSlotView(sizePx: Int) {
        val root = FrameLayout(context)
        private val cover = ImageView(context)
        private val collapsedScrim = View(context)
        var boundPackId: String? = null
            private set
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
            val clipRadius = dp(10).toFloat()
            root.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, clipRadius)
                }
            }
            root.clipToOutline = true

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
            boundPackId = pack.id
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

            // 2. 其次直读 PanelFirstFrameCache 内存首帧位图（0ms 同步渲染）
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
                cover.setImageDrawable(RecentClockDrawable(foregroundColor))
            }
        }

        fun hide() {
            root.visibility = View.GONE
        }

        fun dispose() {
            disposable?.dispose()
            disposable = null
            boundPackId = null
            boundKey = null
            cover.setImageDrawable(null)
            root.visibility = View.GONE
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val SLOT_POOL_SIZE = 15
        private const val MAX_SLOT_SIZE_DP = 76
        private const val BASE_SLOT_SIZE_DP = 38
        private const val PREFERRED_SLOT_SPACING_DP = 44
        private const val CAPSULE_HEIGHT_DP = 58
        private const val CAPSULE_BOTTOM_MARGIN_DP = 14
        private const val CAPSULE_MIN_SIDE_MARGIN_DP = 16
        private const val CAPSULE_INNER_TRACK_PADDING_DP = 28
        private const val MAX_CAPSULE_WIDTH_DP = 360
        private const val WAVE_MAX_LIFT_DP = 44
        private const val TOUCH_SLOP_HORIZONTAL_DP = 16
        private const val TOUCH_SLOP_TOP_DP = 12
        private const val TOUCH_SLOP_BOTTOM_DP = 14
        private const val SCRUB_EXPAND_DURATION_MS = 130L
        private const val SCRUB_COLLAPSE_DURATION_MS = 180L
        private const val IDLE_SCROLL_DURATION_MS = 160L
        private const val MAX_COVER_CACHE_ENTRIES = 96
        internal const val CONTENT_BOTTOM_CLEARANCE_DP = 84
        internal val COLLAPSED_COVER_SCRIM_COLOR: Int = Color.argb(128, 128, 128, 128)
    }
}
