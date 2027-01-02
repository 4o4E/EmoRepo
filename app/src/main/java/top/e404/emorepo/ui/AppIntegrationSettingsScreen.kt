package top.e404.emorepo.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.e404.emorepo.R
import top.e404.emorepo.config.OverlayTriggerMode
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.config.WechatIntegrationMode
import top.e404.emorepo.overlay.AccessibilityServiceState
import top.e404.emorepo.overlay.EmoRepoAccessibilityService
import top.e404.emorepo.overlay.EmoRepoQuickTileService
import top.e404.emorepo.qqbot.QqBotKeepAliveMode
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotRuntimePhase
import top.e404.emorepo.qqbot.QqBotSettingsStore

@Composable
fun QqIntegrationSettingsScreen(
    state: EmoRepoState,
    onBack: () -> Unit,
    onOpenQqBotSettings: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val settings = state.settings
    val qqBotRuntimeState by QqBotRuntime.state.collectAsState()
    val qqBotEnabled = remember(qqBotRuntimeState) { QqBotSettingsStore(context).load().enabled }
    val accessibilityState = rememberAccessibilityServiceState(context)
    val ignoringBatteryOptimizations = rememberIgnoringBatteryOptimizationsState(context)
    var showModeDialog by remember { mutableStateOf(false) }
    var showTriggerDialog by remember { mutableStateOf(false) }

    val accessibilityMode = settings.qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY
    val lsposedMode = settings.qqIntegrationMode == QqIntegrationMode.LSPOSED

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SettingsTopBar(title = "QQ", onBack = onBack, showBack = showBackButton) }

        item {
            SettingsGroup("接入方式") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "接入模式",
                    subtitle = qqModeLabel(settings.qqIntegrationMode),
                    onClick = { showModeDialog = true },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Bubble,
                    title = "悬浮窗唤起方式",
                    subtitle = if (accessibilityMode) {
                        triggerModeLabel(settings.qqOverlayTriggerMode)
                    } else {
                        "${triggerModeLabel(settings.qqOverlayTriggerMode)}（仅无障碍模式生效）"
                    },
                    enabled = accessibilityMode,
                    onClick = { showTriggerDialog = true },
                )
                SettingsGroupDivider()
                SettingsSwitchRow(
                    icon = SettingsIcons.Scrub,
                    title = "静图转 GIF 发送",
                    subtitle = if (accessibilityMode) {
                        "以表情形态发送静图，不修改仓库原图"
                    } else {
                        "仅无障碍模式生效，LSPosed 模式原生发送表情"
                    },
                    checked = settings.qqAccessibilityStaticToGif,
                    enabled = accessibilityMode,
                    onCheckedChange = { checked ->
                        state.updateStaticToGifSettings(checked, settings.wechatAccessibilityStaticToGif)
                    },
                )
            }
        }

        item {
            SettingsGroup("聊天功能") {
                val qqActive = settings.qqIntegrationMode != QqIntegrationMode.DISABLED
                SettingsSwitchRow(
                    icon = SettingsIcons.AutoAwesome,
                    title = "QQ 输入联想表情",
                    subtitle = if (qqActive) {
                        "在 QQ 聊天框输入表情名或首字母，长按候选可预览"
                    } else {
                        "开启 QQ LSPosed 或无障碍接入后生效"
                    },
                    checked = settings.qqInputSuggestionEnabled,
                    enabled = qqActive,
                    onCheckedChange = state::updateQqInputSuggestionEnabled,
                )
                SettingsGroupDivider()
                SettingsSwitchRow(
                    icon = SettingsIcons.Chat,
                    title = "表情名用作消息预览",
                    subtitle = if (lsposedMode) "在 QQ 会话列表显示发出的表情名" else "仅 LSPosed 模式可用",
                    checked = settings.effectiveQqNamedEmoticonPreviewEnabled,
                    enabled = lsposedMode,
                    onCheckedChange = state::updateQqNamedEmoticonPreviewEnabled,
                )
            }
        }

        item {
            SettingsGroup("表情收录") {
                val botStatus = when {
                    !qqBotEnabled -> "已关闭"
                    qqBotRuntimeState.phase == QqBotRuntimePhase.RUNNING -> buildString {
                        append("运行中")
                        qqBotRuntimeState.botUsername?.let { append("（$it）") }
                        append(
                            if (qqBotRuntimeState.activeHost == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                                " · 前台服务"
                            } else {
                                " · 随无障碍"
                            },
                        )
                    }
                    qqBotRuntimeState.phase == QqBotRuntimePhase.WAITING_ACCESSIBILITY -> "等待无障碍服务"
                    qqBotRuntimeState.phase == QqBotRuntimePhase.CONNECTING -> "正在连接"
                    qqBotRuntimeState.phase == QqBotRuntimePhase.ERROR ->
                        qqBotRuntimeState.lastError ?: "连接异常"
                    else -> "已开启"
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Bot,
                    title = "QQ 官方机器人收录",
                    subtitle = botStatus,
                    subtitleIsError = qqBotEnabled && qqBotRuntimeState.phase == QqBotRuntimePhase.ERROR,
                    onClick = onOpenQqBotSettings,
                )
            }
        }

        item {
            SettingsGroup("无障碍系统权限与开关") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Shield,
                    title = "无障碍服务",
                    subtitle = when {
                        !accessibilityMode -> "当前未启用无障碍模式"
                        accessibilityState == AccessibilityServiceState.RUNNING -> "运行中"
                        accessibilityState == AccessibilityServiceState.MALFUNCTIONING ->
                            "系统开关已开但服务故障，请前往系统设置关闭后重新开启"
                        else -> "未开启，点击前往系统设置"
                    },
                    subtitleIsError = accessibilityMode && accessibilityState != AccessibilityServiceState.RUNNING,
                    enabled = accessibilityMode,
                    onClick = { openSystemAccessibilitySettings(context) },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Battery,
                    title = "忽略电池优化",
                    subtitle = when {
                        !accessibilityMode -> "开启无障碍模式后建议放行，防后台被系统强杀"
                        ignoringBatteryOptimizations -> "已允许后台运行"
                        else -> "未放行，建议忽略以防无障碍服务被系统清理导致故障"
                    },
                    subtitleIsError = accessibilityMode && !ignoringBatteryOptimizations,
                    enabled = accessibilityMode && !ignoringBatteryOptimizations,
                    onClick = { openIgnoreBatteryOptimizationSettings(context) },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    SettingsGroupDivider()
                    SettingsNavigationRow(
                        icon = SettingsIcons.Tune,
                        title = "允许受限设置（Android 13+）",
                        subtitle = "无障碍开关为灰色时，点右上角菜单放行",
                        enabled = accessibilityMode && accessibilityState == AccessibilityServiceState.DISABLED,
                        onClick = { openPackageInfoSettings(context, context.packageName) },
                    )
                }
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Grid,
                    title = "添加控制中心开关",
                    subtitle = if (accessibilityMode && settings.qqOverlayTriggerMode == OverlayTriggerMode.QUICK_TILE) {
                        "下拉控制中心点磁贴单次展开表情面板"
                    } else {
                        "切换为「无障碍 + 控制中心单次展开」后可用"
                    },
                    enabled = accessibilityMode && settings.qqOverlayTriggerMode == OverlayTriggerMode.QUICK_TILE,
                    onClick = { requestAddQuickTileFromSettings(context) },
                )
            }
        }
    }

    if (showModeDialog) {
        SettingsSingleChoiceDialog(
            title = "QQ 接入模式",
            options = listOf(
                QqIntegrationMode.DISABLED to "关闭",
                QqIntegrationMode.LSPOSED to "LSPosed",
                QqIntegrationMode.ACCESSIBILITY to "无障碍悬浮窗",
            ),
            descriptions = mapOf(
                QqIntegrationMode.LSPOSED to "长按 QQ 原生表情按钮展开面板与反向导入",
                QqIntegrationMode.ACCESSIBILITY to "免 Root / LSPosed，通过悬浮窗拖放发送",
            ),
            selected = settings.qqIntegrationMode,
            onDismiss = { showModeDialog = false },
            onSelect = { mode ->
                showModeDialog = false
                state.updateIntegrationSettings(
                    qqMode = mode,
                    wechatMode = settings.wechatIntegrationMode,
                    qqTrigger = settings.qqOverlayTriggerMode,
                    wechatTrigger = settings.wechatOverlayTriggerMode,
                )
            },
        )
    }

    if (showTriggerDialog) {
        SettingsSingleChoiceDialog(
            title = "悬浮窗唤起方式",
            options = listOf(
                OverlayTriggerMode.FLOATING_BALL to "常驻悬浮球",
                OverlayTriggerMode.QUICK_TILE to "控制中心单次展开",
            ),
            selected = settings.qqOverlayTriggerMode,
            onDismiss = { showTriggerDialog = false },
            onSelect = { trigger ->
                showTriggerDialog = false
                state.updateIntegrationSettings(
                    qqMode = settings.qqIntegrationMode,
                    wechatMode = settings.wechatIntegrationMode,
                    qqTrigger = trigger,
                    wechatTrigger = settings.wechatOverlayTriggerMode,
                )
            },
        )
    }
}

