package top.e404.emorepo.panel

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.setPadding
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import top.e404.emorepo.ipc.EmoRepoIpcContract

/**
 * QQ LSPosed 面板与 App 无障碍悬浮窗共享的表情面板核心控制器。
 * 保持 72%/92% 底部抽屉、单一纵向连续滚动、底部居中悬浮波浪快选胶囊、长按浮层大图预览、
 * 无损首帧缓存与 GIF 原尺寸播放一致体验。
 */
class SharedEmoticonPanelController(
    private val hostContext: Context,
    private val backend: EmoticonPanelBackend,
    private val onRequestDismiss: () -> Unit,
    private val dimBackdrop: Boolean = false,
    private val maxDrawerWidthPx: Int? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dark = hostContext.resources.configuration.uiMode and
        Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val foregroundColor = if (dark) Color.rgb(238, 241, 247) else Color.rgb(24, 28, 36)
    private val secondaryColor = if (dark) Color.rgb(154, 163, 178) else Color.rgb(107, 114, 128)
    private val surfaceColor = if (dark) Color.rgb(22, 25, 32) else Color.rgb(244, 246, 250)
    private val tileSurfaceColor = if (dark) Color.rgb(35, 40, 52) else Color.WHITE
    private val tileBorderColor = if (dark) Color.argb(26, 255, 255, 255) else Color.argb(20, 24, 28, 36)
    private val countChipColor = if (dark) Color.rgb(38, 44, 56) else Color.rgb(232, 236, 244)

    private val sheetHost = PanelRootFrameLayout(
        hostContext,
        ::dispatchPanelTouch,
        ::handleBackPressed,
    )
    private val drawerRoot = DrawerDismissLayout(
        hostContext,
        ::canDragDrawer,
        ::canExpandDrawer,
        ::expandDrawer,
        ::finishDrawerDrag,
    ).apply { preserveMediaColors() }
    private val topSettingsButton = ImageView(hostContext)
    private val searchBarContainer = LinearLayout(hostContext)
    private val searchInput = EditText(hostContext)
    private val searchClearButton = TextView(hostContext)
    private val contentList = RecyclerView(hostContext)
    private val verticalScrollIndicator = VerticalScrollIndicatorView(hostContext, dark)
    private val globalStatus = TextView(hostContext)
    private val globalProgress = ProgressBar(hostContext)
    private val previewOverlay = FrameLayout(hostContext)
    private val previewCard = FrameLayout(hostContext)
    private val previewImage = ImageView(hostContext).apply { preserveImageColors() }
    private val previewLabel = TextView(hostContext)
    private val previewProgress = ProgressBar(hostContext)
    private val packScrubOverlay = PackScrubOverlay(
        context = hostContext,
        dark = dark,
        foregroundColor = foregroundColor,
        loadStaticCover = ::loadStaticScrubCover,
    )
    private val touchSlop = ViewConfiguration.get(hostContext).scaledTouchSlop
    private val minFlingVelocity = ViewConfiguration.get(hostContext).scaledMinimumFlingVelocity.toFloat()

    private val destroyed = AtomicBoolean(false)
    private val sending = AtomicBoolean(false)
    private val imageLoader = sharedPanelImageLoader(hostContext)

    private var revision = 0L
    private var packs: List<SharedPanelPack> = emptyList()
    private var panelColumns = DEFAULT_PANEL_COLUMNS
    private var panelScrubWidthPercent = DEFAULT_SCRUB_WIDTH_PERCENT
    private var contentAdapter: PanelContentAdapter? = null
    private var contentLayoutManager: GridLayoutManager? = null
    private var collapsedExpanded = false
    private var activePackPosition = RecyclerView.NO_POSITION
    private var drawerState = DrawerState.COLLAPSED
    private var previewGeneration = 0
    private var previewDisposable: Disposable? = null
    private var touchPreviewActive = false
    private var touchPreviewPosition = RecyclerView.NO_POSITION
    private var previewEndedAt = 0L
    private val previewPreloadTasks = mutableListOf<Future<*>>()
    private var autoExpandPending = false
    private var scrubBarTouchActive = false
    private var iconRowCandidate = false
    private var iconRowCaughtCoast = false
    private var iconRowScrollActive = false
    private var packScrubActive = false
    private var scrubDownX = 0f
    private var scrubDownY = 0f
    private var scrubSelectedIndex = RecyclerView.NO_POSITION
    private var iconRowVelocityTracker: VelocityTracker? = null
    private var pendingScrubGridScroll: Runnable? = null
    private var pendingVerticalIndicatorDim: Runnable? = null
    private var verticalScrollDragActive = false
    private var verticalTrackCandidate = false
    private var verticalTrackDownX = 0f
    private var verticalTrackDownY = 0f
    private var verticalDragGrabOffsetY = 0f
    private var lastVerticalDragProgress = 0f
    private var keyboardInset = 0
    private var scrubPackPositions: List<Int> = emptyList()

    val rootView: View
        get() = sheetHost

    init {
        buildContent()
    }

    fun start() {
        loadPacks()
    }

    fun dispatchTouchPreviewMotion(event: MotionEvent): Boolean {
        if (touchPreviewActive) {
            handleTouchPreviewMotion(event)
            return true
        }
        return false
    }

    /**
     * 面板根容器统一触摸分发：
     * 1. 长按大图预览中优先处理预览拖动；
     * 2. 落点在下方手柄热区立刻进入超大波浪全局快选；
     * 3. 落点在上方图标行支持 1:1 直接左右滑动（实时同步底栏滑块与上方网格）及轻点切包；
     * 4. 落点在右侧纵向滑块或边缘支持拖动快速滚动全列表。
     */
    private fun dispatchPanelTouch(event: MotionEvent): Boolean {
        if (touchPreviewActive) {
            handleTouchPreviewMotion(event)
            return true
        }
        if (packScrubActive) {
            handlePackScrubMotion(event)
            return true
        }
        if (iconRowScrollActive) {
            handleIconRowScrollMotion(event)
            return true
        }
        if (verticalScrollDragActive) {
            handleVerticalScrollDragMotion(event)
            return true
        }
        if (packs.isEmpty()) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                verticalTrackCandidate = false
                if (packScrubOverlay.isPointInHandleArea(event.rawX, event.rawY)) {
                    contentList.stopScroll()
                    scrubBarTouchActive = true
                    beginPackScrub(event.rawX)
                    return true
                }
                if (packScrubOverlay.isPointInIconRowArea(event.rawX, event.rawY)) {
                    contentList.stopScroll()
                    scrubBarTouchActive = true
                    iconRowCandidate = true
                    iconRowCaughtCoast = packScrubOverlay.stopDirectScrollCoast()
                    scrubDownX = event.rawX
                    scrubDownY = event.rawY
                    iconRowVelocityTracker?.recycle()
                    iconRowVelocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    return true
                }
                if (verticalScrollIndicator.isPointOnThumb(event.rawX, event.rawY)) {
                    beginVerticalScrollDrag(event.rawY, preserveGrabOffset = true)
                    return true
                }
                if (verticalScrollIndicator.isPointOnTrack(event.rawX, event.rawY)) {
                    verticalTrackCandidate = true
                    verticalTrackDownX = event.rawX
                    verticalTrackDownY = event.rawY
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (iconRowCandidate) {
                    iconRowVelocityTracker?.addMovement(event)
                    val dx = kotlin.math.abs(event.rawX - scrubDownX)
                    val dy = kotlin.math.abs(event.rawY - scrubDownY)
                    if (dx >= touchSlop * SCRUB_START_SLOP_RATIO && dx >= dy * SCRUB_HORIZONTAL_BIAS) {
                        beginIconRowDirectScroll(event.rawX)
                        return true
                    }
                    if (dy >= touchSlop * 2.5f && dy > dx * 2f) {
                        iconRowCandidate = false
                        scrubBarTouchActive = false
                        recycleIconRowVelocityTracker()
                    }
                    return true
                }
                if (verticalTrackCandidate) {
                    val dx = kotlin.math.abs(event.rawX - verticalTrackDownX)
                    val dy = kotlin.math.abs(event.rawY - verticalTrackDownY)
                    if (dy >= touchSlop * VERTICAL_DRAG_START_SLOP_RATIO && dy >= dx) {
                        verticalTrackCandidate = false
                        cancelDrawerTouch(event)
                        beginVerticalScrollDrag(event.rawY, preserveGrabOffset = false)
                        return true
                    }
                    if (dx >= touchSlop * 1.5f && dx > dy * 1.5f) {
                        verticalTrackCandidate = false
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                verticalTrackCandidate = false
                if (iconRowCandidate) {
                    val isTap = event.actionMasked == MotionEvent.ACTION_UP
                    val caughtCoast = iconRowCaughtCoast
                    iconRowCandidate = false
                    iconRowCaughtCoast = false
                    scrubBarTouchActive = false
                    recycleIconRowVelocityTracker()
                    if (caughtCoast) {
                        // 轻点刹停惯性滑行后就近吸附到当前正中包，避免误跳到其他包。
                        packScrubOverlay.endDirectScroll(
                            velocityXPxPerSec = 0f,
                            minFlingVelocityPxPerSec = minFlingVelocity,
                            onPackCrossed = { crossedIndex ->
                                if (!destroyed.get()) onScrubTargetChanged(crossedIndex)
                            },
                            onSettled = { settledIndex ->
                                if (destroyed.get()) return@endDirectScroll
                                val position = scrubPackPositions.getOrNull(settledIndex) ?: return@endDirectScroll
                                activePackPosition = position
                                val headerPosition = contentAdapter?.headerPositionForPack(position)
                                if (headerPosition != null) {
                                    contentLayoutManager?.scrollToPositionWithOffset(headerPosition, 0)
                                    updateVerticalScrollIndicatorForPosition(
                                        firstVisiblePosition = headerPosition,
                                        firstVisibleTopPx = 0,
                                        emphasize = true,
                                    )
                                }
                                startPreviewPreload(
                                    contentAdapter?.itemsForPack(position).orEmpty(),
                                    packs[position].displayName,
                                )
                            },
                        )
                    } else if (isTap) {
                        packScrubOverlay.hitTestPack(event.rawX)?.let { hitIndex ->
                            scrubPackPositions.getOrNull(hitIndex)?.let { position ->
                                packScrubOverlay.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                selectPack(position, revealScrollIndicator = true)
                            }
                        }
                    }
                    return true
                }
                scrubBarTouchActive = false
            }
        }
        return false
    }

    /** 跨应用拖放开始瞬间隐去遮罩与抽屉视觉，使界面呈现点击即收起效果。 */
    fun hideVisualsForDrag() {
        finishPackScrub()
        finishVerticalScrollDrag(preloadLandingPack = false)
        sheetHost.setBackgroundColor(Color.TRANSPARENT)
        drawerRoot.alpha = 0f
        packScrubOverlay.view.alpha = 0f
        packScrubOverlay.setModeVisible(false)
        previewOverlay.visibility = View.GONE
    }

    fun dispose() {
        if (!destroyed.compareAndSet(false, true)) return
        hideKeyboard()
        finishPackScrub()
        finishVerticalScrollDrag(preloadLandingPack = false)
        hideVerticalScrollIndicator()
        packScrubOverlay.dispose()
        finishTouchPreview("面板关闭")
        stopPreviewPreload()
        contentAdapter?.dispose()
    }

    private fun handleBackPressed() {
        when {
            searchInput.hasFocus() -> hideKeyboard()
            searchInput.text.isNotEmpty() -> searchInput.setText("")
            else -> onRequestDismiss()
        }
    }

    private fun buildContent() {
        drawerRoot.orientation = LinearLayout.VERTICAL
        drawerRoot.isClickable = true
        drawerRoot.setPadding(0, dp(4), 0, 0)
        drawerRoot.background = topRoundedBackground(surfaceColor, dp(22).toFloat())

        val headerBar = FrameLayout(hostContext)
        headerBar.addView(
            View(hostContext).apply {
                background = roundedBackground(
                    if (dark) Color.argb(72, 255, 255, 255) else Color.argb(56, 24, 28, 36),
                    dp(2).toFloat(),
                )
            },
            FrameLayout.LayoutParams(dp(38), dp(4), Gravity.CENTER),
        )
        topSettingsButton.apply {
            setImageDrawable(SettingsGearDrawable(secondaryColor))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(7), dp(4), dp(7), dp(4))
            contentDescription = "打开 EmoRepo 设置"
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { backend.onOpenSettings(onRequestDismiss) }
        }
        headerBar.addView(
            topSettingsButton,
            FrameLayout.LayoutParams(dp(34), dp(26), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(10)
            },
        )
        drawerRoot.addView(
            headerBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(26)).apply {
                topMargin = dp(2)
            },
        )

        buildSearchBar()
        drawerRoot.addView(
            searchBarContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                topMargin = dp(6)
                bottomMargin = dp(4)
            },
        )

        val content = FrameLayout(hostContext)
        contentList.itemAnimator = null
        contentList.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        contentList.setPadding(
            dp(CONTENT_SIDE_PADDING_DP),
            0,
            dp(CONTENT_SIDE_PADDING_DP),
            dp(PackScrubOverlay.CONTENT_BOTTOM_CLEARANCE_DP),
        )
        contentList.clipToPadding = false
        contentList.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val widthChanged = (right - left) != (oldRight - oldLeft) && (right - left) > 0
            val heightChanged = (bottom - top) != (oldBottom - oldTop) && (bottom - top) > 0
            if (widthChanged || heightChanged) {
                contentList.post {
                    if (destroyed.get()) return@post
                    if (widthChanged) contentAdapter?.notifyDataSetChanged()
                    contentAdapter?.refreshTrailingSpace()
                    if (!packScrubActive && !iconRowScrollActive && !verticalScrollDragActive) {
                        updateVerticalScrollIndicator(emphasize = false)
                    }
                }
            }
        }
        contentList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 && !verticalScrollDragActive) {
                    syncActivePackFromScroll()
                    maybeAutoExpandCollapsed(dy)
                    updateVerticalScrollIndicator(emphasize = true)
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && !verticalScrollDragActive) {
                    updateVerticalScrollIndicator(emphasize = true)
                }
            }
        })
        content.addView(
            contentList,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        content.addView(
            verticalScrollIndicator,
            FrameLayout.LayoutParams(
                dp(VERTICAL_INDICATOR_WIDTH_DP),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END,
            ),
        )
        globalStatus.gravity = Gravity.CENTER
        globalStatus.textSize = 16f
        globalStatus.setTextColor(secondaryColor)
        globalStatus.setPadding(dp(24))
        content.addView(
            globalStatus,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        content.addView(globalProgress, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        drawerRoot.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val drawerWidth = resolvedDrawerWidthLayoutParam()

        if (dimBackdrop) {
            sheetHost.setBackgroundColor(Color.argb(132, 0, 0, 0))
        }
        sheetHost.isClickable = true
        sheetHost.isFocusable = true
        sheetHost.isFocusableInTouchMode = true
        sheetHost.setOnClickListener { onRequestDismiss() }
        sheetHost.addView(
            drawerRoot,
            FrameLayout.LayoutParams(
                drawerWidth,
                drawerHeight(EXPANDED_HEIGHT_RATIO),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )
        drawerRoot.translationY = collapsedDrawerOffset()
        sheetHost.addView(
            packScrubOverlay.view,
            FrameLayout.LayoutParams(
                drawerWidth,
                dp(SCRUB_OVERLAY_HEIGHT_DP),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ),
        )
        buildTouchPreview()
        sheetHost.addView(
            previewOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        ViewCompat.setOnApplyWindowInsetsListener(sheetHost) { _, insets ->
            keyboardInset = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            resizeDrawerForKeyboard()
            insets
        }
        sheetHost.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) resizeDrawerForKeyboard()
        }
        showGlobalStatus("正在读取 EmoRepo…", loading = true)
        sheetHost.requestFocus()
    }

    private fun resizeDrawerForKeyboard() {
        if (sheetHost.height == 0) return
        val screenHeight = hostContext.resources.displayMetrics.heightPixels
        val obscured = if (keyboardInset == 0) 0 else
            (sheetHost.height - (screenHeight - keyboardInset)).coerceAtLeast(0)
        if (sheetHost.paddingBottom != obscured) sheetHost.setPadding(0, 0, 0, obscured)
        val height = minOf(drawerHeight(EXPANDED_HEIGHT_RATIO), (sheetHost.height - obscured).coerceAtLeast(1))
        val params = drawerRoot.layoutParams
        if (params.height != height) {
            params.height = height
            drawerRoot.layoutParams = params
        }
    }

    private fun buildTouchPreview() {
        previewOverlay.visibility = View.GONE
        previewOverlay.isClickable = false
        previewOverlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        previewCard.apply {
            background = GradientDrawable().apply {
                setColor(tileSurfaceColor)
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), tileBorderColor)
            }
            elevation = dp(12).toFloat()
        }
        previewImage.scaleType = ImageView.ScaleType.FIT_CENTER
        previewImage.setPadding(dp(10))
        previewCard.addView(
            previewImage,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        previewLabel.apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            textSize = 12.5f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), dp(4), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.argb(176, 18, 22, 30))
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(17).toFloat(), dp(17).toFloat(), dp(17).toFloat(), dp(17).toFloat(),
                )
            }
        }
        previewCard.addView(
            previewLabel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        previewCard.addView(previewProgress, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
        previewOverlay.addView(
            previewCard,
            FrameLayout.LayoutParams(
                dp(PREVIEW_CARD_SIZE_DP),
                dp(PREVIEW_CARD_SIZE_DP),
                Gravity.TOP or Gravity.START,
            ),
        )
    }

    private fun loadPacks() {
        val cached = backend.cacheStore.currentSnapshot()
        if (cached != null) applyPanelSnapshot(cached)
        refreshPanelSnapshot(hasVisibleCache = cached != null)
    }

    private fun refreshPanelSnapshot(hasVisibleCache: Boolean) {
        metadataWorker.execute {
            runCatching { backend.loadSnapshot() }
                .onSuccess { snapshot ->
                    val previous = backend.cacheStore.updateSnapshot(snapshot)
                    mainHandler.post {
                        if (destroyed.get()) return@post
                        if (previous != snapshot) applyPanelSnapshot(snapshot)
                    }
                }.onFailure { error ->
                    mainHandler.post {
                        if (destroyed.get()) return@post
                        if (hasVisibleCache) {
                            backend.log("表情面板后台刷新失败，继续使用进程缓存", error)
                        } else {
                            showGlobalError(error.message ?: "EmoRepo 仓库读取失败", ::loadPacks)
                        }
                    }
                }
        }
    }

    private fun applyPanelSnapshot(snapshot: SharedPanelSnapshot) {
        panelColumns = snapshot.columns
        panelScrubWidthPercent = snapshot.scrubWidthPercent.coerceIn(
            MINIMUM_SCRUB_WIDTH_PERCENT,
            MAXIMUM_SCRUB_WIDTH_PERCENT,
        )
        revision = snapshot.revision
        applyDrawerWidth()
        packScrubOverlay.setWidthPercent(panelScrubWidthPercent)
        packs = orderSharedPanelPacksForBrowsing(
            snapshot.packs.filter { pack ->
                pack.id == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID || pack.itemCount > 0
            },
        )
        if (packs.isEmpty()) {
            showGlobalError("EmoRepo 暂时没有表情包", ::loadPacks)
        } else {
            showContent()
            bindPacks()
        }
    }

    private fun resolvedDrawerWidthPx(): Int {
        val screenWidth = hostContext.resources.displayMetrics.widthPixels
        val limit = maxDrawerWidthPx ?: dp(MAX_DRAWER_WIDTH_DP)
        return minOf(screenWidth, limit).coerceAtLeast(1)
    }

    private fun resolvedDrawerWidthLayoutParam(): Int {
        val screenWidth = hostContext.resources.displayMetrics.widthPixels
        val limit = maxDrawerWidthPx ?: dp(MAX_DRAWER_WIDTH_DP)
        return if (screenWidth <= limit) {
            ViewGroup.LayoutParams.MATCH_PARENT
        } else {
            limit
        }
    }

    private fun applyDrawerWidth() {
        val targetWidth = resolvedDrawerWidthLayoutParam()
        listOf(drawerRoot, packScrubOverlay.view).forEach { target ->
            val lp = target.layoutParams as? FrameLayout.LayoutParams ?: return@forEach
            if (lp.width != targetWidth) {
                lp.width = targetWidth
                target.layoutParams = lp
            }
        }
    }

    private fun bindPacks() {
        contentAdapter?.dispose()
        collapsedExpanded = false
        val adapter = PanelContentAdapter(packs).also { contentAdapter = it }
        val layoutManager = GridLayoutManager(hostContext, panelColumns).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int =
                    if (adapter.isHeader(position)) panelColumns else 1
            }
        }
        contentLayoutManager = layoutManager
        contentList.layoutManager = layoutManager
        contentList.adapter = adapter
        adapter.loadVisibleSections()
        val initial = visibleSharedPanelPackPositions(packs, collapsedExpanded).firstOrNull() ?: 0
        scrubPackPositions = emptyList()
        packScrubOverlay.setModeVisible(false)
        activePackPosition = initial
        searchBarContainer.visibility = View.VISIBLE
        topSettingsButton.visibility = View.VISIBLE
        adapter.updateSearchQuery(searchInput.text.toString())
        if (!adapter.isFiltering) selectPack(initial)
        contentList.post {
            if (destroyed.get()) return@post
            adapter.refreshTrailingSpace()
            updateVerticalScrollIndicator(emphasize = false)
        }
    }

    private fun buildSearchBar() {
        searchBarContainer.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        searchInput.apply {
            hint = "搜索表情名称、拼音首字母或包名"
            textSize = 14f
            setTextColor(foregroundColor)
            setHintTextColor(secondaryColor)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(tileSurfaceColor)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), tileBorderColor)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchClearButton.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                    contentAdapter?.updateSearchQuery(s?.toString().orEmpty())
                }
            })
            setOnFocusChangeListener { _, focused ->
                if (focused) expandDrawer()
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
        }
        searchClearButton.apply {
            text = "清空"
            visibility = View.GONE
            textSize = 14f
            setTextColor(secondaryColor)
            setPadding(dp(12), dp(8), dp(4), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { searchInput.setText("") }
        }
        searchBarContainer.addView(
            searchInput,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        searchBarContainer.addView(
            searchClearButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = hostContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
            searchInput.clearFocus()
        }
    }

    private fun updateScrubPacks(positions: List<Int>) {
        if (scrubPackPositions == positions) return
        finishPackScrub()
        scrubPackPositions = positions
        if (activePackPosition !in positions) {
            activePackPosition = positions.firstOrNull() ?: RecyclerView.NO_POSITION
        }
        packScrubOverlay.setPacks(positions.map(packs::get), positions.indexOf(activePackPosition))
        packScrubOverlay.setModeVisible(positions.isNotEmpty())
        updateContentListPadding()
    }

    /**
     * 同步列表底部净空：
     * - 顶部 padding 恒为 0，确保定位到目标表情包标题时顶部严丝合缝，不露上一套表情底部；
     * - 底部 padding = 悬浮胶囊净空 + 抽屉收起态伸出屏幕外的高度，保证可视区高度与末尾留白精确匹配。
     */
    private fun updateContentListPadding() {
        val baseBottom = if (scrubPackPositions.isEmpty()) dp(16) else dp(PackScrubOverlay.CONTENT_BOTTOM_CLEARANCE_DP)
        val hiddenBottom = if (drawerState == DrawerState.COLLAPSED) {
            collapsedDrawerOffset().toInt().coerceAtLeast(0)
        } else {
            0
        }
        contentList.setPadding(
            dp(CONTENT_SIDE_PADDING_DP),
            0,
            dp(CONTENT_SIDE_PADDING_DP),
            baseBottom + hiddenBottom,
        )
        contentAdapter?.refreshTrailingSpace()
        updateVerticalScrollIndicator(emphasize = false)
    }

    private fun verticalScrollTrackBounds(): Pair<Float, Float> {
        val top = dp(VERTICAL_INDICATOR_MARGIN_DP).toFloat()
        val bottom = (verticalScrollIndicator.height - contentList.paddingBottom - dp(VERTICAL_INDICATOR_MARGIN_DP))
            .toFloat()
        return top to bottom
    }

    private fun currentScrollSections(): List<PanelScrollSection> =
        contentAdapter?.buildScrollSections().orEmpty()

    private fun currentScrollMetrics(sections: List<PanelScrollSection>): PanelScrollMetrics {
        val viewport = (contentList.height - contentList.paddingTop - contentList.paddingBottom).coerceAtLeast(0)
        return computePanelScrollMetrics(
            sections = sections,
            columns = panelColumns,
            headerHeightPx = dp(CONTENT_HEADER_HEIGHT_DP),
            rowHeightPx = cellSize() + dp(CELL_MARGIN_DP) * 2,
            footerHeightPx = contentAdapter?.currentTrailingSpaceHeight() ?: 0,
            viewportHeightPx = viewport,
        )
    }

    private fun updateVerticalScrollIndicator(emphasize: Boolean) {
        val layoutManager = contentLayoutManager
        if (destroyed.get() || contentList.visibility != View.VISIBLE || verticalScrollIndicator.height <= 0 || layoutManager == null) {
            hideVerticalScrollIndicator()
            return
        }
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
            .takeIf { it != RecyclerView.NO_POSITION } ?: 0
        val firstView = layoutManager.findViewByPosition(firstVisible)
        val firstTop = if (firstView != null) firstView.top - contentList.paddingTop else 0
        updateVerticalScrollIndicatorForPosition(
            firstVisiblePosition = firstVisible,
            firstVisibleTopPx = firstTop,
            emphasize = emphasize,
        )
    }

    /** 按已知目标条目与偏移同帧更新右侧滚动条，使底栏点击/拖动切包时零延迟联动。 */
    private fun updateVerticalScrollIndicatorForPosition(
        firstVisiblePosition: Int,
        firstVisibleTopPx: Int,
        emphasize: Boolean,
    ) {
        if (destroyed.get() || contentList.visibility != View.VISIBLE || verticalScrollIndicator.height <= 0) {
            hideVerticalScrollIndicator()
            return
        }
        val adapter = contentAdapter
        val sections = currentScrollSections()
        if (adapter == null || sections.isEmpty()) {
            hideVerticalScrollIndicator()
            return
        }
        val metrics = currentScrollMetrics(sections)
        val viewport = (contentList.height - contentList.paddingTop - contentList.paddingBottom).coerceAtLeast(0)
        val (trackTop, trackBottom) = verticalScrollTrackBounds()
        if (metrics.maxScrollOffsetPx <= 0 || viewport <= 0) {
            hideVerticalScrollIndicator()
            return
        }
        val scrollOffset = resolvePanelScrollOffsetPx(
            sections = sections,
            columns = panelColumns,
            headerHeightPx = dp(CONTENT_HEADER_HEIGHT_DP),
            rowHeightPx = cellSize() + dp(CELL_MARGIN_DP) * 2,
            footerAdapterPosition = adapter.footerAdapterPosition(),
            firstVisiblePosition = firstVisiblePosition,
            firstVisibleTopPx = firstVisibleTopPx,
            maxScrollOffsetPx = metrics.maxScrollOffsetPx,
        )
        val spec = computeVerticalScrollIndicatorSpec(
            scrollOffset = scrollOffset,
            scrollExtent = viewport,
            scrollRange = metrics.totalHeightPx,
            trackTopPx = trackTop,
            trackBottomPx = trackBottom,
            minThumbHeightPx = dp(VERTICAL_INDICATOR_MIN_THUMB_DP).toFloat(),
        )
        if (spec == null) {
            hideVerticalScrollIndicator()
            return
        }
        verticalScrollIndicator.updateSpec(spec, trackTop, trackBottom)
        if (verticalScrollDragActive) return
        if (emphasize) {
            emphasizeVerticalScrollIndicator()
        } else if (pendingVerticalIndicatorDim == null && verticalScrollIndicator.alpha < 0.05f) {
            verticalScrollIndicator.alpha = VERTICAL_INDICATOR_IDLE_ALPHA
        }
    }

    private fun emphasizeVerticalScrollIndicator() {
        pendingVerticalIndicatorDim?.let(mainHandler::removeCallbacks)
        verticalScrollIndicator.animate().cancel()
        if (verticalScrollIndicator.alpha < VERTICAL_INDICATOR_ACTIVE_ALPHA - 0.01f) {
            verticalScrollIndicator.animate()
                .alpha(VERTICAL_INDICATOR_ACTIVE_ALPHA)
                .setDuration(VERTICAL_INDICATOR_FADE_IN_MS)
                .start()
        }
        val settleIdle = Runnable {
            pendingVerticalIndicatorDim = null
            if (destroyed.get() || verticalScrollDragActive) return@Runnable
            verticalScrollIndicator.animate()
                .alpha(VERTICAL_INDICATOR_IDLE_ALPHA)
                .setDuration(VERTICAL_INDICATOR_FADE_OUT_MS)
                .start()
        }
        pendingVerticalIndicatorDim = settleIdle
        mainHandler.postDelayed(settleIdle, VERTICAL_INDICATOR_HIDE_DELAY_MS)
    }

    private fun hideVerticalScrollIndicator() {
        pendingVerticalIndicatorDim?.let(mainHandler::removeCallbacks)
        pendingVerticalIndicatorDim = null
        verticalScrollIndicator.animate().cancel()
        verticalScrollIndicator.alpha = 0f
        verticalScrollIndicator.setDragging(false)
        verticalScrollIndicator.updateSpec(null, 0f, 0f)
    }

    private fun cancelDrawerTouch(sourceEvent: MotionEvent) {
        val cancel = MotionEvent.obtain(sourceEvent).apply { action = MotionEvent.ACTION_CANCEL }
        try {
            drawerRoot.dispatchTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun beginVerticalScrollDrag(rawY: Float, preserveGrabOffset: Boolean) {
        val currentSpec = verticalScrollIndicator.currentSpec ?: return
        verticalScrollDragActive = true
        verticalTrackCandidate = false
        contentList.stopScroll()
        stopPreviewPreload()
        pendingVerticalIndicatorDim?.let(mainHandler::removeCallbacks)
        pendingVerticalIndicatorDim = null
        verticalScrollIndicator.animate().cancel()
        verticalScrollIndicator.alpha = 1f
        verticalScrollIndicator.setDragging(true)

        val localY = verticalScrollIndicator.toLocalY(rawY)
        val thumbCenterY = currentSpec.thumbTopPx + currentSpec.thumbHeightPx / 2f
        verticalDragGrabOffsetY = if (preserveGrabOffset) localY - thumbCenterY else 0f
        applyVerticalScrollDragY(rawY)
    }

    private fun handleVerticalScrollDragMotion(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> applyVerticalScrollDragY(event.rawY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishVerticalScrollDrag(preloadLandingPack = true)
        }
    }

    private fun applyVerticalScrollDragY(rawY: Float) {
        val adapter = contentAdapter ?: return
        val layoutManager = contentLayoutManager ?: return
        val sections = currentScrollSections()
        if (sections.isEmpty()) return
        val metrics = currentScrollMetrics(sections)
        val viewport = (contentList.height - contentList.paddingTop - contentList.paddingBottom).coerceAtLeast(0)
        if (metrics.maxScrollOffsetPx <= 0 || viewport <= 0) return

        val (trackTop, trackBottom) = verticalScrollTrackBounds()
        val existingThumbHeight = verticalScrollIndicator.currentSpec?.thumbHeightPx
            ?: dp(VERTICAL_INDICATOR_MIN_THUMB_DP).toFloat()
        val localY = verticalScrollIndicator.toLocalY(rawY)
        val targetThumbCenterY = localY - verticalDragGrabOffsetY
        val progress = mapVerticalDragCenterYToProgress(
            thumbCenterYPx = targetThumbCenterY,
            trackTopPx = trackTop,
            trackBottomPx = trackBottom,
            thumbHeightPx = existingThumbHeight,
        )
        lastVerticalDragProgress = progress

        val targetOffset = (progress * metrics.maxScrollOffsetPx).toInt().coerceIn(0, metrics.maxScrollOffsetPx)
        val spec = computeVerticalScrollIndicatorSpec(
            scrollOffset = targetOffset,
            scrollExtent = viewport,
            scrollRange = metrics.totalHeightPx,
            trackTopPx = trackTop,
            trackBottomPx = trackBottom,
            minThumbHeightPx = dp(VERTICAL_INDICATOR_MIN_THUMB_DP).toFloat(),
        )
        if (spec != null) {
            verticalScrollIndicator.updateSpec(spec, trackTop, trackBottom)
        }

        val targetPos = resolvePanelScrollPositionForProgress(
            sections = sections,
            columns = panelColumns,
            headerHeightPx = dp(CONTENT_HEADER_HEIGHT_DP),
            rowHeightPx = cellSize() + dp(CELL_MARGIN_DP) * 2,
            footerAdapterPosition = adapter.footerAdapterPosition(),
            maxScrollOffsetPx = metrics.maxScrollOffsetPx,
            progress = progress,
        ) ?: return
        layoutManager.scrollToPositionWithOffset(targetPos.adapterPosition, targetPos.offsetPx)
        adapter.packPositionAt(targetPos.adapterPosition)?.let { packPos ->
            activatePack(packPos, preload = false)
        }
    }

    private fun finishVerticalScrollDrag(preloadLandingPack: Boolean) {
        if (!verticalScrollDragActive) return
        verticalScrollDragActive = false
        verticalTrackCandidate = false
        verticalDragGrabOffsetY = 0f
        verticalScrollIndicator.setDragging(false)
        emphasizeVerticalScrollIndicator()
        if (preloadLandingPack && activePackPosition in packs.indices) {
            startPreviewPreload(
                contentAdapter?.itemsForPack(activePackPosition).orEmpty(),
                packs[activePackPosition].displayName,
            )
        }
        if (preloadLandingPack &&
            lastVerticalDragProgress >= 0.99f &&
            contentAdapter?.isFiltering != true &&
            !collapsedExpanded &&
            packs.any(SharedPanelPack::collapsed)
        ) {
            contentList.post {
                if (!destroyed.get() && !collapsedExpanded) {
                    updateCollapsedExpanded(expanded = true, preserveAnchor = true)
                }
            }
        }
    }

    private fun selectPack(
        position: Int,
        preload: Boolean = true,
        revealScrollIndicator: Boolean = false,
    ) {
        if (position !in packs.indices) return
        if (contentAdapter?.isFiltering != true && packs[position].collapsed && !collapsedExpanded) {
            updateCollapsedExpanded(expanded = true, preserveAnchor = false)
        }
        val adapterPosition = contentAdapter?.headerPositionForPack(position) ?: return
        activatePack(position, preload = preload)
        val layoutManager = contentLayoutManager ?: return
        layoutManager.scrollToPositionWithOffset(adapterPosition, 0)
        updateVerticalScrollIndicatorForPosition(
            firstVisiblePosition = adapterPosition,
            firstVisibleTopPx = 0,
            emphasize = revealScrollIndicator,
        )
    }

    private fun activatePack(position: Int, preload: Boolean = true) {
        // 仅在真正切换到新表情包时联动底栏，避免同一表情包内滚动导致底栏反复微调。
        if (position !in packs.indices || activePackPosition == position) return
        activePackPosition = position
        if (preload) {
            startPreviewPreload(contentAdapter?.itemsForPack(position).orEmpty(), packs[position].displayName)
        }
        scrubPackPositions.indexOf(position).takeIf { it >= 0 }?.let {
            packScrubOverlay.selectIdlePack(it, animate = true)
        }
    }

    private fun syncActivePackFromScroll() {
        // 用户正在操作底部图标行（含惯性滑行）或手柄快选时，禁止上方惯性回调抢占选中态与底栏位置。
        if (scrubBarTouchActive || packScrubActive || iconRowScrollActive || packScrubOverlay.isDirectScrollCoasting) return
        val first = contentLayoutManager?.findFirstVisibleItemPosition()
            ?.takeIf { it != RecyclerView.NO_POSITION } ?: return
        contentAdapter?.packPositionAt(first)?.let(::activatePack)
    }

    private fun maybeAutoExpandCollapsed(verticalDelta: Int) {
        if (contentAdapter?.isFiltering == true) return
        val layoutManager = contentLayoutManager ?: return
        val adapter = contentAdapter ?: return
        if (!autoExpandPending &&
            shouldAutoExpandSharedCollapsed(
                collapsedExpanded = collapsedExpanded,
                hasCollapsedPacks = packs.any(SharedPanelPack::collapsed),
                userScrollActive = contentList.scrollState != RecyclerView.SCROLL_STATE_IDLE,
                verticalDelta = verticalDelta,
                lastVisiblePosition = layoutManager.findLastVisibleItemPosition(),
                lastContentPosition = adapter.lastContentPosition(),
            )
        ) {
            autoExpandPending = true
            contentList.post {
                autoExpandPending = false
                if (destroyed.get() || collapsedExpanded) return@post
                backend.log("纵向滚动到普通分组末尾，自动展开折叠表情包")
                updateCollapsedExpanded(expanded = true)
            }
        }
    }

    private fun updateCollapsedExpanded(
        expanded: Boolean,
        preserveAnchor: Boolean = true,
    ) {
        if (collapsedExpanded == expanded) return
        collapsedExpanded = expanded
        contentAdapter?.setCollapsedExpanded(expanded, preserveAnchor = preserveAnchor)
        if (!expanded && packs.getOrNull(activePackPosition)?.collapsed == true) stopPreviewPreload()
    }

    private fun canDragDrawer(touchY: Float): Boolean {
        if (contentList.top > 0 && touchY < contentList.top) return true
        return !contentList.canScrollVertically(-1)
    }

    private fun canExpandDrawer(): Boolean = drawerState == DrawerState.COLLAPSED

    private fun expandDrawer() {
        if (drawerState != DrawerState.COLLAPSED) return
        animateDrawerState(DrawerState.EXPANDED)
    }

    private fun finishDrawerDrag(distance: Float, velocityY: Float) {
        val shouldAdvance = distance >= drawerHeight(COLLAPSED_HEIGHT_RATIO) * DRAWER_CLOSE_RATIO ||
            velocityY >= DRAWER_CLOSE_VELOCITY
        if (!shouldAdvance) {
            animateDrawerState(drawerState)
        } else if (drawerState == DrawerState.EXPANDED) {
            animateDrawerState(DrawerState.COLLAPSED)
        } else {
            drawerRoot.animate()
                .translationY(drawerRoot.height.toFloat())
                .setDuration(DRAWER_CLOSE_DURATION_MS)
                .withEndAction(onRequestDismiss)
                .start()
            packScrubOverlay.view.animate()
                .translationY(packScrubOverlay.view.height.toFloat())
                .setDuration(DRAWER_CLOSE_DURATION_MS)
                .start()
        }
    }

    private fun animateDrawerState(targetState: DrawerState) {
        drawerState = targetState
        updateContentListPadding()
        drawerRoot.animate().cancel()
        val targetTranslation = if (targetState == DrawerState.EXPANDED) 0f else collapsedDrawerOffset()
        drawerRoot.animate()
            .translationY(targetTranslation)
            .setDuration(DRAWER_RESIZE_DURATION_MS)
            .start()
    }

    private fun collapsedDrawerOffset(): Float =
        (drawerHeight(EXPANDED_HEIGHT_RATIO) - drawerHeight(COLLAPSED_HEIGHT_RATIO)).toFloat()

    private fun drawerHeight(ratio: Float): Int =
        (hostContext.resources.displayMetrics.heightPixels * ratio).toInt()

    private fun selectItem(item: SharedPanelItem, anchor: View) {
        if (!sending.compareAndSet(false, true)) return
        if (searchInput.hasFocus()) hideKeyboard()
        backend.onItemSelected(item, anchor, onRequestDismiss)
    }

    private fun showTouchPreview(item: SharedPanelItem, anchor: View) {
        val requestGeneration = ++previewGeneration
        positionTouchPreview(anchor)
        previewDisposable?.dispose()
        previewDisposable = null
        previewImage.setImageDrawable(null)
        previewImage.contentDescription = item.label?.takeIf(String::isNotBlank) ?: "表情预览"
        val labelText = item.label?.takeIf(String::isNotBlank)
        if (labelText != null) {
            previewLabel.text = labelText
            previewLabel.visibility = View.VISIBLE
            previewImage.setPadding(dp(10), dp(10), dp(10), dp(30))
        } else {
            previewLabel.text = ""
            previewLabel.visibility = View.GONE
            previewImage.setPadding(dp(10))
        }
        previewProgress.visibility = View.VISIBLE
        previewOverlay.visibility = View.VISIBLE
        imageWorker.execute {
            runCatching { backend.acquireFile(item) }
                .onSuccess { lease ->
                    mainHandler.post {
                        if (destroyed.get() || requestGeneration != previewGeneration) {
                            lease.close()
                            return@post
                        }
                        previewDisposable = LeaseDisposable(
                            loadItemImage(
                                target = previewImage,
                                file = lease.file,
                                item = item,
                                size = PREVIEW_SIZE_PX,
                                preserveAnimatedSourceSize = false,
                            ),
                            lease,
                        )
                        previewProgress.visibility = View.GONE
                    }
                }.onFailure { error ->
                    mainHandler.post {
                        if (requestGeneration == previewGeneration) {
                            hideTouchPreview()
                            Toast.makeText(hostContext, error.message ?: "预览读取失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
        }
    }

    private fun positionTouchPreview(anchor: View) {
        val cardSize = dp(PREVIEW_CARD_SIZE_DP)
        val margin = dp(PREVIEW_ANCHOR_MARGIN_DP)
        val hostLocation = IntArray(2).also(sheetHost::getLocationOnScreen)
        val anchorLocation = IntArray(2).also(anchor::getLocationOnScreen)
        val anchorLeft = anchorLocation[0] - hostLocation[0]
        val anchorTop = anchorLocation[1] - hostLocation[1]
        val anchorBottom = anchorTop + anchor.height
        val maximumLeft = maxOf(margin, sheetHost.width - cardSize - margin)
        val maximumTop = maxOf(margin, sheetHost.height - cardSize - margin)
        val centeredLeft = anchorLeft + (anchor.width - cardSize) / 2
        val aboveTop = anchorTop - cardSize - margin
        val preferredTop = if (aboveTop >= margin) aboveTop else anchorBottom + margin
        previewCard.layoutParams = (previewCard.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = centeredLeft.coerceIn(margin, maximumLeft)
            topMargin = preferredTop.coerceIn(margin, maximumTop)
        }
    }

    private fun hideTouchPreview() {
        previewGeneration += 1
        previewDisposable?.dispose()
        previewDisposable = null
        previewImage.setImageDrawable(null)
        previewImage.contentDescription = null
        previewLabel.text = ""
        previewLabel.visibility = View.GONE
        previewProgress.visibility = View.GONE
        previewOverlay.visibility = View.GONE
    }

    private fun showGlobalStatus(message: String, loading: Boolean) {
        globalStatus.setOnClickListener(null)
        globalStatus.text = message
        globalStatus.visibility = View.VISIBLE
        globalProgress.visibility = if (loading) View.VISIBLE else View.GONE
        contentList.visibility = View.GONE
        hideVerticalScrollIndicator()
        topSettingsButton.visibility = View.GONE
        searchBarContainer.visibility = View.GONE
        packScrubOverlay.setModeVisible(false)
    }

    private fun showGlobalError(message: String, retry: () -> Unit) {
        showGlobalStatus("$message\n\n点击重试", loading = false)
        globalStatus.setOnClickListener { retry() }
    }

    private fun showContent() {
        globalStatus.visibility = View.GONE
        globalProgress.visibility = View.GONE
        contentList.visibility = View.VISIBLE
    }

    private fun loadItemImage(
        target: ImageView,
        file: File,
        item: SharedPanelItem,
        size: Int,
        preserveAnimatedSourceSize: Boolean,
    ): Disposable = enqueueAnimated(
        target,
        ImageRequest.Builder(hostContext)
            .data(file)
            .apply {
                // 小网格动画降采样在部分调色板 GIF 上偏色；长按大图使用稳定的 1024 px 帧合成。
                if (item.animated && preserveAnimatedSourceSize) {
                    size(Size.ORIGINAL)
                } else {
                    size(size, size)
                }
            }
            .memoryCacheKey(itemMemoryCacheKey(item, size))
            .memoryCachePolicy(if (item.animated) CachePolicy.DISABLED else CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build(),
    )

    private fun itemMemoryCacheKey(item: SharedPanelItem, size: Int): String =
        "${backend.memoryCacheNamespace}:${item.id}:$size"

    /** 悬浮鱼眼快选专用小尺寸静态封面加载：固定缩略尺寸、不播动图，避免拖动期间解码掉帧。 */
    private fun loadStaticScrubCover(
        target: ImageView,
        pack: SharedPanelPack,
        onDrawableReady: (Drawable) -> Unit,
    ): Disposable? {
        val source = backend.coverSource(pack) ?: return null
        val data: Any = when (source) {
            is PanelMediaSource.LocalFile -> source.file
            is PanelMediaSource.ContentUri -> source.uri
        }
        val sizePx = dp(SCRUB_COVER_DECODE_DP)
        val request = ImageRequest.Builder(hostContext)
            .data(data)
            .size(sizePx, sizePx)
            .memoryCacheKey("${backend.memoryCacheNamespace}-scrub:$revision:${pack.id}:${pack.coverItemId}")
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { image ->
                    val drawable = BitmapDrawable(
                        hostContext.resources,
                        (image as? coil3.BitmapImage)?.bitmap ?: run {
                            val width = image.width.coerceAtLeast(1)
                            val height = image.height.coerceAtLeast(1)
                            val bmp = android.graphics.Bitmap.createBitmap(
                                width,
                                height,
                                android.graphics.Bitmap.Config.ARGB_8888,
                            )
                            image.draw(Canvas(bmp))
                            bmp
                        },
                    )
                    target.setImageDrawable(drawable)
                    onDrawableReady(drawable)
                },
            )
            .build()
        return imageLoader.enqueue(request)
    }

    private fun enqueueAnimated(target: ImageView, request: ImageRequest): Disposable {
        val imageTarget = AlwaysAnimatingImageViewTarget(target)
        val disposable = imageLoader.enqueue(request.newBuilder().target(imageTarget).build())
        return AnimationDisposable(disposable, imageTarget)
    }

    private inner class PanelContentAdapter(
        private val allPacks: List<SharedPanelPack>,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val states = mutableSetOf<CellState>()
        private val sectionItems = mutableMapOf<Int, List<SharedPanelItem>>()
        private var visiblePacks = visibleSharedPanelPackPositions(allPacks, collapsedExpanded)
        private var activeSearchQuery = ""
        val isFiltering: Boolean get() = activeSearchQuery.isNotEmpty()
        private val filteredItems = mutableMapOf<Int, List<SharedPanelItem>>()
        private val pendingSections = mutableSetOf<Int>()
        private val displayedPacks: List<Int>
            get() = if (isFiltering) filteredItems.keys.sorted() else visiblePacks
        private var entries = buildEntries()
        private var generation = 0
        private var memoryHits = 0
        private var memoryMisses = 0
        private var firstFrameHits = 0
        private var firstFrameMisses = 0

        override fun getItemCount(): Int = entries.size

        override fun getItemViewType(position: Int): Int = when (entries[position]) {
            is ContentEntry.Header, is ContentEntry.SearchHeader -> CONTENT_HEADER_TYPE
            is ContentEntry.Item -> CONTENT_ITEM_TYPE
            ContentEntry.Footer -> CONTENT_FOOTER_TYPE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                CONTENT_HEADER_TYPE -> {
                    val row = LinearLayout(hostContext).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(CONTENT_HEADER_HEIGHT_DP),
                        )
                        setPadding(dp(4), dp(12), dp(4), dp(6))
                        addView(TextView(hostContext).apply {
                            textSize = 16.5f
                            setTextColor(foregroundColor)
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        addView(TextView(hostContext).apply {
                            textSize = 12f
                            setTextColor(secondaryColor)
                            setPadding(dp(8), dp(2), dp(8), dp(2))
                            background = roundedBackground(countChipColor, dp(999).toFloat())
                        })
                    }
                    HeaderHolder(row)
                }
                CONTENT_ITEM_TYPE -> ItemHolder(ImageView(hostContext).apply {
                    preserveImageColors()
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val margin = dp(CELL_MARGIN_DP)
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellSize()).apply {
                        setMargins(margin, margin, margin, margin)
                    }
                    setPadding(0, 0, 0, 0)
                    val radius = dp(10).toFloat()
                    background = GradientDrawable().apply {
                        setColor(tileSurfaceColor)
                        cornerRadius = radius
                        setStroke(1, tileBorderColor)
                    }
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, radius)
                        }
                    }
                    clipToOutline = true
                })
                else -> FooterHolder(View(hostContext).apply { setBackgroundColor(Color.TRANSPARENT) })
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val entry = entries[position]) {
                is ContentEntry.Header -> (holder as HeaderHolder).bind(
                    allPacks[entry.packPosition],
                    itemsForPack(entry.packPosition)?.size,
                )
                is ContentEntry.SearchHeader -> (holder as HeaderHolder).bindStatus(entry.title)
                is ContentEntry.Item -> bindItem(
                    (holder as ItemHolder).image,
                    itemsForPack(entry.packPosition)?.getOrNull(entry.itemPosition),
                    position,
                )
                ContentEntry.Footer -> (holder as FooterHolder).bind(trailingSpaceHeight())
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is ItemHolder) releaseCell(holder.image)
        }

        fun isHeader(position: Int): Boolean = when (entries.getOrNull(position)) {
            is ContentEntry.Header, is ContentEntry.SearchHeader, ContentEntry.Footer -> true
            else -> false
        }

        fun headerPositionForPack(packPosition: Int): Int? =
            entries.indexOfFirst { it == ContentEntry.Header(packPosition) }.takeIf { it >= 0 }

        fun packPositionAt(adapterPosition: Int): Int? = when (val entry = entries.getOrNull(adapterPosition)) {
            is ContentEntry.Header -> entry.packPosition
            is ContentEntry.Item -> entry.packPosition
            is ContentEntry.SearchHeader -> null
            ContentEntry.Footer -> displayedPacks.lastOrNull()
            null -> null
        }

        fun itemAtAdapterPosition(adapterPosition: Int): SharedPanelItem? =
            when (val entry = entries.getOrNull(adapterPosition)) {
                is ContentEntry.Item -> itemsForPack(entry.packPosition)?.getOrNull(entry.itemPosition)
                else -> null
            }

        fun itemsForPack(packPosition: Int): List<SharedPanelItem>? =
            if (isFiltering) filteredItems[packPosition] else sectionItems[packPosition]

        fun lastContentPosition(): Int = entries.indexOfLast { entry -> entry != ContentEntry.Footer }

        fun footerAdapterPosition(): Int =
            entries.indexOfLast { entry -> entry == ContentEntry.Footer }.coerceAtLeast(0)

        fun currentTrailingSpaceHeight(): Int = trailingSpaceHeight()

        fun buildScrollSections(): List<PanelScrollSection> = buildList {
            for (index in entries.indices) {
                val header = entries[index] as? ContentEntry.Header ?: continue
                val count = itemsForPack(header.packPosition)?.size ?: allPacks[header.packPosition].itemCount
                add(PanelScrollSection(headerAdapterPosition = index, itemCount = count))
            }
        }

        fun refreshTrailingSpace() {
            entries.lastIndex.takeIf { entries.getOrNull(it) == ContentEntry.Footer }?.let(::notifyItemChanged)
        }

        fun setCollapsedExpanded(expanded: Boolean, preserveAnchor: Boolean = true) {
            val anchor = if (preserveAnchor) captureAnchor() else null
            visiblePacks = visibleSharedPanelPackPositions(allPacks, expanded)
            entries = buildEntries()
            notifyDataSetChanged()
            loadVisibleSections()
            if (preserveAnchor) {
                contentList.post {
                    restoreAnchor(anchor)
                    syncActivePackFromScroll()
                    if (!packScrubActive && !iconRowScrollActive && !verticalScrollDragActive) {
                        updateVerticalScrollIndicator(emphasize = false)
                    }
                }
            } else {
                contentList.post {
                    if (!destroyed.get() && !packScrubActive && !iconRowScrollActive && !verticalScrollDragActive) {
                        updateVerticalScrollIndicator(emphasize = false)
                    }
                }
            }
        }

        fun loadVisibleSections() {
            visiblePacks.forEach { position ->
                val id = allPacks[position].id
                loadSection(position, refresh = id == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID ||
                    id == EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID)
            }
        }

        private fun loadSection(position: Int, refresh: Boolean = false, publishCached: Boolean = true) {
            val pack = allPacks[position]
            val cached = sectionItems[position] ?: backend.cacheStore.cachedItems(revision, pack)
            if (cached != null) {
                if (publishCached) applyItems(position, cached) else sectionItems[position] = cached
            }
            if ((cached != null && !refresh) || !pendingSections.add(position)) return
            val requestGeneration = generation
            val requestRevision = revision
            metadataWorker.execute {
                val result = runCatching { backend.loadItems(pack) }
                result.onSuccess { backend.cacheStore.putItems(requestRevision, pack, it) }
                    .onFailure { backend.log("读取表情分组失败：${pack.displayName}", it) }
                mainHandler.post {
                    if (destroyed.get() || generation != requestGeneration) return@post
                    pendingSections.remove(position)
                    result.onSuccess { applyItems(position, it) }
                    if (isFiltering && filteredItems.isEmpty()) refreshFilteredEntries()
                }
            }
        }

        fun updateSearchQuery(query: String) {
            activeSearchQuery = query.trim()
            filteredItems.clear()
            if (isFiltering) {
                allPacks.indices.filter { allPacks[it].writable }.forEach { position ->
                    loadSection(position, publishCached = false)
                    filterSection(position)
                }
            }
            refreshFilteredEntries()
            displayedPacks.firstOrNull()?.let { activatePack(it, preload = false) }
            contentLayoutManager?.scrollToPositionWithOffset(0, 0)
        }

        private fun filterSection(position: Int) {
            val matches = filterSharedPanelItems(allPacks[position], sectionItems[position].orEmpty(), activeSearchQuery)
            if (matches.isEmpty()) filteredItems.remove(position) else filteredItems[position] = matches
        }

        private fun refreshFilteredEntries() {
            entries = buildEntries()
            notifyDataSetChanged()
            updateScrubPacks(if (isFiltering) displayedPacks else allPacks.indices.toList())
            contentList.post {
                if (!destroyed.get()) updateVerticalScrollIndicator(emphasize = false)
            }
        }

        private fun applyItems(packPosition: Int, items: List<SharedPanelItem>) {
            if (sectionItems[packPosition] == items) return
            sectionItems[packPosition] = items
            if (isFiltering) {
                filterSection(packPosition)
                refreshFilteredEntries()
                return
            }
            val header = headerPositionForPack(packPosition)
            val expected = entries.count { entry ->
                entry is ContentEntry.Item && entry.packPosition == packPosition
            }
            if (header != null && expected == items.size) {
                notifyItemRangeChanged(header, items.size + 1)
                if (packPosition == visiblePacks.lastOrNull()) refreshTrailingSpace()
            } else if (header != null) {
                val anchor = if (packScrubActive) null else captureAnchor()
                entries = buildEntries()
                notifyDataSetChanged()
                contentList.post {
                    if (packScrubActive && scrubSelectedIndex in allPacks.indices) {
                        headerPositionForPack(scrubSelectedIndex)?.let { targetPos ->
                            contentLayoutManager?.scrollToPositionWithOffset(targetPos, 0)
                        }
                    } else {
                        restoreAnchor(anchor)
                    }
                }
            }
            if (packPosition == activePackPosition) {
                startPreviewPreload(items, allPacks[packPosition].displayName)
            }
        }

        private fun buildEntries(): List<ContentEntry> = buildList {
            val positions = displayedPacks
            if (isFiltering && positions.isEmpty()) {
                val title = if (pendingSections.isEmpty()) "没有找到匹配的表情" else "正在读取表情…"
                add(ContentEntry.SearchHeader(title))
            }
            positions.forEach { position ->
                add(ContentEntry.Header(position))
                val itemCount = itemsForPack(position)?.size ?: allPacks[position].itemCount
                repeat(itemCount) { index -> add(ContentEntry.Item(position, index)) }
            }
            add(ContentEntry.Footer)
        }

        private fun captureAnchor(): ContentAnchor? {
            val layoutManager = contentLayoutManager ?: return null
            val position = layoutManager.findFirstVisibleItemPosition().takeIf { it != RecyclerView.NO_POSITION }
                ?: return null
            val entry = entries.getOrNull(position) ?: return null
            val view = layoutManager.findViewByPosition(position) ?: return null
            return ContentAnchor(entryKey(entry), view.top - contentList.paddingTop)
        }

        private fun restoreAnchor(anchor: ContentAnchor?) {
            if (anchor == null) return
            val position = entries.indexOfFirst { entry -> entryKey(entry) == anchor.key }
            if (position >= 0) contentLayoutManager?.scrollToPositionWithOffset(position, anchor.offset)
        }

        private fun entryKey(entry: ContentEntry): String = when (entry) {
            is ContentEntry.Header -> "header:${allPacks[entry.packPosition].id}"
            is ContentEntry.SearchHeader -> "search_header:${entry.title}"
            is ContentEntry.Item -> {
                val pack = allPacks[entry.packPosition]
                val item = itemsForPack(entry.packPosition)?.getOrNull(entry.itemPosition)
                "item:${pack.id}:${item?.packId.orEmpty()}:${item?.id ?: entry.itemPosition}"
            }
            ContentEntry.Footer -> "footer"
        }

        private fun trailingSpaceHeight(): Int {
            val lastPackPosition = displayedPacks.lastOrNull() ?: return 0
            val itemCount = itemsForPack(lastPackPosition)?.size ?: allPacks[lastPackPosition].itemCount
            val rows = (itemCount + panelColumns - 1) / panelColumns
            val viewport = contentList.height - contentList.paddingTop - contentList.paddingBottom
            val rowHeight = cellSize() + dp(CELL_MARGIN_DP) * 2
            return (viewport - dp(CONTENT_HEADER_HEIGHT_DP) - rows * rowHeight).coerceAtLeast(0)
        }

        private fun bindItem(image: ImageView, item: SharedPanelItem?, adapterPosition: Int) {
            releaseCell(image)
            image.preserveImageColors()
            image.setImageDrawable(null)
            image.layoutParams = (image.layoutParams as RecyclerView.LayoutParams).apply { height = cellSize() }
            image.contentDescription = item?.fileName ?: "正在读取表情"
            image.setOnClickListener(null)
            image.setOnLongClickListener(null)
            if (item == null) return
            image.setOnClickListener {
                if (SystemClock.uptimeMillis() - previewEndedAt >= PREVIEW_CLICK_SUPPRESSION_MS) {
                    selectItem(item, image)
                }
            }
            image.setOnLongClickListener {
                val position = contentList.getChildAdapterPosition(image)
                    .takeIf { it != RecyclerView.NO_POSITION } ?: adapterPosition
                beginTouchPreview(position, item, image)
                true
            }
            val state = CellState(item.packId, item.id)
            image.tag = state
            states += state
            val size = cellSize()
            val firstFrame = PanelFirstFrameCache.get(item.id)
            if (firstFrame != null) {
                firstFrameHits += 1
                image.setImageDrawable(BitmapDrawable(hostContext.resources, firstFrame))
            } else {
                firstFrameMisses += 1
            }
            val memoryValue = if (item.animated) {
                null
            } else {
                imageLoader.memoryCache?.get(MemoryCache.Key(itemMemoryCacheKey(item, size)))
            }
            if (memoryValue != null) {
                memoryHits += 1
                state.cachedTarget = AlwaysAnimatingImageViewTarget(image).also { target ->
                    target.onSuccess(memoryValue.image)
                }
                state.fileTask = imageWorker.submit {
                    runCatching { backend.acquireFile(item) }
                        .onSuccess { lease ->
                            mainHandler.post {
                                if (!destroyed.get() && state.active && image.tag === state) {
                                    state.cachedLease = lease
                                } else {
                                    lease.close()
                                }
                            }
                        }.onFailure { error ->
                            backend.log("保护面板内存缓存原文件失败", error)
                        }
                }
                return
            }
            memoryMisses += 1
            state.fileTask = imageWorker.submit {
                if (!state.active || Thread.currentThread().isInterrupted) return@submit
                runCatching { backend.acquireFile(item) }
                    .onSuccess { lease ->
                        val loadedFirstFrame = firstFrame ?: runCatching {
                            PanelFirstFrameCache.loadFromFile(hostContext.cacheDir, lease.file, item.id)
                        }.onFailure { error ->
                            backend.log("生成面板首帧失败", error)
                        }.getOrNull()
                        mainHandler.post {
                            if (!destroyed.get() && state.active && image.tag === state) {
                                if (image.drawable == null && loadedFirstFrame != null) {
                                    image.setImageDrawable(
                                        BitmapDrawable(hostContext.resources, loadedFirstFrame),
                                    )
                                }
                                state.disposable = LeaseDisposable(
                                    loadItemImage(
                                        target = image,
                                        file = lease.file,
                                        item = item,
                                        size = cellSize(),
                                        preserveAnimatedSourceSize = true,
                                    ),
                                    lease,
                                )
                            } else {
                                lease.close()
                            }
                        }
                    }.onFailure { error ->
                        backend.log("加载面板表情失败", error)
                    }
            }
        }

        private fun releaseCell(image: ImageView) {
            val state = image.tag as? CellState ?: return
            state.active = false
            state.fileTask?.cancel(false)
            state.disposable?.dispose()
            state.cachedTarget?.stop()
            state.cachedLease?.close()
            states.remove(state)
            image.tag = null
        }

        fun dispose() {
            generation += 1
            releaseStates(logStatistics = true)
        }

        private fun releaseStates(logStatistics: Boolean) {
            states.forEach {
                it.active = false
                it.fileTask?.cancel(false)
                it.disposable?.dispose()
                it.cachedTarget?.stop()
                it.cachedLease?.close()
            }
            states.clear()
            if (!logStatistics) return
            val cache = imageLoader.memoryCache
            backend.log(
                "释放表情网格：memoryHits=$memoryHits，memoryMisses=$memoryMisses，" +
                    "firstFrameHits=$firstFrameHits，firstFrameMisses=$firstFrameMisses，" +
                    "cacheBytes=${cache?.size ?: 0}/${cache?.maxSize ?: 0}",
            )
        }

        private inner class HeaderHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val row = itemView as LinearLayout
            private val name = row.getChildAt(0) as TextView
            private val count = row.getChildAt(1) as TextView

            fun bind(pack: SharedPanelPack, loadedCount: Int?) {
                name.text = if (pack.collapsed) "${pack.displayName} · 折叠" else pack.displayName
                count.visibility = View.VISIBLE
                count.text = (loadedCount ?: pack.itemCount).toString()
            }

            fun bindStatus(title: String) {
                name.text = title
                count.visibility = View.GONE
            }
        }

        private inner class ItemHolder(val image: ImageView) : RecyclerView.ViewHolder(image)

        private inner class FooterHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            fun bind(height: Int) {
                itemView.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
            }
        }
    }

    private fun recycleIconRowVelocityTracker() {
        iconRowVelocityTracker?.recycle()
        iconRowVelocityTracker = null
    }

    private fun beginIconRowDirectScroll(currentRawX: Float) {
        iconRowCandidate = false
        iconRowCaughtCoast = false
        iconRowScrollActive = true
        scrubSelectedIndex = activePackPosition
        contentList.stopScroll()
        stopPreviewPreload()
        if (contentAdapter?.isFiltering != true && !collapsedExpanded && packs.any(SharedPanelPack::collapsed)) {
            updateCollapsedExpanded(expanded = true, preserveAnchor = false)
        }
        packScrubOverlay.beginDirectScroll()
        val targetIndex = packScrubOverlay.updateDirectScroll(currentRawX - scrubDownX)
        onScrubTargetChanged(targetIndex)
    }

    private fun handleIconRowScrollMotion(event: MotionEvent) {
        iconRowVelocityTracker?.addMovement(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (packs.isEmpty()) return
                val targetIndex = packScrubOverlay.updateDirectScroll(event.rawX - scrubDownX)
                onScrubTargetChanged(targetIndex)
            }
            MotionEvent.ACTION_UP -> finishIconRowDirectScroll(allowFling = true)
            MotionEvent.ACTION_CANCEL -> finishIconRowDirectScroll(allowFling = false)
        }
    }

    private fun finishIconRowDirectScroll(allowFling: Boolean) {
        val wasActive = iconRowScrollActive
        val velocityX = if (allowFling) {
            iconRowVelocityTracker?.computeCurrentVelocity(1000)
            iconRowVelocityTracker?.xVelocity ?: 0f
        } else {
            0f
        }
        recycleIconRowVelocityTracker()
        iconRowScrollActive = false
        iconRowCandidate = false
        scrubBarTouchActive = false
        if (!wasActive) return

        packScrubOverlay.endDirectScroll(
            velocityXPxPerSec = velocityX,
            minFlingVelocityPxPerSec = minFlingVelocity,
            onPackCrossed = { crossedIndex ->
                if (!destroyed.get()) onScrubTargetChanged(crossedIndex)
            },
            onSettled = { settledIndex ->
                if (destroyed.get()) return@endDirectScroll
                val position = scrubPackPositions.getOrNull(settledIndex) ?: return@endDirectScroll
                scrubSelectedIndex = RecyclerView.NO_POSITION
                activePackPosition = position
                val headerPosition = contentAdapter?.headerPositionForPack(position)
                if (headerPosition != null) {
                    contentLayoutManager?.scrollToPositionWithOffset(headerPosition, 0)
                    updateVerticalScrollIndicatorForPosition(
                        firstVisiblePosition = headerPosition,
                        firstVisibleTopPx = 0,
                        emphasize = true,
                    )
                }
                startPreviewPreload(
                    contentAdapter?.itemsForPack(position).orEmpty(),
                    packs[position].displayName,
                )
            },
        )
    }

    private fun beginPackScrub(rawX: Float) {
        recycleIconRowVelocityTracker()
        iconRowCandidate = false
        iconRowScrollActive = false
        packScrubActive = true
        scrubSelectedIndex = RecyclerView.NO_POSITION
        contentList.stopScroll()
        stopPreviewPreload()

        // 拖动开始时若存在折叠包则一次性展开（无需恢复旧锚点，紧接着直接跳到目标包）。
        if (contentAdapter?.isFiltering != true && !collapsedExpanded && packs.any(SharedPanelPack::collapsed)) {
            updateCollapsedExpanded(expanded = true, preserveAnchor = false)
        }

        val targetIndex = packScrubOverlay.beginScrub(rawX)
        onScrubTargetChanged(targetIndex)
    }

    private fun handlePackScrubMotion(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (packs.isEmpty()) return
                val targetIndex = packScrubOverlay.updateScrub(event.rawX)
                onScrubTargetChanged(targetIndex)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishPackScrub()
        }
    }

    private fun onScrubTargetChanged(targetIndex: Int) {
        val position = scrubPackPositions.getOrNull(targetIndex) ?: return
        if (position == scrubSelectedIndex) return
        scrubSelectedIndex = position
        activePackPosition = position
        packScrubOverlay.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        contentAdapter?.headerPositionForPack(position)?.let { headerPosition ->
            updateVerticalScrollIndicatorForPosition(
                firstVisiblePosition = headerPosition,
                firstVisibleTopPx = 0,
                emphasize = true,
            )
        }
        scheduleScrubGridScroll(position)
    }

    /** 合并同一帧内多次跨包跳转，直接定位上方网格，拖动期跳过重负载预加载。 */
    private fun scheduleScrubGridScroll(packPosition: Int) {
        pendingScrubGridScroll?.let(mainHandler::removeCallbacks)
        val task = Runnable {
            pendingScrubGridScroll = null
            if (destroyed.get() || packPosition !in packs.indices) return@Runnable
            val headerPosition = contentAdapter?.headerPositionForPack(packPosition) ?: return@Runnable
            contentLayoutManager?.scrollToPositionWithOffset(headerPosition, 0)
            updateVerticalScrollIndicatorForPosition(
                firstVisiblePosition = headerPosition,
                firstVisibleTopPx = 0,
                emphasize = true,
            )
        }
        pendingScrubGridScroll = task
        mainHandler.post(task)
    }

    private fun finishPackScrub() {
        val finalIndex = scrubSelectedIndex
        val wasActive = packScrubActive
        recycleIconRowVelocityTracker()
        iconRowScrollActive = false
        pendingScrubGridScroll?.let(mainHandler::removeCallbacks)
        pendingScrubGridScroll = null
        packScrubActive = false
        iconRowCandidate = false
        iconRowCaughtCoast = false
        scrubBarTouchActive = false
        scrubSelectedIndex = RecyclerView.NO_POSITION
        if (wasActive && finalIndex in packs.indices) {
            packScrubOverlay.endScrub(scrubPackPositions.indexOf(finalIndex))
            val headerPosition = contentAdapter?.headerPositionForPack(finalIndex)
            if (headerPosition != null) {
                contentLayoutManager?.scrollToPositionWithOffset(headerPosition, 0)
                updateVerticalScrollIndicatorForPosition(
                    firstVisiblePosition = headerPosition,
                    firstVisibleTopPx = 0,
                    emphasize = true,
                )
            }
            activePackPosition = finalIndex
            startPreviewPreload(
                contentAdapter?.itemsForPack(finalIndex).orEmpty(),
                packs[finalIndex].displayName,
            )
        } else if (wasActive) {
            packScrubOverlay.endScrub(scrubPackPositions.indexOf(activePackPosition).coerceAtLeast(0))
        }
    }

    private fun beginTouchPreview(position: Int, item: SharedPanelItem, anchor: View) {
        touchPreviewActive = true
        touchPreviewPosition = position
        showTouchPreview(item, anchor)
    }

    private fun handleTouchPreviewMotion(event: MotionEvent) {
        if (!touchPreviewActive) return
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val location = IntArray(2)
                contentList.getLocationOnScreen(location)
                val child = contentList.findChildViewUnder(
                    event.rawX - location[0],
                    event.rawY - location[1],
                ) ?: return
                val position = contentList.getChildAdapterPosition(child)
                if (position != RecyclerView.NO_POSITION && position != touchPreviewPosition) {
                    contentAdapter?.itemAtAdapterPosition(position)?.let { item ->
                        touchPreviewPosition = position
                        showTouchPreview(item, child)
                    }
                }
            }
            MotionEvent.ACTION_UP -> finishTouchPreview("松手")
            MotionEvent.ACTION_CANCEL -> finishTouchPreview("手势取消")
        }
    }

    private fun finishTouchPreview(reason: String) {
        if (!touchPreviewActive) {
            hideTouchPreview()
            return
        }
        backend.log("关闭按压预览：$reason")
        touchPreviewActive = false
        touchPreviewPosition = RecyclerView.NO_POSITION
        previewEndedAt = SystemClock.uptimeMillis()
        contentList.isPressed = false
        contentList.cancelLongPress()
        for (index in 0 until contentList.childCount) contentList.getChildAt(index).isPressed = false
        hideTouchPreview()
    }

    private fun startPreviewPreload(items: List<SharedPanelItem>, groupName: String) {
        stopPreviewPreload()
        if (items.isEmpty()) return
        val visibleBoundary = (panelColumns * PRELOAD_VISIBLE_ROWS).coerceAtMost(items.size)
        val ordered = items.drop(visibleBoundary) + items.take(visibleBoundary)
        val candidates = ordered.filter { item -> PanelFirstFrameCache.get(item.id) == null }
        if (candidates.isEmpty()) return
        val completed = AtomicInteger()
        val failed = AtomicInteger()
        candidates.forEach { item ->
            previewPreloadTasks += previewPreloadWorker.submit {
                if (Thread.currentThread().isInterrupted || destroyed.get()) return@submit
                val successful = runCatching { backend.preloadFirstFrame(item) }
                    .onFailure { error -> backend.log("预加载面板首帧失败", error) }
                    .getOrDefault(false)
                if (!successful) failed.incrementAndGet()
                if (completed.incrementAndGet() == candidates.size) {
                    backend.log(
                        "表情分组首帧预加载完成：group=$groupName，total=${candidates.size}，failed=${failed.get()}",
                    )
                }
            }
        }
    }

    private fun stopPreviewPreload() {
        previewPreloadTasks.forEach { task -> task.cancel(false) }
        previewPreloadTasks.clear()
    }

    private fun cellSize(): Int {
        val totalWidth = contentList.width.takeIf { it > 0 } ?: resolvedDrawerWidthPx()
        val innerWidth = (totalWidth - dp(CONTENT_SIDE_PADDING_DP) * 2).coerceAtLeast(1)
        return ((innerWidth / panelColumns) - dp(CELL_MARGIN_DP) * 2).coerceAtLeast(dp(24))
    }

    private fun View.preserveMediaColors() {
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    private fun ImageView.preserveImageColors() {
        preserveMediaColors()
        clearColorFilter()
    }

    private fun dp(value: Int): Int =
        (value * hostContext.resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBackground(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun topRoundedBackground(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
    }

    private class PanelRootFrameLayout(
        context: Context,
        private val onPreviewMotion: (MotionEvent) -> Boolean,
        private val onBackPressed: () -> Unit,
    ) : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean =
            if (onPreviewMotion(event)) true else super.dispatchTouchEvent(event)

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBackPressed()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private class CellState(
        val packId: String,
        val itemId: String,
        var disposable: Disposable? = null,
        var cachedTarget: AlwaysAnimatingImageViewTarget? = null,
        var cachedLease: PanelFileLease? = null,
        var fileTask: Future<*>? = null,
        var active: Boolean = true,
    )

    private enum class DrawerState {
        COLLAPSED,
        EXPANDED,
    }

    private sealed interface ContentEntry {
        data class Header(val packPosition: Int) : ContentEntry
        data class SearchHeader(val title: String) : ContentEntry
        data class Item(val packPosition: Int, val itemPosition: Int) : ContentEntry
        data object Footer : ContentEntry
    }

    private data class ContentAnchor(val key: String, val offset: Int)

    private class AlwaysAnimatingImageViewTarget(
        private val imageView: ImageView,
    ) : ImageViewTarget(imageView) {
        override fun onSuccess(result: Image) {
            // 显式写入 Drawable 并启动动画，避免依赖 GenericViewTarget 父类链受 R8 优化影响。
            val drawable = result.asDrawable(imageView.resources)
            (imageView.drawable as? Animatable)?.stop()
            imageView.setImageDrawable(drawable)
            (drawable as? Animatable)?.start()
        }

        override fun onStart(placeholder: Image?) {
            if (placeholder != null) {
                val drawable = placeholder.asDrawable(imageView.resources)
                (imageView.drawable as? Animatable)?.stop()
                imageView.setImageDrawable(drawable)
            }
        }

        override fun onError(error: Image?) {
            if (error != null) {
                val drawable = error.asDrawable(imageView.resources)
                (imageView.drawable as? Animatable)?.stop()
                imageView.setImageDrawable(drawable)
            }
        }

        fun stop() {
            (imageView.drawable as? Animatable)?.stop()
            imageView.setImageDrawable(null)
        }
    }

    private class AnimationDisposable(
        private val delegate: Disposable,
        private val target: AlwaysAnimatingImageViewTarget,
    ) : Disposable by delegate {
        override fun dispose() {
            delegate.dispose()
            target.stop()
        }
    }

    private class LeaseDisposable(
        private val delegate: Disposable,
        private val lease: PanelFileLease,
    ) : Disposable by delegate {
        override fun dispose() {
            try {
                delegate.dispose()
            } finally {
                lease.close()
            }
        }
    }

    private class DrawerDismissLayout(
        context: Context,
        private val canDrag: (touchY: Float) -> Boolean,
        private val canExpand: () -> Boolean,
        private val onExpand: () -> Unit,
        private val onRelease: (distance: Float, velocityY: Float) -> Unit,
    ) : LinearLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var downLocalY = 0f
        private var startTranslationY = 0f
        private var dragDistance = 0f
        private var dragMode = DragMode.NONE
        private var velocityTracker: VelocityTracker? = null

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    downLocalY = event.y
                    startTranslationY = translationY
                    dragDistance = 0f
                    dragMode = DragMode.NONE
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val nextMode = requestedDragMode(event)
                    if (nextMode != DragMode.NONE) {
                        dragMode = nextMode
                        parent?.requestDisallowInterceptTouchEvent(true)
                        if (nextMode == DragMode.EXPAND) onExpand()
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> recycleTracker()
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            velocityTracker?.addMovement(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == DragMode.NONE) {
                        dragMode = requestedDragMode(event)
                        if (dragMode == DragMode.EXPAND) onExpand()
                    }
                    if (dragMode == DragMode.DOWN) {
                        dragDistance = maxOf(0f, event.rawY - downY)
                        translationY = startTranslationY + dragDistance
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragMode == DragMode.DOWN) {
                        velocityTracker?.computeCurrentVelocity(1000)
                        onRelease(dragDistance, velocityTracker?.yVelocity ?: 0f)
                    }
                    dragMode = DragMode.NONE
                    recycleTracker()
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragMode == DragMode.DOWN) onRelease(dragDistance, 0f)
                    dragMode = DragMode.NONE
                    recycleTracker()
                }
            }
            return true
        }

        private fun requestedDragMode(event: MotionEvent): DragMode {
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (kotlin.math.abs(dy) <= touchSlop || kotlin.math.abs(dy) <= kotlin.math.abs(dx)) {
                return DragMode.NONE
            }
            return when {
                dy > 0f && canDrag(downLocalY) -> DragMode.DOWN
                dy < 0f && canExpand() -> DragMode.EXPAND
                else -> DragMode.NONE
            }
        }

        private fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        private enum class DragMode {
            NONE,
            DOWN,
            EXPAND,
        }
    }

    /** 列表右侧可拖动纵向滑动条：常驻极淡提示，按住滑块或边缘拖动可直达全列表任意位置。 */
    private class VerticalScrollIndicatorView(
        context: Context,
        dark: Boolean,
    ) : View(context) {
        private val density = context.resources.displayMetrics.density
        private val idleColor = if (dark) Color.argb(140, 238, 241, 247) else Color.argb(115, 24, 28, 36)
        private val dragColor = if (dark) Color.rgb(96, 165, 250) else Color.rgb(37, 99, 235)
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = idleColor }
        private val thumbRect = RectF()
        private val screenLocation = IntArray(2)
        private var trackTopPx = 0f
        private var trackBottomPx = 0f
        private var dragging = false
        var currentSpec: VerticalScrollIndicatorSpec? = null
            private set

        init {
            alpha = 0f
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun setDragging(active: Boolean) {
            if (dragging == active) return
            dragging = active
            thumbPaint.color = if (active) dragColor else idleColor
            invalidate()
        }

        fun updateSpec(next: VerticalScrollIndicatorSpec?, trackTop: Float, trackBottom: Float) {
            currentSpec = next
            trackTopPx = trackTop
            trackBottomPx = trackBottom
            updateSystemGestureExclusion(next)
            invalidate()
        }

        fun toLocalY(rawY: Float): Float {
            getLocationOnScreen(screenLocation)
            return rawY - screenLocation[1]
        }

        fun isPointOnThumb(rawX: Float, rawY: Float): Boolean {
            val spec = currentSpec ?: return false
            if (width <= 0 || height <= 0) return false
            getLocationOnScreen(screenLocation)
            val localX = rawX - screenLocation[0]
            val localY = rawY - screenLocation[1]
            val slopY = 20f * density
            return localX >= 0f && localX <= width + 8f * density &&
                localY >= spec.thumbTopPx - slopY &&
                localY <= spec.thumbTopPx + spec.thumbHeightPx + slopY
        }

        fun isPointOnTrack(rawX: Float, rawY: Float): Boolean {
            if (currentSpec == null || width <= 0 || height <= 0) return false
            getLocationOnScreen(screenLocation)
            val localX = rawX - screenLocation[0]
            val localY = rawY - screenLocation[1]
            val trackStripStart = (width - 20f * density).coerceAtLeast(0f)
            return localX >= trackStripStart && localX <= width + 8f * density &&
                localY >= trackTopPx && localY <= trackBottomPx
        }

        private fun updateSystemGestureExclusion(spec: VerticalScrollIndicatorSpec?) {
            if (Build.VERSION.SDK_INT < 29) return
            if (spec == null || width <= 0 || height <= 0) {
                ViewCompat.setSystemGestureExclusionRects(this, emptyList())
                return
            }
            val padY = (16f * density).toInt()
            val top = (spec.thumbTopPx.toInt() - padY).coerceIn(0, height)
            val bottom = ((spec.thumbTopPx + spec.thumbHeightPx).toInt() + padY).coerceIn(top, height)
            ViewCompat.setSystemGestureExclusionRects(this, listOf(Rect(0, top, width, bottom)))
        }

        override fun onDraw(canvas: Canvas) {
            val current = currentSpec ?: return
            val thumbWidth = (if (dragging) 6.5f else 4f) * density
            val rightInset = 3f * density
            val right = (width - rightInset).coerceAtLeast(thumbWidth)
            val left = right - thumbWidth
            val radius = thumbWidth / 2f
            thumbRect.set(left, current.thumbTopPx, right, current.thumbTopPx + current.thumbHeightPx)
            canvas.drawRoundRect(thumbRect, radius, radius, thumbPaint)
        }
    }

    private class SettingsGearDrawable(color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val scale = minOf(bounds.width(), bounds.height()) / 24f
            if (scale <= 0f) return
            paint.strokeWidth = 1.9f * scale
            val cx = bounds.centerX().toFloat()
            val cy = bounds.centerY().toFloat()
            canvas.drawCircle(cx, cy, 3.2f * scale, paint)
            canvas.drawCircle(cx, cy, 6.8f * scale, paint)
            val innerR = 7.1f * scale
            val outerR = 9.4f * scale
            for (step in 0 until 8) {
                val angle = step * Math.PI / 4.0
                val cosA = kotlin.math.cos(angle).toFloat()
                val sinA = kotlin.math.sin(angle).toFloat()
                canvas.drawLine(
                    cx + innerR * cosA,
                    cy + innerR * sinA,
                    cx + outerR * cosA,
                    cy + outerR * sinA,
                    paint,
                )
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Android Drawable 兼容接口")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        private val loaderLock = Any()
        private var sharedImageLoader: ImageLoader? = null

        private val metadataWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "EmoRepo-Panel-Metadata").apply { isDaemon = true }
        }
        private val imageWorker: ExecutorService = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "EmoRepo-Panel-Image").apply { isDaemon = true }
        }
        private val previewPreloadWorker: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "EmoRepo-Preview-Preload").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }

        private fun sharedPanelImageLoader(context: Context): ImageLoader = synchronized(loaderLock) {
            sharedImageLoader ?: ImageLoader.Builder(context.applicationContext)
                .memoryCache {
                    MemoryCache.Builder().maxSizeBytes(IMAGE_MEMORY_CACHE_BYTES).build()
                }
                .components {
                    if (Build.VERSION.SDK_INT >= 28) {
                        add(AnimatedImageDecoder.Factory(enforceMinimumFrameDelay = false))
                    } else {
                        add(GifDecoder.Factory(enforceMinimumFrameDelay = false))
                    }
                }
                .build()
                .also { sharedImageLoader = it }
        }

        private const val DEFAULT_PANEL_COLUMNS = 4
        private const val MAX_DRAWER_WIDTH_DP = 560
        private const val DEFAULT_SCRUB_WIDTH_PERCENT = 80
        private const val MINIMUM_SCRUB_WIDTH_PERCENT = 50
        private const val MAXIMUM_SCRUB_WIDTH_PERCENT = 100
        private const val COLLAPSED_HEIGHT_RATIO = 0.72f
        private const val EXPANDED_HEIGHT_RATIO = 0.92f
        private const val CONTENT_SIDE_PADDING_DP = 8
        private const val CELL_MARGIN_DP = 3
        private const val SCRUB_OVERLAY_HEIGHT_DP = 268
        private const val SCRUB_COVER_DECODE_DP = 112
        private const val SCRUB_START_SLOP_RATIO = 0.50f
        private const val SCRUB_HORIZONTAL_BIAS = 0.65f
        private const val PREVIEW_CARD_SIZE_DP = 190
        private const val PREVIEW_ANCHOR_MARGIN_DP = 8
        private const val IMAGE_MEMORY_CACHE_BYTES = 128L * 1024L * 1024L
        private const val PREVIEW_SIZE_PX = 1024
        private const val PREVIEW_CLICK_SUPPRESSION_MS = 350L
        private const val CONTENT_HEADER_TYPE = 0
        private const val CONTENT_ITEM_TYPE = 1
        private const val CONTENT_FOOTER_TYPE = 2
        private const val CONTENT_HEADER_HEIGHT_DP = 46
        private const val PRELOAD_VISIBLE_ROWS = 8
        private const val DRAWER_CLOSE_RATIO = 0.22f
        private const val DRAWER_CLOSE_VELOCITY = 1_200f
        private const val DRAWER_CLOSE_DURATION_MS = 160L
        private const val DRAWER_RESIZE_DURATION_MS = 220L
        private const val VERTICAL_INDICATOR_WIDTH_DP = 32
        private const val VERTICAL_INDICATOR_MARGIN_DP = 6
        private const val VERTICAL_INDICATOR_MIN_THUMB_DP = 36
        private const val VERTICAL_INDICATOR_IDLE_ALPHA = 0.45f
        private const val VERTICAL_INDICATOR_ACTIVE_ALPHA = 0.90f
        private const val VERTICAL_INDICATOR_FADE_IN_MS = 120L
        private const val VERTICAL_INDICATOR_FADE_OUT_MS = 350L
        private const val VERTICAL_INDICATOR_HIDE_DELAY_MS = 900L
        private const val VERTICAL_DRAG_START_SLOP_RATIO = 0.50f
    }
}

internal class RecentClockDrawable(color: Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun draw(canvas: Canvas) {
        val scale = minOf(bounds.width(), bounds.height()) / 24f
        if (scale <= 0f) return
        paint.strokeWidth = 1.9f * scale
        val cx = bounds.centerX().toFloat()
        val cy = bounds.centerY().toFloat()
        canvas.drawCircle(cx, cy, 8f * scale, paint)
        canvas.drawLine(cx, cy - 4.2f * scale, cx, cy, paint)
        canvas.drawLine(cx, cy, cx + 3.2f * scale, cy + 2.2f * scale, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Android Drawable 兼容接口")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
