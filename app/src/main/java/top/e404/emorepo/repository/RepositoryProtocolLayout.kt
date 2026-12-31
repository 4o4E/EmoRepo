package top.e404.emorepo.repository

import java.io.File
import java.io.IOException
import top.e404.emorepo.protocol.ProtocolException
import top.e404.emorepo.protocol.ProtocolNames
import top.e404.emorepo.protocol.pack.RootIndexJsonlCodec
import top.e404.emorepo.protocol.recent.RecentCsvCodec
import top.e404.emorepo.protocol.recent.RecentUsageRecord
import top.e404.emorepo.protocol.usage.FrecencyScore
import top.e404.emorepo.protocol.usage.FrecencyScorer
import top.e404.emorepo.protocol.usage.UsageDeviceHistory
import top.e404.emorepo.protocol.usage.UsageEventRecord
import top.e404.emorepo.protocol.usage.UsageHistoryCodec
import top.e404.emorepo.protocol.usage.UsageKey
import top.e404.emorepo.protocol.version.ProtocolVersion
import top.e404.emorepo.protocol.version.VersionJsonCodec

/** 读取兼容 v1/v2。升级只在仓库写入锁内运行，最后写入 v3 标记。 */
internal class RepositoryProtocolLayout(private val root: File) {
    val versionFile = File(root, ProtocolNames.VERSION_FILE_NAME)
    private val previousVersionFile = File(root, ProtocolNames.LEGACY_VERSION_FILE_NAME)
    private val recent = File(root, ProtocolNames.RECENT_DIRECTORY_NAME)
    private val oldRecent = File(root, ProtocolNames.LEGACY_RECENT_DIRECTORY_NAME)
    private val usage = File(root, ProtocolNames.USAGE_DIRECTORY_NAME)
    private val legacyUsage = File(root, ProtocolNames.LEGACY_USAGE_DIRECTORY_NAME)

    private fun oldUsage(): File? {
        if (!legacyUsage.isDirectory || legacyUsage.canonicalFile != legacyUsage) return null

        // v2 离线发送可能先写统计、后写版本文件。已登记的同名表情包始终优先保留。
        val index = File(root, ProtocolNames.ROOT_INDEX_FILE_NAME)
        val indexedPacks = if (index.isFile || AtomicFileStore.hasRecoveryArtifacts(index)) {
            runCatching { RootIndexJsonlCodec.decode(AtomicFileStore.readSnapshotText(index)) }
                .getOrElse { return null }
        } else {
            null
        }
        if (indexedPacks?.any { it.name == legacyUsage.name } == true) return null
        val files = legacyUsage.listFiles() ?: return null
        // 旧统计目录里的文件由 App 直接创建。链接的归属不能由统计格式判定。
        if (files.any { it.canonicalFile != it }) return null
        if (hasLegacyVersionMarker()) return legacyUsage
        val names = files.map { deviceFileName(it, "jsonl") ?: return null }.distinct()
        val histories = runCatching {
            names.map {
                RecentUsageRepository.validateDeviceId(it.substringBeforeLast('.'))
                UsageHistoryCodec.decode(AtomicFileStore.readSnapshotText(File(legacyUsage, it)))
            }
        }.getOrElse { return null }
        if (histories.any { !it.isEmpty }) return legacyUsage
        // 空的包索引也能被统计解析器读成空历史。缺少 v2 标记时保留这个歧义路径。
        return legacyUsage.takeIf {
            indexedPacks != null && ProtocolNames.ROOT_INDEX_FILE_NAME !in names &&
                readVersion(versionFile) == VersionJsonCodec.CURRENT_PROTOCOL_VERSION
        }
    }

    val recentDirectory: File get() = if (versionFile.isFile || recent.isDirectory) recent else oldRecent
    val usageDirectory: File get() = if (versionFile.isFile || usage.isDirectory) usage else oldUsage() ?: usage
    val recentDirectories: List<File> get() = listOf(oldRecent, recent)
    val usageDirectories: List<File> get() = listOfNotNull(oldUsage(), usage)

    fun isLegacyUsagePath(name: String): Boolean = name == legacyUsage.name && oldUsage() != null