@Composable
fun WechatIntegrationSettingsScreen(
    state: EmoRepoState,
    onBack: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val settings = state.settings
    val accessibilityState = rememberAccessibilityServiceState(context)
    val ignoringBatteryOptimizations = rememberIgnoringBatteryOptimizationsState(context)
    var showModeDialog by remember { mutableStateOf(false) }
    var showTriggerDialog by remember { mutableStateOf(false) }

    val accessibilityMode = settings.wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SettingsTopBar(title = "微信", onBack = onBack, showBack = showBackButton) }

        item {
            SettingsGroup("接入方式") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "接入模式",
                    subtitle = wechatModeLabel(settings.wechatIntegrationMode),
                    onClick = { showModeDialog = true },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Bubble,
                    title = "悬浮窗唤起方式",
                    subtitle = if (accessibilityMode) {
                        triggerModeLabel(settings.wechatOverlayTriggerMode)
                    } else {
                        "${triggerModeLabel(settings.wechatOverlayTriggerMode)}（开启无障碍后生效）"
                    },
                    enabled = accessibilityMode,
                    onClick = { showTriggerDialog = true },
                )
                SettingsGroupDivider()
                SettingsSwitchRow(
                    icon = SettingsIcons.Scrub,
                    title = "静图转 GIF 发送",
                    subtitle = if (accessibilityMode) {
                        "静图临时转为动图表情发送，不修改仓库原图"
                    } else {
                        "开启无障碍悬浮窗后生效"
                    },
                    checked = settings.wechatAccessibilityStaticToGif,
                    enabled = accessibilityMode,
                    onCheckedChange = { checked ->
                        state.updateStaticToGifSettings(settings.qqAccessibilityStaticToGif, checked)
                    },
                )
            }
        }

        item {
            SettingsGroup("无障碍系统权限与开关") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Shield,
                    title = "无障碍服务",
                    subtitle = when {
                        !accessibilityMode -> "当前未启用无障碍模式"
                        accessibilityState == AccessibilityServiceState.RUNNING -> "运行中"
                        accessibilityState == AccessibilityServiceState.MALFUNCTIONING ->
                            "系统开关已开但服务故障，请前往系统设置关闭后重新开启"
                        else -> "未开启，点击前往系统设置"
                    },
                    subtitleIsError = accessibilityMode && accessibilityState != AccessibilityServiceState.RUNNING,
                    enabled = accessibilityMode,
                    onClick = { openSystemAccessibilitySettings(context) },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Battery,
                    title = "忽略电池优化",
                    subtitle = when {
                        !accessibilityMode -> "开启无障碍模式后建议放行，防后台被系统强杀"
                        ignoringBatteryOptimizations -> "已允许后台运行"
                        else -> "未放行，建议忽略以防无障碍服务被系统清理导致故障"
                    },
                    subtitleIsError = accessibilityMode && !ignoringBatteryOptimizations,
                    enabled = accessibilityMode && !ignoringBatteryOptimizations,
                    onClick = { openIgnoreBatteryOptimizationSettings(context) },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    SettingsGroupDivider()
                    SettingsNavigationRow(
                        icon = SettingsIcons.Tune,
                        title = "允许受限设置（Android 13+）",
                        subtitle = "无障碍开关为灰色时，点右上角菜单放行",
                        enabled = accessibilityMode && accessibilityState == AccessibilityServiceState.DISABLED,
                        onClick = { openPackageInfoSettings(context, context.packageName) },
                    )
                }
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Folder,
                    title = "微信照片权限",
                    subtitle = "需在微信应用信息中授予「允许访问全部照片」",
                    enabled = accessibilityMode,
                    onClick = { openPackageInfoSettings(context, WECHAT_PACKAGE_NAME) },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Grid,
                    title = "添加控制中心开关",
                    subtitle = if (accessibilityMode && settings.wechatOverlayTriggerMode == OverlayTriggerMode.QUICK_TILE) {
                        "下拉控制中心点磁贴单次展开表情面板"
                    } else {
                        "切换为「无障碍 + 控制中心单次展开」后可用"
                    },
                    enabled = accessibilityMode && settings.wechatOverlayTriggerMode == OverlayTriggerMode.QUICK_TILE,
                    onClick = { requestAddQuickTileFromSettings(context) },
                )
            }
        }
    }

    if (showModeDialog) {
        SettingsSingleChoiceDialog(
            title = "微信接入模式",
            options = listOf(
                WechatIntegrationMode.DISABLED to "关闭",
                WechatIntegrationMode.ACCESSIBILITY to "无障碍悬浮窗",
            ),
            selected = settings.wechatIntegrationMode,
            onDismiss = { showModeDialog = false },
            onSelect = { mode ->
                showModeDialog = false
                state.updateIntegrationSettings(
                    qqMode = settings.qqIntegrationMode,
                    wechatMode = mode,
                    qqTrigger = settings.qqOverlayTriggerMode,
                    wechatTrigger = settings.wechatOverlayTriggerMode,
                )
            },
        )
    }

    if (showTriggerDialog) {
        SettingsSingleChoiceDialog(
            title = "悬浮窗唤起方式",
            options = listOf(
                OverlayTriggerMode.FLOATING_BALL to "常驻悬浮球",
                OverlayTriggerMode.QUICK_TILE to "控制中心单次展开",
            ),
            selected = settings.wechatOverlayTriggerMode,
            onDismiss = { showTriggerDialog = false },
            onSelect = { trigger ->
                showTriggerDialog = false
                state.updateIntegrationSettings(
                    qqMode = settings.qqIntegrationMode,
                    wechatMode = settings.wechatIntegrationMode,
                    qqTrigger = settings.qqOverlayTriggerMode,
                    wechatTrigger = trigger,
                )
            },
        )
    }
}

