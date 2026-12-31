package top.e404.emorepo.repository

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.withLock
import top.e404.emorepo.protocol.usage.FrecencyScore
import top.e404.emorepo.protocol.usage.UsageDeviceHistory
import top.e404.emorepo.protocol.usage.UsageEventRecord
import top.e404.emorepo.protocol.usage.UsageHistoryCodec
import top.e404.emorepo.protocol.usage.UsageKey

/**
 * 按设备隔离的使用明细与月度聚合统计仓库（__emorepo_usage/<device-id>.jsonl）：
 * - 每台设备只写自己的文件，写入时仅将本设备超 30 天明细按 UTC 自然月 Rollup 聚合；
 * - 读取时跨全部设备汇总计算双半衰期 Frecency 分数。
 */
class UsageHistoryRepository(
    rootDirectory: File,
    val deviceId: String,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    private val root = rootDirectory.canonicalFile
    private val layout = RepositoryProtocolLayout(root)
    private val usageDirectory: File get() = layout.usageDirectory
    private val lock = RepositoryLocks.forMutation(root)

    init {
        RecentUsageRepository.validateDeviceId(deviceId)
        root.mkdirs()
        require(root.isDirectory) { "repository root is not a directory" }
    }

    fun readCurrentDevice(): UsageDeviceHistory = readWithFallback(cacheKey(deviceId)) {
        layout.usageForDevice(deviceId)
    }

    fun readAllDevices(): List<UsageDeviceHistory> = readAllWithFallback(allCacheKey()) {
        layout.usageByDevice().values.toList()
    }

    fun computeScores(nowMillis: Long = currentTimeMillis()): Map<UsageKey, FrecencyScore> =
        layout.scores(readAllDevices(), nowMillis)

    fun recordUse(packageName: String, name: String, time: Long) = lock.withLock {
        val file = deviceFile(deviceId)
        val current = readDeviceFile(file)
        val appended = current.copy(
            events = current.events + UsageEventRecord(packageName, name, time),
        )
        val rolled = UsageHistoryCodec.rollup(appended, maxOf(currentTimeMillis(), time))
        writeDeviceFile(file, rolled)
    }

    internal fun applyPackEdit(
        packName: String,
        removed: Set<String>,
        destinations: Map<String, Pair<String, String>>,
    ) = lock.withLock {
        val file = deviceFile(deviceId)
        if (removed.isEmpty() || !file.exists()) return@withLock
        val current = readDeviceFile(file)
        val hasAffected = current.events.any { it.packageName == packName && it.name in removed } ||
            current.months.any { it.packageName == packName && it.name in removed }
        if (!hasAffected) return@withLock
        val updatedEvents = current.events.mapNotNull { record ->
            if (record.packageName != packName || record.name !in removed) record
            else destinations[record.name]?.let { (targetPack, targetName) ->
                record.copy(packageName = targetPack, name = targetName)
            }
        }
        val updatedMonths = current.months.mapNotNull { record ->
            if (record.packageName != packName || record.name !in removed) record
            else destinations[record.name]?.let { (targetPack, targetName) ->
                record.copy(packageName = targetPack, name = targetName)
            }
        }
        writeDeviceFile(file, UsageHistoryCodec.canonicalize(UsageDeviceHistory(updatedMonths, updatedEvents)))
    }

    fun renameDevice(newDeviceId: String): UsageHistoryRepository = lock.withLock {
        RecentUsageRepository.validateDeviceId(newDeviceId)
        if (newDeviceId == deviceId) return@withLock this
        val oldFile = deviceFile(deviceId)
        val newFile = deviceFile(newDeviceId)
        val hadOld = oldFile.exists()
        val hadNew = newFile.exists()
        if (hadOld || hadNew) {
            val merged = UsageHistoryCodec.mergeForDeviceRename(
                readDeviceFile(oldFile),
                readDeviceFile(newFile),
            )
            writeDeviceFile(newFile, UsageHistoryCodec.rollup(merged, currentTimeMillis()))
            if (hadOld && !oldFile.delete()) {
                throw IOException("cannot delete old usage device file: ${oldFile.name}")
            }
        }
        invalidateReadCaches()
        UsageHistoryRepository(root, newDeviceId, currentTimeMillis)
    }

    fun renamePackageAcrossDevices(oldPackageName: String, newPackageName: String) = lock.withLock {
        usageFiles().forEach { file ->
            val current = readDeviceFile(file)
            val updatedEvents = current.events.map { record ->
                if (record.packageName == oldPackageName) record.copy(packageName = newPackageName) else record
            }
            val updatedMonths = current.months.map { record ->
                if (record.packageName == oldPackageName) record.copy(packageName = newPackageName) else record
            }
            val updated = UsageHistoryCodec.canonicalize(UsageDeviceHistory(updatedMonths, updatedEvents))
            if (updated != current) writeDeviceFile(file, updated)
        }
        invalidateReadCaches()
    }

    fun removePackageAcrossDevices(packageName: String) = lock.withLock {
        usageFiles().forEach { file ->
            val current = readDeviceFile(file)
            val updatedEvents = current.events.filterNot { it.packageName == packageName }
            val updatedMonths = current.months.filterNot { it.packageName == packageName }
            val updated = UsageHistoryCodec.canonicalize(UsageDeviceHistory(updatedMonths, updatedEvents))
            if (updated != current) writeDeviceFile(file, updated)
        }
        invalidateReadCaches()
    }

    private fun usageFiles(): List<File> = usageDirectory.listFiles()
        .orEmpty()
        .filter { it.isFile && it.extension.equals("jsonl", ignoreCase = true) }
        .sortedBy { it.name }

    private fun readDeviceFile(file: File): UsageDeviceHistory {
        AtomicFileStore.recover(file)
        if (!file.exists()) return UsageDeviceHistory()
        return UsageHistoryCodec.decode(AtomicFileStore.readText(file))
    }

    private fun writeDeviceFile(file: File, history: UsageDeviceHistory) {
        usageDirectory.mkdirs()
        if (!usageDirectory.isDirectory) {
            throw IOException("cannot create usage directory")
        }
        val encoded = UsageHistoryCodec.encode(history)
        AtomicFileStore.writeText(file, encoded)
        val verified = UsageHistoryCodec.decode(AtomicFileStore.readText(file))
        deviceSnapshots[cacheKey(file.nameWithoutExtension)] = verified
        allSnapshots.remove(allCacheKey())
    }

    private fun readWithFallback(
        key: String,
        operation: () -> UsageDeviceHistory,
    ): UsageDeviceHistory = runCatching(operation)
        .onSuccess { deviceSnapshots[key] = it }
        .getOrElse { error -> deviceSnapshots[key] ?: throw error }

    private fun readAllWithFallback(
        key: String,
        operation: () -> List<UsageDeviceHistory>,
    ): List<UsageDeviceHistory> = runCatching(operation)
        .onSuccess { allSnapshots[key] = it }
        .getOrElse { error -> allSnapshots[key] ?: throw error }

    private fun invalidateReadCaches() {
        val prefix = "${root.path}\u0000"
        deviceSnapshots.keys.removeIf { key -> key.startsWith(prefix) }
        allSnapshots.keys.removeIf { key -> key.startsWith(prefix) }
    }

    private fun cacheKey(id: String): String = "${root.path}\u0000device\u0000$id"

    private fun allCacheKey(): String = "${root.path}\u0000all"

    private fun deviceFile(id: String): File = File(usageDirectory, "$id.jsonl")

    companion object {
        private val deviceSnapshots = ConcurrentHashMap<String, UsageDeviceHistory>()
        private val allSnapshots = ConcurrentHashMap<String, List<UsageDeviceHistory>>()
    }
}
