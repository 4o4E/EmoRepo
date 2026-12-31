package top.e404.emorepo.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.DEFAULT_FLOATING_BALL_LABEL
import top.e404.emorepo.config.FLOATING_BALL_LABEL_PRESETS
import top.e404.emorepo.config.MAXIMUM_PACK_LIST_COLUMNS
import top.e404.emorepo.config.MAXIMUM_QQ_PANEL_COLUMNS
import top.e404.emorepo.config.MAXIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT
import top.e404.emorepo.config.MINIMUM_PACK_LIST_COLUMNS
import top.e404.emorepo.config.MINIMUM_QQ_PANEL_COLUMNS
import top.e404.emorepo.config.MINIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT
import top.e404.emorepo.config.MaintenancePhase
import top.e404.emorepo.config.QQ_PANEL_SCRUB_WIDTH_STEP_PERCENT
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.SyncPhase
import top.e404.emorepo.config.WechatIntegrationMode
import top.e404.emorepo.config.validateFloatingBallLabel
import top.e404.emorepo.config.validated
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.qqbot.QqBotKeepAliveMode
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotRuntimePhase
import top.e404.emorepo.qqbot.QqBotSettingsStore
import top.e404.emorepo.security.KeystoreTokenStore
import top.e404.emorepo.update.AppUpdatePhase

private enum class ActiveSettingsDialog {
    NONE,
    OPTIMIZE_REPOSITORY,
    BACKGROUND_INTERVAL,
    COMMIT_MESSAGE,
    AUTHOR_NAME,
    AUTHOR_EMAIL,
    GIT_TOKEN,
    DEVICE_ID,
    MAX_RECENT_RECORDS,
    RECENT_SYNC_DELAY,
    FLOATING_BALL_LABEL,
    APP_UPDATE,
}

enum class SettingsDetailPane {
    QQ_INTEGRATION,
    WECHAT_INTEGRATION,
    QQ_BOT,
    QQ_BOT_ADVANCED,
}

