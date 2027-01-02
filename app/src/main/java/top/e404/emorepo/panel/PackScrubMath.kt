package top.e404.emorepo.panel

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 屏幕底部正中悬浮胶囊与有效拖动轨道的几何边界（严格水平居中，不默认左右手习惯）。
 */
data class CenteredDockGeometry(
    val capsuleLeft: Float,
    val capsuleRight: Float,
    val trackStart: Float,
    val trackEnd: Float,
) {
    val capsuleWidth: Float
        get() = (capsuleRight - capsuleLeft).coerceAtLeast(1f)
    val capsuleCenterX: Float
        get() = (capsuleLeft + capsuleRight) / 2f
    val trackSpan: Float
        get() = (trackEnd - trackStart).coerceAtLeast(1f)
}

/**
 * 居中悬浮视差波浪条中单个可见槽位的连续渲染参数（全部随手指距离平滑变化）。
 */
data class ParallaxDockSlot(
    val packIndex: Int,
    val centerX: Float,
    val scale: Float,
    val liftFactor: Float,
    val idleLiftFactor: Float = 0f,
    val alpha: Float,
    val zOrder: Float,
    val isSelected: Boolean,
)

/**
 * 底栏胶囊内横向进度条的几何与位置参数：
 * - 仅 0 或 1 个表情包时无需进度条，返回 null；
 * - progress 处于 [0f, 1f]，拖动时实时对齐手指位置，平时态平滑跟随当前选中表情包。
 */
data class DockProgressBarSpec(
    val trackLeft: Float,
    val trackRight: Float,
    val progress: Float,
    val thumbCenterX: Float,
    val activeWeight: Float,
)

/**
 * 表情列表右侧可拖动纵向滑动条的几何参数：
 * - 内容未超出一屏或有效轨道不足时返回 null（不显示）。
 */
data class VerticalScrollIndicatorSpec(
    val thumbTopPx: Float,
    val thumbHeightPx: Float,
    val progress: Float,
)

/**
 * 表情面板单一连续网格中的单个分组布局描述，用于精确计算滚动总高与任意进度对应的目标位置。
 */
data class PanelScrollSection(
    val headerAdapterPosition: Int,
    val itemCount: Int,
)

data class PanelScrollMetrics(
    val totalHeightPx: Int,
    val maxScrollOffsetPx: Int,
)

data class PanelScrollPosition(
    val adapterPosition: Int,
    val offsetPx: Int,
)

