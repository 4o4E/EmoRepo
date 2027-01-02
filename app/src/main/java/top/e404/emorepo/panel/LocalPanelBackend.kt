package top.e404.emorepo.panel

import android.content.Context
import android.content.Intent
import android.view.View
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.MainActivityActions
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.ipc.EmoRepoIpcContract
import top.e404.emorepo.ipc.RepositoryRevisionTracker
import top.e404.emorepo.ipc.VirtualPanelItem
import top.e404.emorepo.ipc.selectRecentlyAddedItems
import top.e404.emorepo.protocol.usage.FrecencyScorer
import top.e404.emorepo.protocol.usage.UsageKey
import top.e404.emorepo.repository.EmoticonPack
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.UsageHistoryRepository

/**
 * App 进程无障碍悬浮窗使用的本地面板后端：
 * 直接读取私有仓库与本地原图文件，不经过 ContentProvider IPC，不复制 128 MiB 缓存。
 */
class LocalPanelBackend(
    context: Context,
    private val onSelectItem: (item: SharedPanelItem, file: File, anchorView: View, dismissPanel: () -> Unit) -> Unit,
) : EmoticonPanelBackend {
    private val appContext = context.applicationContext
    private val repositoryRoot = File(appContext.filesDir, "repository")
    private val repository = EmoticonRepository(repositoryRoot)
    private val settingsStore = SettingsStore(appContext)
    private val revisionTracker = RepositoryRevisionTracker(appContext)

    override val cacheStore: PanelCacheStore = sharedCacheStore
    override val memoryCacheNamespace: String = "overlay-panel"

    override fun loadSnapshot(): SharedPanelSnapshot {
        check(File(repositoryRoot, ".git").isDirectory) { "EmoRepo 仓库尚未完成初始化" }
        val settings = settingsStore.load()
        val revision = revisionTracker.revision(repositoryRoot)
        val rawPacks = repository.listPacks()
        val scores = if (settings.effectiveSortByFrequency || settings.effectiveSortPacksByFrequency) {
            UsageHistoryRepository(repositoryRoot, settings.deviceId).computeScores()
        } else {
            emptyMap()
        }
        val packs = if (settings.effectiveSortPacksByFrequency) {
            FrecencyScorer.rankPacks(
                packs = rawPacks,
                nameOf = { it.name },
                collapsedOf = { it.collapsed },
                recordNamesOf = { pack -> pack.records.map { it.name } },
                scores = scores,
            )
        } else {
            rawPacks
        }
        val recentItems = resolveRecentItems(
            packs = rawPacks,
            deviceId = settings.deviceId,
            maximumRecords = settings.recentMaximumRecords,
            sortByFrequency = settings.effectiveSortByFrequency,
            precomputedScores = scores,
        )
        val recentlyAddedItems = selectRecentlyAddedItems(packs, recentItems) { item ->
            repository.imageFile(item.packId, item.record.name).isFile
        }
        val panelPacks = buildList {
            val recentCover = recentItems.firstOrNull()
            add(
                SharedPanelPack(
                    id = EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID,
                    displayName = EmoRepoIpcContract.VIRTUAL_RECENT_PACK_NAME,
                    coverItemId = recentCover?.record?.md5,
                    coverPackId = recentCover?.packId,
                    coverAnimated = recentCover?.let { item ->
                        isAnimated(repository.imageFile(item.packId, item.record.name), item.record.ext)
                    } ?: false,
                    itemCount = recentItems.size,
                    writable = false,
                    collapsed = false,
                ),
            )
            if (recentlyAddedItems.isNotEmpty()) {
                val addedCover = recentlyAddedItems.first()
                add(
                    SharedPanelPack(
                        id = EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID,
                        displayName = EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_NAME,
                        coverItemId = addedCover.record.md5,
                        coverPackId = addedCover.packId,
                        coverAnimated = isAnimated(
                            repository.imageFile(addedCover.packId, addedCover.record.name),
                            addedCover.record.ext,
                        ),
                        itemCount = recentlyAddedItems.size,
                        writable = false,
                        collapsed = false,
                    ),
                )
            }
            packs.forEach { pack ->
                val cover = pack.records.firstOrNull { it.icon } ?: pack.records.firstOrNull()
                add(
                    SharedPanelPack(
                        id = pack.name,
                        displayName = pack.name,
                        coverItemId = cover?.md5,
                        coverPackId = pack.name,
                        coverAnimated = cover?.let { record ->
                            isAnimated(repository.imageFile(pack.name, record.name), record.ext)
                        } ?: false,
                        itemCount = pack.records.size,
                        writable = true,
                        collapsed = pack.collapsed,
                    ),
                )
            }
        }
        return SharedPanelSnapshot(
            columns = settings.qqPanelColumns,
            revision = revision,
            packs = panelPacks,
            scrubWidthPercent = settings.qqPanelScrubWidthPercent,
            sortByFrequency = settings.effectiveSortByFrequency,
        )
    }

    override fun loadItems(pack: SharedPanelPack): List<SharedPanelItem> {
        val settings = settingsStore.load()
        val items = when (pack.id) {
            EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID ->
                resolveRecentItems(
                    packs = repository.listPacks(),
                    deviceId = settings.deviceId,
                    maximumRecords = settings.recentMaximumRecords,
                    sortByFrequency = settings.effectiveSortByFrequency,
                )
            EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID -> {
                val packs = repository.listPacks()
                selectRecentlyAddedItems(
                    packs,
                    resolveRecentItems(
                        packs = packs,
                        deviceId = settings.deviceId,
                        maximumRecords = settings.recentMaximumRecords,
                        sortByFrequency = settings.effectiveSortByFrequency,
                    ),
                ) { item -> repository.imageFile(item.packId, item.record.name).isFile }
            }
            else -> {
                val records = repository.getPack(pack.id).records
                val ordered = if (settings.effectiveSortByFrequency) {
                    val scores = UsageHistoryRepository(repositoryRoot, settings.deviceId).computeScores()
                    FrecencyScorer.rankPackRecords(pack.id, records, scores)
                } else {
                    records
                }
                ordered.map { record -> VirtualPanelItem(pack.id, record) }
            }
        }
        return items.map { item ->
            val file = repository.imageFile(item.packId, item.record.name)
            SharedPanelItem(
                id = item.record.md5,
                fileName = item.record.name,
                mimeType = mimeType(item.record.ext),
                animated = isAnimated(file, item.record.ext),
                packId = item.packId,
                label = item.record.label,
            )
        }
    }

    override fun acquireFile(item: SharedPanelItem): PanelFileLease {
        val file = resolveItemFile(item.packId, item.id, item.fileName)
        return PanelFileLease(file)
    }

    override fun preloadFirstFrame(item: SharedPanelItem): Boolean {
        val file = runCatching { resolveItemFile(item.packId, item.id, item.fileName) }.getOrNull()
            ?: return false
        return PanelFirstFrameCache.preloadFromFile(appContext.cacheDir, file, item.id)
    }

    override fun coverSource(pack: SharedPanelPack): PanelMediaSource? {
        val coverPackId = pack.coverPackId ?: return null
        val coverItemId = pack.coverItemId ?: return null
        val record = runCatching {
            repository.getPack(coverPackId).records.firstOrNull { it.md5 == coverItemId }
        }.getOrNull() ?: return null
        val file = repository.imageFile(coverPackId, record.name)
        return file.takeIf(File::isFile)?.let(PanelMediaSource::LocalFile)
    }

    override fun onItemSelected(item: SharedPanelItem, anchorView: View, dismissPanel: () -> Unit) {
        val file = runCatching { resolveItemFile(item.packId, item.id, item.fileName) }
            .onFailure { error -> log("解析无障碍待发送原图失败", error) }
            .getOrNull() ?: return
        onSelectItem(item, file, anchorView, dismissPanel)
    }

    override fun onOpenSettings(dismissPanel: () -> Unit) {
        dismissPanel()
        runCatching {
            val intent = Intent(Intent.ACTION_MAIN)
                .setClassName(BuildConfig.APPLICATION_ID, MainActivityActions.MAIN_ACTIVITY_CLASS)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            appContext.startActivity(intent)
        }.onFailure { error ->
            log("从无障碍悬浮窗打开 EmoRepo 主页失败", error)
        }
    }

    override fun log(message: String, error: Throwable?) {
        if (error == null) {
            DiagnosticLogger.info("overlay_panel", "event", message)
        } else {
            DiagnosticLogger.error("overlay_panel", "error", message, error = error)
        }
    }

    private fun resolveItemFile(packId: String, itemId: String, fileName: String): File {
        val direct = repository.imageFile(packId, fileName)
        if (direct.isFile) return direct
        val record = repository.getPack(packId).records.firstOrNull { it.md5 == itemId }
            ?: throw FileNotFoundException("表情不存在：$packId/$itemId")
        val resolved = repository.imageFile(packId, record.name)
        if (!resolved.isFile) throw FileNotFoundException("表情文件不存在：$packId/${record.name}")
        return resolved
    }

    private fun resolveRecentItems(
        packs: List<EmoticonPack>,
        deviceId: String,
        maximumRecords: Int,
        sortByFrequency: Boolean,
        precomputedScores: Map<UsageKey, top.e404.emorepo.protocol.usage.FrecencyScore>? = null,
    ): List<VirtualPanelItem> {
        if (sortByFrequency) {
            if (maximumRecords <= 0) return emptyList()
            val scores = precomputedScores ?: UsageHistoryRepository(repositoryRoot, deviceId).computeScores()
            val candidates = packs.flatMap { pack ->
                pack.records.mapNotNull { record ->
                    if (!repository.imageFile(pack.name, record.name).isFile) null
                    else VirtualPanelItem(pack.name, record)
                }
            }
            return FrecencyScorer.rankFrequentItems(
                items = candidates,
                keyOf = { item -> UsageKey(item.packId, item.record.name) },
                scores = scores,
                limit = maximumRecords,
            )
        }
        val byName = packs.associateBy { it.name }
        return RecentUsageRepository(repositoryRoot, deviceId, maximumRecords)
            .readMerged()
            .mapNotNull { usage ->
                val record = byName[usage.packageName]?.records?.firstOrNull { it.name == usage.name }
                    ?: return@mapNotNull null
                if (!repository.imageFile(usage.packageName, record.name).isFile) return@mapNotNull null
                VirtualPanelItem(usage.packageName, record)
            }
    }

    private fun mimeType(extension: String): String = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(extension.lowercase()) ?: "application/octet-stream"

    private fun isAnimated(file: File, extension: String): Boolean = when (extension.lowercase()) {
        "gif" -> true
        "webp" -> runCatching {
            RandomAccessFile(file, "r").use { input ->
                val bytes = ByteArray(minOf(input.length(), WEBP_ANIMATION_SCAN_BYTES.toLong()).toInt())
                input.readFully(bytes)
                bytes.toString(Charsets.ISO_8859_1).contains("ANIM")
            }
        }.getOrDefault(false)
        else -> false
    }

    companion object {
        val sharedCacheStore = PanelCacheStore()
        private const val WEBP_ANIMATION_SCAN_BYTES = 64 * 1024
    }
}
