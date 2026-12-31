package top.e404.emorepo.panel

import android.net.Uri
import android.view.View
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import top.e404.emorepo.ipc.EmoRepoIpcContract
import top.e404.emorepo.protocol.search.EmoticonSearchMatcher

data class SharedPanelPack(
    val id: String,
    val displayName: String,
    val coverItemId: String?,
    val coverPackId: String?,
    val coverAnimated: Boolean,
    val itemCount: Int,
    val writable: Boolean,
    val collapsed: Boolean,
)

data class SharedPanelItem(
    val id: String,
    val fileName: String,
    val mimeType: String,
    val animated: Boolean,
    val packId: String,
    val label: String? = null,
)

/** 包名命中展示整包，表情名称命中时保留包内原有顺序。 */
internal fun filterSharedPanelItems(
    pack: SharedPanelPack,
    items: List<SharedPanelItem>,
    query: String,
): List<SharedPanelItem> = when {
    !pack.writable -> emptyList()
    EmoticonSearchMatcher.matchPanelItem(null, pack.displayName, query) != null -> items
    else -> items.filter { EmoticonSearchMatcher.matchPanelItem(it.label, "", query) != null }
}

data class SharedPanelSnapshot(
    val columns: Int,
    val revision: Long,
    val packs: List<SharedPanelPack>,
    val scrubWidthPercent: Int = 80,
    val sortByFrequency: Boolean = false,
)

class PanelFileLease(
    val file: File,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose()
    }
}

sealed interface PanelMediaSource {
    data class LocalFile(val file: File) : PanelMediaSource
    data class ContentUri(val uri: Uri) : PanelMediaSource
}

/**
 * 共享表情面板的数据源与动作端口：
 * - QQ LSPosed 侧通过受控 ContentProvider IPC 与 QQ 私有文件缓存实现；
 * - App 无障碍悬浮窗侧直读私有 Git 仓库与本地文件实现，免 IPC 与重复复制。
 */
interface EmoticonPanelBackend {
    val cacheStore: PanelCacheStore
    val memoryCacheNamespace: String

    fun loadSnapshot(): SharedPanelSnapshot
    fun loadItems(pack: SharedPanelPack): List<SharedPanelItem>
    fun acquireFile(item: SharedPanelItem): PanelFileLease
    fun preloadFirstFrame(item: SharedPanelItem): Boolean
    fun coverSource(pack: SharedPanelPack): PanelMediaSource?
    fun onItemSelected(item: SharedPanelItem, anchorView: View, dismissPanel: () -> Unit)
    fun onOpenSettings(dismissPanel: () -> Unit)
    fun log(message: String, error: Throwable? = null)
}

/** 进程级 stale-while-revalidate 面板元数据缓存。 */
class PanelCacheStore {
    private val lock = Any()
    private val itemCache = ConcurrentHashMap<CacheKey, List<SharedPanelItem>>()
    private var snapshot: SharedPanelSnapshot? = null

    fun currentSnapshot(): SharedPanelSnapshot? = synchronized(lock) { snapshot }

    fun updateSnapshot(next: SharedPanelSnapshot): SharedPanelSnapshot? = synchronized(lock) {
        val previous = snapshot
        if (previous?.revision != next.revision) itemCache.clear()
        snapshot = next
        previous
    }

    fun cachedItems(revision: Long, pack: SharedPanelPack): List<SharedPanelItem>? =
        itemCache[key(revision, pack)]

    fun putItems(revision: Long, pack: SharedPanelPack, items: List<SharedPanelItem>) {
        itemCache[key(revision, pack)] = items
    }