@Composable
internal fun rememberAccessibilityServiceState(context: Context): AccessibilityServiceState {
    val lifecycleOwner = LocalLifecycleOwner.current
    val serviceRunning by EmoRepoAccessibilityService.runningState.collectAsState()
    var enabledInSettings by remember {
        mutableStateOf(EmoRepoAccessibilityService.isEnabledInSettings(context))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                enabledInSettings = EmoRepoAccessibilityService.isEnabledInSettings(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return when {
        serviceRunning -> AccessibilityServiceState.RUNNING
        enabledInSettings -> AccessibilityServiceState.MALFUNCTIONING
        else -> AccessibilityServiceState.DISABLED
    }
}

@Composable
internal fun rememberIgnoringBatteryOptimizationsState(context: Context): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var ignoring by remember {
        mutableStateOf(EmoRepoAccessibilityService.isIgnoringBatteryOptimizations(context))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoring = EmoRepoAccessibilityService.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return ignoring
}

internal fun openIgnoreBatteryOptimizationSettings(context: Context) {
    val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(directIntent) }.isSuccess) return
    val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(listIntent) }.isSuccess) return
    openPackageInfoSettings(context, context.packageName)
}

internal fun qqModeLabel(mode: QqIntegrationMode): String = when (mode) {
    QqIntegrationMode.DISABLED -> "已关闭"
    QqIntegrationMode.LSPOSED -> "LSPosed"
    QqIntegrationMode.ACCESSIBILITY -> "无障碍悬浮窗"
}

