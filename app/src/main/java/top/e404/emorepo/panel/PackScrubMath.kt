package top.e404.emorepo.panel

import kotlin.math.abs
import kotlin.math.roundToInt

data class DockSlotSpec(
    val packIndex: Int,
    val distanceFromSelected: Int,
    val scale: Float,
    val alpha: Float,
    val liftFactor: Float,
)

data class DockFisheyeWindow(
    val selectedIndex: Int,
    val slots: List<DockSlotSpec>,
    val leftHiddenCount: Int,
    val rightHiddenCount: Int,
)

/**
 * 将底栏上的局部横坐标按从左到右相对位置（0%..100%）线性映射到全部表情包索引。
 */
fun mapScrubXToPackIndex(
    localX: Float,
    barWidth: Float,
    edgePaddingPx: Float,
    packCount: Int,
): Int {
    if (packCount <= 1) return 0
    val safePadding = edgePaddingPx.coerceIn(0f, (barWidth / 2f - 1f).coerceAtLeast(0f))
    val usableWidth = (barWidth - 2f * safePadding).coerceAtLeast(1f)
    val fraction = ((localX - safePadding) / usableWidth).coerceIn(0f, 1f)
    return (fraction * (packCount - 1)).roundToInt().coerceIn(0, packCount - 1)
}

/**
 * 计算拖动快选时的鱼眼 Dock 窗口与逐项缩放/上浮/压缩权重：
 * - 当前命中表情包最大（1.45×）并明显上浮；
 * - 左右相邻表情包（距离 ±1）次大（1.16×）；
 * - 更远表情包逐级缩小，超出可视槽位上限的剩余包按左右侧折叠计数收拢。
 */
fun computeDockFisheyeWindow(
    packCount: Int,
    selectedIndex: Int,
    maxVisibleSlots: Int = DEFAULT_MAX_DOCK_SLOTS,
): DockFisheyeWindow {
    if (packCount <= 0) {
        return DockFisheyeWindow(
            selectedIndex = 0,
            slots = emptyList(),
            leftHiddenCount = 0,
            rightHiddenCount = 0,
        )
    }
    val clampedSelected = selectedIndex.coerceIn(0, packCount - 1)
    val windowSize = maxVisibleSlots.coerceAtLeast(3).coerceAtMost(packCount)
    val half = windowSize / 2
    var start = clampedSelected - half
    var end = start + windowSize - 1
    if (start < 0) {
        start = 0
        end = (windowSize - 1).coerceAtMost(packCount - 1)
    } else if (end >= packCount) {
        end = packCount - 1
        start = (end - windowSize + 1).coerceAtLeast(0)
    }

    val slots = (start..end).map { index ->
        val distance = abs(index - clampedSelected)
        val scale = when (distance) {
            0 -> 1.45f
            1 -> 1.16f
            2 -> 0.90f
            3 -> 0.74f
            else -> 0.62f
        }
        val alpha = when (distance) {
            0 -> 1.0f
            1 -> 0.94f
            2 -> 0.84f
            else -> 0.70f
        }
        val liftFactor = when (distance) {
            0 -> 1.0f
            1 -> 0.42f
            else -> 0f
        }
        DockSlotSpec(
            packIndex = index,
            distanceFromSelected = distance,
            scale = scale,
            alpha = alpha,
            liftFactor = liftFactor,
        )
    }

    return DockFisheyeWindow(
        selectedIndex = clampedSelected,
        slots = slots,
        leftHiddenCount = start,
        rightHiddenCount = (packCount - 1 - end).coerceAtLeast(0),
    )
}

internal const val DEFAULT_MAX_DOCK_SLOTS = 9
