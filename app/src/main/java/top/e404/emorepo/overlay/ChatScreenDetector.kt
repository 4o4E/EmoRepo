package top.e404.emorepo.overlay

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME

internal data class QqChatInputAnchor(
    val chatWindowBounds: Rect,
    val inputBounds: Rect,
    val text: String,
)

internal data class ChatUiNodeSnapshot(
    val className: String,
    val contentDescription: String,
    val text: String,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
    val editable: Boolean = false,
)

/**
 * 识别 QQ / 微信当前前台是否处于真实聊天界面：
 * - 微信与 QQ 均大量使用单 Activity 多 Fragment 及平板双栏，单靠 Activity 类名会误判；
 * - 结合排除已知非聊天独立页 + 聊天窗口中下部输入区与工具栏语义特征（不依赖易混淆资源 ID），
 *   同时兼容手机单栏、平板双栏、输入法弹起、语音输入态及草稿输入态。
 */
internal object ChatScreenDetector {
    private const val MAX_TRAVERSAL_NODES = 480

    private val EXCLUDED_CLASS_KEYWORDS = listOf(
        "EmptyActivity",
        "AlbumPreviewUI",
        "LocalMediaPickerUI",
        "ImageGalleryUI",
        "PhotoBrowser",
        "MediaPreview",
        "SnsTimeLineUI",
        "SnsUploadUI",
        "PermissionActivity",
        "AppBrandUI",
        "WebViewUI",
        "SettingsUI",
        "SettingActivity",
        "ContactInfoUI",
        "FTSMainUI",
        "SearchActivity",
        "QZone",
        "TroopInfoActivity",
    )

    fun isKnownNonChatActivity(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return EXCLUDED_CLASS_KEYWORDS.any { keyword ->
            className.contains(keyword, ignoreCase = true)
        }
    }

    fun isKnownWeChatChatActivity(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return className.contains("ChattingUI", ignoreCase = true)
    }

    /**
     * 检查目标应用（QQ/微信）的聊天主窗口当前是否处于聊天界面。
     * 注意：必须在持有可访问节点树的无障碍服务主线程中调用，并回收临时获取的节点引用。
     */
    fun isInChatScreen(
        windows: List<AccessibilityWindowInfo>?,
        targetPackage: String,
        windowClassById: Map<Int, String> = emptyMap(),
        lastWindowClassName: String? = null,
        displayWidthPx: Int = 0,
    ): Boolean {
        if (targetPackage != WECHAT_PACKAGE_NAME && targetPackage != QQ_PACKAGE_NAME) return false
        if (windows.isNullOrEmpty()) return false

        val candidates = TargetWindowLocator.fromAccessibilityWindows(windows)
        val targetAppWindows = candidates.filter {
            it.packageName == targetPackage && it.isApplicationWindow && it.width > 0 && it.height > 0
        }
        val chatWindow = TargetWindowLocator.selectChatWindow(candidates, targetPackage) ?: return false
        val focusedWindow = targetAppWindows.firstOrNull { it.focused || it.active }
        val chatWindowClass = windowClassById[chatWindow.windowId]
        val focusedWindowClass = focusedWindow?.let { windowClassById[it.windowId] }

        if (isKnownNonChatActivity(chatWindowClass) || isKnownNonChatActivity(focusedWindowClass)) {
            return false
        }
        if (chatWindowClass == null && focusedWindowClass == null && isKnownNonChatActivity(lastWindowClassName)) {
            return false
        }

        val targetWinInfo = windows.firstOrNull { it.id == chatWindow.windowId } ?: return false
        val root = runCatching { targetWinInfo.root }.getOrNull() ?: return false

        val nodes = ArrayList<ChatUiNodeSnapshot>(96)
        try {
            collectNodes(root, nodes, MAX_TRAVERSAL_NODES)
        } finally {
            runCatching { root.recycle() }
        }
        if (nodes.isNotEmpty()) {
            return matchesChatBottomBar(
                targetPackage = targetPackage,
                windowTop = chatWindow.top,
                windowHeight = chatWindow.height,
                nodes = nodes,
            )
        }
        if (targetPackage == WECHAT_PACKAGE_NAME) {
            return resolveWeChatNoNodeFallback(
                chatWindow = chatWindow,
                wechatWindowCount = targetAppWindows.size,
                chatWindowClassName = chatWindowClass,
                focusedWindowClassName = focusedWindowClass,
                lastPackageClassName = lastWindowClassName,
                displayWidthPx = displayWidthPx,
            )
        }
        return false
    }

