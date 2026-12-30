package top.e404.emorepo.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME

class ChatScreenDetectorTest {

    @Test
    fun `detects QQ chat screen on tablet split-screen and phone`() {
        val nodes = listOf(
            node("android.widget.EditText", top = 1337, bottom = 1426, left = 802, right = 2347, editable = true),
            node("android.widget.Button", text = "发送", top = 1337, bottom = 1426, left = 2373, right = 2526),
            node("android.widget.ImageView", desc = "语音", top = 1447, bottom = 1507, left = 768, right = 1066),
            node("android.widget.ImageView", desc = "表情", top = 1447, bottom = 1507, left = 1962, right = 2261),
            node("android.widget.ImageView", desc = "更多功能", top = 1447, bottom = 1507, left = 2261, right = 2560),
        )
        assertTrue(ChatScreenDetector.matchesChatBottomBar(QQ_PACKAGE_NAME, 0, 1600, nodes))
    }

    @Test
    fun `detects WeChat chat screen in text, voice-hold, and keyboard-open states`() {
        val textMode = listOf(
            node("android.widget.ImageButton", desc = "切换到按住说话", top = 2100, bottom = 2220),
            node("android.widget.EditText", top = 2100, bottom = 2220, editable = true),
            node("android.widget.ImageButton", desc = "表情", top = 2100, bottom = 2220),
            node("android.widget.ImageButton", desc = "更多功能按钮，已折叠", top = 2100, bottom = 2220),
        )
        assertTrue(ChatScreenDetector.matchesChatBottomBar(WECHAT_PACKAGE_NAME, 0, 2376, textMode))

        val voiceMode = listOf(
            node("android.widget.ImageButton", desc = "切换到键盘", top = 2100, bottom = 2220),
            node("android.widget.Button", text = "按住 说话", top = 2100, bottom = 2220),
            node("android.widget.ImageButton", desc = "表情", top = 2100, bottom = 2220),
            node("android.widget.ImageButton", desc = "更多功能按钮，已折叠", top = 2100, bottom = 2220),
        )
        assertTrue(ChatScreenDetector.matchesChatBottomBar(WECHAT_PACKAGE_NAME, 0, 2376, voiceMode))

        // 软键盘弹起时输入区位于屏幕中部偏下（约 48% 高度）
        val keyboardOpen = listOf(
            node("android.widget.EditText", top = 1120, bottom = 1230, editable = true),
            node("android.widget.ImageButton", desc = "表情", top = 1120, bottom = 1230),
            node("android.widget.Button", text = "发送", top = 1120, bottom = 1230),
        )
        assertTrue(ChatScreenDetector.matchesChatBottomBar(WECHAT_PACKAGE_NAME, 0, 2376, keyboardOpen))
    }

