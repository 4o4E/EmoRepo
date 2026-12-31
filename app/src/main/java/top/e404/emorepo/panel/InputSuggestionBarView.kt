package top.e404.emorepo.panel

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import coil3.Image
import coil3.ImageLoader
import coil3.asDrawable
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.size.Size
import coil3.target.ImageViewTarget
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import top.e404.emorepo.protocol.search.EmoticonSearchMatcher
import top.e404.emorepo.protocol.search.SearchMatchTier

internal const val INPUT_SUGGESTION_MAX_ITEMS = 8
internal const val INPUT_SUGGESTION_DEBOUNCE_MS = 150L
internal const val INPUT_SUGGESTION_IDLE_DISMISS_MS = 6_000L
internal const val INPUT_SUGGESTION_BAR_HEIGHT_DP = 72

/**
 * 供 QQ LSPosed 与 QQ 无障碍共用的纯函数联想筛选器：
 * - 仅扫描真实表情包，按单张表情 label 匹配；
 * - 按精确 > 前缀 > 子串/首字母分层排序，同层保持包内当前顺序（遵循常用度排序开关）。
 */
internal fun selectInputSuggestions(
    realPackItems: List<List<SharedPanelItem>>,
    query: String,
    maxCount: Int = INPUT_SUGGESTION_MAX_ITEMS,
): List<SharedPanelItem> {
    if (maxCount <= 0) return emptyList()
    val trimmed = query.trim()
    if (!EmoticonSearchMatcher.isInputSuggestionQuery(trimmed)) return emptyList()
    val seen = HashSet<Pair<String, String>>()
    val matches = mutableListOf<Triple<SearchMatchTier, Int, SharedPanelItem>>()
    var orderIndex = 0
    realPackItems.forEach { items ->
        items.forEach { item ->
            val key = item.packId to item.id
            if (!seen.add(key)) return@forEach
            val tier = EmoticonSearchMatcher.matchInputSuggestion(item.label, trimmed) ?: return@forEach
            matches += Triple(tier, orderIndex++, item)
        }
    }
    matches.sortWith(
        compareBy<Triple<SearchMatchTier, Int, SharedPanelItem>> { it.first.ordinal }
            .thenBy { it.second },
    )
    return matches.take(maxCount).map { it.third }
}

/**
 * QQ LSPosed 与 QQ 无障碍共享的无焦点横向胶囊联想候选条：
 * - 高度固定约 72 dp，最多展示 8 张命中表情 + 右侧轻量 × 收起按钮；
 * - 单击立即发送，长按显示无焦点带 label 大图预览，6 秒无交互自动收起。
 */
