package top.e404.emorepo.overlay

import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo

data class WindowCandidate(
    val windowId: Int,
    val packageName: String,
    val isApplicationWindow: Boolean,
    val active: Boolean,
    val focused: Boolean,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
}

object TargetWindowLocator {
    /**
     * 选择目标应用的聊天主窗口：
     * 在平板双栏模式下（例如微信左侧会话列表 + 右侧聊天窗），优先选最右侧且活跃的聊天窗口。
     */
    fun selectChatWindow(
        candidates: List<WindowCandidate>,
        targetPackage: String,
    ): WindowCandidate? = candidates
        .asSequence()
        .filter { it.packageName == targetPackage && it.isApplicationWindow && it.width > 0 && it.height > 0 }
        .sortedWith(
            compareByDescending<WindowCandidate> { it.right }
                .thenByDescending { it.focused || it.active }
                .thenByDescending { it.area },
        )
        .firstOrNull()

    /** 返回当前最顶层的真实应用窗口包名（忽略非应用浮层、系统栏和系统过渡窗口）。 */
    fun selectTopApplicationPackage(candidates: List<WindowCandidate>): String? = candidates
        .asSequence()
        .filter {
            it.isApplicationWindow &&
                it.width > 0 &&
                it.height > 0 &&
                it.packageName != "com.android.systemui" &&
                it.packageName != "android"
        }
        .sortedWith(
            compareByDescending<WindowCandidate> { it.focused || it.active }
                .thenByDescending { it.area },
        )
        .map(WindowCandidate::packageName)
        .firstOrNull()

    /** 计算拖放落点：落在聊天窗口中上部可见消息区，避开状态栏、标题栏和底部抽屉。 */
    fun computeDropPoint(window: WindowCandidate): Pair<Float, Float> {
        val x = window.left + window.width * 0.65f
        val y = window.top + window.height * 0.30f
        return x to y
    }

    fun fromAccessibilityWindows(windows: List<AccessibilityWindowInfo>?): List<WindowCandidate> {
        if (windows.isNullOrEmpty()) return emptyList()
        return windows.mapNotNull { window ->
            val root = runCatching { window.root }.getOrNull() ?: return@mapNotNull null
            val pkg = try {
                root.packageName?.toString()
            } finally {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            } ?: return@mapNotNull null
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            WindowCandidate(
                windowId = window.id,
                packageName = pkg,
                isApplicationWindow = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                active = window.isActive,
                focused = window.isFocused,
                left = bounds.left,
                top = bounds.top,
                right = bounds.right,
                bottom = bounds.bottom,
            )
        }
    }
}