    /** 发送成功后更新缓存；关闭常用排序时直接前移最近项，开启常用排序时由下次打开按新分数重算。 */
    fun recordSentInCache(item: SharedPanelItem) = synchronized(lock) {
        val current = snapshot ?: return@synchronized
        if (current.sortByFrequency) return@synchronized
        val recentIndex = current.packs.indexOfFirst {
            it.id == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID
        }
        if (recentIndex < 0) return@synchronized
        val recentPack = current.packs[recentIndex]
        val cachedRecent = itemCache.entries.firstOrNull { (key, _) ->
            key.revision == current.revision && key.packId == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID
        }?.value ?: return@synchronized
        val updatedItems = listOf(item) + cachedRecent.filterNot { recent ->
            recent.packId == item.packId && recent.id == item.id
        }
        val updatedPack = recentPack.copy(
            coverPackId = item.packId,
            coverItemId = item.id,
            coverAnimated = item.animated,
            itemCount = updatedItems.size,
        )
        val updatedPacks = current.packs.toMutableList().apply { this[recentIndex] = updatedPack }
        itemCache.keys
            .filter { it.packId == EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID }
            .forEach(itemCache::remove)
        itemCache[key(current.revision, updatedPack)] = updatedItems
        val addedIndex = updatedPacks.indexOfFirst {
            it.id == EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID
        }
        if (addedIndex >= 0) {
            val addedPack = updatedPacks[addedIndex]
            val cachedAdded = itemCache.entries.firstOrNull { (key, _) ->
                key.revision == current.revision &&
                    key.packId == EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID
            }?.value
            if (cachedAdded != null) {
                val filteredAdded = cachedAdded.filterNot { added ->
                    added.packId == item.packId && added.id == item.id
                }
                itemCache.keys
                    .filter { it.packId == EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID }
                    .forEach(itemCache::remove)
                if (filteredAdded.isEmpty()) {
                    updatedPacks.removeAt(addedIndex)
                } else {
                    val updatedAddedPack = addedPack.copy(
                        coverPackId = filteredAdded.first().packId,
                        coverItemId = filteredAdded.first().id,
                        coverAnimated = filteredAdded.first().animated,
                        itemCount = filteredAdded.size,
                    )
                    updatedPacks[addedIndex] = updatedAddedPack
                    itemCache[key(current.revision, updatedAddedPack)] = filteredAdded
                }
            }
        }
        snapshot = current.copy(packs = updatedPacks)
    }

    private fun key(revision: Long, pack: SharedPanelPack) = CacheKey(
        revision = revision,
        packId = pack.id,
        coverPackId = pack.coverPackId,
        coverItemId = pack.coverItemId,
        itemCount = pack.itemCount,
    )

    private data class CacheKey(
        val revision: Long,
        val packId: String,
        val coverPackId: String?,
        val coverItemId: String?,
        val itemCount: Int,
    )
}

/** 浏览顺序只重排展示，不改写根索引。 */
fun orderSharedPanelPacksForBrowsing(items: List<SharedPanelPack>): List<SharedPanelPack> {
    val byId = items.associateBy(SharedPanelPack::id)
    val virtual = listOfNotNull(
        byId[EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID],
        byId[EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID],
    )
    val real = items.filterNot { it.id in SHARED_VIRTUAL_PACK_IDS }
    return virtual + real.filterNot(SharedPanelPack::collapsed) + real.filter(SharedPanelPack::collapsed)
}

fun visibleSharedPanelPackPositions(
    items: List<SharedPanelPack>,
    collapsedExpanded: Boolean,
): List<Int> = items.indices.filter { position -> !items[position].collapsed || collapsedExpanded }

fun shouldAutoExpandSharedCollapsed(
    collapsedExpanded: Boolean,
    hasCollapsedPacks: Boolean,
    userScrollActive: Boolean,
    verticalDelta: Int,
    lastVisiblePosition: Int,
    lastContentPosition: Int,
): Boolean = !collapsedExpanded &&
    hasCollapsedPacks &&
    userScrollActive &&
    verticalDelta > 0 &&
    lastContentPosition >= 0 &&
    lastVisiblePosition >= lastContentPosition

private val SHARED_VIRTUAL_PACK_IDS = setOf(
    EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID,
    EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID,
)
