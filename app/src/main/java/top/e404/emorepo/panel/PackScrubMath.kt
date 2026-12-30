package top.e404.emorepo.panel

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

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
    val alpha: Float,
    val zOrder: Float,
    val isSelected: Boolean,
)

/**
 * 计算水平居中的悬浮胶囊与居中有效拖动轨道。
 * - 不偏向任何一侧，左右对称留白；
 * - 宽屏与平板受 maxCapsuleWidthPx 限制，始终居中落在单手可达范围。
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

    // 当表情包总数少于可见槽位上限时，胶囊紧凑自适应包裹实际图标，避免两侧留出空胶囊尾巴。
    val effectiveSlots = packCount.coerceIn(1, visibleCount)
    val capsuleWidth = if (effectiveSlots < visibleCount) {
        ((effectiveSlots - 1) * baseStep + 2f * safeInnerPad).coerceIn(2f * safeInnerPad + 1f, fullCapsuleWidth)
    } else {
        fullCapsuleWidth
    }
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
 * 胶囊内相邻图标的基准步距：保证在可见数量（或实际较少包数）下填满居中有效轨道。
 */
fun computeDockBaseStep(
    geometry: CenteredDockGeometry,
    packCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    val intervals = (minOf(packCount.coerceAtLeast(1), visibleCount) - 1).coerceAtLeast(1)
    return geometry.trackSpan / intervals.toFloat()
}

/**
 * 将居中轨道上的手指横坐标连续映射为浮点表情包索引（0f .. packCount - 1）。
 * 胶囊在少包时已紧凑包裹，无论包数多少，有效轨道 [trackStart, trackEnd] 均精确对应首尾表情包。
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
 * 计算视差窗口中心：
 * - 当 packCount <= visibleCount 时恒定为中点，图标基准位置完全不动；
 * - 当 packCount > visibleCount 时随连续进度 p 在 [halfVisible, packCount - 1 - halfVisible] 之间平滑流过，
 *   且满足几何恒等式：focusFloat 在胶囊内的基准位置精确等于手指横坐标（不整排 1:1 跟跑，而是优雅视差流过）。
 */
fun computeParallaxWindowCenter(
    focusFloat: Float,
    packCount: Int,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    if (packCount <= 1) return 0f
    if (packCount <= visibleCount) return (packCount - 1) / 2f
    val halfVisible = (visibleCount - 1) / 2f
    val progress = (focusFloat / (packCount - 1).toFloat()).coerceIn(0f, 1f)
    val minCenter = halfVisible
    val maxCenter = (packCount - 1).toFloat() - halfVisible
    return minCenter + progress * (maxCenter - minCenter)
}

/**
 * 计算平时态（或列表滚动跟随态）的窗口中心：将目标包尽量居中并钳位在首尾合法窗口内。
 */
fun clampIdleWindowCenter(
    targetIndex: Float,
    packCount: Int,
    visibleCount: Int = DEFAULT_DOCK_VISIBLE_COUNT,
): Float {
    if (packCount <= 1) return 0f
    if (packCount <= visibleCount) return (packCount - 1) / 2f
    val halfVisible = (visibleCount - 1) / 2f
    return targetIndex.coerceIn(halfVisible, (packCount - 1).toFloat() - halfVisible)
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
    val halfVisible = (visibleCount - 1) / 2f
    val baseScale = (baseSlotSizePx / maxSlotSizePx.coerceAtLeast(1f)).coerceIn(0.25f, 1f)
    val maxRepelPx = (maxSlotSizePx - baseSlotSizePx).coerceAtLeast(0f) * REPULSION_RATIO

    val startIndex = if (packCount <= visibleCount) {
        0
    } else {
        floor(windowCenterFloat - halfVisible - EDGE_FADE_SLOTS).toInt().coerceAtLeast(0)
    }
    val endIndex = if (packCount <= visibleCount) {
        packCount - 1
    } else {
        ceil(windowCenterFloat + halfVisible + EDGE_FADE_SLOTS).toInt().coerceAtMost(packCount - 1)
    }

    val result = ArrayList<ParallaxDockSlot>((endIndex - startIndex + 1).coerceAtLeast(0))
    for (index in startIndex..endIndex) {
        val rawOffsetSlots = index.toFloat() - windowCenterFloat
        val edgeOverflow = if (packCount <= visibleCount) {
            0f
        } else {
            (abs(rawOffsetSlots) - halfVisible).coerceAtLeast(0f)
        }
        val edgeAlpha = (1f - edgeOverflow / EDGE_FADE_SLOTS).coerceIn(0f, 1f)

        val signedDistance = index.toFloat() - focusFloat
        val distance = abs(signedDistance)
        val waveT = (1f - distance / WAVE_INFLUENCE_RADIUS).coerceIn(0f, 1f)
        val wave = (0.5 - 0.5 * cos(PI * waveT)).toFloat()

        // 平时态仅对当前选中包做轻微放大提示；波浪展开后完全由连续余弦曲线主导尺寸与抬升。
        val idleHighlight = if (index == selectedIndex) IDLE_SELECTED_SCALE_BOOST * (1f - clampedScrub) else 0f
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
            alpha = alpha,
            zOrder = zOrder,
            isSelected = index == selectedIndex,
        )
    }
    return result
}

/**
 * 平时态轻点悬浮胶囊时，按距离命中最近且有效的表情包索引。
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
private const val IDLE_SELECTED_SCALE_BOOST = 0.06f
private const val REPULSION_RATIO = 0.62f
private const val REPULSION_TAIL_SLOTS = 2.8f