    /**
     * 查找 QQ 聊天窗口底部的可编辑输入框节点：返回其文本与屏幕坐标，供无障碍输入联想候选条精准贴合。
     * 若提供 clearTextAction=true，则同时尝试以 ACTION_SET_TEXT 清空该输入框。
     */
    fun findQqChatInputAnchor(
        windows: List<AccessibilityWindowInfo>?,
        windowClassById: Map<Int, String> = emptyMap(),
        lastWindowClassName: String? = null,
        clearText: Boolean = false,
    ): QqChatInputAnchor? {
        if (windows.isNullOrEmpty()) return null
        val candidates = TargetWindowLocator.fromAccessibilityWindows(windows)
        val targetAppWindows = candidates.filter {
            it.packageName == QQ_PACKAGE_NAME && it.isApplicationWindow && it.width > 0 && it.height > 0
        }
        val chatWindow = TargetWindowLocator.selectChatWindow(candidates, QQ_PACKAGE_NAME) ?: return null
        val focusedWindow = targetAppWindows.firstOrNull { it.focused || it.active }
        val chatWindowClass = windowClassById[chatWindow.windowId]
        val focusedWindowClass = focusedWindow?.let { windowClassById[it.windowId] }
        if (isKnownNonChatActivity(chatWindowClass) || isKnownNonChatActivity(focusedWindowClass)) return null
        if (chatWindowClass == null && focusedWindowClass == null && isKnownNonChatActivity(lastWindowClassName)) {
            return null
        }

        val targetWinInfo = windows.firstOrNull { it.id == chatWindow.windowId } ?: return null
        val root = runCatching { targetWinInfo.root }.getOrNull() ?: return null
        val minInputTop = chatWindow.top + (chatWindow.height * 0.25f).toInt()
        val rect = Rect()
        val queue = ArrayDeque<AccessibilityNodeInfo>(64)
        queue.addLast(root)
        var bestNode: AccessibilityNodeInfo? = null
        var bestBounds: Rect? = null
        var visited = 0
        try {
            while (queue.isNotEmpty() && visited < MAX_TRAVERSAL_NODES) {
                val current = queue.removeFirst()
                visited++
                var keepCurrent = false
                try {
                    current.getBoundsInScreen(rect)
                    val cls = current.className?.toString().orEmpty()
                    val isEdit = current.isEditable || cls.endsWith("EditText")
                    if (
                        isEdit &&
                        rect.bottom > minInputTop &&
                        rect.width() > 0 &&
                        rect.height() > 0
                    ) {
                        val better = bestBounds == null ||
                            current.isFocused ||
                            rect.bottom > bestBounds!!.bottom
                        if (better) {
                            bestNode?.takeIf { it !== root }?.let { runCatching { it.recycle() } }
                            bestNode = current
                            bestBounds = Rect(rect)
                            keepCurrent = true
                        }
                    }
                    val childCount = current.childCount
                    for (i in 0 until childCount) {
                        if (visited + queue.size >= MAX_TRAVERSAL_NODES) break
                        val child = runCatching { current.getChild(i) }.getOrNull() ?: continue
                        queue.addLast(child)
                    }
                } finally {
                    if (!keepCurrent && current !== root) runCatching { current.recycle() }
                }
            }
            val foundNode = bestNode ?: return null
            val foundBounds = bestBounds ?: return null
            val text = foundNode.text?.toString().orEmpty()
            if (clearText) {
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                runCatching { foundNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            }
            return QqChatInputAnchor(
                chatWindowBounds = Rect(chatWindow.left, chatWindow.top, chatWindow.right, chatWindow.bottom),
                inputBounds = foundBounds,
                text = text,
            )
        } finally {
            while (queue.isNotEmpty()) {
                val remaining = queue.removeFirst()
                if (remaining !== root && remaining !== bestNode) runCatching { remaining.recycle() }
            }
            bestNode?.takeIf { it !== root }?.let { runCatching { it.recycle() } }
            runCatching { root.recycle() }
        }
    }

    /**
     * 微信 8.0.x 主动屏蔽无障碍节点树（nodes=0）时的方案 A 混合判定：
     * - 已知非聊天独立页（朋友圈/相册/大图/搜索/小程序/设置/权限弹窗/平板空右栏）一律隐藏；
     * - 明确聊天 Activity（如平板分栏 ChattingUI）显示；
     * - 平板分栏态未打开 ChattingUI 时隐藏；手机单栏 LauncherUI 默认保持显示以避免聊天中丢球。
     */
    internal fun resolveWeChatNoNodeFallback(
        chatWindow: WindowCandidate,
        wechatWindowCount: Int,
        chatWindowClassName: String?,
        focusedWindowClassName: String?,
        lastPackageClassName: String?,
        displayWidthPx: Int,
    ): Boolean {
        if (isKnownNonChatActivity(chatWindowClassName) || isKnownNonChatActivity(focusedWindowClassName)) {
            return false
        }
        if (isKnownWeChatChatActivity(chatWindowClassName)) return true
        val isTabletSplitLayout = wechatWindowCount >= 2 ||
            (displayWidthPx > 0 && chatWindow.width < (displayWidthPx * 0.6f).toInt())
        if (isTabletSplitLayout) return false
        if (isKnownNonChatActivity(lastPackageClassName)) return false
        return true
    }

    internal fun matchesChatBottomBar(
        targetPackage: String,
        windowTop: Int,
        windowHeight: Int,
        nodes: List<ChatUiNodeSnapshot>,
    ): Boolean {
        if (windowHeight <= 0 || nodes.isEmpty()) return false
        // 排除顶部搜索框（< 25% 高度），兼容软键盘弹起时输入框上移至窗口中下部的场景。
        val minInputTop = windowTop + (windowHeight * 0.25f).toInt()

        var hasInputOrVoiceHold = false
        var hasEmojiButton = false
        var hasMoreOrPlusButton = false
        var hasVoiceToggle = false
        var hasSendButton = false

        for (node in nodes) {
            if (node.bottom <= minInputTop || node.right <= node.left || node.bottom <= node.top) {
                continue
            }
            val cls = node.className
            val desc = node.contentDescription.trim()
            val text = node.text.trim()

            if (node.editable || cls.endsWith("EditText")) {
                hasInputOrVoiceHold = true
            }
            if (isVoiceHoldText(text) || isVoiceHoldText(desc)) {
                hasInputOrVoiceHold = true
                hasVoiceToggle = true
            }
            if (isEmojiLabel(desc) || isEmojiLabel(text)) {
                hasEmojiButton = true
            }
            if (isMoreActionLabel(desc) || isMoreActionLabel(text)) {
                hasMoreOrPlusButton = true
            }
            if (isVoiceToggleLabel(desc) || isVoiceToggleLabel(text)) {
                hasVoiceToggle = true
            }
            if (isSendLabel(text) || isSendLabel(desc)) {
                hasSendButton = true
            }
        }

        if (!hasInputOrVoiceHold) return false

        return when (targetPackage) {
            // 微信聊天底栏：输入框/按住说话 + 表情 +（更多功能 / 语音切换 / 发送）；朋友圈评论框不含更多功能与语音切换。
            WECHAT_PACKAGE_NAME -> hasEmojiButton && (hasMoreOrPlusButton || hasVoiceToggle || hasSendButton)
            // QQ 聊天底栏：输入框/按住说话 + 表情/语音/更多功能/发送中至少命中 2 项（或命中表情+发送/更多功能/语音）。
            QQ_PACKAGE_NAME -> {
                val toolSignals = listOf(hasEmojiButton, hasMoreOrPlusButton, hasVoiceToggle, hasSendButton)
                    .count { it }
                toolSignals >= 2
            }
            else -> false
        }
    }

    private fun isVoiceHoldText(s: String): Boolean =
        s == "按住 说话" || s == "按住说话" || s.equals("Hold to talk", ignoreCase = true)

    private fun isEmojiLabel(s: String): Boolean =
        s.isNotEmpty() && (
            s == "表情" ||
                s.contains("表情") && s.length <= 10 ||
                s.equals("Emoji", ignoreCase = true) ||
                s.equals("Emoticon", ignoreCase = true) ||
                s.equals("Stickers", ignoreCase = true)
            )

    private fun isMoreActionLabel(s: String): Boolean =
        s.isNotEmpty() && (
            s.contains("更多功能") ||
                s == "更多" ||
                s == "加号" ||
                s.contains("More function", ignoreCase = true) ||
                s.equals("More", ignoreCase = true)
            )

    private fun isVoiceToggleLabel(s: String): Boolean =
        s.isNotEmpty() && (
            s == "语音" ||
                s.contains("切换到按住说话") ||
                s.contains("切换到键盘") ||
                s.equals("Voice", ignoreCase = true) ||
                s.contains("Switch to voice", ignoreCase = true) ||
                s.contains("Switch to keyboard", ignoreCase = true)
            )

    private fun isSendLabel(s: String): Boolean =
        s == "发送" || s.equals("Send", ignoreCase = true)

    private fun collectNodes(
        root: AccessibilityNodeInfo,
        out: MutableList<ChatUiNodeSnapshot>,
        limit: Int,
    ) {
        val queue = ArrayDeque<AccessibilityNodeInfo>(64)
        queue.addLast(root)
        val rect = Rect()
        while (queue.isNotEmpty() && out.size < limit) {
            val current = queue.removeFirst()
            try {
                current.getBoundsInScreen(rect)
                val cls = current.className?.toString().orEmpty()
                val desc = current.contentDescription?.toString().orEmpty()
                val txt = current.text?.toString().orEmpty()
                val editable = current.isEditable
                if (editable || cls.endsWith("EditText") || desc.isNotEmpty() || txt.isNotEmpty()) {
                    out += ChatUiNodeSnapshot(
                        className = cls,
                        contentDescription = desc,
                        text = txt,
                        top = rect.top,
                        bottom = rect.bottom,
                        left = rect.left,
                        right = rect.right,
                        editable = editable,
                    )
                }
                val childCount = current.childCount
                for (i in 0 until childCount) {
                    if (out.size + queue.size >= limit) break
                    val child = runCatching { current.getChild(i) }.getOrNull() ?: continue
                    queue.addLast(child)
                }
            } finally {
                if (current !== root) runCatching { current.recycle() }
            }
        }
        while (queue.isNotEmpty()) {
            val remaining = queue.removeFirst()
            if (remaining !== root) runCatching { remaining.recycle() }
        }
    }
}
