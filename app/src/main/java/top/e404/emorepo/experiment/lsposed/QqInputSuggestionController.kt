package top.e404.emorepo.experiment.lsposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.PopupWindow
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors
import top.e404.emorepo.panel.INPUT_SUGGESTION_BAR_HEIGHT_DP
import top.e404.emorepo.panel.INPUT_SUGGESTION_DEBOUNCE_MS
import top.e404.emorepo.panel.INPUT_SUGGESTION_MAX_ITEMS
import top.e404.emorepo.panel.InputSuggestionBarView
import top.e404.emorepo.panel.PanelFileLease
import top.e404.emorepo.panel.SharedPanelItem
import top.e404.emorepo.panel.selectInputSuggestions
import top.e404.emorepo.protocol.search.EmoticonSearchMatcher

/**
 * QQ LSPosed 模式下的输入内容实时联想控制器：
 * - 在聊天输入区 EditText 上幂等挂载 TextWatcher；
 * - 150 ms 防抖后按单张表情 label（原文子串/全拼/拼音首字母）匹配并缓存全量索引；
 * - 使用非聚焦 PopupWindow 贴合输入框顶边正上方展示共享横向胶囊候选条，点选发图并清空触发词。
 */
internal object QqInputSuggestionController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-QQ-Suggestion").apply { isDaemon = true }
    }
    private val sendWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-QQ-Suggestion-Send").apply { isDaemon = true }
    }
    private val boundEditTexts: MutableSet<EditText> = Collections.newSetFromMap(WeakHashMap())

    @Volatile
    private var cachedRevision: Long = -1L

    @Volatile
    private var cachedRealPackItems: List<List<SharedPanelItem>> = emptyList()

    private var activePopup: PopupWindow? = null
    private var activeBar: InputSuggestionBarView? = null
    private var activeEditText: EditText? = null
    private var pendingMatch: Runnable? = null
    private var generation = 0
    private var dismissedForQuery: String? = null

    fun attachIfNeeded(editText: EditText, hostClassLoader: ClassLoader) {
        val newlyBound = synchronized(boundEditTexts) { boundEditTexts.add(editText) }
        if (!newlyBound) return
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onInputChanged(editText, hostClassLoader, s?.toString().orEmpty())
            }
        })
        var inputMethodWasVisible = isInputMethodVisible(editText)
        val inputMethodListener = ViewTreeObserver.OnGlobalLayoutListener {
            val visible = isInputMethodVisible(editText)
            if (inputMethodWasVisible && !visible && activeEditText === editText) {
                dismissedForQuery = editText.text.toString().trim()
                dismiss()
            }
            inputMethodWasVisible = visible
        }
        editText.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                inputMethodWasVisible = isInputMethodVisible(editText)
                v.viewTreeObserver.addOnGlobalLayoutListener(inputMethodListener)
            }

            override fun onViewDetachedFromWindow(v: View) {
                v.viewTreeObserver.removeOnGlobalLayoutListener(inputMethodListener)
                if (activeEditText === editText) dismiss()
            }
        })
        if (editText.isAttachedToWindow) editText.viewTreeObserver.addOnGlobalLayoutListener(inputMethodListener)
        QqPanelIntegration.log("已绑定 QQ 聊天输入框实时联想监听")
    }

    private fun isInputMethodVisible(editText: EditText): Boolean =
        ViewCompat.getRootWindowInsets(editText)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    fun dismiss() {
        cancelPending()
        generation++
        activeEditText = null
        activeBar?.dispose()
        activeBar = null
        runCatching { activePopup?.dismiss() }
        activePopup = null
    }

    private fun onInputChanged(
        editText: EditText,
        hostClassLoader: ClassLoader,
        rawText: String,
    ) {
        val context = editText.context
        if (!QqLspModeGate.isInputSuggestionEnabled(context)) {
            if (activeEditText === editText) dismiss()
            return
        }
        val trimmed = rawText.trim()
        if (trimmed != dismissedForQuery) {
            dismissedForQuery = null
        } else {
            return
        }
        if (!EmoticonSearchMatcher.isInputSuggestionQuery(trimmed)) {
            if (activeEditText === editText) dismiss()
            return
        }
        if (!editText.isAttachedToWindow || editText.windowToken == null) {
            dismiss()
            return
        }
        if (activeEditText !== editText) {
            dismiss()
            activeEditText = editText
        }
        cancelPending()
        val requestGeneration = ++generation
        val appContext = context.applicationContext ?: context
        val task = Runnable {
            pendingMatch = null
            worker.execute {
                val items = runCatching { queryMatches(appContext, trimmed) }
                    .onFailure { error -> QqPanelIntegration.log("QQ 输入联想查询失败", error) }
                    .getOrDefault(emptyList())
                mainHandler.post {
                    if (requestGeneration != generation) return@post
                    if (items.isEmpty() || !editText.isAttachedToWindow || editText.windowToken == null) {
                        if (activeEditText === editText) dismiss()
                        return@post
                    }
                    showOrUpdate(editText, hostClassLoader, trimmed, items)
                }
            }
        }
        pendingMatch = task
        mainHandler.postDelayed(task, INPUT_SUGGESTION_DEBOUNCE_MS)
    }

    private fun queryMatches(context: Context, query: String): List<SharedPanelItem> {
        val revision = QqPanelRepository.revision(context)
        val packItems = if (revision == cachedRevision && cachedRealPackItems.isNotEmpty()) {
            cachedRealPackItems
        } else {
            val realPacks = QqPanelRepository.listPacks(context).filter { it.writable && it.itemCount > 0 }
            val loaded = realPacks.map { pack ->
                QqPanelRepository.listItems(context, pack).map { item ->
                    SharedPanelItem(
                        id = item.id,
                        fileName = item.fileName,
                        mimeType = item.mimeType,
                        animated = item.animated,
                        packId = item.packId,
                        label = item.label,
                    )
                }
            }
            cachedRevision = revision
            cachedRealPackItems = loaded
            loaded
        }
        return selectInputSuggestions(packItems, query, INPUT_SUGGESTION_MAX_ITEMS)
    }

    private fun showOrUpdate(
        editText: EditText,
        hostClassLoader: ClassLoader,
        query: String,
        items: List<SharedPanelItem>,
    ) {
        val hostContext = editText.context
        val density = hostContext.resources.displayMetrics.density
        val barHeightPx = (INPUT_SUGGESTION_BAR_HEIGHT_DP * density + 0.5f).toInt()
        val marginPx = (8 * density + 0.5f).toInt()
        val screenWidth = hostContext.resources.displayMetrics.widthPixels
        val editLoc = IntArray(2).also(editText::getLocationOnScreen)
        val inputWidth = editText.width.takeIf { it > 0 } ?: (screenWidth - editLoc[0] - marginPx)
        val maxBarWidth = minOf(
            (inputWidth).coerceAtLeast((180 * density + 0.5f).toInt()),
            (540 * density + 0.5f).toInt(),
            (screenWidth - marginPx * 2).coerceAtLeast((180 * density + 0.5f).toInt()),
        )

        if (activeEditText === editText && activePopup?.isShowing == true && activeBar != null) {
            activeBar?.updateItems(query, items)
            val barWidth = activeBar!!.preferredWidthPx(items.size, maxBarWidth)
            val targetX = editLoc[0].coerceIn(marginPx, (screenWidth - barWidth - marginPx).coerceAtLeast(marginPx))
            val targetY = (editLoc[1] - barHeightPx - marginPx).coerceAtLeast((24 * density + 0.5f).toInt())
            runCatching { activePopup?.update(targetX, targetY, barWidth, barHeightPx) }
            return
        }

        dismiss()
        val bar = InputSuggestionBarView(
            hostContext = hostContext,
            acquireFile = { item ->
                val lease = QqPanelFileCache.acquire(
                    hostContext,
                    item.packId,
                    PanelItem(
                        id = item.id,
                        fileName = item.fileName,
                        mimeType = item.mimeType,
                        animated = item.animated,
                        packId = item.packId,
                        label = item.label,
                    ),
                )
                PanelFileLease(lease.file, lease::close)
            },
            onSelectItem = { selected, displayedQuery ->
                dismissedForQuery = displayedQuery
                dismiss()
                val contact = QqSessionTracker.currentContact(hostContext)
                if (contact == null) {
                    QqPanelIntegration.log("QQ 输入联想发图失败：未取得当前会话")
                    return@InputSuggestionBarView
                }
                // 发图同时清空输入框触发词。
                runCatching { editText.setText("") }
                sendSuggestedItem(hostContext, hostClassLoader, contact, selected)
            },
            onDismissRequested = { displayedQuery ->
                dismissedForQuery = displayedQuery
                dismiss()
            },
            onLog = QqPanelIntegration::log,
        )
        bar.updateItems(query, items)
        val barWidth = bar.preferredWidthPx(items.size, maxBarWidth)
        val targetX = editLoc[0].coerceIn(marginPx, (screenWidth - barWidth - marginPx).coerceAtLeast(marginPx))
        val targetY = (editLoc[1] - barHeightPx - marginPx).coerceAtLeast((24 * density + 0.5f).toInt())
        val popup = PopupWindow(bar, barWidth, barHeightPx, false).apply {
            isFocusable = false
            isOutsideTouchable = false
            isTouchable = true
            isClippingEnabled = true
        }
        runCatching {
            popup.showAtLocation(editText, Gravity.TOP or Gravity.START, targetX, targetY)
            activePopup = popup
            activeBar = bar
            activeEditText = editText
        }.onFailure { error ->
            bar.dispose()
            QqPanelIntegration.log("展示 QQ 输入联想条失败", error)
        }
    }

    private fun sendSuggestedItem(
        hostContext: Context,
        hostClassLoader: ClassLoader,
        contact: QqContact,
        item: SharedPanelItem,
    ) {
        sendWorker.execute {
            runCatching {
                QqPanelFileCache.acquire(
                    hostContext,
                    item.packId,
                    PanelItem(
                        id = item.id,
                        fileName = item.fileName,
                        mimeType = item.mimeType,
                        animated = item.animated,
                        packId = item.packId,
                        label = item.label,
                    ),
                )
            }.onSuccess { lease ->
                val previewText = QqPanelRepository.namedEmoticonPreview(hostContext, item.label)
                mainHandler.post {
                    QqMessageSender.send(hostClassLoader, contact, lease.file, previewText) { result ->
                        try {
                            if (result.successful) {
                                worker.execute {
                                    runCatching {
                                        QqPanelRepository.recordUse(
                                            hostContext,
                                            item.packId,
                                            item.id,
                                            System.currentTimeMillis(),
                                        )
                                    }.onFailure { error ->
                                        QqPanelIntegration.log("QQ 输入联想已发送，但记录使用失败", error)
                                    }
                                }
                            } else {
                                QqPanelIntegration.log(
                                    "QQ 输入联想发图失败：code=${result.code}, message=${result.message.orEmpty()}",
                                )
                            }
                        } finally {
                            lease.close()
                        }
                    }
                }
            }.onFailure { error ->
                QqPanelIntegration.log("QQ 输入联想读取原图失败", error)
            }
        }
    }

    private fun cancelPending() {
        pendingMatch?.let(mainHandler::removeCallbacks)
        pendingMatch = null
    }
}