    @Test
    fun `rejects conversation list, top search bar, and moments comment box`() {
        // 首页会话列表（无输入框）
        val homeList = listOf(
            node("android.widget.TextView", text = "微信", top = 100, bottom = 180),
            node("android.widget.TextView", text = "通讯录", top = 2200, bottom = 2320),
            node("android.widget.TextView", text = "发现", top = 2200, bottom = 2320),
        )
        assertFalse(ChatScreenDetector.matchesChatBottomBar(WECHAT_PACKAGE_NAME, 0, 2376, homeList))

        // 顶部搜索栏（输入框位于顶部 < 25%）
        val topSearch = listOf(
            node("android.widget.EditText", top = 120, bottom = 220, editable = true),
            node("android.widget.TextView", text = "搜索", top = 120, bottom = 220),
        )
        assertFalse(ChatScreenDetector.matchesChatBottomBar(QQ_PACKAGE_NAME, 0, 2376, topSearch))
        assertFalse(ChatScreenDetector.matchesChatBottomBar(WECHAT_PACKAGE_NAME, 0, 2376, topSearch))

        // 非聊天独立页面排除
        assertTrue(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mm.ui.EmptyActivity"))
        assertTrue(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI"))
        assertTrue(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mm.pluginsdk.permission.PermissionActivity"))
        assertTrue(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mm.plugin.sns.ui.SnsTimeLineUI"))
        assertFalse(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mm.ui.LauncherUI"))
        assertFalse(ChatScreenDetector.isKnownNonChatActivity("com.tencent.mobileqq.activity.SplashActivity"))
    }

    @Test
    fun `handles WeChat Scheme A fallback when node tree is blocked`() {
        val tabletRightPane = WindowCandidate(
            windowId = 1011,
            packageName = WECHAT_PACKAGE_NAME,
            isApplicationWindow = true,
            active = true,
            focused = true,
            left = 768,
            top = 0,
            right = 2560,
            bottom = 1600,
        )
        val phoneFullWindow = WindowCandidate(
            windowId = 100,
            packageName = WECHAT_PACKAGE_NAME,
            isApplicationWindow = true,
            active = true,
            focused = true,
            left = 0,
            top = 0,
            right = 1080,
            bottom = 2376,
        )

        // 平板双栏：右栏为 ChattingUI 显示，哪怕焦点切到左侧 LauncherUI 也保持显示
        assertTrue(
            ChatScreenDetector.resolveWeChatNoNodeFallback(
                chatWindow = tabletRightPane,
                wechatWindowCount = 2,
                chatWindowClassName = "com.tencent.mm.ui.chatting.ChattingUI",
                focusedWindowClassName = "com.tencent.mm.ui.LauncherUI",
                lastPackageClassName = "com.tencent.mm.ui.LauncherUI",
                displayWidthPx = 2560,
            ),
        )
        // 平板双栏：右栏为 EmptyActivity 或权限弹窗时隐藏
        assertFalse(
            ChatScreenDetector.resolveWeChatNoNodeFallback(
                chatWindow = tabletRightPane,
                wechatWindowCount = 2,
                chatWindowClassName = "com.tencent.mm.ui.EmptyActivity",
                focusedWindowClassName = "com.tencent.mm.ui.EmptyActivity",
                lastPackageClassName = "com.tencent.mm.ui.EmptyActivity",
                displayWidthPx = 2560,
            ),
        )
        assertFalse(
            ChatScreenDetector.resolveWeChatNoNodeFallback(
                chatWindow = tabletRightPane,
                wechatWindowCount = 2,
                chatWindowClassName = "com.tencent.mm.ui.chatting.ChattingUI",
                focusedWindowClassName = "com.tencent.mm.pluginsdk.permission.PermissionActivity",
                lastPackageClassName = "com.tencent.mm.pluginsdk.permission.PermissionActivity",
                displayWidthPx = 2560,
            ),
        )
        // 手机单栏：LauncherUI 保持显示（方案 A），朋友圈/相册等非聊天页隐藏
        assertTrue(
            ChatScreenDetector.resolveWeChatNoNodeFallback(
                chatWindow = phoneFullWindow,
                wechatWindowCount = 1,
                chatWindowClassName = "com.tencent.mm.ui.LauncherUI",
                focusedWindowClassName = "com.tencent.mm.ui.LauncherUI",
                lastPackageClassName = "com.tencent.mm.ui.LauncherUI",
                displayWidthPx = 1080,
            ),
        )
        assertFalse(
            ChatScreenDetector.resolveWeChatNoNodeFallback(
                chatWindow = phoneFullWindow,
                wechatWindowCount = 1,
                chatWindowClassName = "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
                focusedWindowClassName = "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
                lastPackageClassName = "com.tencent.mm.plugin.sns.ui.SnsTimeLineUI",
                displayWidthPx = 1080,
            ),
        )
    }

    private fun node(
        cls: String,
        desc: String = "",
        text: String = "",
        top: Int,
        bottom: Int,
        left: Int = 100,
        right: Int = 300,
        editable: Boolean = false,
    ) = ChatUiNodeSnapshot(
        className = cls,
        contentDescription = desc,
        text = text,
        top = top,
        bottom = bottom,
        left = left,
        right = right,
        editable = editable,
    )
}
