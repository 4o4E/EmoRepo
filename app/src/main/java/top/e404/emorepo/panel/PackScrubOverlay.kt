package top.e404.emorepo.panel

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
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
 * 底部无胶囊悬浮视差波浪与大抓手快选区：
 * - 去掉图标行外层圆角胶囊，改由底部整宽向上渐隐的深色渐变阴影提供高对比度衬底；
 * - 上方图标行支持 1:1 直接左右滚动（带惯性与居中吸附，同步带动底部滑块）以及轻点切包；
 * - 下方宽扁圆角药丸手柄配合 36dp 外扩触控热区，按住左右拖动触发超大 104dp 波浪放大全局快选；
 * - 槽位按 packId 稳定复用 + 纯 GPU 属性更新（零 addView/removeView/requestLayout），保证 60-120fps 顺滑。
 */
internal class PackScrubOverlay(
    private val context: Context,
    private val dark: Boolean,
    private val foregroundColor: Int,
    private val loadStaticCover: (ImageView, SharedPanelPack, onDrawableReady: (Drawable) -> Unit) -> Disposable?,
) {
    private val container = FrameLayout(context)
    private val scrimView = View(context)
    private val progressBarView = DockProgressBarView(context)
    private val selectionPill = View(context)
    private val nameChip = TextView(context)
    private val slotPool: List<DockSlotView>
    private val coverDrawableCache = LinkedHashMap<String, Drawable>(96, 0.75f, true)
    private val accentColor = Color.rgb(96, 165, 250)
    private val slotCardColor = if (dark) Color.rgb(38, 43, 56) else Color.rgb(248, 250, 253)
    private val slotCardBorderColor = if (dark) Color.argb(42, 255, 255, 255) else Color.argb(36, 18, 22, 30)

    private var packs: List<SharedPanelPack> = emptyList()
    private var selectedIndex: Int = 0
    private var widthRatio: Float = CENTERED_DOCK_WIDTH_RATIO
    private var visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT
    private var windowCenterFloat: Float = 0f
    private var progressIndexFloat: Float = 0f
    private var idleTargetCenter: Float = Float.NaN
    private var idleTargetProgress: Float = Float.NaN
    private var focusFloat: Float = 0f
    private var scrubAmount: Float = 0f
    private var scrubbing: Boolean = false
    private var directScrolling: Boolean = false
    private var directScrollCoasting: Boolean = false
    private var directScrollStartCenter: Float = 0f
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

        // 整宽底部深色渐变阴影：底部扎实、图标区柔和、向上自然融出，确保深浅模式下图标与手柄都清晰。
        scrimView.background = GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(
                Color.argb(232, 12, 15, 22),
                Color.argb(156, 12, 15, 22),
                Color.TRANSPARENT,
            ),
        )
        scrimView.isClickable = false
        scrimView.isFocusable = false
        scrimView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scrimView.elevation = dp(6).toFloat()
        container.addView(
            scrimView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(SCRIM_HEIGHT_DP),
                Gravity.BOTTOM,
            ),
        )

        progressBarView.elevation = dp(9).toFloat()
        progressBarView.visibility = View.GONE
        container.addView(
            progressBarView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(PROGRESS_BAR_VIEW_HEIGHT_DP),
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                bottomMargin = dp(PROGRESS_BAR_BOTTOM_MARGIN_DP)
            },
        )

        val pillSizePx = dp(SELECTED_PILL_SIZE_DP)
        selectionPill.background = GradientDrawable().apply {
            setColor(Color.argb(88, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)))
            cornerRadius = dp(14).toFloat()
            setStroke(
                dp(1),
                Color.argb(120, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
            )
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
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(244, 247, 252))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 26, 30, 40))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(54, 255, 255, 255))
            }
            elevation = dp(24).toFloat()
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
            directScrolling = false
            scrubAmount = 0f
            container.visibility = View.GONE
            nameChip.visibility = View.GONE
            selectionPill.visibility = View.GONE
            progressBarView.visibility = View.GONE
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
        idleWindowAnimator?.cancel()
        idleWindowAnimator = null
        directScrolling = false
        directScrollCoasting = false
        packs = newPacks
        val safeSelected = initialSelectedIndex.coerceIn(0, (newPacks.size - 1).coerceAtLeast(0))
        selectedIndex = safeSelected
        focusFloat = safeSelected.toFloat()
        progressIndexFloat = safeSelected.toFloat()
        if (container.width > 0) refreshVisibleCount(container.width.toFloat())
        windowCenterFloat = clampIdleWindowCenter(safeSelected.toFloat(), newPacks.size, visibleCount)
        idleTargetCenter = windowCenterFloat
        idleTargetProgress = progressIndexFloat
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
        if (packs.isEmpty() || scrubbing || directScrolling) return
        val safeIndex = packIndex.coerceIn(0, packs.lastIndex)
        val targetCenter = clampIdleWindowCenter(safeIndex.toFloat(), packs.size, visibleCount)
        val targetProgress = safeIndex.toFloat()
        // 同一表情包内重复回调时不重复打断或重启平移动画，只在切入新表情包时联动。
        if (safeIndex == selectedIndex &&
            kotlin.math.abs(idleTargetCenter - targetCenter) < 0.001f &&
            kotlin.math.abs(idleTargetProgress - targetProgress) < 0.001f
        ) {
            return
        }
        selectedIndex = safeIndex
        focusFloat = safeIndex.toFloat()
        animateIdleWindow(
            targetCenter = targetCenter,
            targetProgress = targetProgress,
            durationMs = if (animate) IDLE_SCROLL_DURATION_MS else 0L,
        )
    }

    val isDirectScrollCoasting: Boolean
        get() = directScrollCoasting

    /** 按下捕获正在惯性滑行的图标行：立刻刹停并保持当前所在位置，准备承接下一次连续滑动。 */
    fun stopDirectScrollCoast(): Boolean {
        if (!directScrollCoasting) return false
        directScrollCoasting = false
        idleWindowAnimator?.cancel()
        idleWindowAnimator = null
        idleTargetCenter = Float.NaN
        idleTargetProgress = Float.NaN
        return true
    }

    /** 开始直接左右滑动图标行：1:1 跟手平移并同步带动底部进度滑块。 */
    fun beginDirectScroll() {
        if (packs.isEmpty()) return
        directScrollCoasting = false
        idleWindowAnimator?.cancel()
        idleTargetCenter = Float.NaN
        idleTargetProgress = Float.NaN
        directScrolling = true
        directScrollStartCenter = windowCenterFloat
    }

    /** 直接横滑图标行中更新总位移，返回当前位于正中的最近整数包索引。 */
    fun updateDirectScroll(totalDeltaXPx: Float): Int {
        if (packs.isEmpty()) return 0
        val geometry = currentGeometry() ?: return selectedIndex
        val step = computeDockBaseStep(geometry, packs.size, visibleCount)
        val nextCenter = computeDirectScrollWindowCenter(
            startWindowCenter = directScrollStartCenter,
            totalDeltaXPx = totalDeltaXPx,
            slotStepPx = step,
            packCount = packs.size,
        )
        windowCenterFloat = nextCenter
        progressIndexFloat = nextCenter.coerceIn(0f, (packs.size - 1).toFloat())
        focusFloat = nextCenter
        val nearest = nextCenter.roundToInt().coerceIn(0, packs.lastIndex)
        selectedIndex = nearest
        renderCurrentFrame()
        return nearest
    }

    /**
     * 结束直接横滑图标行：按松手速度物理惯性滑行并柔和减速吸附到目标包正中，
     * 滑行经过新表情包时通过 onPackCrossed 实时联动上方网格，结束后回调 onSettled。
     */
    fun endDirectScroll(
        velocityXPxPerSec: Float,
        minFlingVelocityPxPerSec: Float,
        onPackCrossed: (Int) -> Unit,
        onSettled: (Int) -> Unit,
    ): Int {
        directScrolling = false
        if (packs.isEmpty()) return 0
        val geometry = currentGeometry()
        val step = if (geometry != null) {
            computeDockBaseStep(geometry, packs.size, visibleCount)
        } else {
            dp(PREFERRED_SLOT_SPACING_DP).toFloat()
        }
        val plan = computeDirectScrollFlingPlan(
            currentWindowCenter = windowCenterFloat,
            velocityXPxPerSec = velocityXPxPerSec,
            slotStepPx = step,
            packCount = packs.size,
            minFlingVelocityPxPerSec = minFlingVelocityPxPerSec,
        )
        val targetIndex = plan.targetIndex
        val targetFloat = targetIndex.toFloat()
        val distanceSlots = kotlin.math.abs(targetFloat - windowCenterFloat)
        idleWindowAnimator?.cancel()
        idleTargetCenter = targetFloat
        idleTargetProgress = targetFloat
        if (distanceSlots < 0.01f) {
            directScrollCoasting = false
            windowCenterFloat = targetFloat
            progressIndexFloat = targetFloat
            focusFloat = targetFloat
            selectedIndex = targetIndex
            renderCurrentFrame()
            onSettled(targetIndex)
            return targetIndex
        }
        directScrollCoasting = true
        val startCenter = windowCenterFloat
        var lastReported = selectedIndex
        idleWindowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = plan.durationMs
            interpolator = DecelerateInterpolator(if (plan.isFling) 2.0f else 1.4f)
            addUpdateListener { anim ->
                if (!scrubbing && !directScrolling) {
                    val t = anim.animatedValue as Float
                    val current = startCenter + (targetFloat - startCenter) * t
                    windowCenterFloat = current
                    progressIndexFloat = current.coerceIn(0f, (packs.size - 1).toFloat())
                    focusFloat = current
                    val nearest = current.roundToInt().coerceIn(0, packs.lastIndex)
                    selectedIndex = nearest
                    renderCurrentFrame()
                    if (nearest != lastReported) {
                        lastReported = nearest
                        onPackCrossed(nearest)
                    }
                    if (t >= 0.999f) {
                        directScrollCoasting = false
                        onSettled(targetIndex)
                    }
                }
            }
            start()
        }
        return targetIndex
    }

    /**
     * 开始拖拽底部大手柄快选：平滑展开 104dp 超大波浪放大态，并返回当前手指映射到的目标包索引。
     */
    fun beginScrub(rawX: Float): Int {
        if (packs.isEmpty()) return 0
        directScrollCoasting = false
        idleWindowAnimator?.cancel()
        idleTargetCenter = Float.NaN
        idleTargetProgress = Float.NaN
        directScrolling = false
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
     * 松手结束拖动：波浪平滑回落到平时态，并同步将当前表情包居中展示。
     */
    fun endScrub(finalSelectedIndex: Int) {
        scrubbing = false
        if (packs.isNotEmpty()) {
            val safeIndex = finalSelectedIndex.coerceIn(0, packs.lastIndex)
            selectedIndex = safeIndex
            focusFloat = safeIndex.toFloat()
            animateIdleWindow(
                targetCenter = clampIdleWindowCenter(safeIndex.toFloat(), packs.size, visibleCount),
                targetProgress = safeIndex.toFloat(),
                durationMs = SCRUB_COLLAPSE_DURATION_MS,
            )
        }
        animateScrubAmount(0f, SCRUB_COLLAPSE_DURATION_MS)
    }

    private fun animateIdleWindow(targetCenter: Float, targetProgress: Float, durationMs: Long) {
        directScrollCoasting = false
        idleWindowAnimator?.cancel()
        idleTargetCenter = targetCenter
        idleTargetProgress = targetProgress
        if (durationMs <= 0L ||
            (kotlin.math.abs(targetCenter - windowCenterFloat) < 0.01f &&
                kotlin.math.abs(targetProgress - progressIndexFloat) < 0.01f)
        ) {
            windowCenterFloat = targetCenter
            progressIndexFloat = targetProgress
            if (modeVisible) renderCurrentFrame()
            return
        }
        val startCenter = windowCenterFloat
        val startProgress = progressIndexFloat
        idleWindowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (!scrubbing) {
                    val t = anim.animatedValue as Float
                    windowCenterFloat = startCenter + (targetCenter - startCenter) * t
                    progressIndexFloat = startProgress + (targetProgress - startProgress) * t
                    renderCurrentFrame()
                }
            }
            start()
        }
    }

    /**
     * 判断屏幕坐标是否落在下方大抓手与进度轨道的专属热区（高度约 36dp，一抓就中）。
     */
    fun isPointInHandleArea(rawX: Float, rawY: Float): Boolean {
        if (!modeVisible || packs.size <= 1 || container.visibility != View.VISIBLE || container.width <= 0) {
            return false
        }
        val location = IntArray(2)
        container.getLocationOnScreen(location)
        val geometry = currentGeometry() ?: return false
        val left = location[0] + geometry.trackStart - dp(HANDLE_TOUCH_SLOP_HORIZONTAL_DP)
        val right = location[0] + geometry.trackEnd + dp(HANDLE_TOUCH_SLOP_HORIZONTAL_DP)
        val bottomEdge = location[1] + container.height
        val top = bottomEdge - dp(HANDLE_HIT_BAND_HEIGHT_DP)
        val bottom = bottomEdge + dp(TOUCH_SLOP_BOTTOM_DP)
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
    }

    /**
     * 判断屏幕坐标是否落在上方悬浮图标行交互区（用于 1:1 直接横滑滚动与轻点切包）。
     */
    fun isPointInIconRowArea(rawX: Float, rawY: Float): Boolean {
        if (!modeVisible || container.visibility != View.VISIBLE || container.width <= 0) return false
        val location = IntArray(2)
        container.getLocationOnScreen(location)
        val geometry = currentGeometry() ?: return false
        val left = location[0] + geometry.capsuleLeft - dp(TOUCH_SLOP_HORIZONTAL_DP)
        val right = location[0] + geometry.capsuleRight + dp(TOUCH_SLOP_HORIZONTAL_DP)
        val bottomEdge = location[1] + container.height
        val top = bottomEdge - dp(ICON_ROW_HIT_TOP_FROM_BOTTOM_DP)
        val bottom = if (packs.size <= 1) bottomEdge + dp(TOUCH_SLOP_BOTTOM_DP) else bottomEdge - dp(HANDLE_HIT_BAND_HEIGHT_DP)
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
    }

    /**
     * 平时态轻点悬浮图标行时，命中当前可见的某个表情包槽位。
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
        directScrolling = false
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
        progressIndexFloat = focusFloat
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
        directScrollCoasting = false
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
     * 1. 底部整宽深色渐变阴影提供稳定对比衬底，无图标外层胶囊；
     * 2. 槽位按 packId 稳定复用（滑过时已加载槽位零重绑），仅更新 GPU translationX/Y、scale、alpha、z；
     * 3. 名称气泡仅在手柄波浪快选展开时淡入并跟随超大 104dp 波峰中心。
     */
    private fun renderCurrentFrame() {
        if (!modeVisible || packs.isEmpty()) return
        val barWidth = container.width.toFloat()
        if (barWidth <= 0f) return
        val geometry = currentGeometry() ?: return
        lastGeometry = geometry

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
        // 平时态图标行直接悬浮在深色阴影上方，为下方大抓手轨道留出清晰呼吸空间。
        val idleBottomOffsetY = -dp(ICON_BOTTOM_INSET_DP).toFloat()
        val maxLiftPx = dp(WAVE_MAX_LIFT_DP).toFloat()
        val idleSelectedLiftPx = dpFloat(IDLE_SELECTED_LIFT_DP)
        val idleHighlightAlpha = ((0.25f - scrubAmount) / 0.25f).coerceIn(0f, 1f)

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
            slotView.root.translationY = idleBottomOffsetY -
                maxLiftPx * spec.liftFactor -
                idleSelectedLiftPx * spec.idleLiftFactor
            slotView.root.z = dp(10).toFloat() + spec.zOrder + dp(6).toFloat() * spec.liftFactor
            slotView.setSelectionHighlightAlpha(if (spec.isSelected) idleHighlightAlpha else 0f)

            if (spec.isSelected) selectedSlotSpec = spec
            if (peakSlotSpec == null || spec.liftFactor > peakSlotSpec.liftFactor) {
                peakSlotSpec = spec
            }
        }

        for (unused in freeSlots) {
            unused.hide()
        }

        val progressSpec = computeDockProgressBarSpec(
            packCount = packs.size,
            progressIndexFloat = progressIndexFloat,
            scrubAmount = scrubAmount,
            geometry = geometry,
        )
        progressBarView.updateSpec(progressSpec)

        // 平时态选中高亮底托与选中图标同步居中抬起，进入手柄波浪快选态后平滑隐去。
        if (selectedSlotSpec != null && idleHighlightAlpha > 0.02f) {
            val pillSize = dp(SELECTED_PILL_SIZE_DP).toFloat()
            val selectedVisualHeight = maxSlotPx * selectedSlotSpec.scale
            val selectedTranslationY = idleBottomOffsetY -
                maxLiftPx * selectedSlotSpec.liftFactor -
                idleSelectedLiftPx * selectedSlotSpec.idleLiftFactor
            selectionPill.visibility = View.VISIBLE
            selectionPill.alpha = idleHighlightAlpha * selectedSlotSpec.alpha
            selectionPill.translationX = selectedSlotSpec.centerX - pillSize / 2f
            selectionPill.translationY = selectedTranslationY + (pillSize - selectedVisualHeight) / 2f
        } else {
            selectionPill.visibility = View.GONE
        }

        // 名称气泡仅在手柄波浪展开时浮现在 104dp 超大图标上方，平滑淡入淡出。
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
                    View.MeasureSpec.makeMeasureSpec(dp(42), View.MeasureSpec.AT_MOST),
                )
                cachedChipWidth = nameChip.measuredWidth
            }
            val chipMargin = dp(12).toFloat()
            val maxChipLeft = (barWidth - cachedChipWidth - chipMargin).coerceAtLeast(chipMargin)
            nameChip.visibility = View.VISIBLE
            nameChip.alpha = chipAlpha
            nameChip.translationX = (chipAnchor.centerX - cachedChipWidth / 2f).coerceIn(chipMargin, maxChipLeft)
            nameChip.translationY = idleBottomOffsetY - maxLiftPx * chipAnchor.liftFactor -
                maxSlotPx * chipAnchor.scale - dp(12).toFloat()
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

    private inner class DockProgressBarView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 255, 255, 255)
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpFloat(1f)
            color = Color.argb(54, 12, 15, 22)
        }
        private val rect = RectF()
        private var spec: DockProgressBarSpec? = null

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun updateSpec(next: DockProgressBarSpec?) {
            spec = next
            visibility = if (next == null) GONE else VISIBLE
            if (next != null) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val current = spec ?: return
            val centerY = height / 2f
            val weight = current.activeWeight
            val trackHeight = dpFloat(3.5f + 1.0f * weight)
            val trackRadius = trackHeight / 2f

            rect.set(current.trackLeft, centerY - trackRadius, current.trackRight, centerY + trackRadius)
            canvas.drawRoundRect(rect, trackRadius, trackRadius, trackPaint)

            // 宽扁圆角药丸大抓手：平时高对比浅霜白，按住拖动手柄时加粗并过渡为主题亮蓝。
            val thumbWidth = dpFloat(44f + 10f * weight)
            val thumbHeight = dpFloat(8f + 3f * weight)
            val halfThumbW = minOf(thumbWidth / 2f, (current.trackRight - current.trackLeft) / 2f)
            val halfThumbH = thumbHeight / 2f
            val thumbCenter = current.thumbCenterX.coerceIn(
                current.trackLeft + halfThumbW,
                current.trackRight - halfThumbW,
            )
            thumbPaint.color = blendArgb(
                Color.argb(238, 238, 243, 252),
                accentColor,
                weight,
            )
            rect.set(
                thumbCenter - halfThumbW,
                centerY - halfThumbH,
                thumbCenter + halfThumbW,
                centerY + halfThumbH,
            )
            canvas.drawRoundRect(rect, halfThumbH, halfThumbH, thumbPaint)
            canvas.drawRoundRect(rect, halfThumbH, halfThumbH, thumbStrokePaint)
        }
    }

    private fun blendArgb(start: Int, end: Int, fraction: Float): Int {
        val t = fraction.coerceIn(0f, 1f)
        val a = (Color.alpha(start) + (Color.alpha(end) - Color.alpha(start)) * t).roundToInt()
        val r = (Color.red(start) + (Color.red(end) - Color.red(start)) * t).roundToInt()
        val g = (Color.green(start) + (Color.green(end) - Color.green(start)) * t).roundToInt()
        val b = (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * t).roundToInt()
        return Color.argb(a, r, g, b)
    }

    private inner class DockSlotView(sizePx: Int) {
        val root = FrameLayout(context)
        private val cover = ImageView(context)
        private val collapsedScrim = View(context)
        private val selectionRing = View(context)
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
            val clipRadius = dp(14).toFloat()
            // 柔和卡片底衬防透明黑线图在深色渐变阴影上隐身，放大至 104dp 时同样清晰立体。
            root.background = GradientDrawable().apply {
                setColor(slotCardColor)
                cornerRadius = clipRadius
                setStroke(dp(1), slotCardBorderColor)
            }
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
                cornerRadius = clipRadius
            }
            collapsedScrim.visibility = View.GONE

            // 前景高亮描边确保满铺封面与透明封面均清晰突出当前包（104dp 基准下 5dp 缩放至平时约 2.25dp）。
            selectionRing.background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = clipRadius
                setStroke(dp(5), accentColor)
            }
            selectionRing.alpha = 0f
            selectionRing.visibility = View.GONE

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
            root.addView(
                selectionRing,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        fun setSelectionHighlightAlpha(alpha: Float) {
            if (alpha <= 0.02f) {
                selectionRing.visibility = View.GONE
                selectionRing.alpha = 0f
            } else {
                selectionRing.visibility = View.VISIBLE
                selectionRing.alpha = alpha
            }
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
            selectionRing.visibility = View.GONE
            selectionRing.alpha = 0f
            root.visibility = View.GONE
        }

        fun dispose() {
            disposable?.dispose()
            disposable = null
            boundPackId = null
            boundKey = null
            cover.setImageDrawable(null)
            selectionRing.visibility = View.GONE
            selectionRing.alpha = 0f
            root.visibility = View.GONE
        }
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun dpFloat(value: Float): Float =
        value * context.resources.displayMetrics.density

    companion object {
        private const val SLOT_POOL_SIZE = 15
        private const val MAX_SLOT_SIZE_DP = 104
        private const val BASE_SLOT_SIZE_DP = 36
        private const val SELECTED_PILL_SIZE_DP = 54
        private const val PREFERRED_SLOT_SPACING_DP = 44
        private const val SCRIM_HEIGHT_DP = 112
        private const val ICON_BOTTOM_INSET_DP = 32
        private const val PROGRESS_BAR_VIEW_HEIGHT_DP = 24
        private const val PROGRESS_BAR_BOTTOM_MARGIN_DP = 4
        private const val HANDLE_HIT_BAND_HEIGHT_DP = 36
        private const val ICON_ROW_HIT_TOP_FROM_BOTTOM_DP = 94
        private const val HANDLE_TOUCH_SLOP_HORIZONTAL_DP = 24
        private const val IDLE_SELECTED_LIFT_DP = 4.0f
        private const val CAPSULE_MIN_SIDE_MARGIN_DP = 16
        private const val CAPSULE_INNER_TRACK_PADDING_DP = 28
        private const val WAVE_MAX_LIFT_DP = 56
        private const val TOUCH_SLOP_HORIZONTAL_DP = 16
        private const val TOUCH_SLOP_BOTTOM_DP = 14
        private const val SCRUB_EXPAND_DURATION_MS = 130L
        private const val SCRUB_COLLAPSE_DURATION_MS = 180L
        private const val IDLE_SCROLL_DURATION_MS = 160L
        private const val MAX_COVER_CACHE_ENTRIES = 96
        internal const val CONTENT_BOTTOM_CLEARANCE_DP = 96
        internal val COLLAPSED_COVER_SCRIM_COLOR: Int = Color.argb(128, 128, 128, 128)
    }
}
