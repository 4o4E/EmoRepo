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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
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
private const val TEMPLATE_HELPER_TEXT =
    "留空则跳过该阶段发送。可用占位符：<package>、<count>、<duplicate_count>、<filename>、<commit>、<error>。"

private enum class QqBotBasicDialog {
    NONE,
    APP_ID,
    APP_SECRET,
    DEFAULT_PACKAGE,
    CONFIRM_UNBIND,
}

private enum class QqBotAdvancedDialog {
    NONE,
    KEEP_ALIVE_MODE,
    ALLOWED_OPENIDS,
    DEBOUNCE_SECONDS,
    COMMIT_MESSAGE,
    MSG_ON_ADDED,
    MSG_ON_PUSHED,
    MSG_ON_DUPLICATE,
    MSG_UNSUPPORTED,
    MSG_ON_ERROR,
    MSG_PAIRING_SUCCESS,
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QqBotSettingsScreen(
    state: EmoRepoState,
    onBack: () -> Unit,
    onOpenAdvanced: () -> Unit,
    showBackButton: Boolean = true,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settingsStore = remember(context) { QqBotSettingsStore(context) }
    val secretStore = remember(context) { KeystoreQqBotSecretStore(context) }
    val runtimeState by QqBotRuntime.state.collectAsState()

    var settings by remember { mutableStateOf(settingsStore.load()) }
    var hasSecret by remember { mutableStateOf(secretStore.hasSecret()) }
    var pairedOpenid by remember { mutableStateOf(settingsStore.loadPairedUserOpenid()) }
    var validationError by remember { mutableStateOf<String?>(null) }
    var activeDialog by remember { mutableStateOf(QqBotBasicDialog.NONE) }

    var accessibilityRunning by remember {
        mutableStateOf(
            EmoRepoAccessibilityService.isRunning() ||
                EmoRepoAccessibilityService.isEnabledInSettings(context),
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                settings = settingsStore.load()
                hasSecret = secretStore.hasSecret()
                pairedOpenid = settingsStore.loadPairedUserOpenid()
                accessibilityRunning = EmoRepoAccessibilityService.isRunning() ||
                    EmoRepoAccessibilityService.isEnabledInSettings(context)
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

    fun persist(candidate: QqBotSettings, effectiveHasSecret: Boolean = hasSecret): Boolean {
        if (candidate.enabled) {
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
                return false
            }
        }
        validationError = null
        settingsStore.save(candidate)
        settings = settingsStore.load()
        if (
            candidate.enabled &&
            candidate.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            QqBotRuntime.reconcile(context)
        }
        return true
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SettingsTopBar(title = "QQ 官方机器人收录", onBack = onBack, showBack = showBackButton) }

        item {
            SettingsGroup("运行状态") {
                val activeError = validationError ?: runtimeState.lastError?.takeIf { settings.enabled }
                val statusSubtitle = activeError ?: runtimeStatusText(settings.enabled, runtimeState)
                SettingsSwitchRow(
                    icon = SettingsIcons.Bot,
                    title = "启用 QQ 机器人收录",
                    subtitle = statusSubtitle,
                    subtitleIsError = activeError != null,
                    checked = settings.enabled,
                    onCheckedChange = { checked ->
                        persist(settings.copy(enabled = checked))
                    },
                )
                if (
                    settings.enabled &&
                    settings.keepAliveMode == QqBotKeepAliveMode.ACCESSIBILITY_SERVICE &&
                    !accessibilityRunning
                ) {
                    SettingsGroupDivider()
                    SettingsNavigationRow(
                        icon = SettingsIcons.Shield,
                        title = "打开无障碍设置",
                        subtitle = "无障碍服务未开启，点击前往系统开启",
                        subtitleIsError = true,
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                    )
                }
            }
        }

        item {
            SettingsGroup("基本配置") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Link,
                    title = "前往 QQ 开放平台",
                    subtitle = "q.qq.com/qqbot/dashboard",
                    onClick = { openUrl(context, QQ_BOT_DASHBOARD_URL) },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Bot,
                    title = "AppID",
                    subtitle = settings.appId.ifBlank { "未配置" },
                    onClick = { activeDialog = QqBotBasicDialog.APP_ID },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Key,
                    title = "AppSecret",
                    subtitle = if (hasSecret) "已加密保存（点击更新或清除）" else "未配置",
                    onClick = { activeDialog = QqBotBasicDialog.APP_SECRET },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Folder,
                    title = "默认收录表情包",
                    subtitle = settings.defaultPackage.ifBlank { "未选择" },
                    onClick = { activeDialog = QqBotBasicDialog.DEFAULT_PACKAGE },
                )
                SettingsGroupDivider()
                val pendingCode = runtimeState.pendingPairingCode
                val currentPaired = pairedOpenid ?: settingsStore.loadPairedUserOpenid()
                val pairingTooltip =
                    "未配置白名单时，启动后会在内存生成一次性配对码（未绑定前每次启动都不同）。" +
                        "复制后在 QQ 私聊发给机器人即完成绑定，之后不再生成；需换号时点解除绑定。"
                when {
                    !pendingCode.isNullOrBlank() -> SettingsNavigationRow(
                        icon = SettingsIcons.Person,
                        title = "私聊配对",
                        subtitle = "配对码：$pendingCode（点击复制）",
                        tooltip = pairingTooltip,
                        showChevron = false,
                        onClick = {
                            copyToClipboard(context, pendingCode)
                            Toast.makeText(context, "已复制配对码", Toast.LENGTH_SHORT).show()
                        },
                    )
                    settings.allowedUserOpenids.isNotBlank() -> SettingsNavigationRow(
                        icon = SettingsIcons.Person,
                        title = "私聊配对",
                        subtitle = "已使用手动白名单授权",
                        tooltip = pairingTooltip,
                        showChevron = false,
                        enabled = false,
                        onClick = {},
                    )
                    !currentPaired.isNullOrBlank() || runtimeState.paired -> SettingsNavigationRow(
                        icon = SettingsIcons.Person,
                        title = "私聊配对",
                        subtitle = "已完成私聊绑定（点击解除绑定）",
                        tooltip = pairingTooltip,
                        onClick = { activeDialog = QqBotBasicDialog.CONFIRM_UNBIND },
                    )
                    else -> SettingsNavigationRow(
                        icon = SettingsIcons.Person,
                        title = "私聊配对",
                        subtitle = "开启后将自动生成一次性配对码",
                        tooltip = pairingTooltip,
                        showChevron = false,
                        enabled = false,
                        onClick = {},
                    )
                }
            }
        }