internal fun wechatModeLabel(mode: WechatIntegrationMode): String = when (mode) {
    WechatIntegrationMode.DISABLED -> "已关闭"
    WechatIntegrationMode.ACCESSIBILITY -> "无障碍悬浮窗"
}

internal fun triggerModeLabel(mode: OverlayTriggerMode): String = when (mode) {
    OverlayTriggerMode.FLOATING_BALL -> "常驻悬浮球"
    OverlayTriggerMode.QUICK_TILE -> "控制中心单次展开"
}

private fun openSystemAccessibilitySettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun openPackageInfoSettings(context: Context, packageName: String) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun requestAddQuickTileFromSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val manager = context.getSystemService(StatusBarManager::class.java)
        if (manager != null) {
            manager.requestAddTileService(
                ComponentName(context, EmoRepoQuickTileService::class.java),
                context.getString(R.string.quick_tile_label),
                Icon.createWithResource(context, R.drawable.ic_tile_emorepo),
                context.mainExecutor,
            ) { result ->
                val text = when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加「表情仓」控制中心开关"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "「表情仓」开关已在控制中心"
                    else -> "未添加，可稍后下拉控制中心手动编辑"
                }
                Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
            }
            return
        }
    }
    Toast.makeText(context, "请下拉控制中心点编辑，手动将「表情仓」磁贴拖入面板", Toast.LENGTH_LONG).show()
}
