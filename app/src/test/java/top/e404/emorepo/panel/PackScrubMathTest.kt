package top.e404.emorepo.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackScrubMathTest {
    @Test
    fun `resolveSingleHandScrubTrack uses compact single-hand span and retains previous track`() {
        val track = resolveSingleHandScrubTrack(
            downX = 820f,
            barWidth = 1000f,
            edgeMarginPx = 40f,
            maxSpanPx = 560f,
            packCount = 30,
            initialPackIndex = 15,
            previousTrack = null,
        )
        // 不会拉满整屏宽度，受限于 60% 屏宽与 maxSpanPx
        assertEquals(560f, track.span, 0.01f)
        assertTrue(track.startX >= 40f)
        assertTrue(track.endX <= 960f)

        // 松手后再次按下应沿用原区间，避免位置错位
        val reused = resolveSingleHandScrubTrack(
            downX = 200f,
            barWidth = 1000f,
            edgeMarginPx = 40f,
            maxSpanPx = 560f,
            packCount = 30,
            initialPackIndex = 2,
            previousTrack = track,
        )
        assertEquals(track, reused)
    }

    @Test
    fun `mapScrubXToPackIndex maps compact track proportionally from left to right`() {
        val track = ScrubTrack(startX = 200f, endX = 700f)
        assertEquals(0, mapScrubXToPackIndex(localX = 50f, track = track, packCount = 11))
        assertEquals(0, mapScrubXToPackIndex(localX = 200f, track = track, packCount = 11))
        assertEquals(5, mapScrubXToPackIndex(localX = 450f, track = track, packCount = 11))
        assertEquals(10, mapScrubXToPackIndex(localX = 700f, track = track, packCount = 11))
        assertEquals(10, mapScrubXToPackIndex(localX = 950f, track = track, packCount = 11))
        assertEquals(0, mapScrubXToPackIndex(localX = 600f, track = track, packCount = 1))
    }

    @Test
    fun `computeFloatingFisheyeSlots centers selected largest with fading neighbors`() {
        val slots = computeFloatingFisheyeSlots(packCount = 30, selectedIndex = 15, halfRadius = 3)
        assertEquals(7, slots.size)
        assertEquals(12, slots.first().packIndex)
        assertEquals(18, slots.last().packIndex)

        val center = slots.first { it.offsetFromSelected == 0 }
        val left = slots.first { it.offsetFromSelected == -1 }
        val right = slots.first { it.offsetFromSelected == 1 }
        val far = slots.first { it.offsetFromSelected == 3 }

        assertEquals(1.0f, center.scale, 0.001f)
        assertTrue(center.scale > left.scale)
        assertEquals(left.scale, right.scale, 0.001f)
        assertTrue(left.scale > far.scale)
        assertTrue(center.liftFactor > left.liftFactor)
        assertTrue(left.alpha > far.alpha)
    }

    @Test
    fun `computeFloatingFisheyeSlots handles edges without out-of-bounds indices`() {
        val atLeft = computeFloatingFisheyeSlots(packCount = 20, selectedIndex = 0, halfRadius = 3)
        assertEquals(listOf(0, 1, 2, 3), atLeft.map { it.packIndex })

        val atRight = computeFloatingFisheyeSlots(packCount = 20, selectedIndex = 19, halfRadius = 3)
        assertEquals(listOf(16, 17, 18, 19), atRight.map { it.packIndex })
    }
}
