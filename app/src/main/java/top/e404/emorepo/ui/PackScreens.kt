package top.e404.emorepo.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import top.e404.emorepo.config.MAXIMUM_PACK_LIST_COLUMNS
import top.e404.emorepo.config.MINIMUM_PACK_LIST_COLUMNS
import top.e404.emorepo.protocol.pack.PackIndexRecord
import top.e404.emorepo.repository.EmoticonPack
import top.e404.emorepo.repository.EmoticonRepository

@Composable
fun PackListScreen(
    state: EmoRepoState,
    onOpenSettings: () -> Unit,
    onOpenPack: (String) -> Unit,
    selectedPackName: String? = null,
) {
    var draftArrangement by remember { mutableStateOf<List<PackIndexRecord>?>(null) }
    var menuPack by remember { mutableStateOf<EmoticonPack?>(null) }
    var renamePack by remember { mutableStateOf<EmoticonPack?>(null) }
    var deletePack by remember { mutableStateOf<EmoticonPack?>(null) }
    var createPackDialog by rememberSaveable { mutableStateOf(false) }

    val editing = draftArrangement != null
    val sortPacksByFrequency = state.settings.effectiveSortPacksByFrequency
    val manualReorderEnabled = !sortPacksByFrequency
    val columns = state.settings.packListColumns.coerceIn(
        MINIMUM_PACK_LIST_COLUMNS,
        MAXIMUM_PACK_LIST_COLUMNS,
    )
    // 物理顺序用于初始化编辑草稿，确保按常用度排序期间仅切换折叠状态时不改写根目录 index.jsonl 物理顺序。
    val physicalCollapsedLastPacks = remember(state.packs) { orderPacksCollapsedLast(state.packs) }
    val orderedBrowsePacks = remember(state.packs, sortPacksByFrequency, state.usageScores) {
        state.displayedPacks(state.packs)
    }
    val displayedPacks = draftArrangement?.mapNotNull { record ->
        state.packs.firstOrNull { it.name == record.name }?.copy(collapsed = record.collapsed)
    }
        ?.takeIf { it.size == state.packs.size }
        ?.let { draftPacks ->
            if (sortPacksByFrequency) state.displayedPacks(draftPacks) else orderPacksCollapsedLast(draftPacks)
        }
        ?: orderedBrowsePacks

    BackHandler(enabled = editing) { draftArrangement = null }

    val screenModifier = if (editing) Modifier.retainHorizontalDrag() else Modifier
    Column(screenModifier.fillMaxSize()) {
        if (!state.repositoryConfigured) {
            Box(Modifier.padding(16.dp)) { UnconfiguredRepositoryCard() }
            return@Column
        }

        PackListTopBar(
            packCount = state.packs.size,
            editing = editing,
            manualReorderEnabled = manualReorderEnabled,
            busy = state.busy,
            onOpenSettings = onOpenSettings,
            onCreatePack = { createPackDialog = true },
            onEnterEdit = {
                draftArrangement = physicalCollapsedLastPacks.map { PackIndexRecord(it.name, it.collapsed) }
            },
            onCancelEdit = { draftArrangement = null },
            onConfirmEdit = {
                val records = draftArrangement?.let(::orderPackRecordsCollapsedLast).orEmpty()
                if (records.isNotEmpty()) {
                    state.updatePackArrangement(records) { draftArrangement = null }
                }
            },
        )

        if (displayedPacks.isEmpty() && !editing) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "开始导入表情",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    )
                    Text(
                        "点击右上角「＋」新建表情包分组，进入分组后再点击右上角「＋」即可从系统相册批量导入图片和 GIF。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        PackGridCollection(
            packs = displayedPacks,
            repository = state.repository,
            columns = columns,
            editing = editing,
            manualReorderEnabled = manualReorderEnabled,
            selectedPackName = selectedPackName,
            onPackClick = onOpenPack,
            onPackLongClick = { name -> menuPack = state.packs.firstOrNull { it.name == name } },
            onDragStarted = {
                if (manualReorderEnabled && draftArrangement == null) {
                    draftArrangement = physicalCollapsedLastPacks.map { PackIndexRecord(it.name, it.collapsed) }
                }
            },
            onMove = { fromName, toName ->
                if (!manualReorderEnabled) return@PackGridCollection
                val current = draftArrangement
                    ?: physicalCollapsedLastPacks.map { PackIndexRecord(it.name, it.collapsed) }
                val fromItem = current.firstOrNull { it.name == fromName }
                val toItem = current.firstOrNull { it.name == toName }
                // 保持折叠表情包始终置底：普通包与折叠包各自区内自由排序。
                if (fromItem != null && toItem != null && fromItem.collapsed == toItem.collapsed) {
                    draftArrangement = orderPackRecordsCollapsedLast(
                        movePackItemByName(current, fromName, toName),
                    )
                }
            },
            onToggleCollapsed = { name ->
                val current = draftArrangement
                    ?: physicalCollapsedLastPacks.map { PackIndexRecord(it.name, it.collapsed) }
                draftArrangement = orderPackRecordsCollapsedLast(
                    current.map { record ->
                        if (record.name == name) record.copy(collapsed = !record.collapsed) else record
                    },
                )
            },
            modifier = Modifier.weight(1f),
        )
    }

    menuPack?.let { pack ->
        PackActionsDialog(
            pack = pack,
            onDismiss = { menuPack = null },
            onRename = {
                menuPack = null
                renamePack = pack
            },
            onToggleCollapsed = {
                menuPack = null
                state.togglePackCollapsed(pack.name)
            },
            onDelete = {
                menuPack = null
                deletePack = pack
            },
        )
    }

    renamePack?.let { pack ->
        PackNameDialog(
            title = "重命名表情包",
            initialName = pack.name,
            confirmLabel = "重命名",
            onDismiss = { renamePack = null },
            onConfirm = { newName ->
                renamePack = null
                state.renamePack(pack.name, newName)
            },
        )
    }

    deletePack?.let { pack ->
        AlertDialog(
            onDismissRequest = { deletePack = null },
            title = { Text("删除表情包？") },
            text = { Text("将删除“${pack.name}”及其中 ${pack.records.size} 张表情，此操作会同步到 Git 仓库。") },
            confirmButton = {
                TextButton(onClick = { deletePack = null; state.deletePack(pack.name) }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deletePack = null }) { Text("取消") } },
        )
    }

    if (createPackDialog) {
        PackNameDialog(
            title = "新建表情包",
            confirmLabel = "创建",
            onDismiss = { createPackDialog = false },
            onConfirm = { name ->
                createPackDialog = false
                state.manage(
                    operationName = "create_pack",
                    operation = { createPack(name); "已创建表情包 $name" },
                    onSuccess = { state.dismissMessageAfter(CREATE_PACK_MESSAGE_MILLIS) },
                )
            },
        )
    }
}

