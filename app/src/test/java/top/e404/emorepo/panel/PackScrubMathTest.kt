package top.e404.emorepo.panel

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PackScrubMathTest {

    @Test
    fun `centered dock geometry stays symmetric without handedness bias`() {
        val phone = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
        )
        assertEquals(540f, phone.capsuleCenterX, 0.01f)
        assertEquals(phone.capsuleLeft, 1080f - phone.capsuleRight, 0.01f)
        assertEquals(1080f * 0.80f, phone.capsuleWidth, 0.01f)

        val tablet = resolveCenteredDockGeometry(
            barWidth = 2560f,
            maxCapsuleWidthPx = 1080f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
        )
        assertEquals(1280f, tablet.capsuleCenterX, 0.01f)
        assertEquals(1080f, tablet.capsuleWidth, 0.01f)
    }

    @Test
    fun `parallax identity keeps focused pack aligned to finger while capsule stays centered`() {
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
        )
        val packCount = 40
        val step = computeDockBaseStep(geometry, packCount, DEFAULT_DOCK_VISIBLE_COUNT)

        for (ratio in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val fingerX = geometry.trackStart + ratio * geometry.trackSpan
            val focusFloat = mapFingerXToFocusFloat(fingerX, geometry, packCount)
            val windowCenter = computeParallaxWindowCenter(focusFloat, packCount)
            val focusedBaseX = geometry.capsuleCenterX + (focusFloat - windowCenter) * step
            assertEquals("ratio=$ratio", fingerX, focusedBaseX, 0.05f)
        }
    }

    @Test
    fun `continuous wave scales smoothly as finger moves between neighboring packs`() {
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
        )
        val packCount = 30
        val slotsAt10 = computeParallaxDockSlots(
            packCount = packCount,
            windowCenterFloat = computeParallaxWindowCenter(10f, packCount),
            focusFloat = 10f,
            scrubAmount = 1f,
            selectedIndex = 10,
            geometry = geometry,
            maxSlotSizePx = 228f,
            baseSlotSizePx = 114f,
        )
        val slotsAt10Half = computeParallaxDockSlots(
            packCount = packCount,
            windowCenterFloat = computeParallaxWindowCenter(10.5f, packCount),
            focusFloat = 10.5f,
            scrubAmount = 1f,
            selectedIndex = 11,
            geometry = geometry,
            maxSlotSizePx = 228f,
            baseSlotSizePx = 114f,
        )

        val peak10 = slotsAt10.first { it.packIndex == 10 }
        val neighbor11 = slotsAt10.first { it.packIndex == 11 }
        val far12 = slotsAt10.first { it.packIndex == 12 }
        assertEquals(1f, peak10.scale, 0.001f)
        assertEquals(1f, peak10.liftFactor, 0.001f)
        assertTrue(peak10.scale > neighbor11.scale)
        assertTrue(neighbor11.scale > far12.scale)

        // 手指位于 10 与 11 正中间时，两者尺寸与抬升连续对称且介于基线与峰值之间
        val mid10 = slotsAt10Half.first { it.packIndex == 10 }
        val mid11 = slotsAt10Half.first { it.packIndex == 11 }
        assertEquals(mid10.scale, mid11.scale, 0.001f)
        assertTrue(mid10.scale > 0.5f && mid10.scale < 1f)
        assertTrue(mid10.liftFactor > 0.5f && mid10.liftFactor < 1f)
    }

    @Test
    fun `few packs compact capsule centered without scrolling and hit-test accurately`() {
        val packCount = 4
        val fullGeometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
            packCount = 20,
        )
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
            packCount = packCount,
        )
        assertEquals(540f, geometry.capsuleCenterX, 0.01f)
        assertTrue(geometry.capsuleWidth < fullGeometry.capsuleWidth)

        val windowCenter = computeParallaxWindowCenter(2f, packCount)
        assertEquals(1.5f, windowCenter, 0.001f)

        val idleSlots = computeParallaxDockSlots(
            packCount = packCount,
            windowCenterFloat = windowCenter,
            focusFloat = 1f,
            scrubAmount = 0f,
            selectedIndex = 1,
            geometry = geometry,
            maxSlotSizePx = 228f,
            baseSlotSizePx = 114f,
        )
        assertEquals(4, idleSlots.size)
        // 首尾槽位对称居中
        assertEquals(
            geometry.capsuleCenterX - idleSlots.first().centerX,
            idleSlots.last().centerX - geometry.capsuleCenterX,
            0.05f,
        )
        // 轻点第 3 个槽位准确命中
        val targetX = idleSlots[2].centerX
        val hit = hitTestParallaxDockSlot(targetX + 4f, idleSlots, maxHitDistancePx = 80f)
        assertNotNull(hit)
        assertEquals(2, hit)
        // 拖动落点正对第 3 个槽位中心时，focusFloat 精确等于 2f
        val focus = mapFingerXToFocusFloat(targetX, geometry, packCount)
        assertTrue(abs(focus - 2f) < 0.05f)
    }

    @Test
    fun `custom scrub width ratio scales centered capsule and adapts visible slot count`() {
        val narrow = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 1080f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 84f,
            widthRatio = 0.50f,
        )
        val wide = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 1080f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 84f,
            widthRatio = 1.0f,
        )
        assertEquals(540f, narrow.capsuleWidth, 0.01f)
        assertEquals(984f, wide.capsuleWidth, 0.01f)
        assertEquals(540f, narrow.capsuleCenterX, 0.01f)
        assertEquals(540f, wide.capsuleCenterX, 0.01f)

        val narrowCount = resolveDockVisibleCount(
            barWidth = 1080f,
            widthRatio = 0.50f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 84f,
            preferredSlotSpacingPx = 132f,
        )
        val wideCount = resolveDockVisibleCount(
            barWidth = 1080f,
            widthRatio = 1.0f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 84f,
            preferredSlotSpacingPx = 132f,
        )
        assertTrue(narrowCount in MIN_DOCK_VISIBLE_COUNT..MAX_DOCK_VISIBLE_COUNT)
        assertTrue(wideCount > narrowCount)
    }
}
