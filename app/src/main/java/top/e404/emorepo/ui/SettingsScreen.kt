package top.e404.emorepo.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.MaintenancePhase
import top.e404.emorepo.config.SyncPhase
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.qqbot.QqBotKeepAliveMode
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotRuntimePhase
import top.e404.emorepo.qqbot.QqBotSettingsStore
import top.e404.emorepo.update.AppUpdatePhase

@Composable
fun SettingsScreen(
    state: EmoRepoState,
    onBack: () -> Unit,
    onOpenQqBotSettings: () -> Unit,
) {
    val context = LocalContext.current
    val qqBotRuntimeState by QqBotRuntime.state.collectAsState()
    val qqBotEnabled = remember(qqBotRuntimeState) { QqBotSettingsStore(context).load().enabled }
    val current = state.settings
    var authorName by remember(current) { mutableStateOf(current.authorName) }
    var authorEmail by remember(current) { mutableStateOf(current.authorEmail) }
    var deviceId by remember(current) { mutableStateOf(current.deviceId) }
    var maximumRecords by remember(current) { mutableStateOf(current.recentMaximumRecords.toString()) }
    var recentDelay by remember(current) { mutableStateOf(current.recentSyncDelayMinutes.toString()) }
    var backgroundInterval by remember(current) {
        mutableStateOf(current.backgroundSyncIntervalMinutes.toString())
    }
    var commitMessage by remember(current) { mutableStateOf(current.commitMessage) }
    var qqPanelColumns by remember(current) { mutableStateOf(current.qqPanelColumns) }
    var qqPanelPackScrubEnabled by remember(current) { mutableStateOf(current.qqPanelPackScrubEnabled) }
    var newToken by remember { mutableStateOf("") }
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
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onBack) { Text("返回") }
                Text("软件设置", style = MaterialTheme.typography.titleLarge)
            }
        }
        item {
            SettingsCard("软件更新") {
                Text("当前版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
                state.updateState.latestVersionName?.let { version -> Text("最新版本：$version") }
                Text(state.updateState.message)
                state.updateState.progressPercent?.let { progress -> Text("下载进度：$progress%") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = state::checkForUpdate,
                        enabled = state.updateState.phase !in setOf(
                            AppUpdatePhase.CHECKING,
                            AppUpdatePhase.DOWNLOADING,
                        ),
                    ) { Text(if (state.updateState.phase == AppUpdatePhase.CHECKING) "检查中" else "检查更新") }
                    if (state.updateState.phase == AppUpdatePhase.AVAILABLE) {
                        Button(
                            onClick = state::downloadUpdate,
                            enabled = state.updateState.downloadEnabled,
                        ) { Text("下载并安装") }
                    }
                    if (state.updateState.installEnabled) {
                        Button(
                            onClick = {
                                state.requestUpdateInstall(context, installPermissionLauncher::launch)
                            },
                        ) { Text("安装更新") }
                    }
                }
            }
        }
        item {
            SettingsCard("仓库") {
                Text(current.remoteUrl)
                Text(syncStatusText(state), style = MaterialTheme.typography.bodyMedium)
                state.syncStatus.lastSuccessTime?.let { time ->
                    Text("最近成功：${DateFormat.getDateTimeInstance().format(Date(time))}")
                }
                state.syncStatus.lastError?.let { Text("最近错误：$it", color = MaterialTheme.colorScheme.error) }
                state.repositoryStorage?.let { storage ->
                    Text(
                        "工作区 ${formatBytes(storage.worktreeBytes)} · Git ${formatBytes(storage.gitBytes)} · " +
                            if (storage.shallow) "浅历史" else "完整历史",
                    )
                }
                Text(maintenanceStatusText(state), style = MaterialTheme.typography.bodyMedium)
                state.maintenanceStatus.lastRunTime?.let { time ->
                    Text("最近优化：${DateFormat.getDateTimeInstance().format(Date(time))}")
                }
                val beforeBytes = state.maintenanceStatus.beforeBytes
                val afterBytes = state.maintenanceStatus.afterBytes
                if (beforeBytes != null && afterBytes != null) {
                    Text("空间变化：${formatBytes(beforeBytes)} → ${formatBytes(afterBytes)}")
                }
                state.maintenanceStatus.message?.let { Text(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = state::syncNow, enabled = !state.busy) { Text("立即同步") }
                    OutlinedButton(
                        onClick = state::optimizeRepository,
                        enabled = !state.busy && state.maintenanceStatus.phase !in setOf(
                            MaintenancePhase.QUEUED,
                            MaintenancePhase.RUNNING,
                        ),
                    ) { Text("立即优化仓库") }
                }
            }
        }
        item {
            SettingsCard("Git 身份") {
                OutlinedTextField(
                    value = authorName,
                    onValueChange = { authorName = it },
                    label = { Text("作者名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = authorEmail,
                    onValueChange = { authorEmail = it },
                    label = { Text("作者邮箱") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item {
            SettingsCard("同步") {
                NumberField(backgroundInterval, { backgroundInterval = it }, "后台轮询间隔（分钟，0 为关闭）")
                NumberField(recentDelay, { recentDelay = it }, "使用记录同步延迟（分钟）")
                OutlinedTextField(
                    value = commitMessage,
                    onValueChange = { commitMessage = it },
                    label = { Text("提交信息") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item {
            SettingsCard("使用记录") {
                OutlinedTextField(
                    value = deviceId,
                    onValueChange = { deviceId = it },
                    label = { Text("设备 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                NumberField(maximumRecords, { maximumRecords = it }, "本设备最大记录数")
            }
        }
        item {
            SettingsCard("应用接入与悬浮窗") {
                Text(
                    "无 Root / LSPosed 环境或使用微信时可开启无障碍悬浮窗；以下选项切换后立即生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AppIntegrationSection(
                    qqIntegrationMode = current.qqIntegrationMode,
                    wechatIntegrationMode = current.wechatIntegrationMode,
                    qqOverlayTriggerMode = current.qqOverlayTriggerMode,
                    wechatOverlayTriggerMode = current.wechatOverlayTriggerMode,
                    qqStaticToGif = current.qqAccessibilityStaticToGif,
                    wechatStaticToGif = current.wechatAccessibilityStaticToGif,
                    floatingBallLabel = current.floatingBallLabel,
                    onUpdate = state::updateIntegrationSettings,
                    onStaticToGifChange = state::updateStaticToGifSettings,
                    onFloatingBallLabelChange = state::updateFloatingBallLabel,
                )
            }
        }
        item {
            SettingsCard("QQ 官方机器人收录") {
                val statusLabel = when {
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(statusLabel, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = onOpenQqBotSettings) { Text("配置") }
                }
            }
        }
        item {
            SettingsCard("表情面板") {
                Text("每行 $qqPanelColumns 个表情")
                Slider(
                    value = qqPanelColumns.toFloat(),
                    onValueChange = { qqPanelColumns = it.roundToInt() },
                    valueRange = 3f..8f,
                    steps = 4,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("底栏拖动快选表情包", style = MaterialTheme.typography.bodyLarge)
                        HelpTooltipButton(
                            "开启后在底部表情包栏按住左右拖动，可按从左到右相对位置快速切换全部表情包（含折叠区，折叠包带灰色遮罩），伴随缩放动效与振动反馈。",
                        )
                    }
                    Switch(
                        checked = qqPanelPackScrubEnabled,
                        onCheckedChange = { qqPanelPackScrubEnabled = it },
                    )
                }
                Text("同时作用于 QQ LSPosed 面板与无障碍悬浮窗面板。")
            }
        }
        item {
            Button(
                onClick = {
                    state.updateSettings(
                        current.copy(
                            authorName = authorName,
                            authorEmail = authorEmail,
                            deviceId = deviceId,
                            recentMaximumRecords = maximumRecords.toIntOrNull() ?: -1,
                            recentSyncDelayMinutes = recentDelay.toIntOrNull() ?: -1,
                            backgroundSyncIntervalMinutes = backgroundInterval.toIntOrNull() ?: -1,
                            commitMessage = commitMessage,
                            qqPanelColumns = qqPanelColumns,
                            qqPanelPackScrubEnabled = qqPanelPackScrubEnabled,
                        ),
                    )
                },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存设置") }
        }
        item {
            SettingsCard("凭据") {
                Text("现有 Token 不会回显。输入新 Token 后替换；公开仓库可清除。")
                OutlinedTextField(
                    value = newToken,
                    onValueChange = { newToken = it },
                    label = { Text("新 Token") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { state.updateToken(newToken); newToken = "" },
                        enabled = newToken.isNotBlank() && !state.busy,
                    ) { Text("更新 Token") }
                    OutlinedButton(onClick = { state.updateToken(null) }, enabled = !state.busy) {
                        Text("清除 Token")
                    }
                }
            }
        }
        item {
            SettingsCard("诊断") {
                if (TelemetryReporter.isConfigured()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("自动上报诊断与调试数据", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "仅上报脱敏后的设备参数、各阶段耗时与完整错误栈，不含聊天内容、Token、图片或截屏。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = current.telemetryEnabled,
                            onCheckedChange = state::updateTelemetryEnabled,
                        )
                    }
                }
                Text(
                    "也可手动导出脱敏后的本地应用、同步和 QQ Hook 日志 ZIP。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                        diagnosticExportLauncher.launch("EmoRepo-diagnostics-$time.zip")
                    },
                    enabled = !state.busy,
                ) { Text("导出诊断日志") }
            }
        }
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun NumberField(value: String, onValueChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = { input -> if (input.all(Char::isDigit)) onValueChange(input) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun syncStatusText(state: EmoRepoState): String = when (state.syncStatus.phase) {
    SyncPhase.IDLE -> "尚未同步"
    SyncPhase.RUNNING -> "正在同步"
    SyncPhase.SUCCESS -> "同步正常"
    SyncPhase.ERROR -> "同步失败"
}

private fun maintenanceStatusText(state: EmoRepoState): String = when (state.maintenanceStatus.phase) {
    MaintenancePhase.IDLE -> "仓库尚未执行空间优化"
    MaintenancePhase.QUEUED -> "仓库优化已排队"
    MaintenancePhase.RUNNING -> "正在后台优化仓库"
    MaintenancePhase.SUCCESS -> "最近仓库优化成功"
    MaintenancePhase.SKIPPED -> "最近仓库优化无需执行"
    MaintenancePhase.ERROR -> "最近仓库优化失败"
}

private fun formatBytes(bytes: Long): String {
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return if (bytes >= gib) String.format(Locale.US, "%.2f GiB", bytes / gib)
    else String.format(Locale.US, "%.1f MiB", bytes / mib)
}
