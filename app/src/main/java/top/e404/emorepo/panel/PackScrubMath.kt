package top.e404.emorepo.panel

import kotlin.math.abs
import kotlin.math.roundToInt

data class ScrubTrack(
    val startX: Float,
    val endX: Float,
) {
    val span: Float
        get() = (endX - startX).coerceAtLeast(1f)
}

data class DockSlotSpec(
    val packIndex: Int,
    val offsetFromSelected: Int,
    val scale: Float,
    val alpha: Float,
    val liftFactor: Float,
)

/**
 * 计算适合单手操作的紧凑横向拖动映射区间：
 * - 不拉满整屏宽度，最大跨度受限于单手拇指舒适范围（约 60% 屏宽且上限 maxSpanPx）；
 * - 若同一面板会话内已有上次松手保留的区间（previousTrack），直接复用，确保再次按下位置一致；
 * - 首次按下时以当前已选表情包所在相对位置对齐按下点，使手指刚按下拖动时平滑衔接不突跳。
 */
fun resolveSingleHandScrubTrack(
    downX: Float,
    barWidth: Float,
    edgeMarginPx: Float,
    maxSpanPx: Float,
    packCount: Int,
    initialPackIndex: Int,
    previousTrack: ScrubTrack?,
): ScrubTrack {
    val safeMargin = edgeMarginPx.coerceIn(0f, (barWidth / 2f - 1f).coerceAtLeast(0f))
    val maxAvailable = (barWidth - 2f * safeMargin).coerceAtLeast(1f)
    val span = minOf(barWidth * SINGLE_HAND_WIDTH_RATIO, maxSpanPx, maxAvailable).coerceAtLeast(1f)

    if (previousTrack != null && previousTrack.startX >= 0f && previousTrack.endX <= barWidth) {
        return previousTrack
    }

    val initialFraction = if (packCount <= 1) {
        0.5f
    } else {
        initialPackIndex.coerceIn(0, packCount - 1).toFloat() / (packCount - 1).toFloat()
    }
    val desiredStart = downX - initialFraction * span
    val maxStart = (barWidth - safeMargin - span).coerceAtLeast(safeMargin)
    val clampedStart = desiredStart.coerceIn(safeMargin, maxStart)
    return ScrubTrack(startX = clampedStart, endX = clampedStart + span)
}

/**
 * 将底栏上的局部横坐标按紧凑单手区间的相对位置（0%..100%）线性映射到全部表情包索引。
 */
fun mapScrubXToPackIndex(
    localX: Float,
    track: ScrubTrack,
    packCount: Int,
): Int {
    if (packCount <= 1) return 0
    val fraction = ((localX - track.startX) / track.span).coerceIn(0f, 1f)
    return (fraction * (packCount - 1)).roundToInt().coerceIn(0, packCount - 1)
}

/**
 * 计算悬浮在手指正上方的无数字鱼眼槽位（以选中项为中心向左右各展开最多 halfRadius 项）：
 * - 中心项（offset = 0）：最大且抬得最高，无边框；
 * - 左右相邻项（offset = ±1）：次大；
 * - 更远项逐级缩小并淡出，绝不显示额外数字徽标。
 */
fun computeFloatingFisheyeSlots(
    packCount: Int,
    selectedIndex: Int,
    halfRadius: Int = DEFAULT_FISHEYE_HALF_RADIUS,
): List<DockSlotSpec> {
    if (packCount <= 0) return emptyList()
    val center = selectedIndex.coerceIn(0, packCount - 1)
    val radius = halfRadius.coerceAtLeast(1)
    val start = (center - radius).coerceAtLeast(0)
    val end = (center + radius).coerceAtMost(packCount - 1)

    return (start..end).map { index ->
        val offset = index - center
        val distance = abs(offset)
        val scale = when (distance) {
            0 -> 1.0f
            1 -> 0.66f
            2 -> 0.45f
            else -> 0.30f
        }
        val alpha = when (distance) {
            0 -> 1.0f
            1 -> 0.90f
            2 -> 0.66f
            else -> 0.36f
        }
        val liftFactor = when (distance) {
            0 -> 1.0f
            1 -> 0.36f
            2 -> 0.08f
            else -> 0f
        }
        DockSlotSpec(
            packIndex = index,
            offsetFromSelected = offset,
            scale = scale,
            alpha = alpha,
            liftFactor = liftFactor,
        )
    }
}

internal const val DEFAULT_FISHEYE_HALF_RADIUS = 3
internal const val SINGLE_HAND_WIDTH_RATIO = 0.60f
