package top.e404.emorepo.ui

import android.content.ClipData
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import me.saket.telephoto.zoomable.rememberZoomableState
import me.saket.telephoto.zoomable.zoomable
import top.e404.emorepo.protocol.ProtocolNames
import top.e404.emorepo.protocol.index.EmoticonRecord

private const val PREVIEW_ENTER_DURATION_MS = 240
private const val PREVIEW_EXIT_DURATION_MS = 210
private const val FAST_DOUBLE_TAP_TIMEOUT_MS = 100L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FullScreenPreview(
    state: EmoRepoState,
    packName: String,
    records: List<EmoticonRecord>,
    initialPage: Int,
    onDismiss: () -> Unit,
    sourceBoundsInRoot: (md5: String) -> Rect? = { null },
) {
    if (records.isEmpty()) return
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val baseViewConfig = LocalViewConfiguration.current
    val fastDoubleTapConfig = remember(baseViewConfig) {
        FastDoubleTapViewConfiguration(baseViewConfig, FAST_DOUBLE_TAP_TIMEOUT_MS)
    }

    var actionRecord by remember { mutableStateOf<EmoticonRecord?>(null) }
    var renameRecord by remember { mutableStateOf<EmoticonRecord?>(null) }
    var exportRecord by remember { mutableStateOf<EmoticonRecord?>(null) }
    var closing by remember { mutableStateOf(false) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val transition = remember { Animatable(0f) }
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(records.indices),
        pageCount = records::size,
    )

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/*"),
    ) { destination ->
        val record = exportRecord
        exportRecord = null
        if (destination != null && record != null) {
            state.exportImage(packName, record.name, destination)
        }
    }

    LaunchedEffect(Unit) {
        transition.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = PREVIEW_ENTER_DURATION_MS, easing = FastOutSlowInEasing),
        )
    }

    fun requestClose() {
        if (closing) return
        closing = true
        actionRecord = null
        scope.launch {
            transition.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = PREVIEW_EXIT_DURATION_MS, easing = FastOutSlowInEasing),
            )
            onDismiss()
        }
    }

    BackHandler(enabled = true, onBack = ::requestClose)

    val progress = transition.value.coerceIn(0f, 1f)
    val liveRecordsByMd5 = remember(state.packs, packName) {
        state.packs.firstOrNull { it.name == packName }?.records?.associateBy { it.md5 }.orEmpty()
    }
    val rawActiveRecord = records[pagerState.currentPage]
    val activeRecord = liveRecordsByMd5[rawActiveRecord.md5] ?: rawActiveRecord
    val sourceRect = remember(activeRecord.md5, containerSize, closing) {
        sourceBoundsInRoot(activeRecord.md5)?.takeIf { it.width > 0f && it.height > 0f }
    }

    val edgePadPx = with(density) { 12.dp.toPx() }
    val targetSquare = (minOf(containerSize.width, containerSize.height) - edgePadPx * 2f)
        .coerceAtLeast(1f)
    val centerX = containerSize.width / 2f
    val centerY = containerSize.height / 2f

    // 表情本体直接从网格原位平滑放大/缩小（保持不透明实体感），背景独立由透明渐变到黑色。
    val contentScale: Float
    val contentTx: Float
    val contentTy: Float
    val contentAlpha: Float
    if (sourceRect != null && containerSize.width > 0 && containerSize.height > 0) {
        val startScale = (sourceRect.width / targetSquare).coerceIn(0.10f, 1f)
        contentScale = startScale + (1f - startScale) * progress
        contentTx = (sourceRect.center.x - centerX) * (1f - progress)
        contentTy = (sourceRect.center.y - centerY) * (1f - progress)
        contentAlpha = 1f
    } else {
        contentScale = 0.84f + 0.16f * progress
        contentTx = 0f
        contentTy = 0f
        contentAlpha = progress
    }

    val backgroundAlpha = progress
    val topBarAlpha = ((progress - 0.35f) / 0.65f).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .background(Color.Black.copy(alpha = backgroundAlpha)),
    ) {
        CompositionLocalProvider(LocalViewConfiguration provides fastDoubleTapConfig) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !closing && progress >= 0.98f,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = contentScale
                        scaleY = contentScale
                        translationX = contentTx
                        translationY = contentTy
                        alpha = contentAlpha
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) { page ->
                val rawRecord = records[page]
                val record = liveRecordsByMd5[rawRecord.md5] ?: rawRecord
                val zoomableState = rememberZoomableState()
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zoomable(
                            state = zoomableState,
                            onClick = { requestClose() },
                            onLongClick = { if (!closing) actionRecord = record },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    EmoticonPreview(
                        file = state.repository.imageFile(packName, record.name),
                        md5 = record.md5,
                        ext = record.ext,
                        targetSizePx = 2048,
                        contentDescription = record.name,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(12.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp)
                .graphicsLayer { alpha = topBarAlpha },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = ::requestClose) {
                Icon(
                    imageVector = SettingsIcons.Close,
                    contentDescription = "关闭预览",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp),
            ) {
                Text(
                    text = "${pagerState.currentPage + 1} / ${records.size}",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                activeRecord.label?.takeIf(String::isNotBlank)?.let { labelText ->
                    Text(
                        text = labelText,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(onClick = { if (!closing) actionRecord = activeRecord }) {
                Icon(
                    imageVector = SettingsIcons.MoreVert,
                    contentDescription = "更多操作",
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        actionRecord?.let { record ->
            val currentRecord = liveRecordsByMd5[record.md5] ?: record
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { actionRecord = null },
                sheetState = sheetState,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            ) {
                PreviewActionSheetContent(
                    fileName = currentRecord.label?.takeIf(String::isNotBlank) ?: currentRecord.name,
                    onRename = {
                        actionRecord = null
                        renameRecord = currentRecord
                    },
                    onExport = {
                        actionRecord = null
                        exportRecord = currentRecord
                        exportLauncher.launch(currentRecord.name)
                    },
                    onShare = {
                        actionRecord = null
                        shareImage(
                            context = context,
                            file = state.repository.imageFile(packName, currentRecord.name),
                            mimeType = imageMimeType(currentRecord.ext),
                        )
                    },
                )
            }
        }

        renameRecord?.let { target ->
            EmoticonLabelDialog(
                initialLabel = target.label.orEmpty(),
                onDismiss = { renameRecord = null },
                onConfirm = { newLabel ->
                    renameRecord = null
                    state.updateEmoticonLabel(packName, target.md5, newLabel)
                },
            )
        }
    }
}

@Composable
private fun EmoticonLabelDialog(
    initialLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(initialLabel) { mutableStateOf(initialLabel) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("命名表情") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { value ->
                        text = value
                        error = null
                    },
                    singleLine = true,
                    label = { Text("表情名称（留空清除）") },
                    supportingText = {
                        val message = error ?: "用于预览展示、面板搜索与 QQ 输入联想（支持拼音首字母）"
                        Text(
                            text = message,
                            color = if (error != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    },
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val validation = runCatching { ProtocolNames.normalizeOptionalLabel(text, "表情名称") }
                    if (validation.isFailure) {
                        error = validation.exceptionOrNull()?.message ?: "名称无效"
                    } else {
                        onConfirm(text)
                    }
                },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 缩短双击等待窗口，兼顾双击缩放与极速单击关闭。 */
private class FastDoubleTapViewConfiguration(
    private val delegate: ViewConfiguration,
    override val doubleTapTimeoutMillis: Long,
) : ViewConfiguration by delegate

@Composable
private fun PreviewActionSheetContent(
    fileName: String,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onShare: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = fileName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(18.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PreviewSheetActionItem(
                icon = SettingsIcons.Label,
                label = "命名",
                onClick = onRename,
            )
            PreviewSheetActionItem(
                icon = SettingsIcons.Download,
                label = "导出",
                onClick = onExport,
            )
            PreviewSheetActionItem(
                icon = SettingsIcons.Share,
                label = "转发",
                onClick = onShare,
            )
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun PreviewSheetActionItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            modifier = Modifier.size(60.dp),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun shareImage(context: android.content.Context, file: java.io.File, mimeType: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "转发表情"))
}

internal fun imageMimeType(extension: String): String = when (extension.lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    else -> "image/*"
}
