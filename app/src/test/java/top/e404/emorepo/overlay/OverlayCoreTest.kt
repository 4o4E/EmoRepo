package top.e404.emorepo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME

class OverlayCoreTest {
    @Test
    fun `selects rightmost chat window in tablet dual-pane layout`() {
        val leftList = WindowCandidate(
            windowId = 12,
            packageName = WECHAT_PACKAGE_NAME,
            isApplicationWindow = true,
            active = false,
            focused = false,
            left = 0,
            top = 0,
            right = 768,
            bottom = 1600,
        )
        val rightChat = WindowCandidate(
            windowId = 32,
            packageName = WECHAT_PACKAGE_NAME,
            isApplicationWindow = true,
            active = true,
            focused = true,
            left = 768,
            top = 0,
            right = 2560,
            bottom = 1600,
        )
        val selected = TargetWindowLocator.selectChatWindow(listOf(leftList, rightChat), WECHAT_PACKAGE_NAME)
        assertEquals(rightChat, selected)
        val (dropX, dropY) = TargetWindowLocator.computeDropPoint(selected!!)
        assertTrue(dropX > 768f && dropX < 2560f)
        assertTrue(dropY > 0f && dropY < 800f)
    }

    @Test
    fun `detects green send button when WeChat input box has draft text`() {
        val canvas = SyntheticCanvas(width = 1000, height = 1600, background = rgb(24, 24, 24))
        // 在右下角绘制微信绿 (#07C160) 发送按钮
        canvas.fillRect(850, 1440, 980, 1520, rgb(7, 193, 96))

        val result = WeChatVisualDetector.analyzeBottomRightAction(
            source = canvas,
            win = IntBox(0, 0, 1000, 1600),
            density = 2f,
        )
        assertTrue(result is BottomActionDetection.InputNotEmpty)
    }

    @Test
    fun `detects plus button when WeChat input box is empty`() {
        val canvas = SyntheticCanvas(width = 1000, height = 1600, background = rgb(24, 24, 24))
        // 在右下角绘制 30dp x 30dp（60px x 60px）浅色加号图标
        canvas.fillRect(920, 1450, 980, 1510, rgb(220, 220, 220))

        val result = WeChatVisualDetector.analyzeBottomRightAction(
            source = canvas,
            win = IntBox(0, 0, 1000, 1600),
            density = 2f,
        )
        assertTrue(result is BottomActionDetection.PlusButton)
        val plus = result as BottomActionDetection.PlusButton
        assertEquals(950f, plus.centerX, 4f)
        assertEquals(1480f, plus.centerY, 4f)
    }

    @Test
    fun `skips full-width input bar and finds square album card in plus panel`() {
        val canvas = SyntheticCanvas(width = 1200, height = 1600, background = rgb(24, 24, 24))
        // 面板上方有一条全宽输入框（>92dp 宽），应当被跳过
        canvas.fillRect(20, 1100, 1100, 1160, rgb(55, 55, 55))
        // 第 1 列（0..300px）内有一个 60dp x 60dp（120px x 120px）的相册图标卡
        canvas.fillRect(90, 1240, 210, 1360, rgb(50, 50, 54))

        val card = WeChatVisualDetector.findAlbumCard(
            source = canvas,
            win = IntBox(0, 0, 1200, 1600),
            density = 2f,
        )
        assertNotNull(card)
        assertEquals(150f, card!!.centerX, 4f)
        assertEquals(1300f, card.centerY, 4f)
    }

    @Test
    fun `estimates first gallery checkbox and bottom-right send button for phone and tablet panes`() {
        val tabletRightPane = IntBox(left = 768, top = 0, right = 2560, bottom = 1600)
        val tabletLayout = WeChatVisualDetector.estimateGalleryQuickLayout(tabletRightPane, density = 2.125f)
        assertEquals(448, tabletLayout.cellSize)
        assertTrue(tabletLayout.checkboxX > 768f && tabletLayout.checkboxX < 768f + 448f)
        assertTrue(tabletLayout.checkboxY > tabletLayout.gridTop && tabletLayout.checkboxY < tabletLayout.gridTop + 448f)
        assertTrue(tabletLayout.sendButtonCenter.first in 2350f..2500f)
        assertTrue(tabletLayout.sendButtonCenter.second in 1420f..1540f)

        val phoneFull = IntBox(left = 0, top = 0, right = 1080, bottom = 2400)
        val phoneLayout = WeChatVisualDetector.estimateGalleryQuickLayout(phoneFull, density = 3f)
        assertEquals(270, phoneLayout.cellSize)
        assertEquals(234, phoneLayout.gridTop)
        assertEquals(237.6f, phoneLayout.checkboxX, 0.5f)
        assertEquals(266.4f, phoneLayout.checkboxY, 0.5f)
        assertEquals(906f, phoneLayout.sendButtonCenter.first, 1f)
        assertEquals(2214f, phoneLayout.sendButtonCenter.second, 1f)
    }

    @Test
    fun `finds green send button in gallery fallback scan`() {
        val canvas = SyntheticCanvas(width = 1200, height = 1600, background = rgb(28, 28, 28))
        canvas.fillRect(1020, 1460, 1170, 1540, rgb(7, 193, 96))

        val green = WeChatVisualDetector.findGreenSendButton(
            source = canvas,
            win = IntBox(0, 0, 1200, 1600),
            density = 2f,
        )
        assertNotNull(green)
        assertEquals(1095f, green!!.centerX, 4f)
        assertEquals(1500f, green.centerY, 4f)
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private class SyntheticCanvas(
        override val width: Int,
        override val height: Int,
        background: Int,
    ) : PixelSource {
        private val pixels = IntArray(width * height) { background }

        fun fillRect(left: Int, top: Int, right: Int, bottom: Int, color: Int) {
            for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(height)) {
                val row = y * width
                for (x in left.coerceAtLeast(0) until right.coerceAtMost(width)) {
                    pixels[row + x] = color
                }
            }
        }

        override fun pixelAt(x: Int, y: Int): Int = pixels[y * width + x]
    }
}
