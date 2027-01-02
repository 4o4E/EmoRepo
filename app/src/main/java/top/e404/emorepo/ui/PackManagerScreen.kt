package top.e404.emorepo.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyGridState
import top.e404.emorepo.protocol.index.EmoticonRecord
import top.e404.emorepo.repository.EmoticonPack
import top.e404.emorepo.ui.selection.selectContinuousRange
import top.e404.emorepo.ui.selection.toggleSelection

@Composable
fun PackManagerScreen(
    state: EmoRepoState,
    packName: String,
    onBack: () -> Unit,
    onOpenPreview: (ActivePreviewRequest) -> Unit,
    showBackButton: Boolean = true,
) {
    val pack = state.packs.firstOrNull { it.name == packName }
    if (pack == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("表情包不存在") }
        return
    }

    var editing by remember(packName) { mutableStateOf(false) }
    var originalOrder by remember(packName) { mutableStateOf(emptyList<String>()) }
    var draftOrder by remember(packName) { mutableStateOf(emptyList<String>()) }
    var moves by remember(packName) { mutableStateOf(emptyMap<String, List<String>>()) }
    var selectedNames by remember(packName) { mutableStateOf(emptyList<String>()) }
    var deleteDialog by remember(packName) { mutableStateOf(false) }
    var choosingTarget by remember(packName) { mutableStateOf(false) }
    var creatingTargetPack by remember(packName) { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<PendingImport?>(null) }
    val itemRootBounds = remember(packName) { mutableStateMapOf<String, Rect>() }
    val selected = selectedNames.toSet()
    val sortByFrequency = state.settings.effectiveSortByFrequency
    val recordsByMd5 = pack.records.associateBy { it.md5 }
    val sortedRecords = remember(pack, sortByFrequency, state.usageScores) {
        state.displayedPackRecords(pack)
    }
    val displayedRecords = if (editing) {
        if (sortByFrequency) {
            val remaining = draftOrder.toHashSet()
            sortedRecords.filter { it.md5 in remaining }
        } else {
            draftOrder.mapNotNull(recordsByMd5::get)
        }
    } else {
        sortedRecords
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) pendingImport = PendingImport(packName, uris)
    }

    fun enterEditing() {
        originalOrder = pack.records.map { it.md5 }
        draftOrder = originalOrder
        selectedNames = emptyList()
        editing = true
    }

    fun cancelEditing() {
        editing = false
        originalOrder = emptyList()
        draftOrder = emptyList()
        moves = emptyMap()
        selectedNames = emptyList()
    }

    BackHandler(enabled = editing, onBack = ::cancelEditing)

    PackManager(
        pack = pack,
        state = state,
        records = displayedRecords,
        selected = selected,
        editing = editing,
        manualReorderEnabled = !sortByFrequency,
        showBackButton = showBackButton,
        onBack = { if (editing) cancelEditing() else onBack() },
        onEdit = ::enterEditing,
        onComplete = {
            if (draftOrder == originalOrder && moves.isEmpty()) {
                cancelEditing()
            } else {
                state.applyPackEdit(
                    packName = packName,
                    originalMd5Order = originalOrder,
                    finalMd5Order = draftOrder,
                    moves = moves,
                    onSuccess = ::cancelEditing,
                )
            }
        },
        onSelectionChange = { selectedNames = it.toList() },
        onItemBoundsChanged = { md5, rect -> itemRootBounds[md5] = rect },
        onReorder = { fromMd5, toMd5 ->
            if (!sortByFrequency) {
                val fromIdx = draftOrder.indexOf(fromMd5)
                val toIdx = draftOrder.indexOf(toMd5)
                if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
                    draftOrder = movePackItem(draftOrder, fromIdx, toIdx)
                }
            }
        },
        onPreview = { record ->
            val page = sortedRecords.indexOfFirst { it.md5 == record.md5 }
            if (page >= 0) {
                onOpenPreview(
                    ActivePreviewRequest(
                        packName = packName,
                        records = sortedRecords,
                        initialPage = page,
                        sourceBoundsInRoot = { md5 -> itemRootBounds[md5] },
                    ),
                )
            }
        },
        onImport = { importLauncher.launch(arrayOf("image/*")) },
        onDelete = { deleteDialog = true },
        onMove = { choosingTarget = true },
        onMoveToFront = {
            if (!sortByFrequency) {
                draftOrder = moveSelectedToFront(draftOrder, selected)
                selectedNames = emptyList()
            }
        },
    )

    fun stageMoveToPack(targetPackName: String) {
        val batch = draftOrder.filter { it in selected }
        if (batch.isNotEmpty()) {
            moves = moves + (targetPackName to (batch + moves[targetPackName].orEmpty()))
            draftOrder = draftOrder.filterNot { it in selected }
            selectedNames = emptyList()
        }
        choosingTarget = false
    }

    if (choosingTarget) {
        val targetPacks = remember(
            state.packs,
            packName,
            state.settings.effectiveSortPacksByFrequency,
            state.usageScores,
        ) {
            state.displayedPacks(state.packs.filterNot { it.name == packName })
        }
        AlertDialog(
            onDismissRequest = { choosingTarget = false },
            title = { Text("移动到") },
            text = {
                if (targetPacks.isEmpty()) {
                    Text(
                        text = "暂无其他表情包，可直接新建表情包并移入。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(targetPacks, key = { it.name }) { target ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { stageMoveToPack(target.name) }
                                    .padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(10.dp)),
                                ) {
                                    PackCover(target, state.repository, Modifier.fillMaxSize())
                                    if (target.collapsed) {
                                        Box(
                                            Modifier
                                                .fillMaxSize()
                                                .background(Color.Black.copy(alpha = 0.36f)),
                                        )
                                    }
                                }
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(horizontal = 12.dp),
                                ) {
                                    Text(
                                        text = target.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${target.records.size} 张表情",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (target.collapsed) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    ) {
                                        Text(
                                            text = "折叠",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        choosingTarget = false
                        creatingTargetPack = true
                    },
                ) {
                    Icon(
                        imageVector = SettingsIcons.Plus,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
                    Text("新建表情包")
                }
            },
            confirmButton = { TextButton(onClick = { choosingTarget = false }) { Text("取消") } },
        )
    }
    if (creatingTargetPack) {
        PackNameDialog(
            title = "新建表情包",
            confirmLabel = "创建并移入",
            onDismiss = {
                creatingTargetPack = false
                choosingTarget = true
            },
            onConfirm = { newName ->
                creatingTargetPack = false
                state.manage(
                    operationName = "create_pack",
                    operation = { createPack(newName); "已创建表情包 $newName" },
                    onSuccess = { stageMoveToPack(newName) },
                )
            },
        )
    }
    if (deleteDialog) {
        AlertDialog(
            onDismissRequest = { deleteDialog = false },
            title = { Text("从编辑草稿删除 ${selected.size} 张表情？") },
            text = { Text("点击右上角“完成”后才会删除原文件；返回将放弃本次删除。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteDialog = false
                    draftOrder = draftOrder.filterNot { it in selected }
                    selectedNames = emptyList()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteDialog = false }) { Text("取消") } },
        )
    }
    pendingImport?.let { pending ->
        ImportConfirmationDialog(
            pending = pending,
            onConfirm = {
                pendingImport = null
                state.importUris(pending.packName, pending.uris)
            },
            onDismiss = { pendingImport = null },
        )
    }
}

