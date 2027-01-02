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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import top.e404.emorepo.R
import top.e404.emorepo.config.DEFAULT_FLOATING_BALL_LABEL
import top.e404.emorepo.config.FLOATING_BALL_LABEL_PRESETS
import top.e404.emorepo.config.OverlayTriggerMode
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.config.WechatIntegrationMode
import top.e404.emorepo.config.validateFloatingBallLabel
import top.e404.emorepo.overlay.AccessibilityServiceState
import top.e404.emorepo.overlay.EmoRepoQuickTileService

/**
 * 首次引导第 4 步与设置页共用的应用接入与无障碍权限引导区块；
 * 任一模式或唤起方式切换后由调用方立即持久化生效，避免用户忘记保存。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppIntegrationSection(
    qqIntegrationMode: QqIntegrationMode,
    wechatIntegrationMode: WechatIntegrationMode,
    qqOverlayTriggerMode: OverlayTriggerMode,
    wechatOverlayTriggerMode: OverlayTriggerMode,
    qqStaticToGif: Boolean,
    wechatStaticToGif: Boolean,
    floatingBallLabel: String,
    onUpdate: (
        qqMode: QqIntegrationMode,
        wechatMode: WechatIntegrationMode,
        qqTrigger: OverlayTriggerMode,
        wechatTrigger: OverlayTriggerMode,
    ) -> Unit,
    onStaticToGifChange: (qqEnabled: Boolean, wechatEnabled: Boolean) -> Unit,
    onFloatingBallLabelChange: (String) -> Unit,
) {
    val context = LocalContext.current
    val accessibilityState = rememberAccessibilityServiceState(context)
    val ignoringBatteryOptimizations = rememberIgnoringBatteryOptimizationsState(context)
    val accessibilityRunning = accessibilityState == AccessibilityServiceState.RUNNING

    val anyAccessibilityEnabled =
        qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY ||
            wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY
    val anyFloatingBallEnabled =
        (qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY &&
            qqOverlayTriggerMode == OverlayTriggerMode.FLOATING_BALL) ||
            (wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY &&
                wechatOverlayTriggerMode == OverlayTriggerMode.FLOATING_BALL)
    var customBallInput by remember(floatingBallLabel) { mutableStateOf(floatingBallLabel) }
    val customBallError = remember(customBallInput) {
        runCatching { validateFloatingBallLabel(customBallInput) }.exceptionOrNull()?.message
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("QQ 接入模式", style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val options = listOf(
                QqIntegrationMode.DISABLED to "关闭",
                QqIntegrationMode.LSPOSED to "LSPosed",
                QqIntegrationMode.ACCESSIBILITY to "无障碍",
            )
            options.forEachIndexed { index, (mode, label) ->
                SegmentedButton(
                    selected = qqIntegrationMode == mode,
                    onClick = {
                        onUpdate(mode, wechatIntegrationMode, qqOverlayTriggerMode, wechatOverlayTriggerMode)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                ) { Text(label) }
            }
        }
        if (qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY) {
            Text("QQ 悬浮窗唤起方式", style = MaterialTheme.typography.labelMedium)
            OverlayTriggerSelector(
                selected = qqOverlayTriggerMode,
                onSelect = { trigger ->
                    onUpdate(qqIntegrationMode, wechatIntegrationMode, trigger, wechatOverlayTriggerMode)
                },
            )
            StaticToGifToggleRow(
                title = "QQ 静图转 GIF 发送",
                subtitle = "以表情样式渲染（保留透明底、不改原图）。",
                checked = qqStaticToGif,
                onCheckedChange = { checked -> onStaticToGifChange(checked, wechatStaticToGif) },
            )
        }

        Text("微信接入模式", style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            val options = listOf(
                WechatIntegrationMode.DISABLED to "关闭",
                WechatIntegrationMode.ACCESSIBILITY to "无障碍",
            )
            options.forEachIndexed { index, (mode, label) ->
                SegmentedButton(
                    selected = wechatIntegrationMode == mode,
                    onClick = {
                        onUpdate(qqIntegrationMode, mode, qqOverlayTriggerMode, wechatOverlayTriggerMode)
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                ) { Text(label) }
            }
        }
        if (wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY) {
            Text("微信悬浮窗唤起方式", style = MaterialTheme.typography.labelMedium)
            OverlayTriggerSelector(
                selected = wechatOverlayTriggerMode,
                onSelect = { trigger ->
                    onUpdate(qqIntegrationMode, wechatIntegrationMode, qqOverlayTriggerMode, trigger)
                },
            )
            StaticToGifToggleRow(
                title = "微信静图转 GIF 发送",
                subtitle = "走相册发成 [动画表情]（保留透明底、不改原图，耗时略增）。",
                checked = wechatStaticToGif,
                onCheckedChange = { checked -> onStaticToGifChange(qqStaticToGif, checked) },
            )
        }

        if (anyFloatingBallEnabled) {
            Text("悬浮球显示图标（文字或 Emoji）", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FLOATING_BALL_LABEL_PRESETS.forEach { preset ->
                    FilterChip(
                        selected = floatingBallLabel == preset,
                        onClick = {
                            customBallInput = preset
                            onFloatingBallLabelChange(preset)
                        },
                        label = { Text(preset) },
                    )
                }
            }
            OutlinedTextField(
                value = customBallInput,
                onValueChange = { input ->
                    customBallInput = input
                    runCatching { validateFloatingBallLabel(input) }.getOrNull()?.let(onFloatingBallLabelChange)
                },
                label = { Text("自定义文字或 Emoji（最多 2 个）") },
                isError = customBallError != null,
                supportingText = {
                    Text(customBallError ?: "可点选上方预设，或输入任意 1–2 个文字/Emoji，立即生效。")
                },
                trailingIcon = if (floatingBallLabel != DEFAULT_FLOATING_BALL_LABEL) {
                    {
                        TextButton(
                            onClick = {
                                customBallInput = DEFAULT_FLOATING_BALL_LABEL
                                onFloatingBallLabelChange(DEFAULT_FLOATING_BALL_LABEL)
                            },
                        ) { Text("默认") }
                    }
                } else {
                    null
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (anyAccessibilityEnabled) {
            Text(
                when (accessibilityState) {
                    AccessibilityServiceState.RUNNING -> "无障碍服务：运行中"
                    AccessibilityServiceState.MALFUNCTIONING ->
                        "无障碍服务：出现故障（系统开关已开但服务已停止，请关闭后重新开启）"
                    AccessibilityServiceState.DISABLED ->
                        "无障碍服务：未开启（需要开启才能显示悬浮窗并自动发送）"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (accessibilityRunning) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (accessibilityState == AccessibilityServiceState.DISABLED && Build.VERSION.SDK_INT >= 33) {
                    OutlinedButton(onClick = { openAppDetails(context, context.packageName) }) {
                        Text("1. 应用信息（允许受限设置）")
                    }
                }
                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                ) {
                    Text(
                        when (accessibilityState) {
                            AccessibilityServiceState.RUNNING -> "无障碍设置"
                            AccessibilityServiceState.MALFUNCTIONING -> "重新开启无障碍服务"
                            AccessibilityServiceState.DISABLED -> "开启无障碍服务"
                        },
                    )
                }
                if (!ignoringBatteryOptimizations) {
                    OutlinedButton(onClick = { openIgnoreBatteryOptimizationSettings(context) }) {
                        Text("忽略电池优化")
                    }
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    OutlinedButton(onClick = { requestAddQuickTile(context) }) {
                        Text("添加控制中心开关")
                    }
                }
                if (wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY) {
                    OutlinedButton(onClick = { openAppDetails(context, WECHAT_PACKAGE_NAME) }) {
                        Text("微信应用信息")
                    }
                }
            }
            if (accessibilityState == AccessibilityServiceState.DISABLED && Build.VERSION.SDK_INT >= 33) {
                Text(
                    "Android 13+ 侧载安装若无障碍开关为灰色，请先点「应用信息」→ 右上角更多 →「允许受限设置」，再返回开启无障碍。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY) {
                Text(
                    if (Build.VERSION.SDK_INT >= 30) {
                        "微信使用前置：请确认微信已授予「允许访问全部照片」权限（点上方「微信应用信息 → 权限」核对）；发送动图前请保持输入框为空。"
                    } else {
                        "微信使用前置：请确认微信已授予「允许访问全部照片」权限；Android 10 及以下动图将走静态拖放。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun StaticToGifToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun OverlayTriggerSelector(
    selected: OverlayTriggerMode,
    onSelect: (OverlayTriggerMode) -> Unit,
) {
    val options = listOf(
        OverlayTriggerMode.FLOATING_BALL to "常驻悬浮球",
        OverlayTriggerMode.QUICK_TILE to "控制中心单次展开",
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, (mode, label) ->
            SegmentedButton(
                selected = selected == mode,
                onClick = { onSelect(mode) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
            ) { Text(label) }
        }
    }
}

private fun openAppDetails(context: Context, packageName: String) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure {
        Toast.makeText(context, "未找到对应应用", Toast.LENGTH_SHORT).show()
    }
}

private fun requestAddQuickTile(context: Context) {
    if (Build.VERSION.SDK_INT < 33) return
    val statusBarManager = context.getSystemService(StatusBarManager::class.java) ?: return
    statusBarManager.requestAddTileService(
        ComponentName(context, EmoRepoQuickTileService::class.java),
        context.getString(R.string.quick_tile_label),
        Icon.createWithResource(context, R.drawable.ic_tile_emorepo),
        context.mainExecutor,
    ) { resultCode ->
        val text = when (resultCode) {
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "已添加到下拉控制中心"
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "下拉控制中心中已存在该开关"
            else -> null
        }
        text?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }
}
