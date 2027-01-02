package top.e404.emorepo.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import top.e404.emorepo.protocol.index.EmoticonRecord

@Serializable
data object PackListRoute

@Serializable
data class PackRoute(val packName: String)

@Serializable
data object SettingsRoute

@Serializable
data object QqIntegrationRoute

@Serializable
data object WechatIntegrationRoute

@Serializable
data object QqBotSettingsRoute

@Serializable
data object QqBotAdvancedRoute

private const val SETTINGS_PAGE = 0
private const val PACKS_PAGE = 1
private const val NAV_ANIMATION_DURATION_MS = 220
private val WIDE_SCREEN_BREAKPOINT = 720.dp

data class ActivePreviewRequest(
    val packName: String,
    val records: List<EmoticonRecord>,
    val initialPage: Int,
    val sourceBoundsInRoot: (md5: String) -> Rect?,
)

/**
 * 安全返回：仅在栈内存在上一页且当前页处于 RESUMED 状态时才出栈，
 * 防止转场动画期间快速连点返回把根路由弹空导致黑屏。
 */
private fun NavHostController.safePopBack() {
    val canPop = previousBackStackEntry != null &&
        currentBackStackEntry?.lifecycle?.currentState == Lifecycle.State.RESUMED
    if (canPop) {
        popBackStack()
    }
}

/** 安全前进：避免快速连点向导航栈重复压入同一目标页。 */
private fun <T : Any> NavHostController.safeNavigate(route: T) {
    if (currentBackStackEntry?.lifecycle?.currentState != Lifecycle.State.RESUMED) return
    navigate(route) {
        launchSingleTop = true
    }
}

