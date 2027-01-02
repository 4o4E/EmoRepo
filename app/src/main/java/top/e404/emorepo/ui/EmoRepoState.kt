package top.e404.emorepo.ui

import android.content.Context
import android.app.Application
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.e404.emorepo.config.AppSettings
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.OverlayTriggerMode
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.config.WechatIntegrationMode
import top.e404.emorepo.protocol.index.EmoticonRecord
import top.e404.emorepo.protocol.pack.PackIndexRecord
import top.e404.emorepo.protocol.usage.FrecencyScore
import top.e404.emorepo.protocol.usage.FrecencyScorer
import top.e404.emorepo.protocol.usage.UsageKey
import top.e404.emorepo.config.SetupInput
import top.e404.emorepo.config.SyncStatus
import top.e404.emorepo.config.RepositoryMaintenanceStatus
import top.e404.emorepo.config.validated
import top.e404.emorepo.diagnostics.DiagnosticExporter
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.DiagnosticSanitizer
import top.e404.emorepo.diagnostics.TelemetryCategories
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.diagnostics.extractTelemetryRemoteHost
import top.e404.emorepo.git.GitRepositoryService
import top.e404.emorepo.git.GitSyncExecutor
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.git.importCommitWarning
import top.e404.emorepo.git.GitMaintenanceScheduler
import top.e404.emorepo.git.RepositoryStorageStats
import top.e404.emorepo.git.JGitRepositoryService
import top.e404.emorepo.ipc.EmoRepoIpcContract
import top.e404.emorepo.overlay.EmoRepoAccessibilityService
import top.e404.emorepo.repository.EmoticonPack
import top.e404.emorepo.repository.EmoticonRepository
import top.e404.emorepo.repository.ImportCandidate
import top.e404.emorepo.repository.ImportFeedback
import top.e404.emorepo.repository.ImportInputException
import top.e404.emorepo.repository.ImportLimits
import top.e404.emorepo.repository.ManagementBatchResult
import top.e404.emorepo.repository.ManagementItemResult
import top.e404.emorepo.repository.ManagementStatus
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.RepositoryLocks
import top.e404.emorepo.repository.UsageHistoryRepository
import top.e404.emorepo.repository.importFailureReason
import top.e404.emorepo.repository.readImportBytes
import top.e404.emorepo.security.KeystoreTokenStore
import top.e404.emorepo.update.AppUpdatePhase
import top.e404.emorepo.update.AppUpdateUiState
import top.e404.emorepo.update.GitHubUpdateClient
import top.e404.emorepo.update.UpdateCandidate
import top.e404.emorepo.update.UpdateInstaller
import top.e404.emorepo.update.validateUpdateCandidate

