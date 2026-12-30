package top.e404.emorepo.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackScrubMathTest {
    @Test
    fun `mapScrubXToPackIndex maps left to right proportionally with edge padding`() {
        assertEquals(0, mapScrubXToPackIndex(localX = 0f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 10))
        assertEquals(0, mapScrubXToPackIndex(localX = 50f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 10))
        assertEquals(9, mapScrubXToPackIndex(localX = 950f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 10))
        assertEquals(9, mapScrubXToPackIndex(localX = 1000f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 10))
        // 中点 (500px) -> 50% * 9 = 4.5 -> 5
        assertEquals(5, mapScrubXToPackIndex(localX = 500f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 10))
        // 1 个包始终返回 0
        assertEquals(0, mapScrubXToPackIndex(localX = 800f, barWidth = 1000f, edgePaddingPx = 50f, packCount = 1))
    }

    @Test
    fun `computeDockFisheyeWindow scales selected largest neighbors second and folds overflow`() {
        val window = computeDockFisheyeWindow(packCount = 25, selectedIndex = 12, maxVisibleSlots = 9)
        assertEquals(12, window.selectedIndex)
        assertEquals(9, window.slots.size)
        assertEquals(8, window.leftHiddenCount)
        assertEquals(8, window.rightHiddenCount)
        assertEquals(8, window.slots.first().packIndex)
        assertEquals(16, window.slots.last().packIndex)

        val center = window.slots.first { it.packIndex == 12 }
        val leftNeighbor = window.slots.first { it.packIndex == 11 }
        val rightNeighbor = window.slots.first { it.packIndex == 13 }
        val distant = window.slots.first { it.packIndex == 8 }

        assertTrue(center.scale > leftNeighbor.scale)
        assertEquals(leftNeighbor.scale, rightNeighbor.scale, 0.0001f)
        assertTrue(leftNeighbor.scale > distant.scale)
        assertTrue(center.liftFactor > leftNeighbor.liftFactor)
        assertEquals(0f, distant.liftFactor, 0.0001f)
    }

    @Test
    fun `computeDockFisheyeWindow clamps cleanly at left and right edges`() {
        val leftEdge = computeDockFisheyeWindow(packCount = 20, selectedIndex = 1, maxVisibleSlots = 9)
        assertEquals(0, leftEdge.leftHiddenCount)
        assertEquals(11, leftEdge.rightHiddenCount)
        assertEquals(0, leftEdge.slots.first().packIndex)
        assertEquals(8, leftEdge.slots.last().packIndex)

        val rightEdge = computeDockFisheyeWindow(packCount = 20, selectedIndex = 19, maxVisibleSlots = 9)
        assertEquals(11, rightEdge.leftHiddenCount)
        assertEquals(0, rightEdge.rightHiddenCount)
        assertEquals(11, rightEdge.slots.first().packIndex)
        assertEquals(19, rightEdge.slots.last().packIndex)

        val small = computeDockFisheyeWindow(packCount = 4, selectedIndex = 2, maxVisibleSlots = 9)
        assertEquals(4, small.slots.size)
        assertEquals(0, small.leftHiddenCount)
        assertEquals(0, small.rightHiddenCount)
    }
}