@Composable
private fun PackListTopBar(
    packCount: Int,
    editing: Boolean,
    manualReorderEnabled: Boolean,
    busy: Boolean,
    onOpenSettings: () -> Unit,
    onCreatePack: () -> Unit,
    onEnterEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onConfirmEdit: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = if (editing) onCancelEdit else onOpenSettings) {
            if (editing) {
                Icon(
                    imageVector = SettingsIcons.Close,
                    contentDescription = "取消编辑",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Icon(
                    imageVector = SettingsIcons.Menu,
                    contentDescription = "打开软件设置",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 2.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = if (editing) "编辑表情包" else "表情包",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    editing && manualReorderEnabled -> "长按卡片拖动排序，点击角标切换折叠"
                    editing -> "已开启按常用度排序，点击角标切换折叠"
                    else -> "共 $packCount 个表情包"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (!editing) {
            IconButton(onClick = onCreatePack, enabled = !busy) {
                Icon(
                    imageVector = SettingsIcons.Plus,
                    contentDescription = "新建表情包",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
            IconButton(onClick = onEnterEdit, enabled = !busy && packCount > 0) {
                Icon(
                    imageVector = SettingsIcons.Edit,
                    contentDescription = "进入编辑模式",
                    tint = if (packCount > 0) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    },
                    modifier = Modifier.size(20.dp),
                )
            }
        } else {
            TextButton(onClick = onCancelEdit) { Text("取消") }
            Button(
                onClick = onConfirmEdit,
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text("完成")
            }
        }
    }
}

@Composable
private fun PackGridCollection(
    packs: List<EmoticonPack>,
    repository: EmoticonRepository,
    columns: Int,
    editing: Boolean,
    manualReorderEnabled: Boolean,
    selectedPackName: String? = null,
    onPackClick: (String) -> Unit,
    onPackLongClick: (String) -> Unit,
    onDragStarted: () -> Unit,
    onMove: (String, String) -> Unit,
    onToggleCollapsed: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val gridState = rememberLazyGridState()
    val metrics = remember(columns) { packGridMetrics(columns) }

    fun dragStarted() {
        onDragStarted()
        haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
    }

    fun dragStopped() {
        haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
    }

    if (!editing || !manualReorderEnabled) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = modifier,
            state = gridState,
            contentPadding = PaddingValues(
                start = metrics.outerPadding,
                end = metrics.outerPadding,
                top = 6.dp,
                bottom = 20.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(metrics.spacing),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing),
        ) {
            items(packs, key = { it.name }) { pack ->
                if (editing) {
                    PackGridCard(
                        pack = pack,
                        repository = repository,
                        columns = columns,
                        cornerRadius = metrics.cornerRadius,
                        editing = true,
                        onToggleCollapsed = { onToggleCollapsed(pack.name) },
                    )
                } else {
                    PackGridCard(
                        pack = pack,
                        repository = repository,
                        columns = columns,
                        cornerRadius = metrics.cornerRadius,
                        selected = selectedPackName == pack.name,
                        onClick = { onPackClick(pack.name) },
                        onLongClick = { onPackLongClick(pack.name) },
                    )
                }
            }
        }
    } else {
        val reorderState = rememberReorderableLazyGridState(gridState) { from, to ->
            val fromName = from.key as? String
            val toName = to.key as? String
            if (fromName != null && toName != null) onMove(fromName, toName)
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = modifier,
            state = gridState,
            contentPadding = PaddingValues(
                start = metrics.outerPadding,
                end = metrics.outerPadding,
                top = 6.dp,
                bottom = 20.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(metrics.spacing),
            verticalArrangement = Arrangement.spacedBy(metrics.spacing),
        ) {
            items(packs, key = { it.name }) { pack ->
                ReorderableItem(reorderState, key = pack.name) { isDragging ->
                    val dragModifier = Modifier.longPressDraggableHandle(
                        onDragStarted = { dragStarted() },
                        onDragStopped = { dragStopped() },
                    )
                    PackGridCard(
                        pack = pack,
                        repository = repository,
                        columns = columns,
                        cornerRadius = metrics.cornerRadius,
                        isDragging = isDragging,
                        editing = true,
                        modifier = dragModifier,
                        onToggleCollapsed = { onToggleCollapsed(pack.name) },
                    )
                }
            }
        }
    }
}

private data class PackGridMetrics(
    val outerPadding: Dp,
    val spacing: Dp,
    val cornerRadius: Dp,
)

private fun packGridMetrics(columns: Int): PackGridMetrics = when {
    columns <= 3 -> PackGridMetrics(outerPadding = 14.dp, spacing = 12.dp, cornerRadius = 16.dp)
    columns == 4 -> PackGridMetrics(outerPadding = 12.dp, spacing = 10.dp, cornerRadius = 14.dp)
    else -> PackGridMetrics(outerPadding = 10.dp, spacing = 7.dp, cornerRadius = 12.dp)
}

@Composable
private fun PackGridCard(
    pack: EmoticonPack,
    repository: EmoticonRepository,
    columns: Int,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    isDragging: Boolean = false,
    editing: Boolean = false,
    onToggleCollapsed: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val elevation by animateDpAsState(if (isDragging) 10.dp else 0.dp, label = "pack-grid-elevation")
    val shape = RoundedCornerShape(cornerRadius)
    val border = when {
        isDragging -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        selected && !editing -> BorderStroke(2.5.dp, MaterialTheme.colorScheme.primary)
        pack.collapsed -> BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f))
        else -> BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    }

    Card(
        // 先确立 1:1 卡片尺寸再附加排序长按句柄，普通模式点击与长按菜单仅在非编辑态生效。
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .then(modifier)
            .clip(shape)
            .then(
                if (onClick == null) Modifier
                else Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
            ),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        elevation = CardDefaults.cardElevation(defaultElevation = elevation),
        border = border,
    ) {
        Box(Modifier.fillMaxSize()) {
            PackCover(pack, repository, Modifier.fillMaxSize())

            if (pack.collapsed) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.36f)),
                )
            }

            if (editing) {
                CollapsedToggleChip(
                    collapsed = pack.collapsed,
                    compact = columns >= 5,
                    onClick = onToggleCollapsed,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            } else if (pack.collapsed) {
                CollapsedMarkerBadge(
                    compact = columns >= 5,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                )
            }

            AutoShrinkShadowLabel(
                text = pack.name,
                columns = columns,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(
                        horizontal = if (columns >= 5) 4.dp else 7.dp,
                        vertical = if (columns >= 5) 5.dp else 7.dp,
                    ),
            )
        }
    }
}

