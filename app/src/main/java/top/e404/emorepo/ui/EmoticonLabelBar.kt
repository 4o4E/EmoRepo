package top.e404.emorepo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import top.e404.emorepo.protocol.ProtocolNames

private val LABEL_BAR_COLOR = Color(0xE62B2B2F)
private val LABEL_BAR_ERROR_COLOR = Color(0xFFFFB4AB)

/** 一次预览内的未保存名称，按表情 md5 存放，切页后不会写到另一张表情。 */
internal class EmoticonLabelDrafts {
    private val texts = mutableStateMapOf<String, String>()
    private val errors = mutableStateMapOf<String, String>()
    private val saving = mutableStateMapOf<String, String>()

    fun text(md5: String, label: String?): String = texts[md5] ?: label.orEmpty()

    fun error(md5: String): String? = errors[md5]

    fun isSaving(md5: String): Boolean = md5 in saving

    fun isDirty(md5: String, label: String?): Boolean =
        texts[md5]?.let { it.trim() != label.orEmpty() } ?: false

    /** 等待各页的名称写入结束，返回需要先处理的表情。 */
    suspend fun awaitCloseBlocker(): String? {
        snapshotFlow { saving.isEmpty() }.first { it }
        return errors.keys.firstOrNull() ?: texts.keys.firstOrNull()
    }

    fun edit(md5: String, label: String?, text: String) {
        errors.remove(md5)
        // 保存期间保留与旧名称相同的输入，否则保存完成后会丢失这次改动。
        if (text == label.orEmpty() && !isSaving(md5)) texts.remove(md5) else texts[md5] = text
    }

    /** 校验并提交草稿；返回 `true` 表示可以结束编辑，无改动时不触发写入。 */
    fun submit(md5: String, label: String?, save: (String) -> Unit): Boolean {
        if (isSaving(md5)) return false
        if (!isDirty(md5, label)) {
            texts.remove(md5)
            errors.remove(md5)
            return true
        }
        val text = texts.getValue(md5)
        runCatching { ProtocolNames.normalizeOptionalLabel(text, "表情名称") }.onFailure { error ->
            errors[md5] = error.message ?: "名称无效"
            return false
        }
        errors.remove(md5)
        saving[md5] = text
        save(text)
        return true
    }

    /** 保存期间继续输入的新内容仍作为草稿保留。 */
    fun onSaved(md5: String) {
        val submitted = saving.remove(md5)
        if (texts[md5] == submitted) texts.remove(md5)
    }

    fun onSaveFailed(md5: String, message: String) {
        saving.remove(md5)
        errors[md5] = message
    }
}

/** 表情名称和单行编辑器。调用方按表情 md5 使用 `key`，让输入会话随当前页切换。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmoticonLabelBar(
    text: String,
    error: String?,
    showSave: Boolean,
    saving: Boolean,
    enabled: Boolean,
    onTextChange: (String) -> Unit,
    onEditingChange: (Boolean) -> Unit,
    onFocusLost: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    var focused by remember { mutableStateOf(false) }
    var focusRequested by remember { mutableStateOf(false) }
    var imeShown by remember { mutableStateOf(false) }

    LaunchedEffect(focusRequested, enabled) {
        if (focusRequested) {
            if (enabled) {
                focusRequester.requestFocus()
                keyboard?.show()
            }
            focusRequested = false
        }
    }

    // 系统返回键会先被输入法用来收起键盘，此时同步结束编辑，避免还要多按一次返回。
    LaunchedEffect(focused, imeVisible) {
        when {
            !focused -> imeShown = false
            imeVisible -> imeShown = true
            imeShown -> focusManager.clearFocus()
        }
    }
    val submitOnFocusLost by rememberUpdatedState(onFocusLost)
    fun updateFocus(isFocused: Boolean) {
        if (focused == isFocused) return
        focused = isFocused
        onEditingChange(isFocused)
        if (!isFocused) submitOnFocusLost()
    }

    // 切页会移除旧输入框，仍须用旧表情的回调提交这次编辑。
    DisposableEffect(Unit) {
        onDispose { updateFocus(false) }
    }

    if (!focused && !focusRequested && error == null) {
        val name = text.trim()
        val unnamed = name.isEmpty()
        Box(
            modifier = modifier,
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (unnamed) "命名表情" else name,
                color = Color.White.copy(alpha = if (unnamed) 0.75f else 1f),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (unnamed) LABEL_BAR_COLOR else Color.Transparent)
                    .clickable(enabled = enabled && !saving, role = Role.Button) { focusRequested = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        return
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (error != null) {
            Text(
                text = error,
                color = LABEL_BAR_ERROR_COLOR,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(LABEL_BAR_COLOR)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(LABEL_BAR_COLOR),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                enabled = enabled,
                readOnly = saving,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .focusRequester(focusRequester)
                    .onFocusChanged { updateFocus(it.isFocused) }
                    .semantics { contentDescription = "表情名称" },
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (text.isEmpty()) {
                            Text(
                                text = "命名表情",
                                color = Color.White.copy(alpha = 0.6f),
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (showSave) {
                IconButton(onClick = onSubmit, enabled = enabled && !saving) {
                    Icon(
                        imageVector = SettingsIcons.Check,
                        contentDescription = "保存",
                        tint = Color.White.copy(alpha = if (saving) 0.4f else 1f),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}