        item {
            SettingsGroup("更多") {
                val keepAliveLabel = if (settings.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                    "独立前台服务"
                } else {
                    "随无障碍服务"
                }
                val debounceLabel = if (settings.pushDebounceSeconds == 0) {
                    "立即同步"
                } else {
                    "防抖 ${settings.pushDebounceSeconds}s"
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Tune,
                    title = "高级设置",
                    subtitle = "$keepAliveLabel · $debounceLabel · 回复模板",
                    onClick = onOpenAdvanced,
                )
            }
        }
    }

    when (activeDialog) {
        QqBotBasicDialog.APP_ID -> SettingsTextInputDialog(
            title = "AppID",
            initialValue = settings.appId,
            label = "机器人 AppID",
            keyboardType = KeyboardType.Number,
            digitsOnly = true,
            onDismiss = { activeDialog = QqBotBasicDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotBasicDialog.NONE
                persist(settings.copy(appId = raw.trim()))
            },
        )

        QqBotBasicDialog.APP_SECRET -> SettingsTextInputDialog(
            title = "AppSecret",
            initialValue = "",
            label = "输入新 AppSecret",
            helperText = "经 Android Keystore 加密保存，不回显明文。",
            isPassword = true,
            clearButtonLabel = if (hasSecret) "清除" else null,
            validate = { raw -> if (raw.isBlank()) "请输入 AppSecret，或点击「清除」移除现有凭据" else null },
            onClear = {
                activeDialog = QqBotBasicDialog.NONE
                secretStore.clear()
                hasSecret = false
                if (settings.enabled) {
                    persist(settings.copy(enabled = false), effectiveHasSecret = false)
                }
                Toast.makeText(context, "已清除 AppSecret", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { activeDialog = QqBotBasicDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotBasicDialog.NONE
                secretStore.save(raw.trim())
                hasSecret = secretStore.hasSecret()
                if (settings.enabled) {
                    QqBotRuntime.reconcile(context)
                }
            },
        )

        QqBotBasicDialog.DEFAULT_PACKAGE -> AlertDialog(
            onDismissRequest = { activeDialog = QqBotBasicDialog.NONE },
            title = { Text("默认收录表情包") },
            text = {
                if (state.packs.isEmpty()) {
                    Text(
                        "仓库暂无表情包，请先在首页新建表情包。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            state.packs.forEach { pack ->
                                FilterChip(
                                    selected = settings.defaultPackage == pack.name,
                                    onClick = {
                                        activeDialog = QqBotBasicDialog.NONE
                                        persist(settings.copy(defaultPackage = pack.name))
                                    },
                                    label = { Text(pack.name) },
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { activeDialog = QqBotBasicDialog.NONE }) { Text("关闭") }
            },
        )

        QqBotBasicDialog.CONFIRM_UNBIND -> AlertDialog(
            onDismissRequest = { activeDialog = QqBotBasicDialog.NONE },
            title = { Text("解除私聊绑定") },
            text = { Text("解除后当前绑定账号将无法继续触发收录，重启机器人会生成新的配对码。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        activeDialog = QqBotBasicDialog.NONE
                        settingsStore.savePairedUserOpenid(null)
                        pairedOpenid = null
                        QqBotRuntime.reconcile(context)
                        Toast.makeText(context, "已解除绑定", Toast.LENGTH_SHORT).show()
                    },
                ) { Text("解除绑定", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { activeDialog = QqBotBasicDialog.NONE }) { Text("取消") }
            },
        )

        QqBotBasicDialog.NONE -> Unit
    }
}

@Composable
fun QqBotAdvancedSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settingsStore = remember(context) { QqBotSettingsStore(context) }
    var settings by remember { mutableStateOf(settingsStore.load()) }
    var activeDialog by remember { mutableStateOf(QqBotAdvancedDialog.NONE) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        QqBotRuntime.reconcile(context)
    }

    fun persist(updated: QqBotSettings) {
        settingsStore.save(updated)
        settings = settingsStore.load()
        if (
            updated.enabled &&
            updated.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (updated.enabled) {
            QqBotRuntime.reconcile(context)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SettingsTopBar(title = "机器人高级设置", onBack = onBack) }

        item {
            SettingsGroup("后台保活") {
                val modeLabel = if (settings.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                    "独立前台服务"
                } else {
                    "随无障碍服务"
                }
                SettingsNavigationRow(
                    icon = SettingsIcons.Shield,
                    title = "后台保活方式",
                    subtitle = modeLabel,
                    tooltip = "随无障碍服务（默认）：无常驻通知，需保持无障碍已开启。\n" +
                        "独立前台服务：显示静音常驻通知独立保活，不依赖无障碍，锁屏更稳。",
                    onClick = { activeDialog = QqBotAdvancedDialog.KEEP_ALIVE_MODE },
                )
                if (settings.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                    SettingsGroupDivider()
                    SettingsSwitchRow(
                        icon = SettingsIcons.Sync,
                        title = "开机自动启动前台服务",
                        subtitle = "设备重启后自动恢复机器人连接",
                        checked = settings.autoStartOnBoot,
                        onCheckedChange = { checked ->
                            persist(settings.copy(autoStartOnBoot = checked))
                        },
                    )
                }
            }
        }

        item {
            SettingsGroup("同步与授权") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Person,
                    title = "手动白名单 user_openid",
                    subtitle = settings.allowedUserOpenids.ifBlank { "未配置（默认使用私聊配对）" },
                    onClick = { activeDialog = QqBotAdvancedDialog.ALLOWED_OPENIDS },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Clock,
                    title = "无感防抖秒数",
                    subtitle = if (settings.pushDebounceSeconds == 0) {
                        "立即同步"
                    } else {
                        "${settings.pushDebounceSeconds} 秒"
                    },
                    onClick = { activeDialog = QqBotAdvancedDialog.DEBOUNCE_SECONDS },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Commit,
                    title = "Git 提交说明",
                    subtitle = settings.commitMessage.ifBlank { "更新表情" },
                    onClick = { activeDialog = QqBotAdvancedDialog.COMMIT_MESSAGE },
                )
            }
        }

        item {
            SettingsGroup("消息回复模板") {
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "本地添加完成回复",
                    subtitle = templateSubtitle(settings.msgOnAdded),
                    tooltip = TEMPLATE_HELPER_TEXT,
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_ON_ADDED },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "Git Push 完成回复",
                    subtitle = templateSubtitle(settings.msgOnPushed),
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_ON_PUSHED },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "重复表情提示",
                    subtitle = templateSubtitle(settings.msgOnDuplicate),
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_ON_DUPLICATE },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "不支持消息提示",
                    subtitle = templateSubtitle(settings.msgUnsupported),
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_UNSUPPORTED },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "失败提示",
                    subtitle = templateSubtitle(settings.msgOnError),
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_ON_ERROR },
                )
                SettingsGroupDivider()
                SettingsNavigationRow(
                    icon = SettingsIcons.Chat,
                    title = "配对成功回复",
                    subtitle = templateSubtitle(settings.msgPairingSuccess),
                    onClick = { activeDialog = QqBotAdvancedDialog.MSG_PAIRING_SUCCESS },
                )
            }
        }
    }

    when (activeDialog) {
        QqBotAdvancedDialog.KEEP_ALIVE_MODE -> SettingsSingleChoiceDialog(
            title = "后台保活方式",
            options = listOf(
                QqBotKeepAliveMode.ACCESSIBILITY_SERVICE to "随无障碍服务",
                QqBotKeepAliveMode.FOREGROUND_SERVICE to "独立前台服务",
            ),
            selected = settings.keepAliveMode,
            descriptions = mapOf(
                QqBotKeepAliveMode.ACCESSIBILITY_SERVICE to "无常驻通知，依赖已开启的无障碍服务保活",
                QqBotKeepAliveMode.FOREGROUND_SERVICE to "显示静音常驻通知，不依赖无障碍，锁屏更稳",
            ),
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onSelect = { mode ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(keepAliveMode = mode))
            },
        )

        QqBotAdvancedDialog.ALLOWED_OPENIDS -> SettingsTextInputDialog(
            title = "手动白名单 user_openid",
            initialValue = settings.allowedUserOpenids,
            label = "多个 ID 用英文逗号分隔（留空使用私聊配对）",
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(allowedUserOpenids = raw.trim()))
            },
        )

        QqBotAdvancedDialog.DEBOUNCE_SECONDS -> SettingsTextInputDialog(
            title = "无感防抖秒数",
            initialValue = settings.pushDebounceSeconds.toString(),
            label = "秒（0 为立即同步）",
            keyboardType = KeyboardType.Number,
            digitsOnly = true,
            validate = { raw -> if (raw.toIntOrNull() == null) "请输入非负整数" else null },
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(pushDebounceSeconds = raw.toInt()))
            },
        )

        QqBotAdvancedDialog.COMMIT_MESSAGE -> SettingsTextInputDialog(
            title = "Git 提交说明",
            initialValue = settings.commitMessage,
            label = "提交说明",
            validate = { raw -> if (raw.isBlank()) "提交说明不能为空" else null },
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(commitMessage = raw.trim()))
            },
        )

        QqBotAdvancedDialog.MSG_ON_ADDED -> SettingsTextInputDialog(
            title = "本地添加完成回复",
            initialValue = settings.msgOnAdded,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgOnAdded = raw))
            },
        )

        QqBotAdvancedDialog.MSG_ON_PUSHED -> SettingsTextInputDialog(
            title = "Git Push 完成回复",
            initialValue = settings.msgOnPushed,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgOnPushed = raw))
            },
        )

        QqBotAdvancedDialog.MSG_ON_DUPLICATE -> SettingsTextInputDialog(
            title = "重复表情提示",
            initialValue = settings.msgOnDuplicate,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgOnDuplicate = raw))
            },
        )

        QqBotAdvancedDialog.MSG_UNSUPPORTED -> SettingsTextInputDialog(
            title = "不支持消息提示",
            initialValue = settings.msgUnsupported,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgUnsupported = raw))
            },
        )

        QqBotAdvancedDialog.MSG_ON_ERROR -> SettingsTextInputDialog(
            title = "失败提示",
            initialValue = settings.msgOnError,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgOnError = raw))
            },
        )

        QqBotAdvancedDialog.MSG_PAIRING_SUCCESS -> SettingsTextInputDialog(
            title = "配对成功回复",
            initialValue = settings.msgPairingSuccess,
            label = "回复模板（留空跳过）",
            helperText = TEMPLATE_HELPER_TEXT,
            onDismiss = { activeDialog = QqBotAdvancedDialog.NONE },
            onConfirm = { raw ->
                activeDialog = QqBotAdvancedDialog.NONE
                persist(settings.copy(msgPairingSuccess = raw))
            },
        )

        QqBotAdvancedDialog.NONE -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HelpTooltipButton(text: String) {
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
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
            modifier = Modifier.size(20.dp),
        ) {
            Text("?", style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun templateSubtitle(template: String): String =
    template.ifBlank { "已跳过（留空）" }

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
