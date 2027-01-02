package top.e404.emorepo.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import java.io.File
import java.util.concurrent.Executors
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.panel.INPUT_SUGGESTION_BAR_HEIGHT_DP
import top.e404.emorepo.panel.INPUT_SUGGESTION_DEBOUNCE_MS
import top.e404.emorepo.panel.INPUT_SUGGESTION_MAX_ITEMS
import top.e404.emorepo.panel.InputSuggestionBarView
import top.e404.emorepo.panel.LocalPanelBackend
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.panel.selectInputSuggestions
import top.e404.emorepo.protocol.search.EmoticonSearchMatcher

/**
 * QQ 无障碍模式下的输入内容实时联想悬浮候选条：
 * - 基于 TYPE_ACCESSIBILITY_OVERLAY + FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL，不抢焦点、不顶键盘；
 * - 精准贴合 QQ 聊天输入框顶边正上方，平板双栏按聊天窗口宽度限宽对齐；
 * - 仅匹配单张表情 label（150 ms 防抖），点选发图前尝试清空触发词。
 */
internal class QqInputSuggestionOverlay(
    private val context: Context,
    private val onClearTriggerText: () -> Unit,
    private val onSendSuggestedItem: (item: SharedPanelItem, file: File) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val queryWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-A11y-Suggestion").apply { isDaemon = true }
    }
    private val backend = LocalPanelBackend(context) { _, _, _, _ -> }

    private var barView: InputSuggestionBarView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var pendingMatch: Runnable? = null
    private var generation = 0
    private var lastRequestedQuery: String? = null
    private var dismissedForQuery: String? = null

    fun onInputTextChanged(anchor: QqChatInputAnchor) {
        val trimmed = anchor.text.trim()
        if (trimmed != dismissedForQuery) {
            dismissedForQuery = null
        } else {
            return
        }
        if (!EmoticonSearchMatcher.isInputSuggestionQuery(trimmed)) {
            lastRequestedQuery = null
            hide()
            return
        }
        if (trimmed == lastRequestedQuery && (barView != null || pendingMatch != null)) {
            updateAnchorPositionIfShowing(anchor)
            return
        }
        lastRequestedQuery = trimmed
        cancelPendingMatch()
        val requestGeneration = ++generation
        val task = Runnable {
            pendingMatch = null
            queryWorker.execute {
                val matched = runCatching { queryMatches(trimmed) }
                    .onFailure { error ->
                        DiagnosticLogger.error(
                            "qq_a11y_suggestion",
                            "query_failed",
                            "QQ 无障碍联想查询失败",
                            error = error,
                        )
                    }
                    .getOrDefault(emptyList())
                mainHandler.post {
                    if (requestGeneration != generation) return@post
                    if (matched.isEmpty()) {
                        hide()
                    } else {
                        showOrUpdate(anchor, trimmed, matched)
                    }
                }
            }
        }
        pendingMatch = task
        mainHandler.postDelayed(task, INPUT_SUGGESTION_DEBOUNCE_MS)
    }

    fun dismissCurrentQuery() {
        lastRequestedQuery?.let { dismissedForQuery = it }
        hide()
    }

    fun hide() {
        cancelPendingMatch()
        generation++
        lastRequestedQuery = null
        val view = barView
        barView = null
        layoutParams = null
        if (view != null) {
            view.dispose()
            runCatching { windowManager.removeView(view) }
        }
    }

    fun shutdown() {
        hide()
        mainHandler.removeCallbacksAndMessages(null)
        queryWorker.shutdownNow()
    }

    private fun updateAnchorPositionIfShowing(anchor: QqChatInputAnchor) {
        val existing = barView ?: return
        val params = layoutParams ?: return
        val barHeightPx = dp(INPUT_SUGGESTION_BAR_HEIGHT_DP)
        val marginPx = dp(8)
        val chatBounds = anchor.chatWindowBounds
        val minX = (chatBounds.left + marginPx).coerceAtLeast(marginPx)
        val maxX = (chatBounds.right - params.width - marginPx).coerceAtLeast(minX)
        val targetX = anchor.inputBounds.left.coerceIn(minX, maxX)
        val targetY = (anchor.inputBounds.top - barHeightPx - dp(8)).coerceAtLeast(dp(24))
        if (params.x != targetX || params.y != targetY) {
            params.x = targetX
            params.y = targetY
            runCatching { windowManager.updateViewLayout(existing, params) }
        }
    }

    private fun queryMatches(query: String): List<SharedPanelItem> {
        val snapshot = backend.loadSnapshot()
        backend.cacheStore.updateSnapshot(snapshot)
        val realPacks = snapshot.packs.filter { it.writable && it.itemCount > 0 }
        val packItems = realPacks.map { pack ->
            backend.cacheStore.cachedItems(snapshot.revision, pack)
                ?: backend.loadItems(pack).also { loaded ->
                    backend.cacheStore.putItems(snapshot.revision, pack, loaded)
                }
        }
        return selectInputSuggestions(packItems, query, INPUT_SUGGESTION_MAX_ITEMS)
    }

    private fun showOrUpdate(
        anchor: QqChatInputAnchor,
        query: String,
        items: List<SharedPanelItem>,
    ) {
        val barHeightPx = dp(INPUT_SUGGESTION_BAR_HEIGHT_DP)
        val marginPx = dp(8)
        val chatBounds = anchor.chatWindowBounds
        val maxWidth = (chatBounds.width() - marginPx * 2).coerceAtMost(dp(540)).coerceAtLeast(dp(180))
        val targetY = (anchor.inputBounds.top - barHeightPx - dp(8)).coerceAtLeast(dp(24))

        val existing = barView
        if (existing != null) {
            existing.updateItems(query, items)
            val barWidth = existing.preferredWidthPx(items.size, maxWidth)
            val minX = (chatBounds.left + marginPx).coerceAtLeast(marginPx)
            val maxX = (chatBounds.right - barWidth - marginPx).coerceAtLeast(minX)
            val targetX = anchor.inputBounds.left.coerceIn(minX, maxX)
            layoutParams?.let { params ->
                if (params.x != targetX || params.y != targetY || params.width != barWidth) {
                    params.x = targetX
                    params.y = targetY
                    params.width = barWidth
                    runCatching { windowManager.updateViewLayout(existing, params) }
                }
            }
            return
        }

        val view = InputSuggestionBarView(
            hostContext = context,
            acquireFile = backend::acquireFile,
            onSelectItem = { selected, displayedQuery ->
                dismissedForQuery = displayedQuery
                hide()
                onClearTriggerText()
                queryWorker.execute {
                    val file = runCatching { backend.acquireFile(selected).file }.getOrNull()
                    if (file != null) {
                        mainHandler.post { onSendSuggestedItem(selected, file) }
                    }
                }
            },
            onDismissRequested = { displayedQuery ->
                dismissedForQuery = displayedQuery
                hide()
            },
            onLog = { msg, err ->
                if (err == null) DiagnosticLogger.debug("qq_a11y_suggestion", msg)
                else DiagnosticLogger.error("qq_a11y_suggestion", "error", msg, error = err)
            },
        )
        view.updateItems(query, items)
        val barWidth = view.preferredWidthPx(items.size, maxWidth)
        val minX = (chatBounds.left + marginPx).coerceAtLeast(marginPx)
        val maxX = (chatBounds.right - barWidth - marginPx).coerceAtLeast(minX)
        val targetX = anchor.inputBounds.left.coerceIn(minX, maxX)

        val params = WindowManager.LayoutParams(
            barWidth,
            barHeightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }

        runCatching {
            windowManager.addView(view, params)
            barView = view
            layoutParams = params
        }.onFailure { error ->
            view.dispose()
            DiagnosticLogger.error("qq_a11y_suggestion", "show_failed", "展示 QQ 无障碍联想条失败", error = error)
        }
    }

    private fun cancelPendingMatch() {
        pendingMatch?.let(mainHandler::removeCallbacks)
        pendingMatch = null
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
