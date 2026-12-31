package top.e404.emorepo.repository

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.withLock
import top.e404.emorepo.protocol.ProtocolException
import top.e404.emorepo.protocol.ProtocolNames
import top.e404.emorepo.protocol.index.EmoticonRecord
import top.e404.emorepo.protocol.index.IndexJsonlCodec
import top.e404.emorepo.protocol.pack.PackIndexRecord
import top.e404.emorepo.protocol.pack.RootIndexJsonlCodec
import top.e404.emorepo.protocol.version.VersionJsonCodec

class EmoticonRepository(
    rootDirectory: File,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
) {
    private val root = rootDirectory.canonicalFile
    private val layout = RepositoryProtocolLayout(root)
    private val lock = RepositoryLocks.forMutation(root)
    @Volatile
    private var recoveryCompleted = false

    init {
        root.mkdirs()
        require(root.isDirectory) { "repository root is not a directory" }
    }

    fun listPacks(): List<EmoticonPack> = readPacksWithFallback()

    fun getPack(name: String): EmoticonPack {
        val versionBefore = RepositoryLocks.mutationVersion(root)
        if (versionBefore and 1L == 0L && hasPendingRecovery()) {
            return recoverAndReadPacks().first { it.name == name }
        }
        if (versionBefore and 1L == 1L) {
            cachedPacks()?.firstOrNull { it.name == name }?.let { return it }
        }
        val direct = runCatching { readPackDirect(name) }
        val versionAfter = RepositoryLocks.mutationVersion(root)
        if (versionBefore != versionAfter || versionAfter and 1L == 1L) {
            cachedPacks()?.firstOrNull { it.name == name }?.let { return it }
        }
        return direct.onSuccess(::rememberPack).getOrElse { error ->
            packSnapshots[root.path]
                ?.takeIf(PackReadState::degraded)
                ?.packs
                ?.firstOrNull { it.name == name }
                ?: throw error
        }
    }

    internal fun validateLivePacks(): List<EmoticonPack> = readPacksDirect()

    fun readProtocolVersion(): Int = layout.version()

    fun upgradeProtocolIfNeeded(): Boolean = withContentLock { upgradeProtocolIfNeededInLock() }

    /** 持有仓库写入锁时迁移，避免重复启动写入事务。 */
    internal fun upgradeProtocolIfNeededInLock(): Boolean {
        VersionJsonCodec.requireSupported(readProtocolVersion())
        if (!layout.needsUpgrade()) return false
        layout.upgrade(readPacksDirect())
        return true
    }

    internal fun <T> withGitMutation(operation: () -> T): T = withContentLock(operation = operation)

    private fun readPacksDirect(): List<EmoticonPack> {
        ensureProtocolSupportedForRead()
        val directories = packDirectories()
        return readPackIndex(directories).map { record ->
            readPack(directories.first { it.name == record.name }, record.collapsed)
        }
    }

    private fun readPackDirect(name: String): EmoticonPack {
        ensureProtocolSupportedForRead()
        val directory = requirePackDirectory(name)
        val record = readPackIndex(packDirectories()).firstOrNull { it.name == name }
            ?: throw ProtocolException("root index.jsonl has no pack: $name")
        return readPack(directory, record.collapsed)
    }

    fun initializePackOrder(): List<EmoticonPack> = withContentLock {
        val directories = packDirectories()
        val index = rootIndexFile()
        if (!index.exists()) {
            writePackIndex(temporaryPackIndex(directories))
        }
        readPackIndex(directories).map { record ->
            readPack(directories.first { it.name == record.name }, record.collapsed)
        }
    }

    fun reorderPacks(names: List<String>): List<EmoticonPack> = withContentLock {
        val directories = packDirectories()
        val currentNames = directories.map { it.name }
        if (names.size != currentNames.size || names.toSet() != currentNames.toSet()) {
            throw ProtocolException("pack reorder list must contain every pack exactly once")
        }
        val byName = readPackIndex(directories).associateBy { it.name }
        val normalized = names.map(byName::getValue)
        writePackIndex(normalized)
        normalized.map { record ->
            readPack(directories.first { it.name == record.name }, record.collapsed)
        }
    }

    fun updatePackArrangement(records: List<PackIndexRecord>): List<EmoticonPack> = withContentLock {
        val directories = packDirectories()
        val currentNames = directories.map { it.name }
        if (records.size != currentNames.size || records.map { it.name }.toSet() != currentNames.toSet()) {
            throw ProtocolException("pack arrangement must contain every pack exactly once")
        }
        writePackIndex(records)
        records.map { record ->
            readPack(directories.first { it.name == record.name }, record.collapsed)
        }
    }

    fun imageFile(packName: String, recordName: String): File {
        val directory = requirePackDirectory(packName)
        ProtocolNames.requireSafeSegment(recordName, "emoticon name")
        val file = File(directory, recordName).canonicalFile
        if (file.parentFile != directory) {
            throw ProtocolException("emoticon path escapes pack")
        }
        return file
    }

    fun createPack(name: String): EmoticonPack = withContentLock {
        val directories = packDirectories()
        val currentIndex = readPackIndex(directories)
        val rootIndex = rootIndexFile()
        val previousRootContent = rootIndex.takeIf { it.exists() }?.let(AtomicFileStore::readText)
        val directory = resolvePackDirectory(name)
        if (directory.exists()) {
            throw ProtocolException("emoticon pack already exists: $name")
        }
        if (!directory.mkdir()) {
            throw IOException("cannot create emoticon pack: $name")
        }
        try {
            writeRecords(directory, emptyList())
            writePackIndex(currentIndex + PackIndexRecord(name))
            EmoticonPack(name, emptyList(), collapsed = false)
        } catch (error: Exception) {
            directory.deleteRecursively()
            if (previousRootContent == null) {
                rootIndex.delete()
            } else {
                runCatching { AtomicFileStore.writeText(rootIndex, previousRootContent) }
            }
            throw error
        }
    }

    fun renamePack(oldName: String, newName: String): EmoticonPack = withContentLock {
        val source = requirePackDirectory(oldName)
        val target = resolvePackDirectory(newName)
        if (source == target) return@withContentLock getPack(oldName)
        if (target.exists()) throw ProtocolException("emoticon pack already exists: $newName")
        val directories = packDirectories()
        val currentIndex = readPackIndex(directories)
        val sourceRecord = currentIndex.firstOrNull { it.name == oldName }
            ?: throw ProtocolException("root index.jsonl has no pack: $oldName")
        val transaction = beginPackTransaction(PackTransactionOperation.RENAME, oldName, newName)
        try {
            if (!source.renameTo(target)) throw IOException("cannot rename emoticon pack: $oldName")
            writePackIndex(currentIndex.map { record ->
                if (record.name == oldName) record.copy(name = newName) else record
            })
            RecentUsageRepository(root, "transaction", Int.MAX_VALUE)
                .renamePackageAcrossDevices(oldName, newName)
            UsageHistoryRepository(root, "transaction", currentTimeMillis)
                .renamePackageAcrossDevices(oldName, newName)
            readPackIndex(packDirectories())
            completePackTransaction(transaction)
            readPack(target, sourceRecord.collapsed)
        } catch (error: Exception) {
            recoverPackTransaction()
            throw error
        }
    }

    fun deletePack(name: String): EmoticonPack = withContentLock {
        val source = requirePackDirectory(name)
        val directories = packDirectories()
        val currentIndex = readPackIndex(directories)
        val sourceRecord = currentIndex.firstOrNull { it.name == name }
            ?: throw ProtocolException("root index.jsonl has no pack: $name")
        val deleted = readPack(source, sourceRecord.collapsed)
        val transaction = beginPackTransaction(PackTransactionOperation.DELETE, name, null)
        val stagedPack = File(transaction, TRANSACTION_PACK_DIRECTORY)
        try {
            if (!source.renameTo(stagedPack)) throw IOException("cannot stage deleted emoticon pack: $name")
            writePackIndex(currentIndex.filterNot { it.name == name })
            RecentUsageRepository(root, "transaction", Int.MAX_VALUE).removePackageAcrossDevices(name)
            UsageHistoryRepository(root, "transaction", currentTimeMillis).removePackageAcrossDevices(name)
            readPackIndex(packDirectories())
            completePackTransaction(transaction)
            deleted
        } catch (error: Exception) {
            recoverPackTransaction()
            throw error
        }
    }

    fun applyPackEdit(
        packName: String,
        originalMd5Order: List<String>,
        finalMd5Order: List<String>,
        moves: Map<String, List<String>>,
        recentDeviceId: String,
        recentMaximumRecords: Int,
    ): EmoticonPack = withContentLock {
        val directory = requirePackDirectory(packName)
        val records = readRecords(directory)
        if (records.map { it.md5 } != originalMd5Order) {
            throw ProtocolException("emoticon pack changed while editing")
        }
        val byMd5 = records.associateBy { it.md5 }
        val retained = finalMd5Order.toHashSet()
        if (retained.size != finalMd5Order.size || !byMd5.keys.containsAll(retained)) {
            throw ProtocolException("final edit order must be a unique subset of original emoticons")
        }
        val assigned = HashSet(retained)
        moves.forEach { (target, ids) ->
            if (target == packName || ids.any { it !in byMd5 || !assigned.add(it) }) {
                throw ProtocolException("invalid move in pack edit: $target")
            }
        }
        val finalRecords = finalMd5Order.map(byMd5::getValue)
        val removed = records.filterNot { it.md5 in retained }
        val transaction = beginPackTransaction(PackTransactionOperation.EDIT, packName, null, moves.keys)
        val deletedDirectory = File(transaction, TRANSACTION_DELETED_DIRECTORY).apply {
            if (!mkdirs() && !isDirectory) throw IOException("cannot create edit transaction directory")
        }
        try {
            removed.forEach { record ->
                val source = File(directory, record.name)
                if (source.exists() && !source.renameTo(File(deletedDirectory, record.name))) {
                    throw IOException("cannot stage deleted emoticon: ${record.name}")
                }
            }
            val destinations = mutableMapOf<String, Pair<String, String>>()
            for ((target, ids) in moves) {
                val targetDir = requirePackDirectory(target)
                val existing = readRecords(targetDir)
                val existingById = existing.associateBy { it.md5 }
                val additions = mutableListOf<EmoticonRecord>()
                val undo = File(File(transaction, TRANSACTION_TARGETS), target)
                for (id in ids) {
                    val source = byMd5.getValue(id)
                    val duplicate = existingById[id]
                    val record = duplicate ?: source.copy(icon = false)
                    val staged = File(deletedDirectory, source.name)
                    val destination = File(targetDir, record.name)
                    if (!staged.isFile) throw IOException("来源图片不存在：${source.name}")
                    if (duplicate != null || destination.exists()) {
                        if (!destination.isFile || !sameImageBytes(staged, destination)) {
                            throw ProtocolException("目标图片缺失或内容不一致：$target/${record.name}")
                        }
                    } else {
                        // 先留下撤销标记，再原子改名；中断恢复不需要复制原图。
                        if (!File(undo, record.name).createNewFile() || !staged.renameTo(destination)) {
                            throw IOException("无法移动图片：$target/${record.name}")
                        }
                    }
                    if (duplicate == null) additions.add(record)
                    destinations[source.name] = target to record.name
                }
                if (additions.isNotEmpty()) writeAndVerify(targetDir, additions + existing)
            }
            writeRecords(directory, finalRecords)
            RecentUsageRepository(root, recentDeviceId, recentMaximumRecords)
                .applyPackEdit(packName, removed.mapTo(HashSet()) { it.name }, destinations)
            UsageHistoryRepository(root, recentDeviceId, currentTimeMillis)
                .applyPackEdit(packName, removed.mapTo(HashSet()) { it.name }, destinations)
            val verified = readRecords(directory)
            if (verified.map { it.md5 } != finalMd5Order) throw ProtocolException("pack edit verification failed")
            val collapsed = readPackIndex(packDirectories()).first { it.name == packName }.collapsed
            completePackTransaction(transaction)
            EmoticonPack(packName, verified, collapsed)
        } catch (error: Exception) {
            recoverPackTransaction()
            throw error
        }
    }

    private fun sameImageBytes(first: File, second: File): Boolean {
        if (first.length() != second.length()) return false
        first.inputStream().use { left ->
            second.inputStream().use { right ->
                val a = ByteArray(DEFAULT_BUFFER_SIZE)
                val b = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = left.read(a)
                    if (count != right.read(b)) return false
                    if (count < 0) return true
                    for (i in 0 until count) if (a[i] != b[i]) return false
                }
            }
        }
    }

    fun import(packName: String, candidates: List<ImportCandidate>): ManagementBatchResult =
        withContentLock(requireReadablePacks = true) {
            val directory = validateImportTarget(packName)
            ManagementBatchResult(
                candidates.asReversed().map { candidate -> importOne(directory, candidate) }.asReversed(),
            )
        }

    /** 只对稳定工作树上的明确错误提前结束，写入时仍以锁内校验为准。 */
    internal fun checkImportTargetBeforeWrite(packName: String) {
        val before = RepositoryLocks.mutationVersion(root)
        if (before and 1L != 0L) return
        val error = runCatching { validateImportTarget(packName) }.exceptionOrNull()
        if ((error is PackDirectoryMismatchException || error is ImportPackUnavailableException) &&
            !hasPendingRecovery() && before == RepositoryLocks.mutationVersion(root)
        ) {
            throw error
        }
    }

    internal fun validateRootIndex() {
        readPackIndex(packDirectories())
    }

    private fun validateImportTarget(packName: String): File {
        val directory = resolvePackDirectory(packName)
        validateRootIndex()
        if (!directory.isDirectory) throw ImportPackUnavailableException(packName)
        return directory
    }

    fun delete(packName: String, md5Values: List<String>): ManagementBatchResult = withContentLock {
        val directory = requirePackDirectory(packName)
        ManagementBatchResult(md5Values.map { md5 -> deleteOne(directory, md5) })
    }

    fun move(
        sourcePackName: String,
        targetPackName: String,
        md5Values: List<String>,
    ): ManagementBatchResult = withContentLock {
        if (sourcePackName == targetPackName) {
            return@withContentLock ManagementBatchResult(
                md5Values.map { md5 ->
                    ManagementItemResult(md5, ManagementStatus.FAILED, message = "source and target pack are the same")
                },
            )
        }
        val sourceDirectory = requirePackDirectory(sourcePackName)
        val targetDirectory = requirePackDirectory(targetPackName)
        ManagementBatchResult(
            md5Values.asReversed().map { md5 -> moveOne(sourceDirectory, targetDirectory, md5) }.asReversed(),
        )
    }

    fun setIcon(packName: String, md5: String?): EmoticonPack = withContentLock {
        val directory = requirePackDirectory(packName)
        val records = readRecords(directory)
        if (md5 != null && records.none { it.md5 == md5 }) {
            throw ProtocolException("emoticon does not exist: $md5")
        }
        val updated = records.map { record -> record.copy(icon = md5 != null && record.md5 == md5) }
        writeAndVerify(directory, updated)
    }

    /** 更新单张表情可选名称 label（留空即清除），保留文件名与物理行序。 */
    fun updateLabel(packName: String, md5: String, rawLabel: String?): EmoticonPack = withContentLock {
        val normalized = ProtocolNames.normalizeOptionalLabel(rawLabel, "label")
        val directory = requirePackDirectory(packName)
        val records = readRecords(directory)
        if (records.none { it.md5 == md5 }) {
            throw ProtocolException("emoticon does not exist: $md5")
        }
        if (normalized != null) {
            ensureCurrentProtocolVersion()
        }
        val updated = records.map { record ->
            if (record.md5 == md5) record.copy(label = normalized) else record
        }
        writeAndVerify(directory, updated)
    }

    fun reorder(packName: String, md5Order: List<String>): EmoticonPack = withContentLock {
        val directory = requirePackDirectory(packName)
        val records = readRecords(directory)
        if (md5Order.size != records.size || md5Order.toSet() != records.map { it.md5 }.toSet()) {
            throw ProtocolException("reorder list must contain every emoticon exactly once")
        }
        val byMd5 = records.associateBy { it.md5 }
        val updated = md5Order.map(byMd5::getValue)
        writeAndVerify(directory, updated)
    }

    /** 构造阶段保持无锁，首次实际仓库操作再在调用线程中完成中断恢复。 */
    private inline fun <T> withContentLock(requireReadablePacks: Boolean = false, operation: () -> T): T = lock.withLock {
        val snapshot = runCatching(::readPacksDirect)
        snapshot.getOrNull()?.let(::rememberPacks)
        RepositoryLocks.beginMutation(root)
        try {
            if (!recoveryCompleted) {
                recoverPackTransaction()
                recoveryCompleted = true
            }
            prepareIndexesForMutation()
            // 导入成功后须能重新读取全仓。旧索引或中断的事务可由上面的恢复步骤修好。
            if (requireReadablePacks && snapshot.isFailure) rememberPacks(readPacksDirect())
            operation().also {
                rememberPacks(readPacksDirect())
            }
        } catch (error: Throwable) {
            markReadSnapshotDegraded()
            throw error
        } finally {
            RepositoryLocks.endMutation(root)
        }
    }

    private fun readPacksWithFallback(): List<EmoticonPack> {
        val versionBefore = RepositoryLocks.mutationVersion(root)
        if (versionBefore and 1L == 0L && hasPendingRecovery()) {
            return recoverAndReadPacks()
        }
        if (versionBefore and 1L == 1L) {
            cachedPacks()?.let { return it }
        }
        val direct = runCatching(::readPacksDirect)
        val versionAfter = RepositoryLocks.mutationVersion(root)
        if (versionBefore != versionAfter || versionAfter and 1L == 1L) {
            cachedPacks()?.let { return it }
        }
        return direct.onSuccess(::rememberPacks).getOrElse { error ->
            packSnapshots[root.path]?.takeIf(PackReadState::degraded)?.packs ?: throw error
        }
    }

    private fun recoverAndReadPacks(): List<EmoticonPack> = withContentLock { readPacksDirect() }

    private fun rememberPacks(packs: List<EmoticonPack>) {
        packSnapshots[root.path] = PackReadState(packs, degraded = false)
    }

    private fun rememberPack(pack: EmoticonPack) {
        packSnapshots.computeIfPresent(root.path) { _, current ->
            current.copy(
                packs = current.packs.map { existing -> if (existing.name == pack.name) pack else existing },
                degraded = false,
            )
        }
    }

    private fun cachedPacks(): List<EmoticonPack>? = packSnapshots[root.path]?.packs

    private fun markReadSnapshotDegraded() {
        packSnapshots.computeIfPresent(root.path) { _, current -> current.copy(degraded = true) }
    }

    private fun hasPendingRecovery(): Boolean {
        if (transactionDirectory().exists() || File(root, TRANSACTION_PREPARING_DIRECTORY).exists() ||
            completedTransactionDirectory().exists()
        ) {
            return true
        }
        if (AtomicFileStore.hasRecoveryArtifacts(versionFile())) return true
        if (AtomicFileStore.hasRecoveryArtifacts(rootIndexFile())) return true
        return packDirectories().any { directory ->
            AtomicFileStore.hasRecoveryArtifacts(File(directory, INDEX_FILE_NAME))
        }
    }

    private fun importOne(directory: File, candidate: ImportCandidate): ManagementItemResult = try {
        val image = ImageContentInspector.inspect(candidate.bytes)
        val records = readRecords(directory)
        val existing = records.firstOrNull { it.md5 == image.md5 }
        if (existing != null) {
            val existingFile = File(directory, existing.name)
            if (!existingFile.exists()) {
                AtomicFileStore.writeBytes(existingFile, image.bytes)
            } else if (!AtomicFileStore.readBytes(existingFile).contentEquals(image.bytes)) {
                throw ProtocolException("same md5 corresponds to different image bytes")
            }
            ManagementItemResult(candidate.sourceName, ManagementStatus.DUPLICATE, existing)
        } else {
            val record = EmoticonRecord(
                name = "${image.md5}.${image.extension}",
                md5 = image.md5,
                ext = image.extension,
                time = currentTimeMillis(),
            )
            val imageFile = File(directory, record.name)
            if (imageFile.exists() && !AtomicFileStore.readBytes(imageFile).contentEquals(image.bytes)) {
                throw ProtocolException("same image path contains different bytes: ${record.name}")
            }
            val createdImage = !imageFile.exists()
            if (createdImage) AtomicFileStore.writeBytes(imageFile, image.bytes)
            try {
                writeAndVerify(directory, listOf(record) + records)
            } catch (error: Exception) {
                if (createdImage) imageFile.delete()
                throw error
            }
            ManagementItemResult(candidate.sourceName, ManagementStatus.SUCCESS, record)
        }
    } catch (error: Exception) {
        ManagementItemResult(
            candidate.sourceName, ManagementStatus.FAILED, message = error.message, importError = error,
        )
    }

    private fun deleteOne(directory: File, md5: String): ManagementItemResult = try {
        val records = readRecords(directory)
        val record = records.firstOrNull { it.md5 == md5 }
            ?: return ManagementItemResult(md5, ManagementStatus.FAILED, message = "emoticon does not exist")
        val updated = records.filterNot { it.md5 == md5 }
        writeAndVerify(directory, updated)
        val imageFile = File(directory, record.name)
        if (imageFile.exists() && !imageFile.delete()) {
            writeAndVerify(directory, records)
            throw IOException("cannot delete image: ${record.name}")
        }
        ManagementItemResult(md5, ManagementStatus.SUCCESS, record)
    } catch (error: Exception) {
        ManagementItemResult(md5, ManagementStatus.FAILED, message = error.message)
    }

    private fun moveOne(sourceDirectory: File, targetDirectory: File, md5: String): ManagementItemResult = try {
        val sourceRecords = readRecords(sourceDirectory)
        val sourceRecord = sourceRecords.firstOrNull { it.md5 == md5 }
            ?: return ManagementItemResult(md5, ManagementStatus.FAILED, message = "emoticon does not exist")
        val targetRecords = readRecords(targetDirectory)
        val targetExisting = targetRecords.firstOrNull { it.md5 == md5 }
        val sourceFile = File(sourceDirectory, sourceRecord.name)
        if (!sourceFile.isFile) {
            throw IOException("source image does not exist: ${sourceRecord.name}")
        }

        if (targetExisting != null) {
            val targetFile = File(targetDirectory, targetExisting.name)
            if (!targetFile.isFile || !AtomicFileStore.readBytes(targetFile).contentEquals(AtomicFileStore.readBytes(sourceFile))) {
                throw ProtocolException("same md5 corresponds to different image bytes")
            }
            writeAndVerify(sourceDirectory, sourceRecords.filterNot { it.md5 == md5 })
            if (!sourceFile.delete()) {
                writeAndVerify(sourceDirectory, sourceRecords)
                throw IOException("cannot delete deduplicated source image")
            }
            ManagementItemResult(md5, ManagementStatus.SUCCESS, targetExisting, deduplicated = true)
        } else {
            val targetRecord = sourceRecord.copy(icon = false)
            val targetFile = File(targetDirectory, targetRecord.name)
            val sourceBytes = AtomicFileStore.readBytes(sourceFile)
            if (targetFile.exists() && !AtomicFileStore.readBytes(targetFile).contentEquals(sourceBytes)) {
                throw ProtocolException("target image path contains different bytes")
            }
            val createdTargetFile = !targetFile.exists()
            if (createdTargetFile) AtomicFileStore.writeBytes(targetFile, sourceBytes)
            try {
                writeAndVerify(targetDirectory, listOf(targetRecord) + targetRecords)
                writeAndVerify(sourceDirectory, sourceRecords.filterNot { it.md5 == md5 })
                if (!sourceFile.delete()) {
                    throw IOException("cannot delete moved source image")
                }
            } catch (error: Exception) {
                runCatching { writeAndVerify(sourceDirectory, sourceRecords) }
                runCatching { writeAndVerify(targetDirectory, targetRecords) }
                if (createdTargetFile) targetFile.delete()
                throw error
            }
            ManagementItemResult(md5, ManagementStatus.SUCCESS, targetRecord)
        }
    } catch (error: Exception) {
        ManagementItemResult(md5, ManagementStatus.FAILED, message = error.message)
    }

    private fun readPack(directory: File, collapsed: Boolean = false): EmoticonPack =
        EmoticonPack(directory.name, readRecords(directory), collapsed)

    private fun readRecords(directory: File): List<EmoticonRecord> {
        val index = File(directory, INDEX_FILE_NAME)
        val content = runCatching { AtomicFileStore.readSnapshotText(index) }.getOrElse {
            throw ProtocolException("emoticon pack has no $INDEX_FILE_NAME: ${directory.name}")
        }
        return IndexJsonlCodec.decode(content)
    }

    private fun writeRecords(directory: File, records: List<EmoticonRecord>) {
        AtomicFileStore.writeText(File(directory, INDEX_FILE_NAME), IndexJsonlCodec.encode(records))
    }

    private fun writeAndVerify(directory: File, records: List<EmoticonRecord>): EmoticonPack {
        val collapsed = readPackIndex(packDirectories()).firstOrNull { it.name == directory.name }?.collapsed
            ?: throw ProtocolException("root index.jsonl has no pack: ${directory.name}")
        writeRecords(directory, records)
        val verified = readRecords(directory)
        return EmoticonPack(directory.name, verified, collapsed)
    }

    private fun packDirectories(): List<File> = root.listFiles()
        .orEmpty()
        .filter { directory ->
            layout.isPackDirectory(directory)
        }
        .sortedBy { it.name }

    private fun readPackIndex(directories: List<File>): List<PackIndexRecord> {
        val index = rootIndexFile()
        val content = runCatching { AtomicFileStore.readSnapshotText(index) }.getOrNull()
            ?: return temporaryPackIndex(directories)
        val records = RootIndexJsonlCodec.decode(content)
        val directoryNames = directories.map { it.name }.toSet()
        val recordNames = records.map { it.name }.toSet()
        if (recordNames != directoryNames) {
            val missing = (directoryNames - recordNames).sorted()
            val extra = (recordNames - directoryNames).sorted()
            throw PackDirectoryMismatchException(missing, extra)
        }
        return records
    }

    /** 恢复和历史字段迁移只允许在写入锁内执行，普通读取不改动磁盘。 */
    private fun prepareIndexesForMutation() {
        val version = versionFile()
        AtomicFileStore.recover(version)
        VersionJsonCodec.requireSupported(readProtocolVersion())
        val directories = packDirectories()
        val rootIndex = rootIndexFile()
        AtomicFileStore.recover(rootIndex)
        if (rootIndex.isFile) LegacyOrderMigration.migrateRoot(rootIndex)
        directories.forEach { directory ->
            val index = File(directory, INDEX_FILE_NAME)
            AtomicFileStore.recover(index)
            if (index.isFile) LegacyOrderMigration.migratePack(index)
        }
    }

    private fun ensureProtocolSupportedForRead() {
        VersionJsonCodec.requireSupported(readProtocolVersion())
    }

    private fun ensureCurrentProtocolVersion() {
        if (layout.needsUpgrade()) upgradeProtocolIfNeededInLock()
    }

    private fun temporaryPackIndex(directories: List<File>): List<PackIndexRecord> =
        directories.sortedBy { it.name }.map { directory -> PackIndexRecord(directory.name) }

    private fun writePackIndex(records: List<PackIndexRecord>) {
        AtomicFileStore.writeText(rootIndexFile(), RootIndexJsonlCodec.encode(records))
        RootIndexJsonlCodec.decode(AtomicFileStore.readText(rootIndexFile()))
    }

    private fun beginPackTransaction(
        operation: PackTransactionOperation,
        sourceName: String,
        targetName: String?,
        editTargets: Set<String> = emptySet(),
    ): File {
        cleanCompletedPackTransaction()
        val transaction = transactionDirectory()
        if (transaction.exists()) recoverPackTransaction()
        val preparing = File(root, TRANSACTION_PREPARING_DIRECTORY)
        if (preparing.exists() && !preparing.deleteRecursively()) {
            throw IOException("cannot clean unfinished transaction preparation")
        }
        if (!preparing.mkdir()) throw IOException("cannot create pack transaction directory")
        val properties = Properties().apply {
            setProperty(TRANSACTION_OPERATION, operation.name)
            setProperty(TRANSACTION_SOURCE, sourceName)
            targetName?.let { setProperty(TRANSACTION_TARGET, it) }
            setProperty(TRANSACTION_ROOT_EXISTS, rootIndexFile().isFile.toString())
        }
        val rootIndex = rootIndexFile()
        if (rootIndex.isFile) rootIndex.copyTo(File(preparing, TRANSACTION_ROOT_INDEX), overwrite = true)
        val recent = layout.recentDirectory
        if (recent.isDirectory) {
            recent.copyRecursively(File(preparing, TRANSACTION_RECENT_DIRECTORY), overwrite = true)
        }
        val usage = layout.usageDirectory
        if (usage.isDirectory) {
            usage.copyRecursively(File(preparing, TRANSACTION_USAGE_DIRECTORY), overwrite = true)
        }
        if (operation == PackTransactionOperation.EDIT) {
            val packIndex = File(requirePackDirectory(sourceName), INDEX_FILE_NAME)
            packIndex.copyTo(File(preparing, TRANSACTION_PACK_INDEX), overwrite = true)
            for (target in editTargets) {
                val targetBackup = File(File(preparing, TRANSACTION_TARGETS), target)
                File(requirePackDirectory(target), INDEX_FILE_NAME).copyTo(File(targetBackup, INDEX_FILE_NAME))
            }
        }
        FileOutputStream(File(preparing, TRANSACTION_MANIFEST)).use { output ->
            properties.store(output, null)
            output.fd.sync()
        }
        if (!preparing.renameTo(transaction)) throw IOException("cannot publish pack transaction")
        return transaction
    }

    private fun completePackTransaction(transaction: File) {
        val completed = completedTransactionDirectory()
        if (completed.exists() && !completed.deleteRecursively()) {
            throw IOException("cannot clean previous completed pack transaction")
        }
        if (!transaction.renameTo(completed)) throw IOException("cannot commit pack transaction")
        // 提交点是上面的同目录原子改名；清理失败时下次启动重试，不能再回滚已提交操作。
        completed.deleteRecursively()
    }

    private fun recoverPackTransaction() {
        val preparing = File(root, TRANSACTION_PREPARING_DIRECTORY)
        if (preparing.exists() && !preparing.deleteRecursively()) {
            throw IOException("cannot clean unfinished transaction preparation")
        }
        cleanCompletedPackTransaction()
        val transaction = transactionDirectory()
        if (!transaction.exists()) return
        val manifest = File(transaction, TRANSACTION_MANIFEST)
        if (!manifest.isFile) throw IOException("pack transaction manifest is missing")
        val properties = Properties().apply {
            FileInputStream(manifest).use(::load)
        }
        val operation = PackTransactionOperation.valueOf(
            requireNotNull(properties.getProperty(TRANSACTION_OPERATION)) { "pack transaction operation is missing" },
        )
        val sourceName = requireNotNull(properties.getProperty(TRANSACTION_SOURCE)) {
            "pack transaction source is missing"
        }
        val source = resolvePackDirectory(sourceName)
        when (operation) {
            PackTransactionOperation.RENAME -> {
                val targetName = requireNotNull(properties.getProperty(TRANSACTION_TARGET)) {
                    "pack transaction target is missing"
                }
                val target = resolvePackDirectory(targetName)
                if (!source.exists() && target.exists() && !target.renameTo(source)) {
                    throw IOException("cannot roll back renamed emoticon pack")
                }
            }
            PackTransactionOperation.DELETE -> {
                val stagedPack = File(transaction, TRANSACTION_PACK_DIRECTORY)
                if (!source.exists() && stagedPack.exists() && !stagedPack.renameTo(source)) {
                    throw IOException("cannot roll back deleted emoticon pack")
                }
            }
            PackTransactionOperation.EDIT -> {
                for (backup in File(transaction, TRANSACTION_TARGETS).listFiles().orEmpty()) {
                    val target = requirePackDirectory(backup.name)
                    for (marker in backup.listFiles().orEmpty()) {
                        if (marker.name == INDEX_FILE_NAME) continue
                        val moved = File(target, marker.name)
                        if (moved.exists() && !moved.renameTo(File(source, marker.name))) {
                            throw IOException("cannot restore moved emoticon: ${marker.name}")
                        }
                    }
                    AtomicFileStore.writeBytes(File(target, INDEX_FILE_NAME), File(backup, INDEX_FILE_NAME).readBytes())
                }
                val deleted = File(transaction, TRANSACTION_DELETED_DIRECTORY)
                deleted.listFiles().orEmpty().forEach { staged ->
                    val target = File(source, staged.name)
                    if (!target.exists() && !staged.renameTo(target)) {
                        throw IOException("cannot restore edited emoticon: ${staged.name}")
                    }
                }
                val backupIndex = File(transaction, TRANSACTION_PACK_INDEX)
                if (backupIndex.isFile) AtomicFileStore.writeBytes(File(source, INDEX_FILE_NAME), backupIndex.readBytes())
            }
        }
        restoreRootIndex(transaction, properties)
        restoreRecentDirectory(transaction)
        restoreUsageDirectory(transaction)
        if (!transaction.deleteRecursively()) throw IOException("cannot clean recovered pack transaction")
    }

    private fun restoreRootIndex(transaction: File, properties: Properties) {
        val rootIndex = rootIndexFile()
        if (properties.getProperty(TRANSACTION_ROOT_EXISTS).toBoolean()) {
            val backup = File(transaction, TRANSACTION_ROOT_INDEX)
            if (!backup.isFile) throw IOException("pack transaction root index backup is missing")
            AtomicFileStore.writeBytes(rootIndex, backup.readBytes())
        } else if (rootIndex.exists() && !rootIndex.delete()) {
            throw IOException("cannot remove rolled back root index")
        }
    }

    private fun restoreRecentDirectory(transaction: File) {
        val recent = layout.recentDirectory
        val backup = File(transaction, TRANSACTION_RECENT_DIRECTORY)
        if (recent.exists() && !recent.deleteRecursively()) throw IOException("cannot restore recent usage directory")
        if (backup.isDirectory && !backup.copyRecursively(recent, overwrite = true)) {
            throw IOException("cannot copy recent usage backup")
        }
    }

    private fun restoreUsageDirectory(transaction: File) {
        val usage = layout.usageDirectory
        val backup = File(transaction, TRANSACTION_USAGE_DIRECTORY)
        if (usage.exists() && !usage.deleteRecursively()) throw IOException("cannot restore usage history directory")
        if (backup.isDirectory && !backup.copyRecursively(usage, overwrite = true)) {
            throw IOException("cannot copy usage history backup")
        }
    }

    private fun transactionDirectory(): File = File(root, TRANSACTION_DIRECTORY)

    private fun completedTransactionDirectory(): File = File(root, TRANSACTION_COMPLETED_DIRECTORY)

    private fun cleanCompletedPackTransaction() {
        val completed = completedTransactionDirectory()
        if (completed.exists() && !completed.deleteRecursively()) {
            throw IOException("cannot clean completed pack transaction")
        }
    }

    private fun requirePackIndexed(name: String) {
        if (readPackIndex(packDirectories()).none { it.name == name }) {
            throw ProtocolException("root index.jsonl has no pack: $name")
        }
    }

    private fun rootIndexFile(): File = File(root, INDEX_FILE_NAME)

    private fun versionFile(): File = layout.versionFile

    private fun resolvePackDirectory(name: String): File {
        ProtocolNames.requireSafeSegment(name, "pack name")
        if (ProtocolNames.isReservedRootName(name) || layout.isLegacyUsagePath(name)) {
            throw ProtocolException("reserved emoticon pack name: $name")
        }
        val directory = File(root, name).canonicalFile
        if (directory.parentFile != root) {
            throw ProtocolException("pack path escapes repository")
        }
        return directory
    }

    private fun requirePackDirectory(name: String): File {
        val directory = resolvePackDirectory(name)
        if (!directory.isDirectory) {
            throw ProtocolException("emoticon pack does not exist: $name")
        }
        return directory
    }

    private companion object {
        val packSnapshots = ConcurrentHashMap<String, PackReadState>()
        const val INDEX_FILE_NAME = "index.jsonl"
        const val TRANSACTION_DIRECTORY = ".emorepo-pack-transaction"
        const val TRANSACTION_PREPARING_DIRECTORY = ".emorepo-pack-transaction.preparing"
        const val TRANSACTION_COMPLETED_DIRECTORY = ".emorepo-pack-transaction.completed"
        const val TRANSACTION_MANIFEST = "manifest.properties"
        const val TRANSACTION_OPERATION = "operation"
        const val TRANSACTION_SOURCE = "source"
        const val TRANSACTION_TARGET = "target"
        const val TRANSACTION_ROOT_EXISTS = "rootExists"
        const val TRANSACTION_ROOT_INDEX = "root-index.backup"
        const val TRANSACTION_PACK_INDEX = "pack-index.backup"
        const val TRANSACTION_RECENT_DIRECTORY = "recent-backup"
        const val TRANSACTION_USAGE_DIRECTORY = "usage-backup"
        const val TRANSACTION_PACK_DIRECTORY = "pack"
        const val TRANSACTION_DELETED_DIRECTORY = "deleted"
        const val TRANSACTION_TARGETS = "edit-targets"
    }

    private data class PackReadState(
        val packs: List<EmoticonPack>,
        val degraded: Boolean,
    )

    private enum class PackTransactionOperation { RENAME, DELETE, EDIT }
}