@Stable
class EmoRepoState(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val repositoryDirectory = File(context.filesDir, "repository")
    private val settingsStore = SettingsStore(context)
    private val tokenStore = KeystoreTokenStore(context)
    private val updateClient = GitHubUpdateClient()
    private val gitService: GitRepositoryService = JGitRepositoryService()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val repositoryChangeObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            refreshRepositoryContent()
        }
    }
    private var initialReloadRequested = false
    private var updateCandidate: UpdateCandidate? = null
    private var downloadedUpdateFile: File? = null

    val repository = EmoticonRepository(repositoryDirectory)

    var packs by mutableStateOf<List<EmoticonPack>>(emptyList())
        private set
    var usageScores by mutableStateOf<Map<UsageKey, FrecencyScore>>(emptyMap())
        private set
    var settings by mutableStateOf(settingsStore.load())
        private set
    var syncStatus by mutableStateOf(settingsStore.loadSyncStatus())
        private set
    var maintenanceStatus by mutableStateOf(settingsStore.loadMaintenanceStatus())
        private set
    var repositoryStorage by mutableStateOf<RepositoryStorageStats?>(null)
        private set
    // 主线程只做目录级初判，真正的 JGit 校验在 reload 的 IO 调度器中完成。
    private var repositoryReady by mutableStateOf(
        settings.setupComplete && File(repositoryDirectory, ".git").isDirectory,
    )
    var busy by mutableStateOf(false)
        private set
    var postSetupGuidePending by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var updateState by mutableStateOf(AppUpdateUiState())
        private set

    val repositoryConfigured: Boolean
        get() = repositoryReady

    val setupRequired: Boolean
        get() = !settings.setupComplete || !repositoryConfigured

    init {
        context.contentResolver.registerContentObserver(
            EmoRepoIpcContract.REVISION_URI,
            false,
            repositoryChangeObserver,
        )
    }

    fun onForeground() {
        if (!initialReloadRequested) {
            initialReloadRequested = true
            reload()
        } else {
            refreshRepositoryContent()
        }
    }

    fun reload() {
        scope.launch {
            busy = true
            DiagnosticLogger.info("ui_state", "reload_started")
            settings = settingsStore.load()
            syncStatus = settingsStore.loadSyncStatus()
            maintenanceStatus = settingsStore.loadMaintenanceStatus()
            repositoryReady = withContext(Dispatchers.IO) {
                gitService.isValidRepository(repositoryDirectory)
            }
            val result = withContext(Dispatchers.IO) {
                runCatching { if (setupRequired) emptyList() else repository.listPacks() }
            }
            result.onSuccess {
                packs = it
                refreshUsageScoresAsync()
                DiagnosticLogger.info("ui_state", "reload_succeeded", fields = mapOf("packCount" to it.size))
            }.onFailure { error ->
                DiagnosticLogger.error("ui_state", "reload_failed", "读取仓库失败", error = error)
                message = error.message ?: "读取仓库失败"
            }
            busy = false
            if (!setupRequired) GitSyncScheduler.requestImmediate(context)
        }
    }

    private fun refreshRepositoryContent() {
        if (setupRequired) return
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { repository.listPacks() } }
            result.onSuccess {
                packs = it
                refreshUsageScoresAsync()
                DiagnosticLogger.info(
                    "ui_state",
                    "repository_change_applied",
                    fields = mapOf("packCount" to it.size),
                )
            }.onFailure { error ->
                DiagnosticLogger.error(
                    "ui_state",
                    "repository_change_refresh_failed",
                    "QQ 导入后刷新仓库失败",
                    error = error,
                )
            }
        }
    }

    fun close() {
        context.contentResolver.unregisterContentObserver(repositoryChangeObserver)
    }

    fun completeSetup(input: SetupInput, token: String) {
        scope.launch {
            busy = true
            val started = System.nanoTime()
            DiagnosticLogger.info("setup", "clone_started")
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val valid = input.validated()
                    tokenStore.save(token.takeIf { it.isNotBlank() })
                    val hadRepositoryContent = repositoryDirectory.list().orEmpty().isNotEmpty()
                    try {
                        gitService.cloneRepository(
                            valid.remoteUrl,
                            token.takeIf { it.isNotBlank() },
                            repositoryDirectory,
                        )
                        val loadedPacks = repository.listPacks()
                        val configured = AppSettings(
                            setupComplete = true,
                            remoteUrl = valid.remoteUrl,
                            authorName = valid.authorName,
                            authorEmail = valid.authorEmail,
                            deviceId = valid.deviceId,
                            telemetryEnabled = settings.telemetryEnabled,
                        ).validated()
                        settingsStore.save(configured)
                        configured to loadedPacks
                    } catch (error: Exception) {
                        if (!hadRepositoryContent) repositoryDirectory.deleteRecursively()
                        throw error
                    }
                }
            }
            result.onSuccess { (configured, loadedPacks) ->
                val durationMillis = (System.nanoTime() - started) / 1_000_000L
                settings = configured
                repositoryReady = true
                postSetupGuidePending = true
                GitSyncScheduler.updatePeriodic(context, configured)
                packs = loadedPacks
                message = null
                DiagnosticLogger.info(
                    "setup",
                    "clone_succeeded",
                    fields = mapOf(
                        "packCount" to loadedPacks.size,
                        "durationMillis" to durationMillis,
                    ),
                )
                TelemetryReporter.record(
                    category = TelemetryCategories.GIT_SYNC,
                    outcome = TelemetryOutcomes.SUCCESS,
                    channel = "git_clone",
                    targetPackage = context.packageName,
                    totalMs = durationMillis,
                    context = mapOf(
                        "packCount" to loadedPacks.size,
                        "remoteHost" to extractTelemetryRemoteHost(configured.remoteUrl),
                    ),
                )
            }.onFailure { error ->
                if (error is CancellationException) throw error
                val durationMillis = (System.nanoTime() - started) / 1_000_000L
                DiagnosticLogger.error(
                    component = "setup",
                    event = "clone_failed",
                    message = "仓库克隆失败",
                    fields = mapOf("durationMillis" to durationMillis),
                    error = error,
                    secrets = listOf(token),
                )
                TelemetryReporter.record(
                    category = TelemetryCategories.GIT_SYNC,
                    outcome = TelemetryOutcomes.FAILURE,
                    channel = "git_clone",
                    targetPackage = context.packageName,
                    totalMs = durationMillis,
                    context = mapOf("remoteHost" to extractTelemetryRemoteHost(input.remoteUrl)),
                    error = error,
                    errorCode = "GIT_CLONE_FAILED",
                    secrets = listOf(token),
                )
                message = error.message ?: "仓库克隆失败"
            }
            busy = false
        }
    }

    fun finishPostSetupGuide() {
        postSetupGuidePending = false
        message = null
    }

    /** 应用接入与悬浮窗属于 App 本地配置，不写 Git 仓库，切换后立即保存并刷新无障碍浮层。 */
    fun updateIntegrationSettings(
        qqMode: QqIntegrationMode,
        wechatMode: WechatIntegrationMode,
        qqTrigger: OverlayTriggerMode,
        wechatTrigger: OverlayTriggerMode,
    ) {
        val updated = settings.copy(
            qqIntegrationMode = qqMode,
            wechatIntegrationMode = wechatMode,
            qqOverlayTriggerMode = qqTrigger,
            wechatOverlayTriggerMode = wechatTrigger,
        ).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            EmoRepoAccessibilityService.refreshFromSettings()
            DiagnosticLogger.info(
                "settings",
                "integration_saved",
                fields = mapOf(
                    "qqMode" to qqMode.name,
                    "wechatMode" to wechatMode.name,
                ),
            )
        }
    }

    /** 悬浮球显示内容属于 App 本地配置，校验通过后立即保存并原地刷新悬浮球显示。 */
    fun updateFloatingBallLabel(label: String) {
        val updated = settings.copy(floatingBallLabel = label).validated()
        if (updated.floatingBallLabel == settings.floatingBallLabel) return
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            EmoRepoAccessibilityService.refreshFromSettings()
            DiagnosticLogger.info("settings", "floating_ball_label_saved")
        }
    }

    /** QQ / 微信无障碍静图转 GIF 发送属于 App 本地配置，切换后立即保存生效。 */
    fun updateStaticToGifSettings(qqEnabled: Boolean, wechatEnabled: Boolean) {
        if (
            settings.qqAccessibilityStaticToGif == qqEnabled &&
            settings.wechatAccessibilityStaticToGif == wechatEnabled
        ) return
        val updated = settings.copy(
            qqAccessibilityStaticToGif = qqEnabled,
            wechatAccessibilityStaticToGif = wechatEnabled,
        ).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            DiagnosticLogger.info(
                "settings",
                "static_to_gif_saved",
                fields = mapOf("qq" to qqEnabled, "wechat" to wechatEnabled),
            )
        }
    }

    /** 诊断上报开关属于 App 本地配置，切换后立即生效并同步更新上报器状态。 */
    fun updateTelemetryEnabled(enabled: Boolean) {
        if (settings.telemetryEnabled == enabled) return
        settings = settings.copy(telemetryEnabled = enabled)
        TelemetryReporter.setEnabled(enabled)
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.saveTelemetryEnabled(enabled) }
            DiagnosticLogger.info("settings", "telemetry_toggled", fields = mapOf("enabled" to enabled))
        }
    }

    /** 主页表情包网格列数属于本地展示配置，修改后立即静默保存生效。 */
    fun updatePackListColumns(columns: Int) {
        if (settings.packListColumns == columns) return
        val updated = settings.copy(packListColumns = columns).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            DiagnosticLogger.info(
                "settings",
                "pack_list_columns_saved",
                fields = mapOf("columns" to columns),
            )
        }
    }

    /** 表情面板列数及底栏滑动条宽度属于本地展示配置，修改后立即静默保存生效。 */
    fun updatePanelSettings(
        columns: Int = settings.qqPanelColumns,
        scrubWidthPercent: Int = settings.qqPanelScrubWidthPercent,
    ) {
        if (
            settings.qqPanelColumns == columns &&
            settings.qqPanelScrubWidthPercent == scrubWidthPercent
        ) return
        val updated = settings.copy(
            qqPanelColumns = columns,
            qqPanelScrubWidthPercent = scrubWidthPercent,
        ).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            DiagnosticLogger.info(
                "settings",
                "panel_settings_saved",
                fields = mapOf(
                    "columns" to columns,
                    "scrubWidthPercent" to scrubWidthPercent,
                ),
            )
        }
    }

    /** 返回表情包展示顺序：开启表情包常用度排序时按包总分降序且折叠置底，否则保持根目录物理顺序且折叠置底。 */
    fun displayedPacks(sourcePacks: List<EmoticonPack> = packs): List<EmoticonPack> =
        if (settings.effectiveSortPacksByFrequency) {
            FrecencyScorer.rankPacks(
                packs = sourcePacks,
                nameOf = { it.name },
                collapsedOf = { it.collapsed },
                recordNamesOf = { pack -> pack.records.map { it.name } },
                scores = usageScores,
            )
        } else {
            orderPacksCollapsedLast(sourcePacks)
        }

    /** 返回包内展示顺序：开启常用排序时按 Frecency 降序 + 原序兜底，否则保持 index.jsonl 原序。 */
    fun displayedPackRecords(pack: EmoticonPack): List<EmoticonRecord> =
        if (settings.effectiveSortByFrequency) {
            FrecencyScorer.rankPackRecords(pack.name, pack.records, usageScores)
        } else {
            pack.records
        }

    fun updateUsageSortingSettings(
        recordUsageHistory: Boolean = settings.recordUsageHistory,
        sortByFrequency: Boolean = settings.sortByFrequency,
        sortPacksByFrequency: Boolean = settings.sortPacksByFrequency,
    ) {
        val effectiveSort = recordUsageHistory && sortByFrequency
        val effectiveSortPacks = recordUsageHistory && sortPacksByFrequency
        if (
            settings.recordUsageHistory == recordUsageHistory &&
            settings.sortByFrequency == effectiveSort &&
            settings.sortPacksByFrequency == effectiveSortPacks
        ) return
        val updated = settings.copy(
            recordUsageHistory = recordUsageHistory,
            sortByFrequency = effectiveSort,
            sortPacksByFrequency = effectiveSortPacks,
        ).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            context.contentResolver.notifyChange(EmoRepoIpcContract.REVISION_URI, null)
            refreshUsageScoresAsync()
            EmoRepoAccessibilityService.refreshFromSettings()
            DiagnosticLogger.info(
                "settings",
                "usage_sorting_saved",
                fields = mapOf(
                    "recordUsageHistory" to recordUsageHistory,
                    "sortByFrequency" to effectiveSort,
                    "sortPacksByFrequency" to effectiveSortPacks,
                ),
            )
        }
    }

    fun updateQqInputSuggestionEnabled(enabled: Boolean) {
        if (settings.qqInputSuggestionEnabled == enabled) return
        val updated = settings.copy(qqInputSuggestionEnabled = enabled).validated()
        settings = updated
        scope.launch {
            withContext(Dispatchers.IO) { settingsStore.save(updated) }
            context.contentResolver.notifyChange(EmoRepoIpcContract.REVISION_URI, null)
            EmoRepoAccessibilityService.refreshFromSettings()
            DiagnosticLogger.info(
                "settings",
                "qq_input_suggestion_saved",
                fields = mapOf("enabled" to enabled),
            )
        }
    }

    fun updateQqNamedEmoticonPreviewEnabled(enabled: Boolean) {
        if (settings.qqNamedEmoticonPreviewEnabled == enabled) return
        settingsStore.saveQqNamedEmoticonPreviewEnabled(enabled)
        settings = settings.copy(qqNamedEmoticonPreviewEnabled = enabled)
    }

    fun updateEmoticonLabel(
        packName: String,
        md5: String,
        rawLabel: String?,
        onSuccess: () -> Unit,
        onFailure: (message: String) -> Unit,
    ) {
        manageOperation(
            operationName = "update_emoticon_label",
            operation = {
                val updatedPack = updateLabel(packName, md5, rawLabel)
                val updatedLabel = updatedPack.records.firstOrNull { it.md5 == md5 }?.label
                RepositoryChange(if (updatedLabel == null) "已清除表情名称" else "已重命名")
            },
            onSuccess = {
                context.contentResolver.notifyChange(EmoRepoIpcContract.REVISION_URI, null)
                onSuccess()
            },
            onFailure = onFailure,
        )
    }

    private fun refreshUsageScoresAsync() {
        if (setupRequired) {
            usageScores = emptyMap()
            return
        }
        val currentSettings = settings
        if (!currentSettings.effectiveSortByFrequency && !currentSettings.effectiveSortPacksByFrequency) {
            usageScores = emptyMap()
            return
        }
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    UsageHistoryRepository(repositoryDirectory, currentSettings.deviceId).computeScores()
                }.getOrDefault(emptyMap())
            }
            usageScores = loaded
        }
    }

    /** 文本与数值配置修改后的后台静默自动保存，不弹全屏转圈或提示条打断输入。 */
    fun autoSaveSettings(updated: AppSettings) {
        val previous = settings
        val candidate = runCatching {
            updated.copy(
                setupComplete = previous.setupComplete,
                remoteUrl = previous.remoteUrl,
            ).validated()
        }.getOrNull() ?: return
        if (candidate == previous) return
        settings = candidate
        scope.launch {
            val recentFilesMayHaveChanged = candidate.deviceId != previous.deviceId ||
                candidate.recentMaximumRecords != previous.recentMaximumRecords
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (recentFilesMayHaveChanged) {
                        RepositoryLocks.forMutation(repositoryDirectory).withLock {
                            if (candidate.deviceId != previous.deviceId) {
                                RecentUsageRepository(
                                    repositoryDirectory,
                                    previous.deviceId,
                                    previous.recentMaximumRecords,
                                ).renameDevice(candidate.deviceId)
                                UsageHistoryRepository(
                                    repositoryDirectory,
                                    previous.deviceId,
                                ).renameDevice(candidate.deviceId)
                            }
                            RecentUsageRepository(
                                repositoryDirectory,
                                candidate.deviceId,
                                candidate.recentMaximumRecords,
                            ).trimCurrentDevice()
                            settingsStore.save(candidate)
                            commitLocalOrScheduleFallback("settings_auto_save")
                        }
                    } else {
                        settingsStore.save(candidate)
                    }
                }
            }
            result.onSuccess {
                if (candidate.backgroundSyncIntervalMinutes != previous.backgroundSyncIntervalMinutes) {
                    GitSyncScheduler.updatePeriodic(context, candidate)
                }
                syncStatus = settingsStore.loadSyncStatus()
                DiagnosticLogger.info("settings", "settings_auto_saved")
            }.onFailure { error ->
                if (error is CancellationException) throw error
                syncStatus = settingsStore.loadSyncStatus()
                DiagnosticLogger.error("settings", "settings_auto_save_failed", error = error)
            }
        }
    }

    fun updateSettings(updated: AppSettings) {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    RepositoryLocks.forMutation(repositoryDirectory).withLock {
                        val valid = updated.copy(
                            setupComplete = true,
                            remoteUrl = settings.remoteUrl,
                        ).validated()
                        val recentFilesMayHaveChanged = valid.deviceId != settings.deviceId ||
                            valid.recentMaximumRecords != settings.recentMaximumRecords
                        if (valid.deviceId != settings.deviceId) {
                            RecentUsageRepository(
                                repositoryDirectory,
                                settings.deviceId,
                                settings.recentMaximumRecords,
                            ).renameDevice(valid.deviceId)
                            UsageHistoryRepository(
                                repositoryDirectory,
                                settings.deviceId,
                            ).renameDevice(valid.deviceId)
                        }
                        RecentUsageRepository(
                            repositoryDirectory,
                            valid.deviceId,
                            valid.recentMaximumRecords,
                        ).trimCurrentDevice()
                        settingsStore.save(valid)
                        if (recentFilesMayHaveChanged) {
                            commitLocalOrScheduleFallback("settings_save")
                        }
                        valid
                    }
                }
            }
            result.onSuccess { valid ->
                settings = valid
                syncStatus = settingsStore.loadSyncStatus()
                EmoRepoAccessibilityService.refreshFromSettings()
                GitSyncScheduler.updatePeriodic(context, valid)
                message = "设置已保存"
                DiagnosticLogger.info("settings", "settings_saved")
            }.onFailure { error ->
                if (error is CancellationException) throw error
                syncStatus = settingsStore.loadSyncStatus()
                DiagnosticLogger.error("settings", "settings_save_failed", error = error)
                message = error.message ?: "保存设置失败"
            }
            busy = false
        }
    }

    fun updateToken(token: String?) {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { tokenStore.save(token) } }
            result.onSuccess {
                message = if (token.isNullOrBlank()) "Token 已清除" else "Token 已更新"
                DiagnosticLogger.info(
                    "settings",
                    if (token.isNullOrBlank()) "token_cleared" else "token_updated",
                )
                GitSyncScheduler.requestImmediate(context)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                DiagnosticLogger.error(
                    component = "settings",
                    event = "token_update_failed",
                    error = error,
                    secrets = listOfNotNull(token),
                )
                message = error.message ?: "更新 Token 失败"
            }
            busy = false
        }
    }

    fun syncNow() {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { GitSyncExecutor(context).run() } }
            syncStatus = settingsStore.loadSyncStatus()
            result.onSuccess { outcome ->
                if (outcome.hasMoreLocalCommits) {
                    GitSyncScheduler.requestAfterModification(context)
                }
                packs = withContext(Dispatchers.IO) { repository.listPacks() }
                refreshUsageScoresAsync()
                withContext(Dispatchers.IO) { GitMaintenanceScheduler.requestAutomaticIfNeeded(context) }
                refreshRepositoryStatus()
                message = if (outcome.warnings.isEmpty()) "同步完成" else {
                    "同步完成，${outcome.warnings.size} 条合并警告"
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                // 失败详情已通过 Android 系统通知与设置页同步状态展示，不再依赖短暂 Toast。
                message = null
            }
            busy = false
        }
    }

    fun refreshSyncStatus() {
        syncStatus = settingsStore.loadSyncStatus()
        maintenanceStatus = settingsStore.loadMaintenanceStatus()
    }

    fun refreshRepositoryStatus() {
        if (!repositoryConfigured) return
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { gitService.inspectStorage(repositoryDirectory) }
            }
            result.onSuccess { repositoryStorage = it }
            maintenanceStatus = settingsStore.loadMaintenanceStatus()
        }
    }

    fun optimizeRepository() {
        GitMaintenanceScheduler.requestManual(context)
        maintenanceStatus = settingsStore.loadMaintenanceStatus()
        message = "已安排后台同步和仓库优化"
    }

    fun checkForUpdate() {
        if (updateState.phase in setOf(AppUpdatePhase.CHECKING, AppUpdatePhase.DOWNLOADING)) return
        scope.launch {
            updateState = AppUpdateUiState(
                phase = AppUpdatePhase.CHECKING,
                message = "正在检查 GitHub 最新版本…",
            )
            updateCandidate = null
            downloadedUpdateFile = null
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    updateClient.clearCachedUpdates(File(context.cacheDir, "updates"))
                    val (release, index) = updateClient.latestRelease()
                    validateUpdateCandidate(
                        release = release,
                        index = index,
                        supportedAbis = Build.SUPPORTED_ABIS.toList(),
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        sdkInt = Build.VERSION.SDK_INT,
                        expectedApplicationId = BuildConfig.APPLICATION_ID,
                        expectedCertificateSha256 = BuildConfig.RELEASE_SIGNING_CERTIFICATE_SHA256,
                    )
                }
            }
            result.onSuccess { candidate ->
                if (candidate == null) {
                    updateState = AppUpdateUiState(
                        phase = AppUpdatePhase.LATEST,
                        message = "当前已是最新版本 ${BuildConfig.VERSION_NAME}。",
                    )
                } else {
                    updateCandidate = candidate
                    val compatible = UpdateInstaller.currentSignatureMatchesRelease(context)
                    updateState = AppUpdateUiState(
                        phase = AppUpdatePhase.AVAILABLE,
                        latestVersionName = candidate.versionName,
                        downloadEnabled = compatible,
                        message = if (compatible) {
                            "发现新版本 ${candidate.versionName}，已选择 ${candidate.artifact.abi} APK。"
                        } else {
                            "发现新版本 ${candidate.versionName}，但当前是本地调试签名，不能覆盖安装正式版。请勿卸载，以免删除私有仓库。"
                        },
                    )
                    if (!compatible) updateCandidate = null
                }
                DiagnosticLogger.info(
                    "app_update",
                    "check_succeeded",
                    fields = mapOf("updateAvailable" to (candidate != null)),
                )
            }.onFailure { error ->
                val detail = DiagnosticSanitizer.mostSpecificMessage(error)
                updateState = AppUpdateUiState(AppUpdatePhase.ERROR, message = detail)
                DiagnosticLogger.error(
                    component = "app_update",
                    event = "check_failed",
                    message = "检查更新失败",
                    error = error,
                )
            }
        }
    }

    fun downloadUpdate() {
        val candidate = updateCandidate ?: return
        if (updateState.phase == AppUpdatePhase.DOWNLOADING) return
        scope.launch {
            updateState = AppUpdateUiState(
                phase = AppUpdatePhase.DOWNLOADING,
                latestVersionName = candidate.versionName,
                progressPercent = 0,
                downloadEnabled = false,
                message = "正在下载 ${candidate.artifact.fileName}…",
            )
            var lastProgress = -1
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val file = updateClient.download(
                        candidate,
                        File(context.cacheDir, "updates"),
                    ) { downloaded, total ->
                        val progress = ((downloaded * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                        if (progress != lastProgress) {
                            lastProgress = progress
                            mainHandler.post {
                                if (updateState.phase == AppUpdatePhase.DOWNLOADING) {
                                    updateState = updateState.copy(progressPercent = progress)
                                }
                            }
                        }
                    }
                    UpdateInstaller.verifyDownloadedApk(context, file)
                    file
                }
            }
            result.onSuccess { file ->
                downloadedUpdateFile = file
                updateState = AppUpdateUiState(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    latestVersionName = candidate.versionName,
                    progressPercent = 100,
                    downloadEnabled = false,
                    installEnabled = true,
                    message = "下载和校验完成，准备打开系统安装器。",
                )
                DiagnosticLogger.info("app_update", "download_verified")
            }.onFailure { error ->
                val detail = DiagnosticSanitizer.mostSpecificMessage(error)
                updateState = AppUpdateUiState(
                    phase = AppUpdatePhase.ERROR,
                    latestVersionName = candidate.versionName,
                    message = detail,
                )
                DiagnosticLogger.error(
                    component = "app_update",
                    event = "download_failed",
                    message = "下载更新失败",
                    error = error,
                )
            }
        }
    }

    fun requestUpdateInstall(context: Context, requestPermission: (android.content.Intent) -> Unit) {
        val file = downloadedUpdateFile ?: return
        runCatching {
            UpdateInstaller.verifyDownloadedApk(context, file)
            if (!UpdateInstaller.canRequestInstalls(context)) {
                updateState = updateState.copy(message = "请允许表情仓安装未知应用，返回后将继续打开安装器。")
                requestPermission(UpdateInstaller.unknownSourcesIntent(context))
            } else {
                context.startActivity(UpdateInstaller.installIntent(context, file))
            }
        }.onFailure(::handleInstallFailure)
    }

    fun resumeUpdateInstall(context: Context) {
        val file = downloadedUpdateFile ?: return
        if (!UpdateInstaller.canRequestInstalls(context)) {
            updateState = updateState.copy(
                phase = AppUpdatePhase.ERROR,
                installEnabled = true,
                message = "未获得安装未知应用权限，APK 已保留，可再次点击安装。",
            )
            return
        }
        runCatching {
            UpdateInstaller.verifyDownloadedApk(context, file)
            context.startActivity(UpdateInstaller.installIntent(context, file))
        }.onFailure(::handleInstallFailure)
    }

    private fun handleInstallFailure(error: Throwable) {
        updateState = updateState.copy(
            phase = AppUpdatePhase.ERROR,
            installEnabled = downloadedUpdateFile?.isFile == true,
            message = error.message ?: "无法打开系统安装器",
        )
        DiagnosticLogger.error("app_update", "install_launch_failed", error = error)
    }

    fun reorderPacks(names: List<String>) {
        val byName = packs.associateBy { it.name }
        if (names.size != packs.size || names.toSet() != byName.keys) {
            message = "表情包排序数据已变化，请重试"
            return
        }
        updatePackArrangement(names.map { name ->
            val pack = byName.getValue(name)
            PackIndexRecord(pack.name, pack.collapsed)
        })
    }

    fun updatePackArrangement(records: List<PackIndexRecord>, onSuccess: () -> Unit = {}) {
        val current = packs.map { PackIndexRecord(it.name, it.collapsed) }
        if (records == current) {
            onSuccess()
            return
        }
        val byName = packs.associateBy { it.name }
        if (records.size != packs.size || records.map { it.name }.toSet() != byName.keys) {
            message = "表情包编辑数据已变化，请重试"
            return
        }
        packs = records.map { record -> byName.getValue(record.name).copy(collapsed = record.collapsed) }
        manage(
            operationName = "update_pack_arrangement",
            operation = {
                this.updatePackArrangement(records)
                "表情包顺序和折叠状态已更新"
            },
            onSuccess = onSuccess,
        )
    }

    fun togglePackCollapsed(name: String) {
        val current = packs.map { PackIndexRecord(it.name, it.collapsed) }
        if (current.none { it.name == name }) {
            message = "表情包不存在，请刷新后重试"
            return
        }
        updatePackArrangement(
            current.map { record ->
                if (record.name == name) record.copy(collapsed = !record.collapsed) else record
            },
        )
    }

    fun preloadPack(packName: String) {
        val pack = packs.firstOrNull { it.name == packName } ?: return
        scope.launch {
            preloadPackPreviews(context, repository, pack)
        }
    }

    fun dismissMessage() {
        message = null
    }

    fun dismissMessageAfter(delayMillis: Long) {
        require(delayMillis >= 0L) { "提示停留时间不能小于 0" }
        val expected = message ?: return
        scope.launch {
            delay(delayMillis)
            if (message == expected) message = null
        }
    }

    fun manage(
        operationName: String = "repository_mutation",
        operation: EmoticonRepository.() -> String,
        onSuccess: () -> Unit = {},
        onComplete: () -> Unit = {},
    ) = manageOperation(operationName, onSuccess = onSuccess, onComplete = onComplete) {
        RepositoryChange(operation())
    }

    private data class RepositoryChange(val summary: String = "", val imported: ManagementBatchResult? = null)

    private fun manageOperation(
        operationName: String,
        importPackName: String? = null,
        onSuccess: () -> Unit = {},
        onFailure: (String) -> Unit = {},
        onComplete: () -> Unit = {},
        operation: EmoticonRepository.() -> RepositoryChange,
    ) {
        scope.launch {
            busy = true
            val started = System.nanoTime()
            DiagnosticLogger.info("repository", "operation_started", fields = mapOf("operation" to operationName))
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    importPackName?.let(repository::checkImportTargetBeforeWrite)
                    RepositoryLocks.forMutation(repositoryDirectory).withLock {
                        val change = repository.operation()
                        val imported = change.imported
                        val commitError = if (imported == null || imported.succeeded > 0) {
                            commitLocalOrScheduleFallback(operationName)
                        } else {
                            null
                        }
                        imported?.let { ImportFeedback.from(it, commitError?.let(::importCommitWarning)).message() }
                            ?: change.summary
                    }
                }
            }
            syncStatus = settingsStore.loadSyncStatus()
            val operationMessage = result.fold(
                onSuccess = {
                    DiagnosticLogger.info(
                        "repository",
                        "operation_succeeded",
                        fields = mapOf(
                            "operation" to operationName,
                            "durationMillis" to (System.nanoTime() - started) / 1_000_000L,
                        ),
                    )
                    it
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    DiagnosticLogger.error(
                        component = "repository",
                        event = "operation_failed",
                        message = "仓库操作失败",
                        fields = mapOf(
                            "operation" to operationName,
                            "durationMillis" to (System.nanoTime() - started) / 1_000_000L,
                        ),
                        error = error,
                    )
                    if (importPackName != null) "未添加表情。${importFailureReason(error)}" else error.message ?: "操作失败"
                },
            )
            message = operationMessage
            if (importPackName == null || result.isSuccess) {
                val loaded = withContext(Dispatchers.IO) { runCatching { repository.listPacks() } }
                loaded.onSuccess { packs = it }.onFailure { error ->
                    if (error is CancellationException) throw error
                    if (importPackName == null) message = error.message ?: "刷新失败"
                    else DiagnosticLogger.error(component = "repository", event = "refresh_after_import_failed", error = error)
                }
            }
            busy = false
            if (result.isSuccess) onSuccess() else onFailure(operationMessage)
            onComplete()
        }
    }

    /**
     * 本地仓库变更已落盘后立刻 commit；提交异常时已由 GitSyncExecutor 发出 Android 系统通知，
     * 此处仅记日志并兜底登记后台防抖重试，不把提交失败覆盖成操作本身的失败或底部提示条。
     */
    private fun commitLocalOrScheduleFallback(operationName: String): Throwable? =
        runCatching {
            GitSyncScheduler.commitAndSchedulePush(context)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            DiagnosticLogger.error(
                component = "repository",
                event = "post_mutation_commit_failed",
                message = error.message ?: "本地提交失败",
                fields = mapOf("operation" to operationName),
                error = error,
            )
            GitSyncScheduler.requestAfterModification(context)
        }.exceptionOrNull()

    fun deleteEmoticons(packName: String, md5Values: List<String>, onComplete: () -> Unit = {}) {
        manage(
            operationName = "delete_emoticons",
            operation = {
                val result = delete(packName, md5Values)
                val recent = recentUsageRepository()
                result.items.filter { it.status == ManagementStatus.SUCCESS }.forEach { item ->
                    item.record?.let { record -> recent.remove(packName, record.name) }
                }
                "删除 ${result.succeeded}，失败 ${result.failed}"
            },
            onComplete = onComplete,
        )
    }

    fun renamePack(oldName: String, newName: String, onComplete: () -> Unit = {}) {
        manage(
            operationName = "rename_pack",
            operation = {
                renamePack(oldName, newName)
                "已重命名表情包：$oldName → $newName"
            },
            onComplete = onComplete,
        )
    }

    fun deletePack(name: String, onComplete: () -> Unit = {}) {
        manage(
            operationName = "delete_pack",
            operation = {
                val deleted = deletePack(name)
                "已删除表情包 ${deleted.name}，共 ${deleted.records.size} 张表情"
            },
            onComplete = onComplete,
        )
    }

    fun applyPackEdit(
        packName: String,
        originalMd5Order: List<String>,
        finalMd5Order: List<String>,
        moves: Map<String, List<String>>,
        onSuccess: () -> Unit = {},
        onComplete: () -> Unit = {},
    ) {
        if (originalMd5Order == finalMd5Order && moves.isEmpty()) {
            onSuccess()
            onComplete()
            return
        }
        val movedCount = moves.values.sumOf { it.size }
        val deletedCount = (originalMd5Order.size - finalMd5Order.size - movedCount).coerceAtLeast(0)
        manage(
            operationName = "apply_pack_edit",
            operation = {
                applyPackEdit(
                    packName = packName,
                    originalMd5Order = originalMd5Order,
                    finalMd5Order = finalMd5Order,
                    moves = moves,
                    recentDeviceId = settings.deviceId,
                    recentMaximumRecords = settings.recentMaximumRecords,
                )
                when {
                    movedCount > 0 && deletedCount > 0 -> "已移动 $movedCount 张、删除 $deletedCount 张表情"
                    movedCount > 0 -> "已移动 $movedCount 张表情"
                    deletedCount > 0 -> "已删除 $deletedCount 张表情"
                    else -> "已保存排序修改"
                }
            },
            onSuccess = onSuccess,
            onComplete = onComplete,
        )
    }

    fun moveEmoticons(
        sourcePackName: String,
        targetPackName: String,
        md5Values: List<String>,
        onComplete: () -> Unit = {},
    ) {
        manage(
            operationName = "move_emoticons",
            operation = {
                val sourceNames = getPack(sourcePackName).records.associate { it.md5 to it.name }
                val result = move(sourcePackName, targetPackName, md5Values)
                val recent = recentUsageRepository()
                result.items.filter { it.status == ManagementStatus.SUCCESS }.forEach { item ->
                    val sourceName = sourceNames[item.source]
                    val targetName = item.record?.name
                    if (sourceName != null && targetName != null) {
                        recent.move(sourcePackName, sourceName, targetPackName, targetName)
                    }
                }
                val deduplicated = result.items.count { it.deduplicated }
                "移动 ${result.succeeded}，去重 $deduplicated，失败 ${result.failed}"
            },
            onComplete = onComplete,
        )
    }

    fun importUris(packName: String, uris: List<Uri>, onComplete: () -> Unit = {}) {
        if (uris.isEmpty()) return
        manageOperation(
            operationName = "import_emoticons",
            importPackName = packName,
            operation = {
                if (uris.size > ImportLimits.MAXIMUM_ITEMS) {
                    throw ImportInputException("单次最多导入 ${ImportLimits.MAXIMUM_ITEMS} 张图片")
                }
                var remainingBytes = ImportLimits.MAXIMUM_BATCH_BYTES
                val items = uris.map { uri ->
                    runCatching {
                        val displayName = context.displayName(uri)
                        val imported = context.contentResolver.openInputStream(uri).use { input ->
                            if (input == null) throw ImportInputException("无法读取所选图片，请重新选择")
                            input.readImportBytes(remainingBytes)
                        }
                        remainingBytes -= imported.size
                        import(packName, listOf(ImportCandidate(displayName, imported.bytes))).items.single()
                    }.getOrElse { error ->
                        if (error is CancellationException) throw error
                        ManagementItemResult(
                            source = uri.lastPathSegment ?: "image",
                            status = ManagementStatus.FAILED,
                            message = error.message,
                            importError = error,
                        )
                    }
                }
                for (error in items.mapNotNull { it.importError }.distinct()) {
                    DiagnosticLogger.error(component = "repository", event = "import_item_failed", error = error)
                }
                RepositoryChange(imported = ManagementBatchResult(items))
            },
            onComplete = onComplete,
        )
    }

    fun exportImage(packName: String, recordName: String, destination: Uri) {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val source = repository.imageFile(packName, recordName)
                    require(source.isFile) { "表情文件不存在" }
                    context.contentResolver.openOutputStream(destination, "w").use { output ->
                        requireNotNull(output) { "无法打开导出位置" }
                        source.inputStream().use { input -> input.copyTo(output) }
                    }
                }
            }
            result.onSuccess { message = "已导出 $recordName" }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    message = error.message ?: "导出失败"
                }
            busy = false
        }
    }

    fun exportDiagnostics(destination: Uri) {
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                runCatching { DiagnosticExporter.export(context, destination) }
            }
            result.onSuccess { message = "诊断日志已导出" }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    DiagnosticLogger.error(
                        component = "ui",
                        event = "diagnostic_export_failed",
                        message = "设置页导出诊断日志失败",
                        error = error,
                    )
                    message = error.message ?: "导出诊断日志失败"
                }
            busy = false
        }
    }

    private fun recentUsageRepository(): RecentUsageRepository = RecentUsageRepository(
        repositoryDirectory,
        settings.deviceId,
        settings.recentMaximumRecords,
    )
}

@Composable
fun rememberEmoRepoState(): EmoRepoState {
    return viewModel<EmoRepoStateViewModel>().state
}

class EmoRepoStateViewModel(application: Application) : AndroidViewModel(application) {
    val state = EmoRepoState(application.applicationContext, viewModelScope)

    override fun onCleared() {
        state.close()
        super.onCleared()
    }
}

private fun Context.displayName(uri: Uri): String {
    val cursor: Cursor? = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    cursor.use {
        if (it != null && it.moveToFirst()) {
            val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) return it.getString(index)
        }
    }
    return uri.lastPathSegment ?: "image"
}
