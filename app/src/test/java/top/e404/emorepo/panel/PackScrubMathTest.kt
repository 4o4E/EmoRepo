package top.e404.emorepo.panel

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        for (packCount in listOf(2, 4, 40)) {
            val geometry = resolveCenteredDockGeometry(
                barWidth = 1080f,
                maxCapsuleWidthPx = 960f,
                horizontalMarginPx = 48f,
                innerTrackPaddingPx = 54f,
                packCount = packCount,
            )
            val step = computeDockBaseStep(geometry, packCount, DEFAULT_DOCK_VISIBLE_COUNT)

            for (ratio in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                val fingerX = geometry.trackStart + ratio * geometry.trackSpan
                val focusFloat = mapFingerXToFocusFloat(fingerX, geometry, packCount)
                val windowCenter = computeParallaxWindowCenter(focusFloat, packCount)
                val focusedBaseX = geometry.capsuleCenterX + (focusFloat - windowCenter) * step
                assertEquals("packCount=$packCount ratio=$ratio", fingerX, focusedBaseX, 0.05f)
            }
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
    fun `idle window always centers current pack including first and last packs`() {
        val packCount = 15
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
            packCount = packCount,
        )

        for (selectedIndex in listOf(0, 1, 7, 13, 14)) {
            val windowCenter = clampIdleWindowCenter(selectedIndex.toFloat(), packCount)
            assertEquals(selectedIndex.toFloat(), windowCenter, 0.001f)
            val idleSlots = computeParallaxDockSlots(
                packCount = packCount,
                windowCenterFloat = windowCenter,
                focusFloat = selectedIndex.toFloat(),
                scrubAmount = 0f,
                selectedIndex = selectedIndex,
                geometry = geometry,
                maxSlotSizePx = 228f,
                baseSlotSizePx = 108f,
            )
            val selectedSlot = idleSlots.first { it.packIndex == selectedIndex }
            assertEquals("selectedIndex=$selectedIndex", geometry.capsuleCenterX, selectedSlot.centerX, 0.05f)
        }
    }

    @Test
    fun `few packs compact symmetrically around centered active pack and hit-test accurately`() {
        val packCount = 3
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

        // 选中第 0 个包时，第 0 个包严格居中，其余 2 个包完整落在右侧胶囊轨道内
        val windowCenter = clampIdleWindowCenter(0f, packCount)
        assertEquals(0f, windowCenter, 0.001f)
        val idleSlots = computeParallaxDockSlots(
            packCount = packCount,
            windowCenterFloat = windowCenter,
            focusFloat = 0f,
            scrubAmount = 0f,
            selectedIndex = 0,
            geometry = geometry,
            maxSlotSizePx = 228f,
            baseSlotSizePx = 108f,
        )
        assertEquals(3, idleSlots.size)
        assertEquals(geometry.capsuleCenterX, idleSlots[0].centerX, 0.05f)
        assertEquals(geometry.trackEnd, idleSlots[2].centerX, 0.05f)

        // 轻点右侧第 3 个槽位准确命中
        val targetX = idleSlots[2].centerX
        val hit = hitTestParallaxDockSlot(targetX + 4f, idleSlots, maxHitDistancePx = 80f)
        assertNotNull(hit)
        assertEquals(2, hit)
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

    @Test
    fun `idle selected pack scales noticeably larger and lifts without disturbing wave peak`() {
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
            packCount = 12,
        )
        val idleSlots = computeParallaxDockSlots(
            packCount = 12,
            windowCenterFloat = 5f,
            focusFloat = 5f,
            scrubAmount = 0f,
            selectedIndex = 5,
            geometry = geometry,
            maxSlotSizePx = 312f,
            baseSlotSizePx = 108f,
        )
        val selected = idleSlots.first { it.packIndex == 5 }
        val neighbor = idleSlots.first { it.packIndex == 6 }
        assertEquals(1.30f, selected.scale / neighbor.scale, 0.02f)
        assertEquals(1f, selected.idleLiftFactor, 0.001f)
        assertEquals(0f, neighbor.idleLiftFactor, 0.001f)
        assertTrue(selected.zOrder > neighbor.zOrder)

        // 进入完整拖动波浪态后，平时态轻抬归零，平滑过渡到 104dp 超大波峰（scale=1f）
        val scrubbingSlots = computeParallaxDockSlots(
            packCount = 12,
            windowCenterFloat = computeParallaxWindowCenter(5f, 12),
            focusFloat = 5f,
            scrubAmount = 1f,
            selectedIndex = 5,
            geometry = geometry,
            maxSlotSizePx = 312f,
            baseSlotSizePx = 108f,
        )
        val scrubbingPeak = scrubbingSlots.first { it.packIndex == 5 }
        assertEquals(1f, scrubbingPeak.scale, 0.001f)
        assertTrue(scrubbingPeak.scale / selected.scale > 2.0f)
        assertEquals(1f, scrubbingPeak.liftFactor, 0.001f)
        assertEquals(0f, scrubbingPeak.idleLiftFactor, 0.001f)
    }

    @Test
    fun `direct icon row horizontal scroll maps 1 to 1 with edge resistance and rich inertia`() {
        // 手指左滑 2 个槽位步距（-264px）时，中心从第 3 包前进到第 5 包
        assertEquals(
            5f,
            computeDirectScrollWindowCenter(
                startWindowCenter = 3f,
                totalDeltaXPx = -264f,
                slotStepPx = 132f,
                packCount = 30,
            ),
            0.001f,
        )
        // 右滑越过开头时提供阻尼橡皮筋拉伸，而不是硬撞墙
        val overscroll = computeDirectScrollWindowCenter(
            startWindowCenter = 0f,
            totalDeltaXPx = 264f,
            slotStepPx = 132f,
            packCount = 30,
        )
        assertTrue(overscroll < 0f && overscroll >= -0.85f)

        // 低速松手就近吸附
        val snap = computeDirectScrollFlingPlan(
            currentWindowCenter = 3.6f,
            velocityXPxPerSec = -50f,
            slotStepPx = 132f,
            packCount = 30,
            minFlingVelocityPxPerSec = 150f,
        )
        assertEquals(4, snap.targetIndex)
        assertTrue(!snap.isFling)

        // 中速与高速甩动呈现明显渐进的物理惯性滑行距离与更长减速拖尾
        val gentle = computeDirectScrollFlingPlan(
            currentWindowCenter = 3f,
            velocityXPxPerSec = -900f,
            slotStepPx = 132f,
            packCount = 30,
            minFlingVelocityPxPerSec = 150f,
        )
        val brisk = computeDirectScrollFlingPlan(
            currentWindowCenter = 3f,
            velocityXPxPerSec = -2600f,
            slotStepPx = 132f,
            packCount = 30,
            minFlingVelocityPxPerSec = 150f,
        )
        assertTrue(gentle.isFling && brisk.isFling)
        assertTrue(gentle.targetIndex in 5..8)
        assertTrue(brisk.targetIndex > gentle.targetIndex + 8)
        assertTrue(brisk.durationMs > gentle.durationMs)
        assertEquals(
            29,
            computeDirectScrollFlingPlan(
                currentWindowCenter = 25f,
                velocityXPxPerSec = -9000f,
                slotStepPx = 132f,
                packCount = 30,
                minFlingVelocityPxPerSec = 150f,
            ).targetIndex,
        )
    }

    @Test
    fun `dock progress bar hides for single pack and aligns thumb to finger across all packs`() {
        val geometry = resolveCenteredDockGeometry(
            barWidth = 1080f,
            maxCapsuleWidthPx = 960f,
            horizontalMarginPx = 48f,
            innerTrackPaddingPx = 54f,
            packCount = 25,
        )
        assertNull(computeDockProgressBarSpec(packCount = 0, progressIndexFloat = 0f, scrubAmount = 0f, geometry = geometry))
        assertNull(computeDockProgressBarSpec(packCount = 1, progressIndexFloat = 0f, scrubAmount = 0f, geometry = geometry))

        val start = computeDockProgressBarSpec(packCount = 25, progressIndexFloat = 0f, scrubAmount = 0f, geometry = geometry)
        val middle = computeDockProgressBarSpec(packCount = 25, progressIndexFloat = 12f, scrubAmount = 1f, geometry = geometry)
        val end = computeDockProgressBarSpec(packCount = 25, progressIndexFloat = 24f, scrubAmount = 1f, geometry = geometry)
        assertNotNull(start)
        assertNotNull(middle)
        assertNotNull(end)
        assertEquals(0f, start!!.progress, 0.001f)
        assertEquals(geometry.trackStart, start.thumbCenterX, 0.01f)
        assertEquals(0.5f, middle!!.progress, 0.001f)
        assertEquals(geometry.capsuleCenterX, middle.thumbCenterX, 0.01f)
        assertEquals(1f, middle.activeWeight, 0.001f)
        assertEquals(1f, end!!.progress, 0.001f)
        assertEquals(geometry.trackEnd, end.thumbCenterX, 0.01f)
    }

    @Test
    fun `vertical scroll indicator hides when content fits and tracks scroll range within bounds`() {
        assertNull(
            computeVerticalScrollIndicatorSpec(
                scrollOffset = 0,
                scrollExtent = 1000,
                scrollRange = 1000,
                trackTopPx = 12f,
                trackBottomPx = 900f,
                minThumbHeightPx = 60f,
            ),
        )

        val top = computeVerticalScrollIndicatorSpec(
            scrollOffset = 0,
            scrollExtent = 1000,
            scrollRange = 5000,
            trackTopPx = 20f,
            trackBottomPx = 820f,
            minThumbHeightPx = 60f,
        )
        val middle = computeVerticalScrollIndicatorSpec(
            scrollOffset = 2000,
            scrollExtent = 1000,
            scrollRange = 5000,
            trackTopPx = 20f,
            trackBottomPx = 820f,
            minThumbHeightPx = 60f,
        )
        val bottom = computeVerticalScrollIndicatorSpec(
            scrollOffset = 4000,
            scrollExtent = 1000,
            scrollRange = 5000,
            trackTopPx = 20f,
            trackBottomPx = 820f,
            minThumbHeightPx = 60f,
        )
        assertNotNull(top)
        assertNotNull(middle)
        assertNotNull(bottom)
        // 800 * (1000 / 5000) = 160
        assertEquals(160f, top!!.thumbHeightPx, 0.01f)
        assertEquals(20f, top.thumbTopPx, 0.01f)
        assertEquals(0.5f, middle!!.progress, 0.001f)
        assertEquals(20f + (800f - 160f) * 0.5f, middle.thumbTopPx, 0.01f)
        assertEquals(820f, bottom!!.thumbTopPx + bottom.thumbHeightPx, 0.01f)

        // 超长列表时滑块高度受最小长度保护，仍严格不越界
        val hugeList = computeVerticalScrollIndicatorSpec(
            scrollOffset = 99000,
            scrollExtent = 1000,
            scrollRange = 100000,
            trackTopPx = 20f,
            trackBottomPx = 820f,
            minThumbHeightPx = 84f,
        )
        assertNotNull(hugeList)
        assertEquals(84f, hugeList!!.thumbHeightPx, 0.01f)
        assertEquals(820f, hugeList.thumbTopPx + hugeList.thumbHeightPx, 0.01f)
    }

    @Test
    fun `vertical drag maps thumb center to progress and exact grid adapter positions`() {
        val sections = listOf(
            PanelScrollSection(headerAdapterPosition = 0, itemCount = 10), // 1 header(50) + 3 rows(3*100) = 350
            PanelScrollSection(headerAdapterPosition = 11, itemCount = 6), // 1 header(50) + 2 rows(2*100) = 250
            PanelScrollSection(headerAdapterPosition = 18, itemCount = 12), // 1 header(50) + 3 rows(3*100) = 350
        )
        val footerAdapterPos = 31
        val metrics = computePanelScrollMetrics(
            sections = sections,
            columns = 4,
            headerHeightPx = 50,
            rowHeightPx = 100,
            footerHeightPx = 150,
            viewportHeightPx = 400,
        )
        assertEquals(1100, metrics.totalHeightPx)
        assertEquals(700, metrics.maxScrollOffsetPx)

        // 拖动坐标映射：轨道 [20, 820]，滑块高 100 -> 中心 [70, 770] 线性对应 [0, 1]
        assertEquals(0f, mapVerticalDragCenterYToProgress(70f, 20f, 820f, 100f), 0.001f)
        assertEquals(0.5f, mapVerticalDragCenterYToProgress(420f, 20f, 820f, 100f), 0.001f)
        assertEquals(1f, mapVerticalDragCenterYToProgress(770f, 20f, 820f, 100f), 0.001f)

        // 进度 0.5 -> targetY = 350 -> 正好落到第 2 个分组的标题位置 11（offset 0）
        val midPos = resolvePanelScrollPositionForProgress(
            sections = sections,
            columns = 4,
            headerHeightPx = 50,
            rowHeightPx = 100,
            footerAdapterPosition = footerAdapterPos,
            maxScrollOffsetPx = metrics.maxScrollOffsetPx,
            progress = 0.5f,
        )
        assertNotNull(midPos)
        assertEquals(11, midPos!!.adapterPosition)
        assertEquals(0, midPos.offsetPx)

        // 反向解析：当前顶部看到第 2 个分组的第 2 行首个表情（pos = 16，顶部偏移 -25px）-> offset = 350 + 50 + 100 + 25 = 525
        val resolvedOffset = resolvePanelScrollOffsetPx(
            sections = sections,
            columns = 4,
            headerHeightPx = 50,
            rowHeightPx = 100,
            footerAdapterPosition = footerAdapterPos,
            firstVisiblePosition = 16,
            firstVisibleTopPx = -25,
            maxScrollOffsetPx = metrics.maxScrollOffsetPx,
        )
        assertEquals(525, resolvedOffset)

        // 往返一致性：将 resolvedOffset 对应进度再映射回目标位置，精确回到 pos=16 offset=-25
        val roundTrip = resolvePanelScrollPositionForProgress(
            sections = sections,
            columns = 4,
            headerHeightPx = 50,
            rowHeightPx = 100,
            footerAdapterPosition = footerAdapterPos,
            maxScrollOffsetPx = metrics.maxScrollOffsetPx,
            progress = resolvedOffset.toFloat() / metrics.maxScrollOffsetPx.toFloat(),
        )
        assertNotNull(roundTrip)
        assertEquals(16, roundTrip!!.adapterPosition)
        assertEquals(-25, roundTrip.offsetPx)
    }
}