internal fun resolveDockSymmetricHalfSlots(
    packCount: Int,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float = minOf((packCount - 1).coerceAtLeast(0).toFloat(), (visibleCount - 1) / 2f)

/**
 * 计算水平居中的悬浮胶囊与居中有效拖动轨道。
 * - 不偏向任何一侧，左右对称留白；
 * - 宽屏与平板受 maxCapsuleWidthPx 限制，始终居中落在单手可达范围；
 * - 少包时按「任意首尾包居中展示且相邻包不溢出」所需对称宽度紧凑包裹。
 */
fun resolveCenteredDockGeometry(
    barWidth: Float,
    maxCapsuleWidthPx: Float,
    horizontalMarginPx: Float,
    innerTrackPaddingPx: Float,
    packCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
    widthRatio: Float = CENTERED_DOCK_WIDTH_RATIO,
): CenteredDockGeometry {
    val safeMargin = horizontalMarginPx.coerceIn(0f, (barWidth / 2f - 1f).coerceAtLeast(0f))
    val maxAvailable = (barWidth - 2f * safeMargin).coerceAtLeast(1f)
    val safeRatio = widthRatio.coerceIn(0.45f, 1f)
    val fullCapsuleWidth = minOf(barWidth * safeRatio, maxCapsuleWidthPx, maxAvailable)
        .coerceAtLeast(1f)
    val safeInnerPad = innerTrackPaddingPx.coerceIn(0f, (fullCapsuleWidth / 2f - 1f).coerceAtLeast(0f))
    val fullTrackSpan = (fullCapsuleWidth - 2f * safeInnerPad).coerceAtLeast(1f)
    val baseStep = fullTrackSpan / (visibleCount - 1).coerceAtLeast(1).toFloat()

    val symmetricHalfSlots = resolveDockSymmetricHalfSlots(packCount, visibleCount)
    val neededTrackSpan = 2f * symmetricHalfSlots * baseStep
    val capsuleWidth = (neededTrackSpan + 2f * safeInnerPad)
        .coerceIn(2f * safeInnerPad + 1f, fullCapsuleWidth)
    val capsuleLeft = (barWidth - capsuleWidth) / 2f
    val capsuleRight = capsuleLeft + capsuleWidth
    return CenteredDockGeometry(
        capsuleLeft = capsuleLeft,
        capsuleRight = capsuleRight,
        trackStart = capsuleLeft + safeInnerPad,
        trackEnd = capsuleRight - safeInnerPad,
    )
}

/** 按胶囊可用轨道宽度自适应计算舒适的同屏图标槽位数（3–9 个），避免调窄时图标挤叠。 */
fun resolveDockVisibleCount(
    barWidth: Float,
    widthRatio: Float,
    horizontalMarginPx: Float,
    innerTrackPaddingPx: Float,
    preferredSlotSpacingPx: Float,
): Int {
    val maxAvailable = (barWidth - 2f * horizontalMarginPx).coerceAtLeast(1f)
    val targetWidth = minOf(barWidth * widthRatio.coerceIn(0.45f, 1f), maxAvailable)
    val trackSpan = (targetWidth - 2f * innerTrackPaddingPx).coerceAtLeast(1f)
    val spacing = preferredSlotSpacingPx.coerceAtLeast(1f)
    return ((trackSpan / spacing).toInt() + 1).coerceIn(MIN_DOCK_VISIBLE_COUNT, MAX_DOCK_VISIBLE_COUNT)
}

/**
 * 胶囊内相邻图标的基准步距：保证在对称可视槽位跨度下填满居中有效轨道。
 */
fun computeDockBaseStep(
    geometry: CenteredDockGeometry,
    packCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    val spanSlots = (2f * resolveDockSymmetricHalfSlots(packCount, visibleCount)).coerceAtLeast(1f)
    return geometry.trackSpan / spanSlots
}

/**
 * 将居中轨道上的手指横坐标连续映射为浮点表情包索引（0f .. packCount - 1）。
 * 无论包数多少，有效轨道 [trackStart, trackEnd] 均精确对应首尾表情包。
 */
fun mapFingerXToFocusFloat(
    localX: Float,
    geometry: CenteredDockGeometry,
    packCount: Int,
): Float {
    if (packCount <= 1) return 0f
    val fraction = ((localX - geometry.trackStart) / geometry.trackSpan).coerceIn(0f, 1f)
    return fraction * (packCount - 1).toFloat()
}

/**
 * 计算拖动波浪态的视差窗口中心：
 * 满足几何恒等式——任意 packCount >= 2 时，focusFloat 在胶囊内的基准位置均精确对齐手指横坐标。
 */
fun computeParallaxWindowCenter(
    focusFloat: Float,
    packCount: Int,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    if (packCount <= 1) return 0f
    val halfSlots = resolveDockSymmetricHalfSlots(packCount, visibleCount)
    val progress = (focusFloat / (packCount - 1).toFloat()).coerceIn(0f, 1f)
    return focusFloat - (2f * progress - 1f) * halfSlots
}

/**
 * 计算平时态（列表滚动、点击切包与松手回落态）的窗口中心：始终将当前表情包保持在底栏胶囊正中。
 */
fun clampIdleWindowCenter(
    targetIndex: Float,
    packCount: Int,
    @Suppress("UNUSED_PARAMETER") visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    if (packCount <= 1) return 0f
    return targetIndex.coerceIn(0f, (packCount - 1).toFloat())
}

/**
 * 计算居中悬浮视差波浪条的可见槽位布局：
 * - 每个槽位的尺寸、抬升高度与左右柔和避让全部是到 focusFloat 的 C¹ 连续函数；
 * - scrubAmount 在 0f（平时态）到 1f（拖动波浪态）之间连续过渡；
 * - 超出胶囊左右边界的槽位平滑淡出，无生硬截断。
 */
fun computeParallaxDockSlots(
    packCount: Int,
    windowCenterFloat: Float,
    focusFloat: Float,
    scrubAmount: Float,
    selectedIndex: Int,
    geometry: CenteredDockGeometry,
    maxSlotSizePx: Float,
    baseSlotSizePx: Float,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): List<ParallaxDockSlot> {
    if (packCount <= 0) return emptyList()
    val clampedScrub = scrubAmount.coerceIn(0f, 1f)
    val step = computeDockBaseStep(geometry, packCount, visibleCount)
    val halfVisible = resolveDockSymmetricHalfSlots(packCount, visibleCount)
    val baseScale = (baseSlotSizePx / maxSlotSizePx.coerceAtLeast(1f)).coerceIn(0.25f, 1f)
    val maxRepelPx = (maxSlotSizePx - baseSlotSizePx).coerceAtLeast(0f) * REPULSION_RATIO

    val startIndex = if (packCount <= 1) {
        0
    } else {
        floor(windowCenterFloat - halfVisible - EDGE_FADE_SLOTS).toInt().coerceAtLeast(0)
    }
    val endIndex = if (packCount <= 1) {
        0
    } else {
        ceil(windowCenterFloat + halfVisible + EDGE_FADE_SLOTS).toInt().coerceAtMost(packCount - 1)
    }

    val result = ArrayList<ParallaxDockSlot>((endIndex - startIndex + 1).coerceAtLeast(0))
    for (index in startIndex..endIndex) {
        val rawOffsetSlots = index.toFloat() - windowCenterFloat
        val edgeOverflow = if (packCount <= 1) {
            0f
        } else {
            (abs(rawOffsetSlots) - halfVisible).coerceAtLeast(0f)
        }
        val edgeAlpha = (1f - edgeOverflow / EDGE_FADE_SLOTS).coerceIn(0f, 1f)

        val signedDistance = index.toFloat() - focusFloat
        val distance = abs(signedDistance)
        val waveT = (1f - distance / WAVE_INFLUENCE_RADIUS).coerceIn(0f, 1f)
        val wave = (0.5 - 0.5 * cos(PI * waveT)).toFloat()

        // 平时态按基础尺寸固定比例放大（约 1.3 倍）并轻抬当前选中包，与波峰最大尺寸解耦；波浪展开后平滑过渡到余弦峰值。
        val idleHighlight = if (index == selectedIndex) {
            baseScale * IDLE_SELECTED_SCALE_RATIO * (1f - clampedScrub)
        } else {
            0f
        }
        val idleLiftFactor = if (index == selectedIndex) 1f - clampedScrub else 0f
        val edgeScaleAttenuation = 1f - 0.18f * (1f - edgeAlpha) * (1f - wave * clampedScrub)
        val scale = (baseScale + idleHighlight + (1f - baseScale) * wave * clampedScrub) * edgeScaleAttenuation
        val liftFactor = wave.pow(1.25f) * clampedScrub

        // 波峰相邻图标向两侧平滑让位，波峰中心（distance = 0）零偏移牢牢对齐手指。
        val repelStrength = if (distance < 0.0001f || clampedScrub <= 0f) {
            0f
        } else {
            val rise = sin((distance / WAVE_INFLUENCE_RADIUS).coerceIn(0f, 1f) * (PI / 2.0)).toFloat()
            val fall = (1f - ((distance - WAVE_INFLUENCE_RADIUS) / REPULSION_TAIL_SLOTS).coerceIn(0f, 1f))
            (if (signedDistance > 0f) 1f else -1f) * maxRepelPx * clampedScrub * rise * fall
        }

        val centerX = geometry.capsuleCenterX + rawOffsetSlots * step + repelStrength
        // 波峰主视觉始终不透明，边缘外侧平滑渐隐
        val alpha = maxOf(edgeAlpha, wave * clampedScrub).coerceIn(0f, 1f)
        if (alpha <= 0.01f) continue

        val zOrder = wave * 10f * clampedScrub + if (index == selectedIndex) 1f else 0f
        result += ParallaxDockSlot(
            packIndex = index,
            centerX = centerX,
            scale = scale,
            liftFactor = liftFactor,
            idleLiftFactor = idleLiftFactor,
            alpha = alpha,
            zOrder = zOrder,
            isSelected = index == selectedIndex,
        )
    }
    return result
}

/**
 * 计算底栏胶囊内横向进度条参数：沿用与图标轨道一致的左右边界，确保拖动时滑块与手指垂直对齐。
 */
fun computeDockProgressBarSpec(
    packCount: Int,
    progressIndexFloat: Float,
    scrubAmount: Float,
    geometry: CenteredDockGeometry,
): DockProgressBarSpec? {
    if (packCount <= 1) return null
    val progress = (progressIndexFloat / (packCount - 1).toFloat()).coerceIn(0f, 1f)
    val trackLeft = geometry.trackStart
    val trackRight = geometry.trackEnd
    return DockProgressBarSpec(
        trackLeft = trackLeft,
        trackRight = trackRight,
        progress = progress,
        thumbCenterX = trackLeft + progress * (trackRight - trackLeft),
        activeWeight = scrubAmount.coerceIn(0f, 1f),
    )
}

/**
 * 计算列表右侧纵向滚动条滑块位置与长度。
 */
fun computeVerticalScrollIndicatorSpec(
    scrollOffset: Int,
    scrollExtent: Int,
    scrollRange: Int,
    trackTopPx: Float,
    trackBottomPx: Float,
    minThumbHeightPx: Float,
): VerticalScrollIndicatorSpec? {
    val trackHeight = trackBottomPx - trackTopPx
    if (trackHeight <= 1f || scrollExtent <= 0 || scrollRange <= scrollExtent) return null
    val maxOffset = (scrollRange - scrollExtent).coerceAtLeast(1)
    val progress = (scrollOffset.toFloat() / maxOffset.toFloat()).coerceIn(0f, 1f)
    val rawThumbHeight = trackHeight * (scrollExtent.toFloat() / scrollRange.toFloat())
    val thumbHeight = rawThumbHeight.coerceIn(minOf(minThumbHeightPx, trackHeight), trackHeight)
    val availableTravel = (trackHeight - thumbHeight).coerceAtLeast(0f)
    return VerticalScrollIndicatorSpec(
        thumbTopPx = trackTopPx + availableTravel * progress,
        thumbHeightPx = thumbHeight,
        progress = progress,
    )
}

/** 将右侧滑动条拖动时的滑块中心纵坐标映射为 [0f, 1f] 列表滚动进度。 */
fun mapVerticalDragCenterYToProgress(
    thumbCenterYPx: Float,
    trackTopPx: Float,
    trackBottomPx: Float,
    thumbHeightPx: Float,
): Float {
    val availableTravel = (trackBottomPx - trackTopPx - thumbHeightPx).coerceAtLeast(0f)
    if (availableTravel <= 0.5f) return 0f
    val thumbTop = thumbCenterYPx - thumbHeightPx / 2f
    return ((thumbTop - trackTopPx) / availableTravel).coerceIn(0f, 1f)
}

/** 根据固定行高的分组元数据计算整张连续列表的总高度与最大可滚动像素偏移。 */
fun computePanelScrollMetrics(
    sections: List<PanelScrollSection>,
    columns: Int,
    headerHeightPx: Int,
    rowHeightPx: Int,
    footerHeightPx: Int,
    viewportHeightPx: Int,
): PanelScrollMetrics {
    val safeColumns = columns.coerceAtLeast(1)
    var contentHeight = 0
    for (section in sections) {
        val rows = if (section.itemCount <= 0) 0 else (section.itemCount + safeColumns - 1) / safeColumns
        contentHeight += headerHeightPx + rows * rowHeightPx
    }
    val totalHeight = (contentHeight + footerHeightPx.coerceAtLeast(0)).coerceAtLeast(0)
    val maxOffset = (totalHeight - viewportHeightPx.coerceAtLeast(0)).coerceAtLeast(0)
    return PanelScrollMetrics(
        totalHeightPx = totalHeight,
        maxScrollOffsetPx = maxOffset,
    )
}

/** 根据首个可见条目与偏移计算整张列表当前的精确像素滚动偏移，避免 GridLayoutManager 估算抖动。 */
fun resolvePanelScrollOffsetPx(
    sections: List<PanelScrollSection>,
    columns: Int,
    headerHeightPx: Int,
    rowHeightPx: Int,
    footerAdapterPosition: Int,
    firstVisiblePosition: Int,
    firstVisibleTopPx: Int,
    maxScrollOffsetPx: Int,
): Int {
    if (maxScrollOffsetPx <= 0 || firstVisiblePosition < 0) return 0
    val safeColumns = columns.coerceAtLeast(1)
    var y = 0
    for (section in sections) {
        if (firstVisiblePosition == section.headerAdapterPosition) {
            return (y - firstVisibleTopPx).coerceIn(0, maxScrollOffsetPx)
        }
        val itemsTop = y + headerHeightPx
        val itemStart = section.headerAdapterPosition + 1
        val itemEnd = section.headerAdapterPosition + section.itemCount
        if (firstVisiblePosition in itemStart..itemEnd) {
            val row = (firstVisiblePosition - itemStart) / safeColumns
            return (itemsTop + row * rowHeightPx - firstVisibleTopPx).coerceIn(0, maxScrollOffsetPx)
        }
        val rows = if (section.itemCount <= 0) 0 else (section.itemCount + safeColumns - 1) / safeColumns
        y = itemsTop + rows * rowHeightPx
    }
    if (firstVisiblePosition == footerAdapterPosition) {
        return (y - firstVisibleTopPx).coerceIn(0, maxScrollOffsetPx)
    }
    return 0
}

/** 将右侧滑动条进度 [0f, 1f] 精确映射为 RecyclerView 的目标适配器位置与像素偏移。 */
fun resolvePanelScrollPositionForProgress(
    sections: List<PanelScrollSection>,
    columns: Int,
    headerHeightPx: Int,
    rowHeightPx: Int,
    footerAdapterPosition: Int,
    maxScrollOffsetPx: Int,
    progress: Float,
): PanelScrollPosition? {
    if (sections.isEmpty()) return null
    val safeColumns = columns.coerceAtLeast(1)
    val targetY = (progress.coerceIn(0f, 1f) * maxScrollOffsetPx.coerceAtLeast(0))
        .toInt()
        .coerceIn(0, maxScrollOffsetPx.coerceAtLeast(0))
    var y = 0
    for (section in sections) {
        if (targetY < y + headerHeightPx) {
            return PanelScrollPosition(
                adapterPosition = section.headerAdapterPosition,
                offsetPx = -(targetY - y),
            )
        }
        val itemsTop = y + headerHeightPx
        val rows = if (section.itemCount <= 0) 0 else (section.itemCount + safeColumns - 1) / safeColumns
        val itemsHeight = rows * rowHeightPx
        if (rows > 0 && targetY < itemsTop + itemsHeight) {
            val row = ((targetY - itemsTop) / rowHeightPx).coerceIn(0, rows - 1)
            val rowTop = itemsTop + row * rowHeightPx
            return PanelScrollPosition(
                adapterPosition = section.headerAdapterPosition + 1 + row * safeColumns,
                offsetPx = -(targetY - rowTop),
            )
        }
        y = itemsTop + itemsHeight
    }
    return PanelScrollPosition(
        adapterPosition = footerAdapterPosition.coerceAtLeast(0),
        offsetPx = -(targetY - y),
    )
}

/**
 * 直接左右拖动图标行时的 1:1 槽位映射：
 * - 手指左滑（deltaX < 0）向后浏览，右滑向前浏览；
 * - 拖越首尾边界时施加阻尼橡皮筋拉伸，松手后柔和回弹。
 */
fun computeDirectScrollWindowCenter(
    startWindowCenter: Float,
    totalDeltaXPx: Float,
    slotStepPx: Float,
    packCount: Int,
): Float {
    if (packCount <= 1) return 0f
    val safeStep = slotStepPx.coerceAtLeast(1f)
    val raw = startWindowCenter - totalDeltaXPx / safeStep
    val maxIndex = (packCount - 1).toFloat()
    return when {
        raw < 0f -> (raw * DIRECT_SCROLL_OVERSCROLL_DAMPING)
            .coerceAtLeast(-DIRECT_SCROLL_MAX_OVERSCROLL_SLOTS)
        raw > maxIndex -> maxIndex + ((raw - maxIndex) * DIRECT_SCROLL_OVERSCROLL_DAMPING)
            .coerceAtMost(DIRECT_SCROLL_MAX_OVERSCROLL_SLOTS)
        else -> raw
    }
}

data class DirectScrollFlingPlan(
    val targetIndex: Int,
    val durationMs: Long,
    val isFling: Boolean,
)

/**
 * 直接横滑图标行松手后的物理惯性滑行计划：
 * - 低速或边界回弹时就近吸附；
 * - 轻甩到快甩按线性 + 速度平方摩擦模型自然拉长滑行距离与减速拖尾，并严格限幅在合法包范围。
 */
fun computeDirectScrollFlingPlan(
    currentWindowCenter: Float,
    velocityXPxPerSec: Float,
    slotStepPx: Float,
    packCount: Int,
    minFlingVelocityPxPerSec: Float,
): DirectScrollFlingPlan {
    if (packCount <= 1) return DirectScrollFlingPlan(targetIndex = 0, durationMs = 0L, isFling = false)
    val maxIndex = packCount - 1
    if (abs(velocityXPxPerSec) < minFlingVelocityPxPerSec) {
        val snapTarget = currentWindowCenter.roundToInt().coerceIn(0, maxIndex)
        val snapDist = abs(snapTarget - currentWindowCenter)
        val snapDuration = (DIRECT_SCROLL_SNAP_MIN_MS + snapDist * 110f)
            .toLong()
            .coerceIn(DIRECT_SCROLL_SNAP_MIN_MS, DIRECT_SCROLL_SNAP_MAX_MS)
        return DirectScrollFlingPlan(targetIndex = snapTarget, durationMs = snapDuration, isFling = false)
    }
    val safeStep = slotStepPx.coerceAtLeast(1f)
    val velocitySlotsPerSec = -velocityXPxPerSec / safeStep
    val absV = abs(velocitySlotsPerSec)
    val travelSlots = (absV * DIRECT_SCROLL_FLING_LINEAR_SEC + (absV * absV) / DIRECT_SCROLL_FLING_QUAD_DIVISOR)
        .coerceAtMost(DIRECT_SCROLL_MAX_FLING_SLOTS)
    val targetIndex = (currentWindowCenter + sign(velocitySlotsPerSec) * travelSlots)
        .roundToInt()
        .coerceIn(0, maxIndex)
    val actualDistance = abs(targetIndex.toFloat() - currentWindowCenter)
    val durationMs = (DIRECT_SCROLL_FLING_BASE_MS + sqrt(actualDistance) * DIRECT_SCROLL_FLING_SQRT_SCALE_MS)
        .toLong()
        .coerceIn(DIRECT_SCROLL_FLING_MIN_MS, DIRECT_SCROLL_FLING_MAX_MS)
    return DirectScrollFlingPlan(targetIndex = targetIndex, durationMs = durationMs, isFling = true)
}

/**
 * 平时态轻点悬浮图标行时，按距离命中最近且有效的表情包索引。
 */
fun hitTestParallaxDockSlot(
    localX: Float,
    slots: List<ParallaxDockSlot>,
    maxHitDistancePx: Float,
): Int? {
    val best = slots
        .filter { it.alpha >= 0.35f }
        .minByOrNull { abs(it.centerX - localX) }
        ?: return null
    return best.packIndex.takeIf { abs(best.centerX - localX) <= maxHitDistancePx }
}

internal const val DEFAULT_DOCK_VISIBLE_COUNT = 7
internal const val MIN_DOCK_VISIBLE_COUNT = 3
internal const val MAX_DOCK_VISIBLE_COUNT = 9
internal const val CENTERED_DOCK_WIDTH_RATIO = 0.80f
internal const val WAVE_INFLUENCE_RADIUS = 2.15f
private const val EDGE_FADE_SLOTS = 1.15f
internal const val IDLE_SELECTED_SCALE_RATIO = 0.30f
private const val REPULSION_RATIO = 0.56f
private const val REPULSION_TAIL_SLOTS = 2.8f
private const val DIRECT_SCROLL_OVERSCROLL_DAMPING = 0.28f
private const val DIRECT_SCROLL_MAX_OVERSCROLL_SLOTS = 0.85f
private const val DIRECT_SCROLL_FLING_LINEAR_SEC = 0.26f
private const val DIRECT_SCROLL_FLING_QUAD_DIVISOR = 32f
private const val DIRECT_SCROLL_MAX_FLING_SLOTS = 36f
private const val DIRECT_SCROLL_SNAP_MIN_MS = 160L
private const val DIRECT_SCROLL_SNAP_MAX_MS = 260L
private const val DIRECT_SCROLL_FLING_BASE_MS = 240f
private const val DIRECT_SCROLL_FLING_SQRT_SCALE_MS = 155f
private const val DIRECT_SCROLL_FLING_MIN_MS = 260L
private const val DIRECT_SCROLL_FLING_MAX_MS = 1050L