/**
 * 封面底部居中白字 + 重黑色阴影标签：
 * 无外挂底条；双层浓黑文字阴影确保在纯白封面图上依然清晰可读；
 * 长文本根据当前卡片列宽自动缩小字号，保持每张卡片规整等高。
 */
@Composable
private fun AutoShrinkShadowLabel(
    text: String,
    columns: Int,
    modifier: Modifier = Modifier,
) {
    val maxSp = when {
        columns <= 2 -> 15.5f
        columns == 3 -> 14f
        columns == 4 -> 12.5f
        else -> 11f
    }
    val minSp = if (columns >= 5) 8.5f else 9.5f
    val visualLength = remember(text) { weightedVisualLength(text) }
    val initialSp = remember(text, columns) {
        when {
            visualLength <= 6f -> maxSp
            visualLength <= 10f -> (maxSp - 1.5f).coerceAtLeast(minSp)
            visualLength <= 14f -> (maxSp - 3f).coerceAtLeast(minSp)
            else -> (maxSp - 4f).coerceAtLeast(minSp)
        }
    }
    var fontSizeSp by remember(text, columns) { mutableFloatStateOf(initialSp) }

    val lineHeightSp = (fontSizeSp * 1.18f).sp
    val baseStyle = MaterialTheme.typography.labelLarge.copy(
        fontSize = fontSizeSp.sp,
        lineHeight = lineHeightSp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = baseStyle.copy(
                color = Color.Black.copy(alpha = 0.88f),
                shadow = Shadow(
                    color = Color.Black,
                    offset = Offset(0f, 1.5f),
                    blurRadius = 14f,
                ),
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = text,
            style = baseStyle.copy(
                color = Color.White,
                shadow = Shadow(
                    color = Color.Black,
                    offset = Offset(0f, 1.5f),
                    blurRadius = 6f,
                ),
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { result ->
                val needsShrink = result.hasVisualOverflow ||
                    (result.lineCount > 1 && fontSizeSp > minSp + 1.5f)
                if (needsShrink && fontSizeSp > minSp) {
                    fontSizeSp = (fontSizeSp - 0.8f).coerceAtLeast(minSp)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun weightedVisualLength(text: String): Float {
    var weight = 0f
    for (ch in text) {
        weight += if (ch.code <= 0x7F) 0.58f else 1f
    }
    return weight
}

@Composable
private fun CollapsedMarkerBadge(
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = Color.Black.copy(alpha = 0.72f),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.28f)),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 5.dp else 7.dp,
                vertical = 3.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = SettingsIcons.Archive,
                contentDescription = "已折叠",
                tint = Color.White,
                modifier = Modifier.size(12.dp),
            )
            if (!compact) {
                Text(
                    text = "折叠",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun CollapsedToggleChip(
    collapsed: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor = if (collapsed) {
        MaterialTheme.colorScheme.primary
    } else {
        Color.Black.copy(alpha = 0.68f)
    }
    val fgColor = if (collapsed) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        Color.White
    }
    val pillShape = RoundedCornerShape(999.dp)
    // 使用非点击 Surface + clickable 避免 M3 强行撑出 48dp 高度导致角标下坠并挤占长按拖动区域。
    Surface(
        modifier = modifier
            .clip(pillShape)
            .clickable(onClick = onClick),
        shape = pillShape,
        color = bgColor,
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.28f)),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 6.dp else 7.dp,
                vertical = 3.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = SettingsIcons.Archive,
                contentDescription = if (collapsed) "取消折叠" else "折叠",
                tint = fgColor,
                modifier = Modifier.size(12.dp),
            )
            if (!compact) {
                Text(
                    text = if (collapsed) "已折叠" else "折叠",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = fgColor,
                )
            }
        }
    }
}

@Composable
private fun PackActionsDialog(
    pack: EmoticonPack,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onToggleCollapsed: () -> Unit,
    onDelete: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = pack.name,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                PackActionRow(
                    icon = SettingsIcons.Edit,
                    label = "重命名",
                    onClick = onRename,
                )
                PackActionRow(
                    icon = SettingsIcons.Folder,
                    label = if (pack.collapsed) "取消折叠" else "标记为折叠",
                    onClick = onToggleCollapsed,
                )
                PackActionRow(
                    icon = SettingsIcons.Trash,
                    label = "删除表情包",
                    destructive = true,
                    onClick = onDelete,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun PackActionRow(
    icon: ImageVector,
    label: String,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val contentColor = if (destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = contentColor,
        )
    }
}

@Composable
internal fun PackCover(
    pack: EmoticonPack,
    repository: EmoticonRepository,
    modifier: Modifier,
) {
    val cover = remember(pack) {
        selectPackCover(pack.records) { repository.imageFile(pack.name, it.name).isFile }
    }
    if (cover == null) {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "空",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
    } else {
        EmoticonPreview(
            file = repository.imageFile(pack.name, cover.name),
            md5 = cover.md5,
            ext = cover.ext,
            targetSizePx = 384,
            contentDescription = "${pack.name} 封面",
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    }
}

@Composable
private fun UnconfiguredRepositoryCard() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("尚未配置 Git 仓库", style = MaterialTheme.typography.titleMedium)
            Text("请先在软件设置中配置并克隆远端仓库。")
        }
    }
}