@Composable
fun EmoRepoApp() {
    val context = LocalContext.current
    val state = rememberEmoRepoState()
    val navController = rememberNavController()
    val pagerState = rememberPagerState(initialPage = PACKS_PAGE) { 2 }
    val pagerScope = rememberCoroutineScope()
    val openSettings: () -> Unit = { pagerScope.launch { pagerState.animateScrollToPage(SETTINGS_PAGE) } }
    val closeSettings: () -> Unit = { pagerScope.launch { pagerState.animateScrollToPage(PACKS_PAGE) } }
    var activePreview by remember { mutableStateOf<ActivePreviewRequest?>(null) }
    var wideSelectedPack by rememberSaveable { mutableStateOf<String?>(null) }
    var wideSettingsDetail by rememberSaveable { mutableStateOf(SettingsDetailPane.QQ_INTEGRATION) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    LifecycleResumeEffect(state) {
        state.onForeground()
        onPauseOrDispose { }
    }
    if (state.setupRequired || state.postSetupGuidePending) {
        Surface(Modifier.fillMaxSize()) { OnboardingScreen(state) }
        return
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            // 仅对老版本覆盖升级直接进主界面的用户直接申请一次；新装用户已在引导第 4 步处理。
            if (!granted && !NotificationPermissionPromptPrefs.hasPrompted(context)) {
                NotificationPermissionPromptPrefs.markPrompted(context)
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val slideSpec = tween<androidx.compose.ui.unit.IntOffset>(
        durationMillis = NAV_ANIMATION_DURATION_MS,
        easing = FastOutSlowInEasing,
    )

    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize()) {
            // 预览内命名弹出的键盘不参与底层布局，避免网格重排打断 GIF 或改变关闭动画的落点。
            val contentInsets = if (activePreview == null) {
                WindowInsets.safeDrawing
            } else {
                WindowInsets.systemBars.union(WindowInsets.displayCutout)
            }
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(contentInsets)) {
                val isWideScreen = maxWidth >= WIDE_SCREEN_BREAKPOINT
                val homeLeftPaneWidth = (maxWidth * 0.38f).coerceIn(300.dp, 420.dp)
                val settingsLeftPaneWidth = (maxWidth * 0.44f).coerceIn(340.dp, 460.dp)
                val settingsSwipeThreshold = if (isWideScreen) {
                    minOf(homeLeftPaneWidth, settingsLeftPaneWidth) / maxWidth / 2f
                } else {
                    0.3f
                }

                NavHost(
                    navController = navController,
                    startDestination = PackListRoute,
                    modifier = Modifier.fillMaxSize(),
                    enterTransition = {
                        slideInHorizontally(animationSpec = slideSpec) { fullWidth -> fullWidth }
                    },
                    exitTransition = {
                        slideOutHorizontally(animationSpec = slideSpec) { fullWidth -> -fullWidth / 4 }
                    },
                    popEnterTransition = {
                        slideInHorizontally(animationSpec = slideSpec) { fullWidth -> -fullWidth / 4 }
                    },
                    popExitTransition = {
                        slideOutHorizontally(animationSpec = slideSpec) { fullWidth -> fullWidth }
                    },
                ) {
                    composable<PackListRoute> {
                        BackHandler(enabled = pagerState.settledPage == SETTINGS_PAGE) { closeSettings() }
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier.fillMaxSize(),
                            userScrollEnabled = activePreview == null,
                            flingBehavior = settingsPageFlingBehavior(pagerState, settingsSwipeThreshold),
                        ) { page ->
                            if (page == PACKS_PAGE) {
                                NavPageSurface {
                                    if (!isWideScreen) {
                                        PackListScreen(
                                            state = state,
                                            onOpenSettings = openSettings,
                                            onOpenPack = { packName ->
                                                wideSelectedPack = packName
                                                state.preloadPack(packName)
                                                navController.safeNavigate(PackRoute(packName))
                                            },
                                        )
                                    } else {
                                        val orderedPacks = remember(
                                            state.packs,
                                            state.settings.effectiveSortPacksByFrequency,
                                            state.usageScores,
                                        ) {
                                            state.displayedPacks(state.packs)
                                        }
                                        val resolvedPackName = wideSelectedPack
                                            ?.takeIf { selected -> orderedPacks.any { it.name == selected } }
                                            ?: orderedPacks.firstOrNull()?.name
                                        Row(Modifier.fillMaxSize()) {
                                            Box(Modifier.width(homeLeftPaneWidth).fillMaxHeight()) {
                                                PackListScreen(
                                                    state = state,
                                                    selectedPackName = resolvedPackName,
                                                    onOpenSettings = openSettings,
                                                    onOpenPack = { packName ->
                                                        wideSelectedPack = packName
                                                        state.preloadPack(packName)
                                                    },
                                                )
                                            }
                                            VerticalDivider(
                                                thickness = 0.5.dp,
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                            )
                                            Box(Modifier.weight(1f).fillMaxHeight().retainHorizontalDrag()) {
                                                if (resolvedPackName != null) {
                                                    PackManagerScreen(
                                                        state = state,
                                                        packName = resolvedPackName,
                                                        showBackButton = false,
                                                        onBack = {},
                                                        onOpenPreview = { request -> activePreview = request },
                                                    )
                                                } else {
                                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                        Text(
                                                            text = "在左侧选择或新建表情包",
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                NavPageSurface {
                                    if (!isWideScreen) {
                                        SettingsScreen(
                                            state = state,
                                            onBack = closeSettings,
                                            onOpenQqIntegration = { navController.safeNavigate(QqIntegrationRoute) },
                                            onOpenWechatIntegration = { navController.safeNavigate(WechatIntegrationRoute) },
                                        )
                                    } else {
                                        val parentDetail = when (wideSettingsDetail) {
                                            SettingsDetailPane.QQ_BOT -> SettingsDetailPane.QQ_INTEGRATION
                                            SettingsDetailPane.QQ_BOT_ADVANCED -> SettingsDetailPane.QQ_BOT
                                            else -> null
                                        }
                                        BackHandler(enabled = pagerState.settledPage == SETTINGS_PAGE && parentDetail != null) {
                                            parentDetail?.let { wideSettingsDetail = it }
                                        }
                                        Row(Modifier.fillMaxSize()) {
                                            Box(Modifier.width(settingsLeftPaneWidth).fillMaxHeight()) {
                                                SettingsScreen(
                                                    state = state,
                                                    selectedDetail = wideSettingsDetail,
                                                    onBack = closeSettings,
                                                    onOpenQqIntegration = {
                                                        wideSettingsDetail = SettingsDetailPane.QQ_INTEGRATION
                                                    },
                                                    onOpenWechatIntegration = {
                                                        wideSettingsDetail = SettingsDetailPane.WECHAT_INTEGRATION
                                                    },
                                                )
                                            }
                                            VerticalDivider(
                                                thickness = 0.5.dp,
                                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                                            )
                                            Box(Modifier.weight(1f).fillMaxHeight().retainHorizontalDrag()) {
                                                when (wideSettingsDetail) {
                                                    SettingsDetailPane.QQ_INTEGRATION -> QqIntegrationSettingsScreen(
                                                        state = state,
                                                        showBackButton = false,
                                                        onBack = {},
                                                        onOpenQqBotSettings = {
                                                            wideSettingsDetail = SettingsDetailPane.QQ_BOT
                                                        },
                                                    )
                                                    SettingsDetailPane.WECHAT_INTEGRATION -> WechatIntegrationSettingsScreen(
                                                        state = state,
                                                        showBackButton = false,
                                                        onBack = {},
                                                    )
                                                    SettingsDetailPane.QQ_BOT -> QqBotSettingsScreen(
                                                        state = state,
                                                        onBack = { wideSettingsDetail = SettingsDetailPane.QQ_INTEGRATION },
                                                        onOpenAdvanced = {
                                                            wideSettingsDetail = SettingsDetailPane.QQ_BOT_ADVANCED
                                                        },
                                                    )
                                                    SettingsDetailPane.QQ_BOT_ADVANCED -> QqBotAdvancedSettingsScreen(
                                                        onBack = { wideSettingsDetail = SettingsDetailPane.QQ_BOT },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    composable<PackRoute> { entry ->
                        val route = entry.toRoute<PackRoute>()
                        NavPageSurface {
                            PackManagerScreen(
                                state = state,
                                packName = route.packName,
                                onBack = { navController.safePopBack() },
                                onOpenPreview = { request -> activePreview = request },
                            )
                        }
                    }
                    composable<SettingsRoute> {
                        // 恢复旧版导航栈时，将独立设置页接回主页的设置分页。
                        LaunchedEffect(Unit) {
                            pagerState.scrollToPage(SETTINGS_PAGE)
                            navController.popBackStack()
                        }
                    }
                    composable<QqIntegrationRoute> {
                        NavPageSurface {
                            QqIntegrationSettingsScreen(
                                state = state,
                                onBack = { navController.safePopBack() },
                                onOpenQqBotSettings = { navController.safeNavigate(QqBotSettingsRoute) },
                            )
                        }
                    }
                    composable<WechatIntegrationRoute> {
                        NavPageSurface {
                            WechatIntegrationSettingsScreen(
                                state = state,
                                onBack = { navController.safePopBack() },
                            )
                        }
                    }
                    composable<QqBotSettingsRoute> {
                        NavPageSurface {
                            QqBotSettingsScreen(
                                state = state,
                                onBack = { navController.safePopBack() },
                                onOpenAdvanced = { navController.safeNavigate(QqBotAdvancedRoute) },
                            )
                        }
                    }
                    composable<QqBotAdvancedRoute> {
                        NavPageSurface {
                            QqBotAdvancedSettingsScreen(
                                onBack = { navController.safePopBack() },
                            )
                        }
                    }
                }

                if (state.busy) {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                val activeMessage = state.message
                LaunchedEffect(activeMessage) {
                    if (activeMessage != null) {
                        val duration = if (activeMessage.contains("失败") || activeMessage.contains("错误")) {
                            ERROR_MESSAGE_AUTO_DISMISS_MILLIS
                        } else {
                            MESSAGE_AUTO_DISMISS_MILLIS
                        }
                        delay(duration)
                        if (state.message == activeMessage) state.dismissMessage()
                    }
                }
                activeMessage?.let { text ->
                    Card(
                        modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.inverseSurface),
                        onClick = state::dismissMessage,
                    ) {
                        Text(
                            text,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            // 同窗口顶层全屏预览覆盖层：不创建新 Dialog 窗口，打开/关闭全程底层其他 GIF 零中断。
            activePreview?.let { request ->
                FullScreenPreview(
                    state = state,
                    packName = request.packName,
                    records = request.records,
                    initialPage = request.initialPage,
                    sourceBoundsInRoot = request.sourceBoundsInRoot,
                    onDismiss = { activePreview = null },
                )
            }
        }
    }
}

/** 根据实际拖过的距离决定是否切页，短距离快划也会回到原位。 */
@Composable
private fun settingsPageFlingBehavior(pagerState: PagerState, positionalThreshold: Float): TargetedFlingBehavior {
    val snap = PagerDefaults.flingBehavior(pagerState, snapPositionalThreshold = positionalThreshold)
    return remember(snap) {
        object : TargetedFlingBehavior {
            override suspend fun ScrollScope.performFling(
                initialVelocity: Float,
                onRemainingDistanceUpdated: (Float) -> Unit,
            ): Float = with(snap) { performFling(0f, onRemainingDistanceUpdated) }
        }
    }
}

/** 编辑区和宽屏详情区优先处理横拖，避免操作途中切换主页与设置。 */
@Composable
internal fun Modifier.retainHorizontalDrag(): Modifier =
    draggable(rememberDraggableState { }, Orientation.Horizontal)

/** 为每个导航页面提供独立的不透明背景层，防止侧面滑入/滑出转场期间透出底层旧页面内容。 */
@Composable
private fun NavPageSurface(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        content = content,
    )
}

private const val MESSAGE_AUTO_DISMISS_MILLIS = 2_500L
private const val ERROR_MESSAGE_AUTO_DISMISS_MILLIS = 4_000L