@Composable
fun SettingsScreen(
    state: EmoRepoState,
    onBack: () -> Unit,
    onOpenQqIntegration: () -> Unit,
    onOpenWechatIntegration: () -> Unit,
    onOpenQqBotSettings: () -> Unit,
    selectedDetail: SettingsDetailPane? = null,
) {
    val context = LocalContext.current
    val tokenStore = remember(context) { KeystoreTokenStore(context) }
    val qqBotRuntimeState by QqBotRuntime.state.collectAsState()
    val qqBotEnabled = remember(qqBotRuntimeState) { QqBotSettingsStore(context).load().enabled }
    val current = state.settings
    var hasToken by remember { mutableStateOf(tokenStore.hasToken()) }
    var activeDialog by remember { mutableStateOf(ActiveSettingsDialog.NONE) }

    val diagnosticExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { destination ->
        if (destination != null) state.exportDiagnostics(destination)
    }
    val installPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        state.resumeUpdateInstall(context)
    }

    LaunchedEffect(Unit) {
        state.refreshSyncStatus()
        state.refreshRepositoryStatus()
        hasToken = tokenStore.hasToken()
    }
    LaunchedEffect(state.updateState.phase) {
        if (state.updateState.phase == AppUpdatePhase.READY_TO_INSTALL) {
            state.requestUpdateInstall(context, installPermissionLauncher::launch)
        }
    }
    LaunchedEffect(state.maintenanceStatus.phase) {
        while (state.maintenanceStatus.phase in setOf(MaintenancePhase.QUEUED, MaintenancePhase.RUNNING)) {
            delay(1_000)
            state.refreshSyncStatus()
            state.refreshRepositoryStatus()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SettingsTopBar(title = "设置", onBack = onBack) }

        item {
            SettingsGroup("仓库") {
                val syncSubtitle = buildString {
                    append(syncStatusText(state))
                    state.syncStatus.lastSuccessTime?.let { time ->
                        append(" · ")
                        append(DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(time)))
                    }
                    state.syncStatus.lastError?.let { err ->
                        append("\n")
                        append(err)
                    }
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Sync,
                    title = "立即同步",
                    subtitle = syncSubtitle,
                    subtitleIsError = state.syncStatus.phase == SyncPhase.ERROR,
                    enabled = !state.busy,
                    showChevron = false,
                    onClick = state::syncNow,
                )
                SettingsGroupDivider()
                val storageSummary = state.repositoryStorage?.let { storage ->
                    "工作区 ${formatBytes(storage.worktreeBytes)} · Git ${formatBytes(storage.gitBytes)} · " +
                        if (storage.shallow) "浅历史" else "完整历史"
                } ?: maintenanceStatusText(state)
                val optimizeSubtitle = buildString {
                    append(storageSummary)
                    state.maintenanceStatus.message?.takeIf(String::isNotBlank)?.let { msg ->
                        append("\n")
                        append(msg)
                    }
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Storage,
                    title = "空间优化",
                    subtitle = optimizeSubtitle,
                    enabled = !state.busy && state.maintenanceStatus.phase !in setOf(
                        MaintenancePhase.QUEUED,
                        MaintenancePhase.RUNNING,
                    ),
                    showChevron = false,
                    onClick = { activeDialog = ActiveSettingsDialog.OPTIMIZE_REPOSITORY },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Clock,
                    title = "后台轮询间隔",
                    subtitle = if (current.backgroundSyncIntervalMinutes == 0) {
                        "已关闭"
                    } else {
                        "每 ${current.backgroundSyncIntervalMinutes} 分钟"
                    },
                    onClick = { activeDialog = ActiveSettingsDialog.BACKGROUND_INTERVAL },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Commit,
                    title = "默认提交说明",
                    subtitle = current.commitMessage,
                    onClick = { activeDialog = ActiveSettingsDialog.COMMIT_MESSAGE },
                )
            }
        }

        item {
            SettingsGroup("Git 身份与凭据") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Person,
                    title = "作者名",
                    subtitle = current.authorName.ifBlank { "未设置" },
                    onClick = { activeDialog = ActiveSettingsDialog.AUTHOR_NAME },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Mail,
                    title = "作者邮箱",
                    subtitle = current.authorEmail.ifBlank { "未设置" },
                    onClick = { activeDialog = ActiveSettingsDialog.AUTHOR_EMAIL },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Key,
                    title = "访问凭据（Token）",
                    subtitle = if (hasToken) "已加密保存（点击更新或清除）" else "未配置（公开只读可留空）",
                    onClick = { activeDialog = ActiveSettingsDialog.GIT_TOKEN },
                )
            }
        }

        item {
            SettingsGroup("使用记录") {
                SettingsSwitchRow(
                    icon = SettingsIcons.History,
                    title = "记录使用明细",
                    subtitle = "独立保存近 30 天使用明细与超期按月统计，关闭时停记并保留已有历史",
                    checked = current.recordUsageHistory,
                    onCheckedChange = { checked ->
                        state.updateUsageSortingSettings(
                            recordUsageHistory = checked,
                            sortByFrequency = if (checked) current.sortByFrequency else false,
                        )
                    },
                )
                SettingsGroupDivider()
                SettingsSwitchRow(
                    icon = SettingsIcons.Sort,
                    title = "按常用度排序",
                    subtitle = if (current.recordUsageHistory) {
                        "开启后常用表情与表情包内均按常用度自动排序，保留原始顺序，开启期间无法手动排序"
                    } else {
                        "请先开启「记录使用明细」；开启后保留原始顺序，启用期间无法手动排序"
                    },
                    checked = current.effectiveSortByFrequency,
                    enabled = current.recordUsageHistory,
                    onCheckedChange = { checked ->
                        state.updateUsageSortingSettings(
                            recordUsageHistory = current.recordUsageHistory,
                            sortByFrequency = checked,
                        )
                    },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Device,
                    title = "设备 ID",
                    subtitle = current.deviceId,
                    onClick = { activeDialog = ActiveSettingsDialog.DEVICE_ID },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.History,
                    title = "最大保留条数",
                    subtitle = if (current.recentMaximumRecords == 0) {
                        "不记录"
                    } else {
                        "最多 ${current.recentMaximumRecords} 条"
                    },
                    onClick = { activeDialog = ActiveSettingsDialog.MAX_RECENT_RECORDS },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Clock,
                    title = "同步延迟",
                    subtitle = if (current.recentSyncDelayMinutes == 0) {
                        "立即同步"
                    } else {
                        "${current.recentSyncDelayMinutes} 分钟"
                    },
                    onClick = { activeDialog = ActiveSettingsDialog.RECENT_SYNC_DELAY },
                )
            }
        }

        item {
            SettingsGroup("表情面板与接入") {
                val qqSummary = if (current.qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY) {
                    "${qqModeLabel(current.qqIntegrationMode)} · ${triggerModeLabel(current.qqOverlayTriggerMode)}"
                } else {
                    qqModeLabel(current.qqIntegrationMode)
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "QQ 接入",
                    subtitle = qqSummary,
                    selected = selectedDetail == SettingsDetailPane.QQ_INTEGRATION,
                    onClick = onOpenQqIntegration,
                )
                SettingsGroupDivider()
                val qqActive = current.qqIntegrationMode != QqIntegrationMode.DISABLED
                SettingsSwitchRow(
                    icon = SettingsIcons.AutoAwesome,
                    title = "QQ 输入联想表情",
                    subtitle = if (qqActive) {
                        "在 QQ 聊天框输入表情名或首字母，长按候选可预览"
                    } else {
                        "开启 QQ LSPosed 或无障碍接入后生效"
                    },
                    checked = current.qqInputSuggestionEnabled,
                    enabled = qqActive,
                    onCheckedChange = state::updateQqInputSuggestionEnabled,
                )
                SettingsGroupDivider()
                val wechatSummary = if (current.wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY) {
                    "${wechatModeLabel(current.wechatIntegrationMode)} · ${triggerModeLabel(current.wechatOverlayTriggerMode)}"
                } else {
                    wechatModeLabel(current.wechatIntegrationMode)
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "微信接入",
                    subtitle = wechatSummary,
                    selected = selectedDetail == SettingsDetailPane.WECHAT_INTEGRATION,
                    onClick = onOpenWechatIntegration,
                )
                SettingsGroupDivider()
                SettingsSliderRow(
                    icon = SettingsIcons.Grid,
                    title = "表情包列表列数",
                    subtitle = "主页表情包网格每行显示数量",
                    value = current.packListColumns,
                    valueRange = MINIMUM_PACK_LIST_COLUMNS..MAXIMUM_PACK_LIST_COLUMNS,
                    valueLabel = { col -> "$col 列" },
                    onValueChange = state::updatePackListColumns,
                )
                SettingsGroupDivider()
                SettingsSliderRow(
                    icon = SettingsIcons.Grid,
                    title = "表情面板列数",
                    subtitle = "QQ 与无障碍悬浮窗面板共用",
                    value = current.qqPanelColumns,
                    valueRange = MINIMUM_QQ_PANEL_COLUMNS..MAXIMUM_QQ_PANEL_COLUMNS,
                    valueLabel = { col -> "$col 列" },
                    onValueChange = { col ->
                        state.updatePanelSettings(columns = col)
                    },
                )
                SettingsGroupDivider()
                SettingsSliderRow(
                    icon = SettingsIcons.Tune,
                    title = "底栏滑动条宽度",
                    subtitle = "调节底部快选胶囊占表情面板宽度的比例",
                    value = current.qqPanelScrubWidthPercent,
                    valueRange = MINIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT..MAXIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT,
                    step = QQ_PANEL_SCRUB_WIDTH_STEP_PERCENT,
                    valueLabel = { pct -> "$pct%" },
                    onValueChange = { pct ->
                        state.updatePanelSettings(scrubWidthPercent = pct)
                    },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Bubble,
                    title = "悬浮球显示图标",
                    subtitle = current.floatingBallLabel,
                    onClick = { activeDialog = ActiveSettingsDialog.FLOATING_BALL_LABEL },
                )
            }
        }

        item {
            SettingsGroup("扩展") {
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
                    selected = selectedDetail == SettingsDetailPane.QQ_BOT ||
                        selectedDetail == SettingsDetailPane.QQ_BOT_ADVANCED,
                    onClick = onOpenQqBotSettings,
                )
            }
        }

        item {
            SettingsGroup("系统") {
                if (TelemetryReporter.isConfigured()) {
                    SettingsSwitchRow(
                        icon = SettingsIcons.Diagnostic,
                        title = "自动上报诊断数据",
                        subtitle = "仅含脱敏耗时与错误栈，不含聊天内容与凭据",
                        checked = current.telemetryEnabled,
                        onCheckedChange = state::updateTelemetryEnabled,
                    )
                    SettingsGroupDivider()
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Folder,
                    title = "导出诊断日志",
                    subtitle = "导出脱敏本地应用、同步与 Hook 日志 ZIP",
                    enabled = !state.busy,
                    onClick = {
                        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        diagnosticExportLauncher.launch("EmoRepo-diagnostics-$time.zip")
                    },
                )
                SettingsGroupDivider()
                val updateSubtitle = buildString {
                    append("v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
                    state.updateState.latestVersionName?.let { latest ->
                        append(" · 最新 $latest")
                    }
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Update,
                    title = "软件更新",
                    subtitle = updateSubtitle,
                    onClick = { activeDialog = ActiveSettingsDialog.APP_UPDATE },
                )
            }
        }
    }

    when (activeDialog) {
        ActiveSettingsDialog.OPTIMIZE_REPOSITORY -> AlertDialog(
            onDismissRequest = { activeDialog = ActiveSettingsDialog.NONE },
            title = { Text("执行空间优化？") },
            text = {
                Text("将先同步本地更改，再在后台清理并压缩 Git 历史冗余对象以释放存储空间，不会删除已有表情。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        activeDialog = ActiveSettingsDialog.NONE
                        state.optimizeRepository()
                    },
                ) { Text("开始优化") }
            },
            dismissButton = {
                TextButton(onClick = { activeDialog = ActiveSettingsDialog.NONE }) { Text("取消") }
            },
        )

        ActiveSettingsDialog.BACKGROUND_INTERVAL -> SettingsTextInputDialog(
            title = "后台轮询间隔",
            initialValue = current.backgroundSyncIntervalMinutes.toString(),
            label = "分钟（0 为关闭，开启至少 15）",
            keyboardType = KeyboardType.Number,
            digitsOnly = true,
            validate = { raw ->
                val v = raw.toIntOrNull()
                runCatching { current.copy(backgroundSyncIntervalMinutes = v ?: -1).validated() }
                    .exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(backgroundSyncIntervalMinutes = raw.toInt()))
            },
        )

        ActiveSettingsDialog.COMMIT_MESSAGE -> SettingsTextInputDialog(
            title = "默认提交说明",
            initialValue = current.commitMessage,
            label = "Git 提交说明",
            validate = { raw ->
                runCatching { current.copy(commitMessage = raw).validated() }.exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(commitMessage = raw))
            },
        )

        ActiveSettingsDialog.AUTHOR_NAME -> SettingsTextInputDialog(
            title = "Git 作者名",
            initialValue = current.authorName,
            label = "作者名",
            validate = { raw ->
                runCatching { current.copy(authorName = raw).validated() }.exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(authorName = raw))
            },
        )

        ActiveSettingsDialog.AUTHOR_EMAIL -> SettingsTextInputDialog(
            title = "Git 作者邮箱",
            initialValue = current.authorEmail,
            label = "作者邮箱",
            keyboardType = KeyboardType.Email,
            validate = { raw ->
                runCatching { current.copy(authorEmail = raw).validated() }.exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(authorEmail = raw))
            },
        )

        ActiveSettingsDialog.GIT_TOKEN -> SettingsTextInputDialog(
            title = "访问凭据（Token）",
            initialValue = "",
            label = "输入新 Token",
            helperText = "现有 Token 经 Android Keystore 加密存储且永不回显；留空请点清除。",
            isPassword = true,
            clearButtonLabel = if (hasToken) "清除" else null,
            validate = { raw -> if (raw.isBlank()) "请输入新 Token，或点击「清除」移除现有凭据" else null },
            onClear = {
                activeDialog = ActiveSettingsDialog.NONE
                state.updateToken(null)
                hasToken = false
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.updateToken(raw)
                hasToken = true
            },
        )

        ActiveSettingsDialog.DEVICE_ID -> SettingsTextInputDialog(
            title = "设备 ID",
            initialValue = current.deviceId,
            label = "设备 ID",
            helperText = "用于区分各设备的最近使用记录文件，修改后自动合并并重命名。",
            validate = { raw ->
                runCatching { current.copy(deviceId = raw).validated() }.exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(deviceId = raw))
            },
        )

        ActiveSettingsDialog.MAX_RECENT_RECORDS -> SettingsTextInputDialog(
            title = "本设备最大保留条数",
            initialValue = current.recentMaximumRecords.toString(),
            label = "条数（0 表示不记录）",
            keyboardType = KeyboardType.Number,
            digitsOnly = true,
            validate = { raw ->
                val v = raw.toIntOrNull()
                runCatching { current.copy(recentMaximumRecords = v ?: -1).validated() }
                    .exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(recentMaximumRecords = raw.toInt()))
            },
        )

        ActiveSettingsDialog.RECENT_SYNC_DELAY -> SettingsTextInputDialog(
            title = "使用记录同步延迟",
            initialValue = current.recentSyncDelayMinutes.toString(),
            label = "分钟（0 为每次使用后立即同步）",
            keyboardType = KeyboardType.Number,
            digitsOnly = true,
            validate = { raw ->
                val v = raw.toIntOrNull()
                runCatching { current.copy(recentSyncDelayMinutes = v ?: -1).validated() }
                    .exceptionOrNull()?.message
            },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { raw ->
                activeDialog = ActiveSettingsDialog.NONE
                state.autoSaveSettings(current.copy(recentSyncDelayMinutes = raw.toInt()))
            },
        )

        ActiveSettingsDialog.FLOATING_BALL_LABEL -> FloatingBallLabelDialog(
            initialLabel = current.floatingBallLabel,
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
            onConfirm = { label ->
                activeDialog = ActiveSettingsDialog.NONE
                state.updateFloatingBallLabel(label)
            },
        )

        ActiveSettingsDialog.APP_UPDATE -> AppUpdateDialog(
            state = state,
            onInstall = { state.requestUpdateInstall(context, installPermissionLauncher::launch) },
            onDismiss = { activeDialog = ActiveSettingsDialog.NONE },
        )

        ActiveSettingsDialog.NONE -> Unit
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FloatingBallLabelDialog(
    initialLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var input by remember(initialLabel) { mutableStateOf(initialLabel) }
    val error = remember(input) {
        runCatching { validateFloatingBallLabel(input) }.exceptionOrNull()?.message
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("悬浮球显示图标") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FLOATING_BALL_LABEL_PRESETS.forEach { preset ->
                        FilterChip(
                            selected = input == preset,
                            onClick = { input = preset },
                            label = { Text(preset) },
                        )
                    }
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("自定义文字或 Emoji（1–2 个）") },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = error == null,
                onClick = { onConfirm(validateFloatingBallLabel(input)) },
            ) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = { input = DEFAULT_FLOATING_BALL_LABEL }) { Text("恢复默认") }
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun AppUpdateDialog(
    state: EmoRepoState,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
) {
    val update = state.updateState
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("软件更新") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("当前版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
                update.latestVersionName?.let { Text("最新版本：$it") }
                Text(
                    update.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                update.progressPercent?.let { Text("下载进度：$it%") }
            }
        },
        confirmButton = {
            when {
                update.installEnabled -> TextButton(onClick = onInstall) { Text("安装更新") }
                update.phase == AppUpdatePhase.AVAILABLE -> TextButton(
                    onClick = state::downloadUpdate,
                    enabled = update.downloadEnabled,
                ) { Text("下载并安装") }
                else -> TextButton(
                    onClick = state::checkForUpdate,
                    enabled = update.phase !in setOf(AppUpdatePhase.CHECKING, AppUpdatePhase.DOWNLOADING),
                ) { Text(if (update.phase == AppUpdatePhase.CHECKING) "检查中…" else "检查更新") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

private fun syncStatusText(state: EmoRepoState): String = when (state.syncStatus.phase) {
    SyncPhase.IDLE -> "尚未同步"
    SyncPhase.RUNNING -> "正在同步…"
    SyncPhase.SUCCESS -> "同步正常"
    SyncPhase.ERROR -> "同步失败"
}

private fun maintenanceStatusText(state: EmoRepoState): String = when (state.maintenanceStatus.phase) {
    MaintenancePhase.IDLE -> "尚未执行空间优化"
    MaintenancePhase.QUEUED -> "空间优化已排队"
    MaintenancePhase.RUNNING -> "正在后台优化仓库…"
    MaintenancePhase.SUCCESS -> "最近优化成功"
    MaintenancePhase.SKIPPED -> "暂无需优化"
    MaintenancePhase.ERROR -> "最近优化失败"
}

private fun formatBytes(bytes: Long): String {
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return if (bytes >= gib) String.format(Locale.US, "%.2f GiB", bytes / gib)
    else String.format(Locale.US, "%.1f MiB", bytes / mib)
}