    fun isPackDirectory(file: File): Boolean = file.isDirectory &&
        !ProtocolNames.isReservedRootName(file.name) && !isLegacyUsagePath(file.name)

    fun version(): Int = maxOf(
        readVersion(versionFile) ?: VersionJsonCodec.IMPLICIT_LEGACY_VERSION,
        if (hasLegacyVersionMarker()) VersionJsonCodec.LEGACY_USAGE_VERSION else VersionJsonCodec.IMPLICIT_LEGACY_VERSION,
    )

    /** 只识别试用版实际写入的固定字节，保留 v1 仓库中用户的同名文件。 */
    private fun hasLegacyVersionMarker(): Boolean {
        if (!previousVersionFile.isFile && !AtomicFileStore.hasRecoveryArtifacts(previousVersionFile)) return false
        return AtomicFileStore.readSnapshotText(previousVersionFile) ==
            VersionJsonCodec.encode(ProtocolVersion(VersionJsonCodec.LEGACY_USAGE_VERSION))
    }

    private fun readVersion(file: File): Int? {
        if (!file.isFile && !AtomicFileStore.hasRecoveryArtifacts(file)) return null
        return VersionJsonCodec.decode(AtomicFileStore.readSnapshotText(file)).version
    }

    fun recentByDevice(): Map<String, List<RecentUsageRecord>> =
        readDeviceFiles(recentDirectories, "csv", RecentCsvCodec::decode) { left, right ->
            RecentCsvCodec.merge(left + right)
        }

    fun recentForDevice(id: String): List<RecentUsageRecord> = RecentCsvCodec.merge(
        snapshots(recentDirectories, "$id.csv").flatMap(RecentCsvCodec::decode),
    )

    fun usageByDevice(): Map<String, UsageDeviceHistory> =
        readDeviceFiles(usageDirectories, "jsonl", UsageHistoryCodec::decode, UsageHistoryCodec::mergeConflict)

    fun usageForDevice(id: String): UsageDeviceHistory = snapshots(usageDirectories, "$id.jsonl")
        .map(UsageHistoryCodec::decode)
        .fold(UsageDeviceHistory(), UsageHistoryCodec::mergeConflict)

    private fun snapshots(directories: List<File>, name: String): List<String> = directories
        .map { File(it, name) }
        .filter { it.isFile || AtomicFileStore.hasRecoveryArtifacts(it) }
        .map(AtomicFileStore::readSnapshotText)

    /** 升级前使用同一条补计规则展示旧记录，读取不修改仓库。 */
    fun scores(histories: Collection<UsageDeviceHistory>, nowMillis: Long): Map<UsageKey, FrecencyScore> {
        val scores = FrecencyScorer.scoreAll(histories, nowMillis)
        if (readVersion(versionFile) == VersionJsonCodec.CURRENT_PROTOCOL_VERSION && !oldRecent.exists()) return scores
        return scores + missingEvents(recentByDevice(), histories).mapValues { (_, entry) ->
            FrecencyScore(FrecencyScorer.decayWeight(nowMillis, entry.second.time), entry.second.time)
        }
    }

    fun needsUpgrade(): Boolean = readVersion(versionFile) != VersionJsonCodec.CURRENT_PROTOCOL_VERSION ||
        hasLegacyVersionMarker() || oldRecent.exists() || oldUsage() != null

