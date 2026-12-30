package top.e404.emorepo.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import top.e404.emorepo.overlay.EmoRepoAccessibilityService
import top.e404.emorepo.qqbot.KeystoreQqBotSecretStore
import top.e404.emorepo.qqbot.QqBotKeepAliveMode
import top.e404.emorepo.qqbot.QqBotRuntime
import top.e404.emorepo.qqbot.QqBotRuntimePhase
import top.e404.emorepo.qqbot.QqBotRuntimeState
import top.e404.emorepo.qqbot.QqBotSettings
import top.e404.emorepo.qqbot.QqBotSettingsStore

private const val QQ_BOT_DASHBOARD_URL = "https://q.qq.com/qqbot/dashboard/"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QqBotSettingsScreen(state: EmoRepoState, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settingsStore = remember(context) { QqBotSettingsStore(context) }
    val secretStore = remember(context) { KeystoreQqBotSecretStore(context) }
    val runtimeState by QqBotRuntime.state.collectAsState()

    var initial by remember { mutableStateOf(settingsStore.load()) }
    var enabled by remember(initial) { mutableStateOf(initial.enabled) }
    var keepAliveMode by remember(initial) { mutableStateOf(initial.keepAliveMode) }
    var autoStartOnBoot by remember(initial) { mutableStateOf(initial.autoStartOnBoot) }
    var appId by remember(initial) { mutableStateOf(initial.appId) }
    var newSecret by remember { mutableStateOf("") }
    var hasSecret by remember { mutableStateOf(secretStore.hasSecret()) }
    var defaultPackage by remember(initial) { mutableStateOf(initial.defaultPackage) }
    var allowedOpenids by remember(initial) { mutableStateOf(initial.allowedUserOpenids) }
    var pairedOpenid by remember { mutableStateOf(settingsStore.loadPairedUserOpenid()) }
    var commitMessage by remember(initial) { mutableStateOf(initial.commitMessage) }
    var debounceSeconds by remember(initial) { mutableStateOf(initial.pushDebounceSeconds.toString()) }
    var msgOnAdded by remember(initial) { mutableStateOf(initial.msgOnAdded) }
    var msgOnPushed by remember(initial) { mutableStateOf(initial.msgOnPushed) }
    var msgOnDuplicate by remember(initial) { mutableStateOf(initial.msgOnDuplicate) }
    var msgUnsupported by remember(initial) { mutableStateOf(initial.msgUnsupported) }
    var msgOnError by remember(initial) { mutableStateOf(initial.msgOnError) }
    var msgPairingSuccess by remember(initial) { mutableStateOf(initial.msgPairingSuccess) }
    var advancedExpanded by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    var accessibilityRunning by remember {
        mutableStateOf(
            EmoRepoAccessibilityService.isRunning() ||
                EmoRepoAccessibilityService.isEnabledInSettings(context),
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accessibilityRunning = EmoRepoAccessibilityService.isRunning() ||
                    EmoRepoAccessibilityService.isEnabledInSettings(context)
                pairedOpenid = settingsStore.loadPairedUserOpenid()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        QqBotRuntime.reconcile(context)
    }

    fun buildCandidate(targetEnabled: Boolean): QqBotSettings = QqBotSettings(
        enabled = targetEnabled,
        keepAliveMode = keepAliveMode,
        autoStartOnBoot = autoStartOnBoot,
        appId = appId,
        defaultPackage = defaultPackage,
        allowedUserOpenids = allowedOpenids,
        commitMessage = commitMessage,
        pushDebounceSeconds = debounceSeconds.toIntOrNull() ?: -1,
        msgOnAdded = msgOnAdded,
        msgOnPushed = msgOnPushed,
        msgOnDuplicate = msgOnDuplicate,
        msgUnsupported = msgUnsupported,
        msgOnError = msgOnError,
        msgPairingSuccess = msgPairingSuccess,
    )

    fun persistAndApply(targetEnabled: Boolean, showSavedToast: Boolean) {
        val effectiveHasSecret = hasSecret || newSecret.isNotBlank()
        val candidate = buildCandidate(targetEnabled)
        if (targetEnabled) {
            val packNames = state.packs.map { it.name }.toSet()
            val error = runCatching {
                candidate.validateForActivation(
                    hasSecret = effectiveHasSecret,
                    setupComplete = state.repositoryConfigured,
                    existingPackNames = packNames,
                )
            }.exceptionOrNull()?.message
            if (error != null) {
                validationError = error
                enabled = false
                return
            }
        } else if (candidate.pushDebounceSeconds < 0) {
            validationError = "防抖秒数必须为非负整数"
            return
        }

        // 若输入框填写了新的 AppSecret，随保存或开启开关一并加密落盘，避免分两步保存踩坑
        if (newSecret.isNotBlank()) {
            secretStore.save(newSecret)
            hasSecret = secretStore.hasSecret()
            newSecret = ""
        }

        validationError = null
        settingsStore.save(candidate)
        initial = settingsStore.load()
        enabled = initial.enabled
        if (
            targetEnabled &&
            keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            QqBotRuntime.reconcile(context)
        }
        if (showSavedToast) {
            Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
        }
    }

    LazyColumn(
        modifier = Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onBack) { Text("返回") }
                Text("QQ 官方机器人收录", style = MaterialTheme.typography.titleLarge)
            }
        }

        item {
            BotSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("启用 QQ 机器人收录", style = MaterialTheme.typography.titleMedium)
                        Text(
                            runtimeStatusText(enabled, runtimeState),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { checked -> persistAndApply(checked, showSavedToast = false) },
                    )
                }

                validationError?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                runtimeState.lastError?.takeIf { enabled }?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                if (
                    enabled &&
                    keepAliveMode == QqBotKeepAliveMode.ACCESSIBILITY_SERVICE &&
                    !accessibilityRunning
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "无障碍服务未开启",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedButton(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                        ) { Text("打开无障碍设置") }
                    }
                }
            }
        }

        item {
            BotSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("机器人与默认表情包", style = MaterialTheme.typography.titleMedium)
                    TextButton(
                        onClick = { openUrl(context, QQ_BOT_DASHBOARD_URL) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("前往开放平台")
                    }
                }
                OutlinedTextField(
                    value = appId,
                    onValueChange = { appId = it },
                    label = { Text("AppID") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newSecret,
                    onValueChange = { newSecret = it },
                    label = { Text(if (hasSecret) "AppSecret（已加密保存，输入新值可更新）" else "AppSecret") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (hasSecret) {
                    OutlinedButton(
                        onClick = {
                            secretStore.clear()
                            hasSecret = false
                            if (enabled) {
                                persistAndApply(false, showSavedToast = false)
                            }
                            Toast.makeText(context, "已清除 AppSecret", Toast.LENGTH_SHORT).show()
                        },
                    ) { Text("清除已保存 Secret") }
                }

                Text("默认收录表情包", style = MaterialTheme.typography.labelLarge)
                if (state.packs.isEmpty()) {
                    Text(
                        "仓库暂无表情包，请先在首页新建表情包。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        state.packs.forEach { pack ->
                            FilterChip(
                                selected = defaultPackage == pack.name,
                                onClick = { defaultPackage = pack.name },
                                label = { Text(pack.name) },
                            )
                        }
                    }
                }
            }
        }

        item {
            BotSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("私聊配对", style = MaterialTheme.typography.titleMedium)
                        HelpTooltipButton(
                            "未配置白名单时，启动后会在内存生成一次性配对码（未绑定前每次启动都不同）。" +
                                "复制后在 QQ 私聊发给机器人即完成绑定，之后不再生成；需换号时点解除绑定。",
                        )
                    }
                }
                val pendingCode = runtimeState.pendingPairingCode
                val currentPaired = pairedOpenid ?: settingsStore.loadPairedUserOpenid()
                if (!pendingCode.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("配对码：$pendingCode", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(
                            onClick = {
                                copyToClipboard(context, pendingCode)
                                Toast.makeText(context, "已复制配对码", Toast.LENGTH_SHORT).show()
                            },
                        ) { Text("复制") }
                    }
                } else if (allowedOpenids.isNotBlank()) {
                    Text("已使用白名单授权", style = MaterialTheme.typography.bodySmall)
                } else if (!currentPaired.isNullOrBlank() || runtimeState.paired) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("已完成私聊绑定", style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(
                            onClick = {
                                settingsStore.savePairedUserOpenid(null)
                                pairedOpenid = null
                                QqBotRuntime.reconcile(context)
                                Toast.makeText(context, "已解除绑定", Toast.LENGTH_SHORT).show()
                            },
                        ) { Text("解除绑定") }
                    }
                } else {
                    Text(
                        "开启后将自动生成一次性配对码",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            BotSettingsCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("高级设置", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { advancedExpanded = !advancedExpanded }) {
                        Text(if (advancedExpanded) "收起" else "展开")
                    }
                }

                if (advancedExpanded) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("后台保活方式", style = MaterialTheme.typography.labelLarge)
                        HelpTooltipButton(
                            "随无障碍服务（默认）：无常驻通知，需保持无障碍已开启。\n" +
                                "独立前台服务：显示静音常驻通知独立保活，不依赖无障碍，锁屏更稳。",
                        )
                    }
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        val options = listOf(
                            QqBotKeepAliveMode.ACCESSIBILITY_SERVICE to "随无障碍服务",
                            QqBotKeepAliveMode.FOREGROUND_SERVICE to "独立前台服务",
                        )
                        options.forEachIndexed { index, (mode, label) ->
                            SegmentedButton(
                                selected = keepAliveMode == mode,
                                onClick = {
                                    keepAliveMode = mode
                                    persistAndApply(enabled, showSavedToast = false)
                                },
                                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                            ) {
                                Text(label)
                            }
                        }
                    }

                    if (keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("开机自动启动前台服务", style = MaterialTheme.typography.bodyMedium)
                            Switch(
                                checked = autoStartOnBoot,
                                onCheckedChange = { checked ->
                                    autoStartOnBoot = checked
                                    persistAndApply(enabled, showSavedToast = false)
                                },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = allowedOpenids,
                        onValueChange = { allowedOpenids = it },
                        label = { Text("手动白名单 user_openid（可选，逗号分隔）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = debounceSeconds,
                        onValueChange = { input -> if (input.all(Char::isDigit)) debounceSeconds = input },
                        label = { Text("无感防抖秒数（0 为立即同步）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = commitMessage,
                        onValueChange = { commitMessage = it },
                        label = { Text("Git 提交说明") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("消息回复模板", style = MaterialTheme.typography.labelLarge)
                        HelpTooltipButton(
                            "任意一项留空即跳过该阶段发送。\n" +
                                "可用占位符：<package>、<count>、<duplicate_count>、<filename>、<commit>、<error>。",
                        )
                    }
                    OutlinedTextField(
                        value = msgOnAdded,
                        onValueChange = { msgOnAdded = it },
                        label = { Text("本地添加完成回复（默认留空）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msgOnPushed,
                        onValueChange = { msgOnPushed = it },
                        label = { Text("Git Push 完成回复") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msgOnDuplicate,
                        onValueChange = { msgOnDuplicate = it },
                        label = { Text("重复表情提示") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msgUnsupported,
                        onValueChange = { msgUnsupported = it },
                        label = { Text("不支持消息提示") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msgOnError,
                        onValueChange = { msgOnError = it },
                        label = { Text("失败提示") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = msgPairingSuccess,
                        onValueChange = { msgPairingSuccess = it },
                        label = { Text("配对成功回复") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        item {
            Button(
                onClick = { persistAndApply(enabled, showSavedToast = true) },
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            ) {
                Text("保存配置")
            }
        }
    }
}

@Composable
private fun BotSettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HelpTooltipButton(text: String) {
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = {
            PlainTooltip { Text(text) }
        },
        state = tooltipState,
    ) {
        OutlinedButton(
            onClick = { scope.launch { tooltipState.show() } },
            shape = CircleShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.size(22.dp),
        ) {
            Text("?", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun runtimeStatusText(enabled: Boolean, state: QqBotRuntimeState): String =
    when {
        !enabled -> "已关闭"
        state.phase == QqBotRuntimePhase.RUNNING -> buildString {
            append("已连接")
            state.botUsername?.let { append("（$it）") }
            if (!state.paired && state.pendingPairingCode != null) append(" · 等待配对")
        }
        state.phase == QqBotRuntimePhase.WAITING_ACCESSIBILITY -> "等待无障碍服务"
        state.phase == QqBotRuntimePhase.CONNECTING -> "正在连接"
        state.phase == QqBotRuntimePhase.ERROR -> "连接或配置异常"
        else -> "已启用"
    }

private fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText("qqbot_pairing_code", text))
}

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }.onFailure {
        Toast.makeText(context, "无法打开浏览器", Toast.LENGTH_SHORT).show()
    }
}
