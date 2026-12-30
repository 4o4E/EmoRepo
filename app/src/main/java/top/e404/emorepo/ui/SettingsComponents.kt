package top.e404.emorepo.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * 统一的 Material You / FlClash 风格设置顶栏：左侧返回图标 + 清爽大标题。
 */
@Composable
internal fun SettingsTopBar(
    title: String,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = SettingsIcons.Back,
                contentDescription = "返回",
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 分组容器：上方主色调小标题 + 20dp 大圆角表面容器。
 */
@Composable
internal fun SettingsGroup(
    title: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 1.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
internal fun SettingsGroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    )
}

/**
 * 标准设置条目：左侧线性图标 + 中间标题/当前值副标题 + 右侧箭头或自定义尾部。
 */
@Composable
internal fun SettingsNavigationRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    subtitleIsError: Boolean = false,
    tooltip: String? = null,
    enabled: Boolean = true,
    showChevron: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
            },
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!tooltip.isNullOrBlank()) {
                    HelpTooltipButton(tooltip)
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (subtitleIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (showChevron) {
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = SettingsIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * 开关设置条目：左侧线性图标 + 中间标题/副标题 + 右侧 Switch。
 */
@Composable
internal fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    subtitleIsError: Boolean = false,
    tooltip: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.88f),
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (!tooltip.isNullOrBlank()) {
                    HelpTooltipButton(tooltip)
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (subtitleIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

/**
 * 统一输入弹窗：支持普通文本、数字、邮箱与密码，内置校验错误与可选清除动作，确认后即自动保存。
 */
@Composable
internal fun SettingsTextInputDialog(
    title: String,
    initialValue: String,
    label: String,
    helperText: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    digitsOnly: Boolean = false,
    isPassword: Boolean = false,
    clearButtonLabel: String? = null,
    validate: (String) -> String? = { null },
    onClear: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    var errorText by remember { mutableStateOf<String?>(null) }

    fun trySubmit() {
        val err = validate(value)
        if (err != null) {
            errorText = err
            return
        }
        onConfirm(value)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!helperText.isNullOrBlank()) {
                    Text(
                        text = helperText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { input ->
                        if (!digitsOnly || input.all(Char::isDigit)) {
                            value = input
                            errorText = null
                        }
                    },
                    label = { Text(label) },
                    singleLine = true,
                    isError = errorText != null,
                    visualTransformation = if (isPassword) {
                        PasswordVisualTransformation()
                    } else {
                        VisualTransformation.None
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = keyboardType,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { trySubmit() }),
                    modifier = Modifier.fillMaxWidth(),
                )
                errorText?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::trySubmit) { Text("确定") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (clearButtonLabel != null && onClear != null) {
                    TextButton(onClick = onClear) {
                        Text(clearButtonLabel, color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

/**
 * 统一单选弹窗：点选任意项立即生效并关闭。
 */
@Composable
internal fun <T> SettingsSingleChoiceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    descriptions: Map<T, String> = emptyMap(),
    onDismiss: () -> Unit,
    onSelect: (T) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                options.forEach { (value, label) ->
                    val desc = descriptions[value]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(value) }
                            .padding(horizontal = 4.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == selected, onClick = { onSelect(value) })
                        Spacer(Modifier.width(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(label, style = MaterialTheme.typography.bodyLarge)
                            if (!desc.isNullOrBlank()) {
                                Text(
                                    desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/**
 * 轻量自绘 24dp 线性矢量图标集，无需引入 10+ MB 的 material-icons-extended。
 */
internal object SettingsIcons {
    private fun strokeIcon(
        name: String,
        build: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(build).build()

    private fun ImageVector.Builder.strokePath(pathBuilder: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = pathBuilder,
        )
    }

    val Back: ImageVector by lazy {
        strokeIcon("back") {
            strokePath {
                moveTo(15f, 18f)
                lineTo(9f, 12f)
                lineTo(15f, 6f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        strokeIcon("chevron_right") {
            strokePath {
                moveTo(9f, 6f)
                lineTo(15f, 12f)
                lineTo(9f, 18f)
            }
        }
    }

    val Sync: ImageVector by lazy {
        strokeIcon("sync") {
            strokePath {
                moveTo(4f, 12f)
                arcTo(8f, 8f, 0f, false, true, 18.2f, 7f)
                moveTo(18.5f, 3.8f)
                lineTo(18.5f, 7.5f)
                lineTo(14.8f, 7.5f)
                moveTo(20f, 12f)
                arcTo(8f, 8f, 0f, false, true, 5.8f, 17f)
                moveTo(5.5f, 20.2f)
                lineTo(5.5f, 16.5f)
                lineTo(9.2f, 16.5f)
            }
        }
    }

    val Storage: ImageVector by lazy {
        strokeIcon("storage") {
            strokePath {
                moveTo(4f, 6f)
                horizontalLineTo(20f)
                verticalLineTo(11f)
                horizontalLineTo(4f)
                close()
                moveTo(4f, 13f)
                horizontalLineTo(20f)
                verticalLineTo(18f)
                horizontalLineTo(4f)
                close()
                moveTo(8f, 8.5f)
                horizontalLineTo(8.1f)
                moveTo(8f, 15.5f)
                horizontalLineTo(8.1f)
            }
        }
    }

    val Clock: ImageVector by lazy {
        strokeIcon("clock") {
            strokePath {
                moveTo(12f, 4f)
                arcTo(8f, 8f, 0f, true, true, 11.99f, 4f)
                moveTo(12f, 8f)
                verticalLineTo(12f)
                lineTo(15f, 14f)
            }
        }
    }

    val Commit: ImageVector by lazy {
        strokeIcon("commit") {
            strokePath {
                moveTo(12f, 9f)
                arcTo(3f, 3f, 0f, true, true, 11.99f, 9f)
                moveTo(3f, 12f)
                horizontalLineTo(9f)
                moveTo(15f, 12f)
                horizontalLineTo(21f)
            }
        }
    }

    val Person: ImageVector by lazy {
        strokeIcon("person") {
            strokePath {
                moveTo(12f, 4.5f)
                arcTo(3.5f, 3.5f, 0f, true, true, 11.99f, 4.5f)
                moveTo(5f, 19.5f)
                arcTo(7f, 6f, 0f, false, true, 19f, 19.5f)
            }
        }
    }

    val Mail: ImageVector by lazy {
        strokeIcon("mail") {
            strokePath {
                moveTo(4f, 6f)
                horizontalLineTo(20f)
                verticalLineTo(18f)
                horizontalLineTo(4f)
                close()
                moveTo(4.5f, 7f)
                lineTo(12f, 12.5f)
                lineTo(19.5f, 7f)
            }
        }
    }

    val Key: ImageVector by lazy {
        strokeIcon("key") {
            strokePath {
                moveTo(8.5f, 6.5f)
                arcTo(4f, 4f, 0f, true, true, 8.49f, 6.5f)
                moveTo(11.5f, 13.5f)
                lineTo(19.5f, 19.5f)
                moveTo(16.5f, 17.2f)
                lineTo(18.5f, 15.2f)
            }
        }
    }

    val Device: ImageVector by lazy {
        strokeIcon("device") {
            strokePath {
                moveTo(7f, 3.5f)
                horizontalLineTo(17f)
                verticalLineTo(20.5f)
                horizontalLineTo(7f)
                close()
                moveTo(11f, 17.5f)
                horizontalLineTo(13f)
            }
        }
    }

    val History: ImageVector by lazy {
        strokeIcon("history") {
            strokePath {
                moveTo(5f, 7f)
                horizontalLineTo(19f)
                moveTo(5f, 12f)
                horizontalLineTo(15f)
                moveTo(5f, 17f)
                horizontalLineTo(12f)
            }
        }
    }

    val Chat: ImageVector by lazy {
        strokeIcon("chat") {
            strokePath {
                moveTo(5f, 5.5f)
                horizontalLineTo(19f)
                verticalLineTo(15.5f)
                horizontalLineTo(10f)
                lineTo(6f, 19f)
                verticalLineTo(15.5f)
                horizontalLineTo(5f)
                close()
            }
        }
    }

    val Grid: ImageVector by lazy {
        strokeIcon("grid") {
            strokePath {
                moveTo(4.5f, 4.5f)
                horizontalLineTo(10.5f)
                verticalLineTo(10.5f)
                horizontalLineTo(4.5f)
                close()
                moveTo(13.5f, 4.5f)
                horizontalLineTo(19.5f)
                verticalLineTo(10.5f)
                horizontalLineTo(13.5f)
                close()
                moveTo(4.5f, 13.5f)
                horizontalLineTo(10.5f)
                verticalLineTo(19.5f)
                horizontalLineTo(4.5f)
                close()
                moveTo(13.5f, 13.5f)
                horizontalLineTo(19.5f)
                verticalLineTo(19.5f)
                horizontalLineTo(13.5f)
                close()
            }
        }
    }

    val Scrub: ImageVector by lazy {
        strokeIcon("scrub") {
            strokePath {
                moveTo(4f, 12f)
                horizontalLineTo(20f)
                moveTo(7.5f, 8.5f)
                lineTo(4f, 12f)
                lineTo(7.5f, 15.5f)
                moveTo(16.5f, 8.5f)
                lineTo(20f, 12f)
                lineTo(16.5f, 15.5f)
            }
        }
    }

    val Bubble: ImageVector by lazy {
        strokeIcon("bubble") {
            strokePath {
                moveTo(12f, 4.5f)
                arcTo(7.5f, 7.5f, 0f, true, true, 11.99f, 4.5f)
                moveTo(9.5f, 10.5f)
                horizontalLineTo(9.6f)
                moveTo(14.5f, 10.5f)
                horizontalLineTo(14.6f)
                moveTo(9f, 14.5f)
                arcTo(3.5f, 3f, 0f, false, false, 15f, 14.5f)
            }
        }
    }

    val Bot: ImageVector by lazy {
        strokeIcon("bot") {
            strokePath {
                moveTo(12f, 3.5f)
                verticalLineTo(7f)
                moveTo(5f, 7f)
                horizontalLineTo(19f)
                verticalLineTo(18f)
                horizontalLineTo(5f)
                close()
                moveTo(9.2f, 12f)
                horizontalLineTo(9.3f)
                moveTo(14.7f, 12f)
                horizontalLineTo(14.8f)
                moveTo(9.5f, 15f)
                horizontalLineTo(14.5f)
            }
        }
    }

    val Shield: ImageVector by lazy {
        strokeIcon("shield") {
            strokePath {
                moveTo(12f, 3.5f)
                lineTo(19f, 6.5f)
                verticalLineTo(12.5f)
                curveTo(19f, 16.5f, 16f, 19.3f, 12f, 20.5f)
                curveTo(8f, 19.3f, 5f, 16.5f, 5f, 12.5f)
                verticalLineTo(6.5f)
                close()
            }
        }
    }

    val Tune: ImageVector by lazy {
        strokeIcon("tune") {
            strokePath {
                moveTo(4f, 7f)
                horizontalLineTo(20f)
                moveTo(4f, 12f)
                horizontalLineTo(20f)
                moveTo(4f, 17f)
                horizontalLineTo(20f)
                moveTo(9f, 5f)
                verticalLineTo(9f)
                moveTo(15f, 10f)
                verticalLineTo(14f)
                moveTo(10f, 15f)
                verticalLineTo(19f)
            }
        }
    }

    val Link: ImageVector by lazy {
        strokeIcon("link") {
            strokePath {
                moveTo(10f, 14f)
                lineTo(14f, 10f)
                moveTo(8f, 11f)
                lineTo(6.5f, 12.5f)
                arcTo(3.5f, 3.5f, 0f, false, false, 11.5f, 17.5f)
                lineTo(13f, 16f)
                moveTo(16f, 13f)
                lineTo(17.5f, 11.5f)
                arcTo(3.5f, 3.5f, 0f, false, false, 12.5f, 6.5f)
                lineTo(11f, 8f)
            }
        }
    }

    val Folder: ImageVector by lazy {
        strokeIcon("folder") {
            strokePath {
                moveTo(3.5f, 6.5f)
                horizontalLineTo(9.5f)
                lineTo(11.5f, 8.5f)
                horizontalLineTo(20.5f)
                verticalLineTo(18.5f)
                horizontalLineTo(3.5f)
                close()
            }
        }
    }

    val Diagnostic: ImageVector by lazy {
        strokeIcon("diagnostic") {
            strokePath {
                moveTo(4f, 13f)
                horizontalLineTo(7.5f)
                lineTo(10f, 7f)
                lineTo(13.5f, 17f)
                lineTo(16f, 11f)
                horizontalLineTo(20f)
            }
        }
    }

    val Update: ImageVector by lazy {
        strokeIcon("update") {
            strokePath {
                moveTo(12f, 4f)
                verticalLineTo(14.5f)
                moveTo(8f, 11f)
                lineTo(12f, 15f)
                lineTo(16f, 11f)
                moveTo(5f, 19f)
                horizontalLineTo(19f)
            }
        }
    }
}