@Composable
internal fun PackNameDialog(
    title: String,
    initialName: String = "",
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(initialName) {
        if (initialName.isEmpty()) focusRequester.requestFocus()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("表情包名称") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim()) }, enabled = name.isNotBlank()) {
                Text(confirmLabel)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private const val CREATE_PACK_MESSAGE_MILLIS = 1_500L

internal fun orderPacksCollapsedLast(packs: List<EmoticonPack>): List<EmoticonPack> =
    packs.filterNot { it.collapsed } + packs.filter { it.collapsed }

internal fun orderPackRecordsCollapsedLast(records: List<PackIndexRecord>): List<PackIndexRecord> =
    records.filterNot { it.collapsed } + records.filter { it.collapsed }

internal fun <T> movePackItem(items: List<T>, fromIndex: Int, toIndex: Int): List<T> {
    require(fromIndex in items.indices) { "fromIndex 超出表情包列表范围" }
    require(toIndex in items.indices) { "toIndex 超出表情包列表范围" }
    if (fromIndex == toIndex) return items
    return items.toMutableList().apply { add(toIndex, removeAt(fromIndex)) }
}

internal fun movePackItemByName(
    items: List<PackIndexRecord>,
    fromName: String,
    toName: String,
): List<PackIndexRecord> {
    val fromIndex = items.indexOfFirst { it.name == fromName }
    val toIndex = items.indexOfFirst { it.name == toName }
    if (fromIndex < 0 || toIndex < 0) return items
    return movePackItem(items, fromIndex, toIndex)
}
