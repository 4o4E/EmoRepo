package top.e404.emorepo.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.diagnostics.DiagnosticLogLevel
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.TelemetryCategories
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.git.importCommitWarning
import top.e404.emorepo.protocol.usage.FrecencyScorer
import top.e404.emorepo.protocol.usage.UsageKey
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.EmoticonPack
import top.e404.emorepo.repository.ImportCandidate
import top.e404.emorepo.repository.ImportFeedback
import top.e404.emorepo.repository.ImportLimits
import top.e404.emorepo.repository.ManagementBatchResult
import top.e404.emorepo.repository.ManagementItemResult
import top.e404.emorepo.repository.ManagementStatus
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.UsageHistoryRepository
import top.e404.emorepo.protocol.version.VersionJsonCodec
import top.e404.emorepo.repository.importFailureReason
import top.e404.emorepo.repository.readImportBytes

class EmoRepoContentProvider : ContentProvider() {
    private lateinit var root: File
    private lateinit var repository: EmoticonRepository
    private lateinit var callerVerifier: CallerVerifier
    private lateinit var revisionTracker: RepositoryRevisionTracker

    override fun onCreate(): Boolean {
        val appContext = requireNotNull(context).applicationContext
        root = File(appContext.filesDir, "repository")
        repository = EmoticonRepository(root)
        callerVerifier = CallerVerifier(appContext)
        revisionTracker = RepositoryRevisionTracker(appContext)
        DiagnosticLogger.initialize(appContext)
        TelemetryReporter.initialize(appContext)
        DiagnosticLogger.info("provider", "created")
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        callerVerifier.enforceAllowedCaller()
        val match = URI_MATCHER.match(uri)
        DiagnosticLogger.debug("provider", "query", fields = mapOf("route" to match))
        if (match == MATCH_PANEL_CONFIGURATION) return queryPanelConfiguration()
        requireReadyRepository()
        return when (match) {
            MATCH_REVISION -> queryRevision()
            MATCH_PACKS -> queryPacks()
            MATCH_ITEMS -> queryItems(uri)
            else -> throw IllegalArgumentException("不支持的 EmoRepo 查询 URI：$uri")
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        callerVerifier.enforceAllowedCaller()
        requireReadyRepository()
        DiagnosticLogger.debug("provider", "open_image")
        require(mode == "r") { "EmoRepo Provider 只允许只读打开图片" }
        require(URI_MATCHER.match(uri) == MATCH_ITEM) { "不支持的 EmoRepo 图片 URI：$uri" }
        val packId = uri.pathSegments[1]
        val itemId = uri.pathSegments[2]
        val record = repository.getPack(packId).records.firstOrNull { it.md5 == itemId }
            ?: throw FileNotFoundException("表情不存在：$packId/$itemId")
        val file = repository.imageFile(packId, record.name)
        if (!file.isFile) throw FileNotFoundException("表情文件不存在：$packId/${record.name}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        callerVerifier.enforceAllowedCaller()
        if (method != EmoRepoIpcContract.METHOD_APPEND_DIAGNOSTIC_LOG) {
            DiagnosticLogger.info("provider", "call", fields = mapOf("method" to method))
        }
        when (method) {
            EmoRepoIpcContract.METHOD_GET_QQ_LOCATOR_CACHE -> return getQqLocatorCache(extras)
            EmoRepoIpcContract.METHOD_PUT_QQ_LOCATOR_CACHE -> return putQqLocatorCache(extras)
            EmoRepoIpcContract.METHOD_APPEND_DIAGNOSTIC_LOG -> return appendDiagnosticLog(extras)
        }
        requireReadyRepository()
        return when (method) {
            EmoRepoIpcContract.METHOD_RECORD_USE -> recordUse(extras)
            EmoRepoIpcContract.METHOD_IMPORT_ITEM -> importItem(extras)
            EmoRepoIpcContract.METHOD_IMPORT_ITEMS -> importItems(extras)
            else -> throw IllegalArgumentException("不支持的 EmoRepo Provider 调用：$method")
        }
    }

    private fun appendDiagnosticLog(extras: Bundle?): Bundle {
        if (!acceptExternalLog()) return Bundle.EMPTY
        val values = requireNotNull(extras) { "诊断日志缺少参数" }
        val level = runCatching {
            DiagnosticLogLevel.valueOf(values.getString(EmoRepoIpcContract.EXTRA_LOG_LEVEL).orEmpty())
        }.getOrElse { throw IllegalArgumentException("诊断日志级别无效") }
        val component = requireBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_COMPONENT),
            MAXIMUM_LOG_NAME_CHARS,
            "组件",
        )
        val event = requireBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_EVENT),
            MAXIMUM_LOG_NAME_CHARS,
            "事件",
        )
        val message = optionalBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_MESSAGE),
            DiagnosticLogger.MAXIMUM_MESSAGE_CHARS,
            "消息",
        )
        val exceptionType = optionalBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_EXCEPTION_TYPE),
            MAXIMUM_EXCEPTION_TYPE_CHARS,
            "异常类型",
        )
        val exceptionMessage = optionalBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_EXCEPTION_MESSAGE),
            DiagnosticLogger.MAXIMUM_MESSAGE_CHARS,
            "异常消息",
        )
        val stackTrace = optionalBoundedLogValue(
            values.getString(EmoRepoIpcContract.EXTRA_LOG_STACK_TRACE),
            DiagnosticLogger.MAXIMUM_STACK_CHARS,
            "异常堆栈",
        )
        DiagnosticLogger.external(level, component, event, message, exceptionType, exceptionMessage, stackTrace)
        if (level == DiagnosticLogLevel.ERROR || exceptionType != null || !stackTrace.isNullOrBlank()) {
            TelemetryReporter.record(
                category = TelemetryCategories.QQ_HOOK,
                outcome = TelemetryOutcomes.FAILURE,
                channel = "qq_hook_$component",
                targetPackage = QQ_PACKAGE_NAME,
                context = mapOf("component" to component, "event" to event),
                errorCode = "QQ_HOOK_${component.uppercase()}",
                errorType = exceptionType,
                errorMessage = exceptionMessage ?: message,
                errorStackTrace = stackTrace,
            )
        }
        return Bundle.EMPTY
    }

    private fun acceptExternalLog(): Boolean {
        val now = System.currentTimeMillis()
        val start = externalLogWindowStarted.get()
        if (now - start >= EXTERNAL_LOG_WINDOW_MILLIS && externalLogWindowStarted.compareAndSet(start, now)) {
            externalLogCount.set(0)
        }
        return externalLogCount.incrementAndGet() <= MAXIMUM_EXTERNAL_LOGS_PER_WINDOW
    }

    private fun requireBoundedLogValue(value: String?, maximum: Int, name: String): String {
        val required = requireNotNull(value) { "诊断日志缺少$name" }
        require(required.isNotBlank() && required.length <= maximum) { "诊断日志${name}长度无效" }
        return required
    }

    private fun optionalBoundedLogValue(value: String?, maximum: Int, name: String): String? {
        if (value == null) return null
        require(value.length <= maximum) { "诊断日志${name}过长" }
        return value
    }

    private fun getQqLocatorCache(extras: Bundle?): Bundle {
        val request = parseLocatorCacheRequest(extras, requireClassName = false)
        val preferences = requireNotNull(context).getSharedPreferences(
            QQ_LOCATOR_CACHE_PREFERENCES,
            0,
        )
        val prefix = "${request.locatorId}."
        val matches = preferences.getInt(prefix + CACHE_SCHEMA_VERSION, -1) == request.schemaVersion &&
            preferences.getLong(prefix + CACHE_HOST_VERSION, -1L) == request.hostVersionCode &&
            preferences.getLong(prefix + CACHE_APK_LAST_MODIFIED, -1L) == request.apkLastModified &&
            preferences.getLong(prefix + CACHE_APK_LENGTH, -1L) == request.apkLength
        return Bundle().apply {
            if (matches) {
                putString(
                    EmoRepoIpcContract.RESULT_LOCATOR_CLASS_NAME,
                    preferences.getString(prefix + CACHE_CLASS_NAME, null),
                )
            }
        }
    }

    private fun putQqLocatorCache(extras: Bundle?): Bundle {
        val request = parseLocatorCacheRequest(extras, requireClassName = true)
        val className = requireNotNull(request.className)
        val prefix = "${request.locatorId}."
        val saved = requireNotNull(context).getSharedPreferences(QQ_LOCATOR_CACHE_PREFERENCES, 0)
            .edit()
            .putInt(prefix + CACHE_SCHEMA_VERSION, request.schemaVersion)
            .putLong(prefix + CACHE_HOST_VERSION, request.hostVersionCode)
            .putLong(prefix + CACHE_APK_LAST_MODIFIED, request.apkLastModified)
            .putLong(prefix + CACHE_APK_LENGTH, request.apkLength)
            .putString(prefix + CACHE_CLASS_NAME, className)
            .commit()
        check(saved) { "QQ 定位缓存保存失败" }
        TelemetryReporter.record(
            category = TelemetryCategories.QQ_HOOK,
            outcome = TelemetryOutcomes.SUCCESS,
            channel = "qq_lsposed_locate",
            targetPackage = QQ_PACKAGE_NAME,
            context = mapOf(
                "locatorId" to request.locatorId,
                "schemaVersion" to request.schemaVersion,
                "hostVersionCode" to request.hostVersionCode,
            ),
        )
        return Bundle.EMPTY
    }

    private fun parseLocatorCacheRequest(
        extras: Bundle?,
        requireClassName: Boolean,
    ): LocatorCacheRequest {
        val values = requireNotNull(extras) { "QQ 定位缓存缺少参数" }
        val locatorId = requireNotNull(values.getString(EmoRepoIpcContract.EXTRA_LOCATOR_ID))
        require(locatorId in ALLOWED_QQ_LOCATOR_IDS) { "不支持的 QQ 定位目标：$locatorId" }
        val schemaVersion = values.getInt(EmoRepoIpcContract.EXTRA_LOCATOR_SCHEMA_VERSION, -1)
        val hostVersionCode = values.getLong(EmoRepoIpcContract.EXTRA_HOST_VERSION_CODE, -1L)
        val apkLastModified = values.getLong(EmoRepoIpcContract.EXTRA_HOST_APK_LAST_MODIFIED, -1L)
        val apkLength = values.getLong(EmoRepoIpcContract.EXTRA_HOST_APK_LENGTH, -1L)
        require(schemaVersion > 0) { "QQ 定位规则版本无效" }
        require(hostVersionCode >= 0L) { "QQ 版本号无效" }
        require(apkLastModified >= 0L && apkLength > 0L) { "QQ APK 指纹无效" }
        val className = values.getString(EmoRepoIpcContract.EXTRA_LOCATOR_CLASS_NAME)
        if (requireClassName) {
            require(!className.isNullOrBlank() && isValidLocatorValue(locatorId, className)) {
                "QQ 定位结果无效"
            }
        }
        return LocatorCacheRequest(
            locatorId = locatorId,
            schemaVersion = schemaVersion,
            hostVersionCode = hostVersionCode,
            apkLastModified = apkLastModified,
            apkLength = apkLength,
            className = className,
        )
    }

    private fun isValidLocatorValue(locatorId: String, value: String): Boolean = when (locatorId) {
        "abstract_qq_custom_menu_item" -> QQ_CLASS_NAME.matches(value)
        else -> value.length <= MAXIMUM_LOCATOR_VALUE_LENGTH &&
            value.startsWith('L') && value.contains(";->") && value.contains('(')
    }

    private fun recordUse(extras: Bundle?): Bundle {
        val values = requireNotNull(extras) { "record_use 缺少参数" }
        val packId = requireNotNull(values.getString(EmoRepoIpcContract.EXTRA_PACK_ID))
        val itemId = requireNotNull(values.getString(EmoRepoIpcContract.EXTRA_ITEM_ID))
        val usedAt = values.getLong(EmoRepoIpcContract.EXTRA_USED_AT, -1L)
        require(usedAt >= 0L) { "record_use 时间无效" }
        val record = repository.getPack(packId).records.firstOrNull { it.md5 == itemId }
            ?: throw IllegalArgumentException("表情不存在：$packId/$itemId")
        val appContext = requireNotNull(context).applicationContext
        val settings = SettingsStore(appContext).load()
        if (settings.recordUsageHistory && repository.readProtocolVersion() < VersionJsonCodec.CURRENT_PROTOCOL_VERSION) {
            repository.upgradeProtocolIfNeeded()
        }
        RecentUsageRepository(root, settings.deviceId, settings.recentMaximumRecords)
            .recordUse(packId, record.name, usedAt)
        if (settings.recordUsageHistory) {
            UsageHistoryRepository(root, settings.deviceId).recordUse(packId, record.name, usedAt)
        }
        DiagnosticLogger.debug("provider", "recent_usage_recorded")
        TelemetryReporter.record(
            category = TelemetryCategories.QQ_HOOK,
            outcome = TelemetryOutcomes.SUCCESS,
            channel = "qq_lsposed_send",
            targetPackage = QQ_PACKAGE_NAME,
        )
        GitSyncScheduler.requestRecentUsage(appContext, settings.recentSyncDelayMinutes)
        return Bundle.EMPTY
    }

    @Suppress("DEPRECATION")
    private fun importItem(extras: Bundle?): Bundle {
        val values = requireNotNull(extras) { "import_item 缺少参数" }
        val packId = requireNotNull(values.getString(EmoRepoIpcContract.EXTRA_PACK_ID))
        val sourceName = values.getString(EmoRepoIpcContract.EXTRA_SOURCE_NAME)
            ?.takeIf(String::isNotBlank) ?: "qq-image"
        val descriptor = requireNotNull(
            values.getParcelable(EmoRepoIpcContract.EXTRA_SOURCE_DESCRIPTOR) as? ParcelFileDescriptor,
        ) { "import_item 缺少原图文件描述符" }
        val result = runCatching {
            val image = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                repository.checkImportTargetBeforeWrite(packId)
                input.readImportBytes(ImportLimits.MAXIMUM_BATCH_BYTES)
            }
            repository.import(packId, listOf(ImportCandidate(sourceName, image.bytes))).items.single()
        }.getOrElse { error ->
            ManagementItemResult(sourceName, ManagementStatus.FAILED, message = error.message, importError = error)
        }
        val warning = handleImportResult(ManagementBatchResult(listOf(result)))
        return Bundle().apply {
            putString(EmoRepoIpcContract.RESULT_STATUS, result.status.name)
            putString(EmoRepoIpcContract.RESULT_MESSAGE, result.importError?.let(::importFailureReason))
            putString(EmoRepoIpcContract.RESULT_LOCAL_COMMIT_WARNING, warning)
            putString(EmoRepoIpcContract.RESULT_ITEM_ID, result.record?.md5)
            putString(EmoRepoIpcContract.RESULT_FILE_NAME, result.record?.name)
        }
    }

    @Suppress("DEPRECATION")
    private fun importItems(extras: Bundle?): Bundle {
        val values = requireNotNull(extras) { "import_items 缺少参数" }
        val packId = requireNotNull(values.getString(EmoRepoIpcContract.EXTRA_PACK_ID))
        val names = requireNotNull(
            values.getStringArrayList(EmoRepoIpcContract.EXTRA_SOURCE_NAMES),
        ) { "import_items 缺少文件名" }
        val descriptors = requireNotNull(
            values.getParcelableArrayList<ParcelFileDescriptor>(
                EmoRepoIpcContract.EXTRA_SOURCE_DESCRIPTORS,
            ),
        ) { "import_items 缺少原图文件描述符" }
        require(names.isNotEmpty() && names.size == descriptors.size) { "import_items 参数数量不一致" }
        require(names.size <= ImportLimits.MAXIMUM_ITEMS) {
            "单次最多导入 ${ImportLimits.MAXIMUM_ITEMS} 张图片"
        }
        var remainingBytes = ImportLimits.MAXIMUM_BATCH_BYTES
        val items = try {
            val preflightError = runCatching { repository.checkImportTargetBeforeWrite(packId) }.exceptionOrNull()
            names.indices.map { index ->
                val sourceName = names[index].takeIf(String::isNotBlank) ?: "qq-image-$index"
                runCatching {
                    if (preflightError != null) throw preflightError
                    val imported = ParcelFileDescriptor.AutoCloseInputStream(descriptors[index]).use { input ->
                        input.readImportBytes(remainingBytes)
                    }
                    remainingBytes -= imported.size
                    repository.import(packId, listOf(ImportCandidate(sourceName, imported.bytes))).items.single()
                }.getOrElse { error ->
                    ManagementItemResult(
                        source = sourceName,
                        status = ManagementStatus.FAILED,
                        message = error.message,
                        importError = error,
                    )
                }
            }
        } finally {
            descriptors.forEach { descriptor -> runCatching { descriptor.close() } }
        }
        val result = ManagementBatchResult(items)
        val feedback = ImportFeedback.from(result, handleImportResult(result))
        return Bundle().apply {
            putInt(EmoRepoIpcContract.RESULT_SUCCESS_COUNT, feedback.succeeded)
            putInt(EmoRepoIpcContract.RESULT_DUPLICATE_COUNT, feedback.duplicates)
            putInt(EmoRepoIpcContract.RESULT_FAILED_COUNT, feedback.failed)
            putString(EmoRepoIpcContract.RESULT_MESSAGE, feedback.failureReason)
            putString(EmoRepoIpcContract.RESULT_LOCAL_COMMIT_WARNING, feedback.localCommitWarning)
        }
    }

    private fun handleImportResult(result: ManagementBatchResult): String? {
        val appContext = requireNotNull(context).applicationContext
        val repositoryChanged = result.succeeded > 0
        val warning = if (repositoryChanged) {
            appContext.contentResolver.notifyChange(EmoRepoIpcContract.REVISION_URI, null)
            runCatching {
                GitSyncScheduler.commitAndSchedulePush(appContext)
            }.onFailure { error ->
                DiagnosticLogger.error(
                    component = "provider",
                    event = "import_commit_failed",
                    message = error.message ?: "导入后本地提交失败",
                    error = error,
                )
                GitSyncScheduler.requestAfterModification(appContext)
            }.exceptionOrNull()?.let(::importCommitWarning)
        } else {
            null
        }
        for (error in result.items.mapNotNull { it.importError }.distinct()) {
            DiagnosticLogger.error(component = "provider", event = "import_item_failed", error = error)
        }
        val successCount = result.succeeded
        val duplicateCount = result.duplicated
        val failureCount = result.failed
        DiagnosticLogger.info(
            component = "provider",
            event = "import_finished",
            fields = mapOf(
                "successCount" to successCount,
                "duplicateCount" to duplicateCount,
                "failureCount" to failureCount,
                "repositoryChangeNotified" to repositoryChanged,
            ),
        )
        TelemetryReporter.record(
            category = TelemetryCategories.QQ_HOOK,
            outcome = if (failureCount > 0 && successCount == 0 && duplicateCount == 0) {
                TelemetryOutcomes.FAILURE
            } else {
                TelemetryOutcomes.SUCCESS
            },
            channel = "qq_lsposed_import",
            targetPackage = QQ_PACKAGE_NAME,
            context = mapOf(
                "successCount" to successCount,
                "duplicateCount" to duplicateCount,
                "failureCount" to failureCount,
                "repositoryChangeNotified" to repositoryChanged,
            ),
            errorCode = if (failureCount > 0) "QQ_IMPORT_PARTIAL_OR_FAILED" else null,
            errorMessage = result.items.firstOrNull { it.status == ManagementStatus.FAILED }?.message,
        )
        return warning
    }

    override fun getType(uri: Uri): String? = when (URI_MATCHER.match(uri)) {
        MATCH_ITEM -> "image/*"
        MATCH_REVISION, MATCH_PANEL_CONFIGURATION, MATCH_PACKS, MATCH_ITEMS ->
            "vnd.android.cursor.dir/vnd.emorepo.emoticon"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("EmoRepo Provider 不支持 insert")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("EmoRepo Provider 不支持 delete")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("EmoRepo Provider 不支持 update")

    private fun queryRevision(): Cursor = MatrixCursor(
        arrayOf(EmoRepoIpcContract.COLUMN_REVISION),
        1,
    ).apply {
        addRow(arrayOf(revisionTracker.revision(root)))
    }

    private fun queryPanelConfiguration(): Cursor = MatrixCursor(
        arrayOf(
            EmoRepoIpcContract.COLUMN_PANEL_COLUMNS,
            EmoRepoIpcContract.COLUMN_QQ_INTEGRATION_MODE,
            EmoRepoIpcContract.COLUMN_PANEL_SCRUB_WIDTH_PERCENT,
            EmoRepoIpcContract.COLUMN_QQ_INPUT_SUGGESTION_ENABLED,
            EmoRepoIpcContract.COLUMN_SORT_BY_FREQUENCY,
            EmoRepoIpcContract.COLUMN_QQ_NAMED_EMOTICON_PREVIEW_ENABLED,
        ),
        1,
    ).apply {
        val settings = SettingsStore(requireNotNull(context).applicationContext).load()
        addRow(
            arrayOf<Any>(
                settings.qqPanelColumns,
                settings.qqIntegrationMode.name,
                settings.qqPanelScrubWidthPercent,
                if (settings.qqInputSuggestionEnabled) 1 else 0,
                if (settings.effectiveSortByFrequency) 1 else 0,
                if (settings.effectiveQqNamedEmoticonPreviewEnabled) 1 else 0,
            ),
        )
    }

    private fun queryPacks(): Cursor = MatrixCursor(PACK_COLUMNS).apply {
        val settings = SettingsStore(requireNotNull(context).applicationContext).load()
        val rawPacks = repository.listPacks()
        val scores = if (settings.effectiveSortByFrequency || settings.effectiveSortPacksByFrequency) {
            UsageHistoryRepository(root, settings.deviceId).computeScores()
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
        val recentItems = resolveRecentItems(rawPacks, precomputedScores = scores)
        val recentlyAddedItems = selectRecentlyAddedItems(rawPacks, recentItems) { item ->
            repository.imageFile(item.packId, item.record.name).isFile
        }
        val recentCover = recentItems.firstOrNull()
        // 最近使用是面板虚拟包，不写入根索引，也不改变真实表情包排序。
        addRow(
            arrayOf<Any?>(
                EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID,
                EmoRepoIpcContract.VIRTUAL_RECENT_PACK_NAME,
                recentCover?.record?.md5,
                recentCover?.packId,
                recentCover?.let { item ->
                    if (isAnimated(repository.imageFile(item.packId, item.record.name), item.record.ext)) 1 else 0
                } ?: 0,
                recentItems.size,
                0,
                0,
            ),
        )
        if (recentlyAddedItems.isNotEmpty()) {
            val recentlyAddedCover = recentlyAddedItems.first()
            addRow(
                arrayOf<Any?>(
                    EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID,
                    EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_NAME,
                    recentlyAddedCover.record.md5,
                    recentlyAddedCover.packId,
                    if (
                        isAnimated(
                            repository.imageFile(recentlyAddedCover.packId, recentlyAddedCover.record.name),
                            recentlyAddedCover.record.ext,
                        )
                    ) 1 else 0,
                    recentlyAddedItems.size,
                    0,
                    0,
                ),
            )
        }
        packs.forEach { pack ->
            val records = pack.records
            val cover = records.firstOrNull { it.icon } ?: records.firstOrNull()
            addRow(
                arrayOf<Any?>(
                    pack.name,
                    pack.name,
                    cover?.md5,
                    pack.name,
                    cover?.let { record ->
                        if (isAnimated(repository.imageFile(pack.name, record.name), record.ext)) 1 else 0
                    } ?: 0,
                    records.size,
                    1,
                    if (pack.collapsed) 1 else 0,
                ),
            )
        }
    }

    private fun queryItems(uri: Uri): Cursor {
        val packId = uri.pathSegments[1]
        val offset = uri.getQueryParameter(EmoRepoIpcContract.QUERY_OFFSET)?.toIntOrNull() ?: 0
        val limit = uri.getQueryParameter(EmoRepoIpcContract.QUERY_LIMIT)?.toIntOrNull()
            ?: EmoRepoIpcContract.MAXIMUM_PAGE_SIZE
        require(offset >= 0) { "offset 不能小于 0" }
        require(limit in 1..EmoRepoIpcContract.MAXIMUM_PAGE_SIZE) { "limit 必须为 1..200" }
        return MatrixCursor(ITEM_COLUMNS).apply {
            val settings = SettingsStore(requireNotNull(context).applicationContext).load()
            val items = when (packId) {
                EmoRepoIpcContract.VIRTUAL_RECENT_PACK_ID -> resolveRecentItems(repository.listPacks())
                EmoRepoIpcContract.VIRTUAL_RECENTLY_ADDED_PACK_ID -> {
                    val packs = repository.listPacks()
                    selectRecentlyAddedItems(packs, resolveRecentItems(packs)) { item ->
                        repository.imageFile(item.packId, item.record.name).isFile
                    }
                }
                else -> {
                    val records = repository.getPack(packId).records
                    val ordered = if (settings.effectiveSortByFrequency) {
                        val scores = UsageHistoryRepository(root, settings.deviceId).computeScores()
                        FrecencyScorer.rankPackRecords(packId, records, scores)
                    } else {
                        records
                    }
                    ordered.map { record -> VirtualPanelItem(packId, record) }
                }
            }
            items.drop(offset).take(limit).forEach { item ->
                val record = item.record
                val file = repository.imageFile(item.packId, record.name)
                addRow(
                    arrayOf<Any?>(
                        record.md5,
                        record.name,
                        mimeType(record.ext),
                        if (isAnimated(file, record.ext)) 1 else 0,
                        item.packId,
                        record.label,
                    ),
                )
            }
        }
    }

    private fun resolveRecentItems(
        packs: List<EmoticonPack>,
        precomputedScores: Map<UsageKey, top.e404.emorepo.protocol.usage.FrecencyScore>? = null,
    ): List<VirtualPanelItem> {
        val settings = SettingsStore(requireNotNull(context).applicationContext).load()
        if (settings.effectiveSortByFrequency) {
            if (settings.recentMaximumRecords <= 0) return emptyList()
            val scores = precomputedScores ?: UsageHistoryRepository(root, settings.deviceId).computeScores()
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
                limit = settings.recentMaximumRecords,
            )
        }
        val byName = packs.associateBy { it.name }
        return RecentUsageRepository(root, settings.deviceId, settings.recentMaximumRecords)
            .readMerged()
            .mapNotNull { usage ->
                val record = byName[usage.packageName]?.records?.firstOrNull { it.name == usage.name }
                    ?: return@mapNotNull null
                if (!repository.imageFile(usage.packageName, record.name).isFile) return@mapNotNull null
                VirtualPanelItem(usage.packageName, record)
            }
    }

    private fun requireReadyRepository() {
        check(File(root, ".git").isDirectory) { "EmoRepo 仓库尚未完成初始化" }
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

    private data class LocatorCacheRequest(
        val locatorId: String,
        val schemaVersion: Int,
        val hostVersionCode: Long,
        val apkLastModified: Long,
        val apkLength: Long,
        val className: String?,
    )

    private companion object {
        const val MATCH_REVISION = 1
        const val MATCH_PANEL_CONFIGURATION = 2
        const val MATCH_PACKS = 3
        const val MATCH_ITEMS = 4
        const val MATCH_ITEM = 5
        const val WEBP_ANIMATION_SCAN_BYTES = 64 * 1024
        const val QQ_LOCATOR_CACHE_PREFERENCES = "qq_locator_cache"
        const val CACHE_SCHEMA_VERSION = "schema_version"
        const val CACHE_HOST_VERSION = "host_version"
        const val CACHE_APK_LAST_MODIFIED = "apk_last_modified"
        const val CACHE_APK_LENGTH = "apk_length"
        const val CACHE_CLASS_NAME = "class_name"
        const val MAXIMUM_LOG_NAME_CHARS = 80
        const val MAXIMUM_EXCEPTION_TYPE_CHARS = 240
        const val MAXIMUM_EXTERNAL_LOGS_PER_WINDOW = 120
        const val EXTERNAL_LOG_WINDOW_MILLIS = 60_000L
        val externalLogWindowStarted = AtomicLong(System.currentTimeMillis())
        val externalLogCount = AtomicInteger(0)

        const val MAXIMUM_LOCATOR_VALUE_LENGTH = 1024
        val ALLOWED_QQ_LOCATOR_IDS = setOf(
            "abstract_qq_custom_menu_item",
            "preview_append_action_item",
            "emotion_preview_share",
            "chat_panel_init",
            "guild_emoji_button_create",
            "panel_icon_layout_update",
            "aio_create",
            "aio_destroy",
        )
        val QQ_CLASS_NAME = Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+")

        val PACK_COLUMNS = arrayOf(
            EmoRepoIpcContract.COLUMN_ID,
            EmoRepoIpcContract.COLUMN_DISPLAY_NAME,
            EmoRepoIpcContract.COLUMN_COVER_ITEM_ID,
            EmoRepoIpcContract.COLUMN_COVER_PACK_ID,
            EmoRepoIpcContract.COLUMN_COVER_ANIMATED,
            EmoRepoIpcContract.COLUMN_ITEM_COUNT,
            EmoRepoIpcContract.COLUMN_WRITABLE,
            EmoRepoIpcContract.COLUMN_COLLAPSED,
        )
        val ITEM_COLUMNS = arrayOf(
            EmoRepoIpcContract.COLUMN_ID,
            EmoRepoIpcContract.COLUMN_FILE_NAME,
            EmoRepoIpcContract.COLUMN_MIME_TYPE,
            EmoRepoIpcContract.COLUMN_ANIMATED,
            EmoRepoIpcContract.COLUMN_SOURCE_PACK_ID,
            EmoRepoIpcContract.COLUMN_LABEL,
        )
        val URI_MATCHER = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(EmoRepoIpcContract.AUTHORITY, EmoRepoIpcContract.PATH_REVISION, MATCH_REVISION)
            addURI(
                EmoRepoIpcContract.AUTHORITY,
                EmoRepoIpcContract.PATH_PANEL_CONFIGURATION,
                MATCH_PANEL_CONFIGURATION,
            )
            addURI(EmoRepoIpcContract.AUTHORITY, EmoRepoIpcContract.PATH_PACKS, MATCH_PACKS)
            addURI(EmoRepoIpcContract.AUTHORITY, "${EmoRepoIpcContract.PATH_ITEMS}/*", MATCH_ITEMS)
            addURI(EmoRepoIpcContract.AUTHORITY, "${EmoRepoIpcContract.PATH_ITEM}/*/*", MATCH_ITEM)
        }
    }
}