    fun upgrade(packs: List<EmoticonPack>) {
        val previousUsage = oldUsage()
        val current = readVersion(versionFile)
        val legacyMarker = hasLegacyVersionMarker()
        VersionJsonCodec.requireSupported(current ?: VersionJsonCodec.IMPLICIT_LEGACY_VERSION)
        if (!needsUpgrade()) return
        if (versionFile.exists() && !versionFile.isFile) {
            throw ProtocolException("协议升级路径被表情包占用：${versionFile.name}")
        }
        val oldDirectories = listOfNotNull(oldRecent, previousUsage)
        for (directory in oldDirectories + recent + usage) {
            if (directory.exists() && !directory.isDirectory) {
                throw ProtocolException("使用记录路径不是目录：${directory.name}")
            }
        }
        val typedDirectories = listOfNotNull(
            oldRecent to "csv", recent to "csv", previousUsage?.let { it to "jsonl" }, usage to "jsonl",
        )
        for ((directory, extension) in typedDirectories) {
            val unrecognized = directory.listFiles().orEmpty().firstOrNull { deviceFileName(it, extension) == null }
            if (unrecognized != null) throw ProtocolException("使用记录目录含非协议文件：${directory.name}/${unrecognized.name}")
        }
        val recentRecords = recentByDevice()
        val histories = usageByDevice().toMutableMap()
        if (current != VersionJsonCodec.CURRENT_PROTOCOL_VERSION || oldRecent.exists()) {
            val valid = buildSet {
                for (pack in packs) {
                    val directory = File(root, pack.name)
                    for (record in pack.records) {
                        if (File(directory, record.name).isFile) add(UsageKey(pack.name, record.name))
                    }
                }
            }
            val seedsByDevice = missingEvents(recentRecords, histories.values)
                .filterKeys { it in valid }.values.groupBy({ it.first }, { it.second })
            for ((device, events) in seedsByDevice) {
                val history = histories[device] ?: UsageDeviceHistory()
                histories[device] = history.copy(events = history.events + events)
            }
        }
        for ((device, records) in recentRecords) {
            writeChanged(File(recent, "$device.csv"), RecentCsvCodec.encode(records))
        }
        for ((device, history) in histories) {
            writeChanged(File(usage, "$device.jsonl"), UsageHistoryCodec.encode(history))
        }
        // 已验证的旧文件在新文件安全落盘后移除。中断后再次运行仍按同一设备键合并。
        for (directory in oldDirectories) {
            if (directory.exists() && !directory.deleteRecursively()) throw IOException("无法清理旧目录：${directory.name}")
        }
        if (legacyMarker) {
            AtomicFileStore.recover(previousVersionFile)
            if (!previousVersionFile.delete()) throw IOException("无法清理旧版本标记")
        }
        writeChanged(versionFile, VersionJsonCodec.encode(ProtocolVersion(VersionJsonCodec.CURRENT_PROTOCOL_VERSION)))
    }

    private fun writeChanged(file: File, text: String) {
        if (!file.isFile || AtomicFileStore.hasRecoveryArtifacts(file) || file.readText() != text) {
            AtomicFileStore.writeText(file, text)
        }
    }

    private fun <T : Any> readDeviceFiles(
        directories: List<File>,
        extension: String,
        decode: (String) -> T,
        merge: (T, T) -> T,
    ): Map<String, T> {
        val byDevice = sortedMapOf<String, T>()
        for (directory in directories) {
            val names = directory.listFiles().orEmpty().mapNotNull { deviceFileName(it, extension) }.toSortedSet()
            for (name in names) {
                val id = name.substringBeforeLast('.')
                val file = File(directory, name)
                RecentUsageRepository.validateDeviceId(id)
                val value = decode(AtomicFileStore.readSnapshotText(file))
                byDevice.merge(id, value, merge)
            }
        }
        return byDevice
    }

    private fun deviceFileName(file: File, extension: String): String? {
        if (!file.isFile) return null
        val name = file.name
        if (name.endsWith(".$extension", ignoreCase = true)) return name
        val recovered = name.removePrefix(".").removeSuffix(".emorepo-backup").removeSuffix(".emorepo-new")
        return recovered.takeIf { name.startsWith('.') && it.endsWith(".$extension", ignoreCase = true) }
    }

    private fun missingEvents(
        recentRecords: Map<String, List<RecentUsageRecord>>,
        histories: Collection<UsageDeviceHistory>,
    ): Map<UsageKey, Pair<String, UsageEventRecord>> {
        val recorded = buildSet {
            for (history in histories) {
                history.events.forEach { add(UsageKey(it.packageName, it.name)) }
                history.months.forEach { add(UsageKey(it.packageName, it.name)) }
            }
        }
        val latest = mutableMapOf<UsageKey, Pair<String, UsageEventRecord>>()
        for ((device, records) in recentRecords.toSortedMap()) {
            for (record in records) {
                val key = UsageKey(record.packageName, record.name)
                if (record.time > 0 && key !in recorded && record.time > (latest[key]?.second?.time ?: 0)) {
                    latest[key] = device to UsageEventRecord(record.packageName, record.name, record.time)
                }
            }
        }
        return latest
    }
}
