package top.e404.emorepo.overlay

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.diagnostics.ProcessExitDiagnostics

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
        val tabletLayout = WeChatVisualDetector.estimateGalleryQuickLayout(
            win = tabletRightPane,
            density = 2.125f,
            statusBarTopPx = 60,
            navigationBarBottomPx = 68,
        )
        assertEquals(448, tabletLayout.cellSize)
        assertEquals(170, tabletLayout.gridTop)
        assertTrue(tabletLayout.checkboxX > 768f && tabletLayout.checkboxX < 768f + 448f)
        assertTrue(tabletLayout.checkboxY > tabletLayout.gridTop && tabletLayout.checkboxY < tabletLayout.gridTop + 448f)
        assertTrue(tabletLayout.sendButtonCenter.first in 2350f..2500f)
        assertTrue(tabletLayout.sendButtonCenter.second in 1420f..1500f)

        val punchHolePhone = IntBox(left = 0, top = 0, right = 1080, bottom = 2400)
        val phoneLayout = WeChatVisualDetector.estimateGalleryQuickLayout(
            win = punchHolePhone,
            density = 3f,
            statusBarTopPx = 132,
            navigationBarBottomPx = 144,
        )
        assertEquals(270, phoneLayout.cellSize)
        assertEquals(288, phoneLayout.gridTop)
        assertEquals(237.6f, phoneLayout.checkboxX, 0.5f)
        assertEquals(320.4f, phoneLayout.checkboxY, 0.5f)
        assertEquals(906f, phoneLayout.sendButtonCenter.first, 1f)
        assertEquals(2172f, phoneLayout.sendButtonCenter.second, 1f)
    }

    @Test
    fun `detects real gallery gridTop on fallback screenshot and ignores system overlay windows`() {
        val canvas = SyntheticCanvas(width = 1080, height = 2400, background = rgb(28, 28, 28))
        // 标题栏左侧关闭按钮与居中标题胶囊不应误触发网格顶边
        canvas.fillRect(36, 170, 110, 240, rgb(220, 220, 220))
        canvas.fillRect(380, 160, 700, 255, rgb(64, 64, 64))
        // 打孔屏状态栏 132px + 微信标题栏至 310px，第一行 4 列图片从 y=310 开始（即使第 1 张较暗也能被同排右侧缩略图检出）
        canvas.fillRect(270, 310, 1080, 580, rgb(210, 60, 60))

        val detectedTop = WeChatVisualDetector.detectGalleryGridTop(
            source = canvas,
            win = IntBox(0, 0, 1080, 2400),
            density = 3f,
            statusBarTopPx = 132,
        )
        assertEquals(310, detectedTop)

        val qqWindow = WindowCandidate(
            windowId = 10,
            packageName = "com.tencent.mobileqq",
            isApplicationWindow = true,
            active = true,
            focused = true,
            left = 0,
            top = 0,
            right = 1080,
            bottom = 2400,
        )
        val dragSystemOverlay = WindowCandidate(
            windowId = 99,
            packageName = "android",
            isApplicationWindow = false,
            active = true,
            focused = false,
            left = 0,
            top = 0,
            right = 1080,
            bottom = 2400,
        )
        assertEquals(
            "com.tencent.mobileqq",
            TargetWindowLocator.selectTopApplicationPackage(listOf(dragSystemOverlay, qqWindow)),
        )
    }

    @Test
    fun `finds green send button in gallery fallback scan`() {
        val canvas = SyntheticCanvas(width = 1200, height = 1600, background = rgb(28, 28, 28))
        canvas.fillRect(1020, 1460, 1170, 1540, rgb(7, 193, 96))

        val green = WeChatVisualDetector.findGreenSendButton(
            source = canvas,
            win = IntBox(0, 0, 1200, 1600),
            density = 2f,
            navigationBarBottomPx = 64,
        )
        assertNotNull(green)
        assertEquals(1095f, green!!.centerX, 4f)
        assertEquals(1500f, green.centerY, 4f)
    }

    @Test
    fun `estimates LocalMediaPickerUI bottom sheet layout inside measured CPH2653 bounds`() {
        assertTrue(WeChatVisualDetector.isBottomSheetPickerClass("com.tencent.mm.plugin.picker.LocalMediaPickerUI"))
        assertTrue(!WeChatVisualDetector.isBottomSheetPickerClass("com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI"))
        assertTrue(!WeChatVisualDetector.isBottomSheetPickerClass(""))

        val win = IntBox(left = 0, top = 0, right = 1080, bottom = 2376)
        val layout = WeChatVisualDetector.estimateGalleryQuickLayout(
            win = win,
            density = 3f,
            statusBarTopPx = 120,
            navigationBarBottomPx = 48,
            isBottomSheetPicker = true,
        )
        assertEquals(270, layout.cellSize)
        assertEquals(768, layout.gridTop)
        // 实测 CPH2653 picker2.png 第一格勾选圆圈位于 x=[185..243], y=[797..855]
        assertTrue(layout.checkboxX in 185f..243f)
        assertTrue(layout.checkboxY in 797f..855f)
        // 实测 CPH2653 picker2.png 绿色「发送(1)」按钮位于 x=[836..1036], y=[2209..2294]
        assertTrue(layout.sendButtonCenter.first in 836f..1036f)
        assertTrue(layout.sendButtonCenter.second in 2209f..2294f)
    }

    @Test
    fun `detects bottom sheet gridTop across dark and light themes with dimmed chat scrim`() {
        val win = IntBox(0, 0, 1080, 2376)

        fun assertSheetTheme(scrimBg: Int, bubbleColor: Int, headerBg: Int, iconColor: Int, gridDivider: Int) {
            val canvas = SyntheticCanvas(width = 1080, height = 2376, background = scrimBg)
            // 顶部 25% 半透明聊天遮罩上的聊天气泡
            canvas.fillRect(140, 260, 620, 420, bubbleColor)
            canvas.fillRect(460, 460, 940, 560, bubbleColor)
            // 75% 高度底部弹层标题栏（y=594..766）及其中间图标行（y=656..705）
            canvas.fillRect(0, 594, 1080, 767, headerBg)
            canvas.fillRect(60, 660, 980, 704, iconColor)
            // 网格顶边与首行缩略图
            canvas.fillRect(0, 767, 1080, 772, gridDivider)
            canvas.fillRect(0, 772, 270, 1042, rgb(20, 80, 160))
            canvas.fillRect(270, 772, 540, 1042, rgb(210, 90, 40))
            canvas.fillRect(540, 772, 810, 1042, rgb(40, 150, 90))
            canvas.fillRect(810, 772, 1080, 1042, rgb(180, 60, 140))

            val detected = WeChatVisualDetector.detectGalleryGridTop(
                source = canvas,
                win = win,
                density = 3f,
                statusBarTopPx = 120,
                isBottomSheetPicker = true,
            )
            assertNotNull(detected)
            assertTrue("expected gridTop near 768..774, got $detected", detected!! in 766..776)
        }

        // 深色模式（匹配 picker1.png / picker2.png 实测色值）
        assertSheetTheme(
            scrimBg = rgb(56, 94, 96),
            bubbleColor = rgb(36, 56, 58),
            headerBg = rgb(44, 44, 44),
            iconColor = rgb(210, 210, 210),
            gridDivider = rgb(25, 25, 25),
        )
        // 浅色模式
        assertSheetTheme(
            scrimBg = rgb(140, 140, 140),
            bubbleColor = rgb(175, 175, 175),
            headerBg = rgb(247, 247, 247),
            iconColor = rgb(30, 30, 30),
            gridDivider = rgb(235, 235, 235),
        )
    }

    @Test
    fun `distinguishes running malfunctioning and disabled accessibility service states`() {
        assertEquals(
            AccessibilityServiceState.RUNNING,
            resolveAccessibilityServiceState(serviceRunning = true, enabledInSettings = true),
        )
        assertEquals(
            AccessibilityServiceState.RUNNING,
            resolveAccessibilityServiceState(serviceRunning = true, enabledInSettings = false),
        )
        assertEquals(
            AccessibilityServiceState.MALFUNCTIONING,
            resolveAccessibilityServiceState(serviceRunning = false, enabledInSettings = true),
        )
        assertEquals(
            AccessibilityServiceState.DISABLED,
            resolveAccessibilityServiceState(serviceRunning = false, enabledInSettings = false),
        )
    }

    @Test
    fun `skips unrelated app window inspection only when no target chat or overlay is active`() {
        assertTrue(
            shouldSkipNonTargetWindowInspection(
                eventPackage = "com.android.settings",
                currentForegroundPackage = "com.android.launcher",
                floatingBallShowing = false,
                panelOpen = false,
                sendingInProgress = false,
            ),
        )
        assertFalse(
            shouldSkipNonTargetWindowInspection(
                eventPackage = QQ_PACKAGE_NAME,
                currentForegroundPackage = "com.android.launcher",
                floatingBallShowing = false,
                panelOpen = false,
                sendingInProgress = false,
            ),
        )
        assertFalse(
            shouldSkipNonTargetWindowInspection(
                eventPackage = "com.android.launcher",
                currentForegroundPackage = WECHAT_PACKAGE_NAME,
                floatingBallShowing = false,
                panelOpen = false,
                sendingInProgress = false,
            ),
        )
        assertFalse(
            shouldSkipNonTargetWindowInspection(
                eventPackage = "com.android.settings",
                currentForegroundPackage = "com.android.launcher",
                floatingBallShowing = true,
                panelOpen = false,
                sendingInProgress = false,
            ),
        )
    }

    @Test
    fun `classifies system process exit reasons for background kill and crash diagnostics`() {
        assertEquals("FREEZER", ProcessExitDiagnostics.processExitReasonName(ApplicationExitInfo.REASON_FREEZER))
        assertEquals("ANR", ProcessExitDiagnostics.processExitReasonName(ApplicationExitInfo.REASON_ANR))
        assertEquals("LOW_MEMORY", ProcessExitDiagnostics.processExitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertTrue(ProcessExitDiagnostics.isAbnormalProcessExitReason(ApplicationExitInfo.REASON_FREEZER))
        assertTrue(ProcessExitDiagnostics.isAbnormalProcessExitReason(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertTrue(ProcessExitDiagnostics.isAbnormalProcessExitReason(ApplicationExitInfo.REASON_ANR))
        assertFalse(ProcessExitDiagnostics.isAbnormalProcessExitReason(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertFalse(ProcessExitDiagnostics.isAbnormalProcessExitReason(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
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