@Composable
private fun PackManager(
    pack: EmoticonPack,
    state: EmoRepoState,
    records: List<EmoticonRecord>,
    selected: Set<String>,
    editing: Boolean,
    manualReorderEnabled: Boolean,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onComplete: () -> Unit,
    onSelectionChange: (Set<String>) -> Unit,
    onItemBoundsChanged: (md5: String, rootBounds: Rect) -> Unit,
    onReorder: (fromMd5: String, toMd5: String) -> Unit,
    onPreview: (EmoticonRecord) -> Unit,
    onImport: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
    onMoveToFront: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val gridState = rememberLazyGridState()
    val orderedIds = remember(records) { records.map { it.md5 } }
    val bounds = remember(pack.name) { mutableStateMapOf<String, Rect>() }

    fun reportBounds(md5: String, coordinates: LayoutCoordinates) {
        val rootRect = coordinates.boundsInRoot()
        bounds[md5] = rootRect
        onItemBoundsChanged(md5, rootRect)
    }
    var dragStart by remember(pack.name) { mutableStateOf<Int?>(null) }
    var dragBase by remember(pack.name) { mutableStateOf(emptySet<String>()) }

    fun selectRange(endIndex: Int) {
        val startIndex = dragStart ?: return
        onSelectionChange(
            selectContinuousRange(
                orderedIds = orderedIds,
                existingSelection = dragBase,
                startIndex = startIndex,
                endIndex = endIndex,
            ),
        )
    }

    fun indexAt(position: Offset): Int? {
        val direct = records.indexOfFirst { record -> bounds[record.md5]?.contains(position) == true }
        if (direct >= 0) return direct
        return records.indices
            .filter { bounds.containsKey(records[it].md5) }
            .minByOrNull { index ->
                val center = bounds.getValue(records[index].md5).center
                val dx = center.x - position.x
                val dy = center.y - position.y
                dx * dx + dy * dy
            }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (showBackButton || editing) 6.dp else 14.dp,
                        end = 10.dp,
                        top = 6.dp,
                        bottom = 6.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showBackButton || editing) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = if (editing) SettingsIcons.Close else SettingsIcons.Back,
                            contentDescription = if (editing) "取消编辑" else "返回",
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
                        text = if (editing) "已选 ${selected.size} 张" else pack.name,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            editing && manualReorderEnabled -> "长按表情拖动排序，长按角标连续多选"
                            editing -> "已开启常用排序，暂不支持手动排序；长按角标可连续多选"
                            !manualReorderEnabled -> "共 ${pack.records.size} 张表情 · 按常用度排序"
                            else -> "共 ${pack.records.size} 张表情"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!editing) {
                    IconButton(onClick = onImport, enabled = !state.busy) {
                        Icon(
                            imageVector = SettingsIcons.Plus,
                            contentDescription = "导入表情",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    IconButton(onClick = onEdit, enabled = !state.busy && records.isNotEmpty()) {
                        Icon(
                            imageVector = SettingsIcons.Edit,
                            contentDescription = "进入编辑模式",
                            tint = if (records.isNotEmpty()) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                            },
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    Button(
                        onClick = onComplete,
                        enabled = !state.busy,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text("完成")
                    }
                }
            }

            if (records.isEmpty() && !editing) {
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
                            "导入第一批表情",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            "点击右上角「＋」从相册或文件多选图片和 GIF，确认后会自动保存并同步到 Git 仓库。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val adaptiveColumns = if (maxWidth < 460.dp) {
                    4
                } else {
                    (maxWidth / 102.dp).toInt().coerceIn(4, 8)
                }
                if (!editing) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(adaptiveColumns),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(records, key = { _, record -> record.md5 }) { _, record ->
                            EmoticonTileCard(
                                packName = pack.name,
                                record = record,
                                state = state,
                                editing = false,
                                selected = false,
                                isDragging = false,
                                onClick = { onPreview(record) },
                                onCoordinatesChanged = { reportBounds(record.md5, it) },
                                onDragSelectStart = {},
                                onDragSelectMove = {},
                                onDragSelectEnd = {},
                            )
                        }
                    }
                } else {
                    val reorderState = rememberReorderableLazyGridState(gridState) { from, to ->
                        val fromKey = from.key as? String
                        val toKey = to.key as? String
                        if (fromKey != null && toKey != null) onReorder(fromKey, toKey)
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(adaptiveColumns),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 92.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(records, key = { _, record -> record.md5 }) { index, record ->
                            val isSelected = record.md5 in selected
                            ReorderableItem(reorderState, key = record.md5) { isDragging ->
                                val dragModifier = if (manualReorderEnabled) {
                                    Modifier.longPressDraggableHandle(
                                        onDragStarted = {
                                            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                        },
                                        onDragStopped = {
                                            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                        },
                                    )
                                } else {
                                    Modifier
                                }
                                EmoticonTileCard(
                                    packName = pack.name,
                                    record = record,
                                    state = state,
                                    editing = true,
                                    selected = isSelected,
                                    isDragging = isDragging,
                                    dragModifier = dragModifier,
                                    onClick = { onSelectionChange(toggleSelection(selected, record.md5)) },
                                    onCoordinatesChanged = { reportBounds(record.md5, it) },
                                    onDragSelectStart = { rootPosition ->
                                        dragStart = index
                                        dragBase = selected
                                        selectRange(indexAt(rootPosition) ?: index)
                                    },
                                    onDragSelectMove = { rootPosition -> indexAt(rootPosition)?.let(::selectRange) },
                                    onDragSelectEnd = {
                                        dragStart = null
                                        dragBase = emptySet()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (editing) {
            PackEditBottomBar(
                hasSelection = selected.isNotEmpty(),
                canMoveToFront = manualReorderEnabled && selected.isNotEmpty(),
                canMove = selected.isNotEmpty() && state.packs.size > 1,
                onMoveToFront = onMoveToFront,
                onMove = onMove,
                onDelete = onDelete,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            )
        }
    }
}

@Composable
private fun EmoticonTileCard(
    packName: String,
    record: EmoticonRecord,
    state: EmoRepoState,
    editing: Boolean,
    selected: Boolean,
    isDragging: Boolean,
    onClick: () -> Unit,
    onCoordinatesChanged: (LayoutCoordinates) -> Unit,
    onDragSelectStart: (Offset) -> Unit,
    onDragSelectMove: (Offset) -> Unit,
    onDragSelectEnd: () -> Unit,
    dragModifier: Modifier = Modifier,
) {
    val imageScale by animateFloatAsState(
        targetValue = if (selected) 0.86f else 1f,
        label = "emoticon-select-scale",
    )
    val elevation by animateDpAsState(
        targetValue = if (isDragging) 10.dp else 0.dp,
        label = "emoticon-drag-elevation",
    )
    val tileShape = RoundedCornerShape(12.dp)

    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .then(dragModifier)
            .onGloballyPositioned(onCoordinatesChanged),
        shape = tileShape,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = elevation),
        border = when {
            isDragging -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            selected -> BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            else -> BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f))
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            EmoticonPreview(
                file = state.repository.imageFile(packName, record.name),
                md5 = record.md5,
                ext = record.ext,
                targetSizePx = 256,
                contentDescription = record.name,
                modifier = Modifier
                    .fillMaxSize()
                    .scale(imageScale),
            )
            if (editing) {
                DragSelectionBadge(
                    checked = selected,
                    onDragStart = onDragSelectStart,
                    onDrag = onDragSelectMove,
                    onDragEnd = onDragSelectEnd,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
    }
}

@Composable
private fun PackEditBottomBar(
    hasSelection: Boolean,
    canMoveToFront: Boolean,
    canMove: Boolean,
    onMoveToFront: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomActionButton(
                icon = SettingsIcons.PinTop,
                label = "置顶",
                enabled = canMoveToFront,
                onClick = onMoveToFront,
                modifier = Modifier.weight(1f),
            )
            BottomActionButton(
                icon = SettingsIcons.Folder,
                label = "移动到",
                enabled = canMove,
                onClick = onMove,
                modifier = Modifier.weight(1f),
            )
            BottomActionButton(
                icon = SettingsIcons.Trash,
                label = "删除",
                enabled = hasSelection,
                destructive = true,
                onClick = onDelete,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun BottomActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val contentColor = if (enabled) activeColor else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
        )
    }
}

internal fun moveSelectedToFront(order: List<String>, selected: Set<String>): List<String> =
    order.filter(selected::contains) + order.filterNot(selected::contains)

@Composable
private fun DragSelectionBadge(
    checked: Boolean,
    onDragStart: (Offset) -> Unit,
    onDrag: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val currentDragStart by rememberUpdatedState(onDragStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentDragEnd by rememberUpdatedState(onDragEnd)

    // 不挂载独立 clickable/toggleable，轻点交由外层 Card 触发全卡波纹扩散；仅在长按后接管连续拖选。
    Box(
        modifier = modifier
            .size(44.dp)
            .onGloballyPositioned { coordinates = it }
            .pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { local -> coordinates?.localToRoot(local)?.let(currentDragStart) },
                    onDrag = { change, _ ->
                        coordinates?.localToRoot(change.position)?.let(currentDrag)
                        change.consume()
                    },
                    onDragEnd = currentDragEnd,
                    onDragCancel = currentDragEnd,
                )
            }
            .padding(6.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(
                    if (checked) MaterialTheme.colorScheme.primary
                    else Color.Black.copy(alpha = 0.28f),
                )
                .border(
                    width = 1.5.dp,
                    color = if (checked) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.85f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                Icon(
                    imageVector = SettingsIcons.Check,
                    contentDescription = "已选中",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}