internal class InputSuggestionBarView(
    private val hostContext: Context,
    private val acquireFile: (SharedPanelItem) -> PanelFileLease,
    private val onSelectItem: (SharedPanelItem, String) -> Unit,
    private val onDismissRequested: (String) -> Unit,
    private val onLog: (String, Throwable?) -> Unit = { _, _ -> },
) : LinearLayout(hostContext) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dark = hostContext.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val surfaceColor = if (dark) Color.argb(236, 28, 32, 42) else Color.argb(242, 250, 251, 254)
    private val borderColor = if (dark) Color.argb(46, 255, 255, 255) else Color.argb(28, 24, 28, 36)
    private val tileBgColor = if (dark) Color.rgb(42, 48, 62) else Color.WHITE
    private val closeTint = if (dark) Color.rgb(184, 192, 206) else Color.rgb(92, 100, 114)
    private val imageLoader = sharedSuggestionImageLoader(hostContext)

    private val scrollView = HorizontalScrollView(hostContext)
    private val itemRow = LinearLayout(hostContext)
    private val closeButton = TextView(hostContext)
    private val activeBindings = mutableListOf<CellBinding>()
    private var previewPopup: PopupWindow? = null
    private var previewDisposable: Disposable? = null
    private var previewLease: PanelFileLease? = null
    private var previewTask: Future<*>? = null
    private var idleDismissRunnable: Runnable? = null
    private var displayedQuery = ""

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        setPadding(dp(8), dp(6), dp(6), dp(6))
        background = GradientDrawable().apply {
            setColor(surfaceColor)
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), borderColor)
        }
        elevation = dp(8).toFloat()

        itemRow.orientation = HORIZONTAL
        itemRow.gravity = Gravity.CENTER_VERTICAL
        scrollView.isHorizontalScrollBarEnabled = false
        scrollView.overScrollMode = OVER_SCROLL_NEVER
        scrollView.addView(
            itemRow,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        addView(scrollView, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        closeButton.apply {
            text = "×"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(closeTint)
            contentDescription = "关闭表情联想"
            isClickable = true
            isFocusable = false
            setOnClickListener {
                dismissPreview()
                onDismissRequested(displayedQuery)
            }
        }
        addView(
            closeButton,
            LayoutParams(dp(30), dp(30)).apply {
                marginStart = dp(4)
            },
        )
    }

    /** 按实际命中数量计算紧凑宽度，避免少量候选时拉出大片空白胶囊或遮挡平板浮动键盘。 */
    fun preferredWidthPx(itemCount: Int, maxWidthPx: Int): Int {
        val count = itemCount.coerceIn(1, INPUT_SUGGESTION_MAX_ITEMS)
        val contentWidth = dp(8) + dp(6) +
            count * dp(56) +
            (count - 1).coerceAtLeast(0) * dp(6) +
            dp(4) + dp(30) + dp(4)
        return minOf(contentWidth, maxWidthPx).coerceAtLeast(dp(100))
    }

    fun updateItems(query: String, items: List<SharedPanelItem>) {
        displayedQuery = query
        dismissPreview()
        releaseBindings()
        itemRow.removeAllViews()
        scrollView.scrollTo(0, 0)
        val cellSize = dp(56)
        val cornerRadius = dp(10).toFloat()
        items.forEachIndexed { index, item ->
            val cell = ImageView(hostContext).apply {
                if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
                clearColorFilter()
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = item.label?.takeIf(String::isNotBlank) ?: item.fileName
                background = GradientDrawable().apply {
                    setColor(tileBgColor)
                    this.cornerRadius = cornerRadius
                    setStroke(1, borderColor)
                }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                    }
                }
                clipToOutline = true
                isClickable = true
                isFocusable = false
            }
            var longPressing = false
            cell.setOnClickListener {
                if (!longPressing) {
                    cancelIdleTimer()
                    dismissPreview()
                    onSelectItem(item, query)
                }
            }
            cell.setOnLongClickListener {
                longPressing = true
                resetIdleTimer()
                showLongPressPreview(item, cell)
                true
            }
            cell.setOnTouchListener { _, event ->
                if (longPressing && (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
                    longPressing = false
                    dismissPreview()
                    return@setOnTouchListener true
                }
                false
            }
            val lp = LayoutParams(cellSize, cellSize).apply {
                if (index > 0) marginStart = dp(6)
            }
            itemRow.addView(cell, lp)
            bindCellImage(cell, item, cellSize)
        }
        resetIdleTimer()
    }

    fun resetIdleTimer() {
        cancelIdleTimer()
        val task = Runnable {
            idleDismissRunnable = null
            dismissPreview()
            onDismissRequested(displayedQuery)
        }
        idleDismissRunnable = task
        mainHandler.postDelayed(task, INPUT_SUGGESTION_IDLE_DISMISS_MS)
    }

    fun cancelIdleTimer() {
        idleDismissRunnable?.let(mainHandler::removeCallbacks)
        idleDismissRunnable = null
    }

    fun dispose() {
        cancelIdleTimer()
        dismissPreview()
        releaseBindings()
        itemRow.removeAllViews()
    }

    private fun bindCellImage(imageView: ImageView, item: SharedPanelItem, sizePx: Int) {
        val binding = CellBinding()
        activeBindings += binding
        PanelFirstFrameCache.get(item.id)?.let { firstFrame ->
            imageView.setImageDrawable(BitmapDrawable(hostContext.resources, firstFrame))
        }
        binding.task = imageWorker.submit {
            if (!binding.active || Thread.currentThread().isInterrupted) return@submit
            runCatching { acquireFile(item) }
                .onSuccess { lease ->
                    val firstFrame = PanelFirstFrameCache.get(item.id) ?: runCatching {
                        PanelFirstFrameCache.loadFromFile(hostContext.cacheDir, lease.file, item.id)
                    }.getOrNull()
                    mainHandler.post {
                        if (!binding.active) {
                            lease.close()
                            return@post
                        }
                        binding.lease = lease
                        if (imageView.drawable == null && firstFrame != null) {
                            imageView.setImageDrawable(BitmapDrawable(hostContext.resources, firstFrame))
                        }
                        binding.disposable = enqueueImage(imageView, lease.file, item, sizePx)
                    }
                }.onFailure { error ->
                    onLog("加载联想候选表情失败", error)
                }
        }
    }

    private fun showLongPressPreview(item: SharedPanelItem, anchor: View) {
        dismissPreview()
        val cardSize = dp(164)
        val container = FrameLayout(hostContext).apply {
            if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
            background = GradientDrawable().apply {
                setColor(tileBgColor)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), borderColor)
            }
            elevation = dp(10).toFloat()
        }
        val imageView = ImageView(hostContext).apply {
            if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
            clearColorFilter()
            scaleType = ImageView.ScaleType.FIT_CENTER
            val bottomPad = if (item.label.isNullOrBlank()) dp(8) else dp(28)
            setPadding(dp(8), dp(8), dp(8), bottomPad)
        }
        container.addView(
            imageView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        item.label?.takeIf(String::isNotBlank)?.let { labelText ->
            val labelView = TextView(hostContext).apply {
                text = labelText
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(8), dp(3), dp(8), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.argb(176, 18, 22, 30))
                    cornerRadii = floatArrayOf(
                        0f, 0f, 0f, 0f,
                        dp(15).toFloat(), dp(15).toFloat(), dp(15).toFloat(), dp(15).toFloat(),
                    )
                }
            }
            container.addView(
                labelView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ),
            )
        }
        val popup = PopupWindow(container, cardSize, cardSize, false).apply {
            isTouchable = false
            isOutsideTouchable = false
            isClippingEnabled = true
        }
        val loc = IntArray(2).also(anchor::getLocationOnScreen)
        val screenWidth = hostContext.resources.displayMetrics.widthPixels
        val x = (loc[0] + (anchor.width - cardSize) / 2).coerceIn(dp(8), (screenWidth - cardSize - dp(8)).coerceAtLeast(dp(8)))
        val y = (loc[1] - cardSize - dp(10)).coerceAtLeast(dp(16))
        runCatching {
            popup.showAtLocation(anchor, Gravity.TOP or Gravity.START, x, y)
            previewPopup = popup
        }.onFailure { error ->
            onLog("展示联想长按预览失败", error)
            return
        }
        previewTask = imageWorker.submit {
            runCatching { acquireFile(item) }
                .onSuccess { lease ->
                    mainHandler.post {
                        if (previewPopup !== popup) {
                            lease.close()
                            return@post
                        }
                        previewLease = lease
                        previewDisposable = enqueueImage(imageView, lease.file, item, 512)
                    }
                }
        }
    }

    private fun dismissPreview() {
        previewTask?.cancel(false)
        previewTask = null
        previewDisposable?.dispose()
        previewDisposable = null
        previewLease?.close()
        previewLease = null
        runCatching { previewPopup?.dismiss() }
        previewPopup = null
    }

    private fun enqueueImage(
        target: ImageView,
        file: File,
        item: SharedPanelItem,
        sizePx: Int,
    ): Disposable {
        val imageTarget = SuggestionImageViewTarget(target)
        val request = ImageRequest.Builder(hostContext)
            .data(file)
            .apply {
                if (item.animated) size(Size.ORIGINAL) else size(sizePx, sizePx)
            }
            .memoryCacheKey("suggestion:${item.id}:$sizePx")
            .memoryCachePolicy(if (item.animated) CachePolicy.DISABLED else CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(imageTarget)
            .build()
        val disposable = imageLoader.enqueue(request)
        return object : Disposable by disposable {
            override fun dispose() {
                disposable.dispose()
                imageTarget.stop()
            }
        }
    }

    private fun releaseBindings() {
        activeBindings.forEach { binding ->
            binding.active = false
            binding.task?.cancel(false)
            binding.disposable?.dispose()
            binding.lease?.close()
        }
        activeBindings.clear()
    }

    private fun dp(value: Int): Int =
        (value * hostContext.resources.displayMetrics.density + 0.5f).toInt()

    private class CellBinding(
        var active: Boolean = true,
        var task: Future<*>? = null,
        var disposable: Disposable? = null,
        var lease: PanelFileLease? = null,
    )

    private class SuggestionImageViewTarget(
        private val imageView: ImageView,
    ) : ImageViewTarget(imageView) {
        override fun onSuccess(result: Image) {
            val drawable = result.asDrawable(imageView.resources)
            (imageView.drawable as? Animatable)?.stop()
            imageView.setImageDrawable(drawable)
            (drawable as? Animatable)?.start()
        }

        fun stop() {
            (imageView.drawable as? Animatable)?.stop()
            imageView.setImageDrawable(null)
        }
    }

    companion object {
        private val loaderLock = Any()
        private var sharedLoader: ImageLoader? = null
        private val imageWorker = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "EmoRepo-Suggestion-Image").apply { isDaemon = true }
        }

        private fun sharedSuggestionImageLoader(context: Context): ImageLoader = synchronized(loaderLock) {
            sharedLoader ?: ImageLoader.Builder(context.applicationContext)
                .memoryCache { MemoryCache.Builder().maxSizeBytes(32L * 1024L * 1024L).build() }
                .components {
                    if (Build.VERSION.SDK_INT >= 28) {
                        add(AnimatedImageDecoder.Factory(enforceMinimumFrameDelay = false))
                    } else {
                        add(GifDecoder.Factory(enforceMinimumFrameDelay = false))
                    }
                }
                .build()
                .also { sharedLoader = it }
        }
    }
}
