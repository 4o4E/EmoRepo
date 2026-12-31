package top.e404.emorepo.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import top.e404.emorepo.config.SetupInput
import top.e404.emorepo.config.validateHttpsRemote
import top.e404.emorepo.config.validated

internal object NotificationPermissionPromptPrefs {
    private const val PREFERENCES_NAME = "emorepo_ui_prompts"
    private const val KEY_SYNC_NOTIFICATION_ASKED = "sync_notification_permission_asked"

    fun hasPrompted(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SYNC_NOTIFICATION_ASKED, false)

    fun markPrompted(context: Context) {
        context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_SYNC_NOTIFICATION_ASKED, true) }
    }
}

@Composable
fun OnboardingScreen(state: EmoRepoState) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableIntStateOf(0) }
    var remoteUrl by rememberSaveable { mutableStateOf(state.settings.remoteUrl) }
    var token by rememberSaveable { mutableStateOf("") }
    var authorName by rememberSaveable { mutableStateOf(state.settings.authorName) }
    var authorEmail by rememberSaveable { mutableStateOf(state.settings.authorEmail) }
    var deviceId by rememberSaveable { mutableStateOf(state.settings.deviceId) }
    var localError by rememberSaveable { mutableStateOf<String?>(null) }

    val activeStep = if (state.postSetupGuidePending) 3 else step
    val completeGuide: () -> Unit = {
        // 新装用户已在第 4 步看过通知权限引导，进入主界面后不再重复突然弹窗。
        NotificationPermissionPromptPrefs.markPrompted(context)
        state.finishPostSetupGuide()
    }
    BackHandler(enabled = state.postSetupGuidePending) {
        completeGuide()
    }

    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("开始使用表情仓", style = MaterialTheme.typography.headlineMedium)
            Text("步骤 ${activeStep + 1} / 4", style = MaterialTheme.typography.labelLarge)
            when (activeStep) {
                0 -> RepositorySetupStep(
                    remoteUrl = remoteUrl,
                    token = token,
                    onRemoteUrlChange = { remoteUrl = it },
                    onTokenChange = { token = it },
                )
                1 -> IdentitySetupStep(
                    authorName = authorName,
                    authorEmail = authorEmail,
                    deviceId = deviceId,
                    onAuthorNameChange = { authorName = it },
                    onAuthorEmailChange = { authorEmail = it },
                    onDeviceIdChange = { deviceId = it },
                )
                2 -> SetupSummary(
                    remoteUrl = remoteUrl.trim(),
                    authorName = authorName.trim(),
                    authorEmail = authorEmail.trim(),
                    deviceId = deviceId.trim(),
                    hasToken = token.isNotBlank(),
                )
                else -> AccessibilitySetupStep(state = state)
            }

            localError?.let { error ->
                Text(error, color = MaterialTheme.colorScheme.error)
            }
            state.message?.let { message ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    onClick = state::dismissMessage,
                ) {
                    Text(message, modifier = Modifier.padding(12.dp))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                when {
                    activeStep == 3 -> {
                        TextButton(onClick = completeGuide) { Text("跳过") }
                        Button(onClick = completeGuide) { Text("完成并进入主页") }
                    }
                    else -> {
                        if (activeStep > 0) {
                            TextButton(onClick = { step--; localError = null }, enabled = !state.busy) {
                                Text("上一步")
                            }
                        } else {
                            Spacer(Modifier)
                        }
                        Button(
                            enabled = !state.busy,
                            onClick = {
                                localError = runCatching {
                                    if (activeStep == 0) validateHttpsRemote(remoteUrl.trim())
                                    else SetupInput(remoteUrl, authorName, authorEmail, deviceId).validated()
                                }.exceptionOrNull()?.message
                                if (localError == null) {
                                    if (activeStep < 2) step++
                                    else state.completeSetup(
                                        SetupInput(remoteUrl, authorName, authorEmail, deviceId),
                                        token,
                                    )
                                }
                            },
                        ) {
                            Text(if (activeStep == 2) "克隆仓库" else "下一步")
                        }
                    }
                }
            }
        }
        if (state.busy) CircularProgressIndicator(Modifier.align(Alignment.Center))
    }
}

@Composable
private fun RepositorySetupStep(
    remoteUrl: String,
    token: String,
    onRemoteUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
) {
    var guideExpanded by rememberSaveable { mutableStateOf(false) }

    Text("仓库", style = MaterialTheme.typography.titleLarge)
    Text("填写已有表情仓库的 HTTPS 地址。公开只读仓库可以不填 Token；需要上传表情或同步记录请填写具备读写权限的 Token。")
    OutlinedTextField(
        value = remoteUrl,
        onValueChange = onRemoteUrlChange,
        label = { Text("HTTPS 远端地址") },
        placeholder = { Text("https://github.com/用户名/仓库名.git") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    OutlinedTextField(
        value = token,
        onValueChange = onTokenChange,
        label = { Text("Token（可选）") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
    )
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        onClick = { guideExpanded = !guideExpanded },
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                if (guideExpanded) "如何准备 Git 仓库与 Token（点此收起）" else "没有现成仓库？点此查看准备步骤",
                style = MaterialTheme.typography.labelLarge,
            )
            if (guideExpanded) {
                Text(
                    "1. 在 GitHub、Gitee 或自建 Git 平台新建仓库（推荐私有仓库）。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "2. 建仓时务必勾选「Add a README file」（或先提交 1 个初始提交），否则空仓库没有默认分支无法克隆。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "3. 复制仓库的 HTTPS 地址填入上方输入框（暂不支持 SSH）。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "4. 私有仓库或需同步写入时生成访问令牌：GitHub 推荐使用 Fine-grained Token，仅选择该仓库并授予 Contents 读写权限。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun IdentitySetupStep(
    authorName: String,
    authorEmail: String,
    deviceId: String,
    onAuthorNameChange: (String) -> Unit,
    onAuthorEmailChange: (String) -> Unit,
    onDeviceIdChange: (String) -> Unit,
) {
    Text("身份和设备", style = MaterialTheme.typography.titleLarge)
    Text("Git 身份用于创建提交；设备 ID 用于区分不同设备的最近使用记录。")
    OutlinedTextField(
        value = authorName,
        onValueChange = onAuthorNameChange,
        label = { Text("Git 作者名") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = authorEmail,
        onValueChange = onAuthorEmailChange,
        label = { Text("Git 作者邮箱") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
    )
    OutlinedTextField(
        value = deviceId,
        onValueChange = onDeviceIdChange,
        label = { Text("设备 ID") },
        supportingText = { Text("仅允许字母、数字、- 和 _，长度 1 到 48") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SetupSummary(
    remoteUrl: String,
    authorName: String,
    authorEmail: String,
    deviceId: String,
    hasToken: Boolean,
) {
    Text("确认配置", style = MaterialTheme.typography.titleLarge)
    SummaryRow("远端", remoteUrl)
    SummaryRow("认证", if (hasToken) "已提供 Token" else "公开访问")
    SummaryRow("Git 作者", "$authorName <$authorEmail>")
    SummaryRow("设备 ID", deviceId)
    Text("克隆成功前不会进入下一步。Token 只会加密保存在 Android Keystore 中。")
}

@Composable
private fun AccessibilitySetupStep(state: EmoRepoState) {
    val context = LocalContext.current
    val current = state.settings
    var notificationGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED,
        )
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationGranted = granted
        NotificationPermissionPromptPrefs.markPrompted(context)
    }

    Text("通知与无障碍悬浮窗（可选）", style = MaterialTheme.typography.titleLarge)
    Text(
        "仓库已克隆完成。建议开启通知权限以便后台推送或提交异常时及时提醒；无障碍仅在无 Root / LSPosed 环境或使用微信时需要配置。",
        style = MaterialTheme.typography.bodyMedium,
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Card(Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("同步异常通知", style = MaterialTheme.typography.titleMedium)
                Text(
                    "表情修改后会立刻本地提交并在后台防抖推送；开启通知权限后，网络失败、凭据失效或冲突时会通过系统通知提醒，同步恢复后自动清除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    enabled = !notificationGranted,
                    onClick = {
                        NotificationPermissionPromptPrefs.markPrompted(context)
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                ) {
                    Text(if (notificationGranted) "通知权限已开启" else "开启通知权限")
                }
            }
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
    Text(
        "以后也可以随时在主页左上角菜单 →「软件设置 → 应用接入与悬浮窗」中调整。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
