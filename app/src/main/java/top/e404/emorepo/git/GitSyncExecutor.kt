package top.e404.emorepo.git

import android.content.Context
import java.io.File
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import java.util.UUID
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.config.SyncPhase
import top.e404.emorepo.config.SyncStatus
import top.e404.emorepo.diagnostics.DiagnosticLogLevel
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.TelemetryCategories
import top.e404.emorepo.diagnostics.TelemetryOutcomes
import top.e404.emorepo.diagnostics.TelemetryReporter
import top.e404.emorepo.diagnostics.TelemetryStage
import top.e404.emorepo.diagnostics.extractTelemetryRemoteHost
import top.e404.emorepo.diagnostics.sanitizeTelemetryMap
import top.e404.emorepo.security.KeystoreTokenStore
import top.e404.emorepo.repository.repositoryUserReason
import javax.net.ssl.SSLException

class GitSyncExecutor(context: Context) {
    private val applicationContext = context.applicationContext
    private val settingsStore = SettingsStore(applicationContext)
    private val tokenStore = KeystoreTokenStore(applicationContext)
    private val gitService: GitRepositoryService = JGitRepositoryService()
    private val repositoryDirectory = File(applicationContext.filesDir, "repository")

    /**
     * 立刻执行本地提交（仅持写入锁，不持同步锁），失败时记录错误并发出 Android 系统通知。
     */
    fun commitLocalChanges(commitMessageOverride: String? = null): GitCommitResult {
        val runId = UUID.randomUUID().toString()
        val started = System.nanoTime()
        val loadedSettings = settingsStore.load()
        val settings = commitMessageOverride
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { loadedSettings.copy(commitMessage = it) }
            ?: loadedSettings
        require(settings.setupComplete && File(repositoryDirectory, ".git").isDirectory) {
            "仓库尚未完成配置"
        }
        val secrets = emptyList<String>()
        var currentStage = GitSyncStage.PRECHECK
        val observer = GitSyncObserver { event ->
            currentStage = event.stage
            val fields = buildMap<String, Any?> {
                put("runId", runId)
                put("stage", event.stage.name)
                put("outcome", event.outcome.name)
                event.durationMillis?.let { put("durationMillis", it) }
                putAll(event.fields)
            }
            when (event.outcome) {
                GitSyncStageOutcome.WARNING -> DiagnosticLogger.warn(
                    component = "git_commit",
                    event = "stage_warning",
                    message = event.stage.displayName,
                    fields = fields,
                    error = event.error,
                    secrets = secrets,
                )
                GitSyncStageOutcome.FAILED -> DiagnosticLogger.error(
                    component = "git_commit",
                    event = "stage_failed",
                    message = event.stage.displayName,
                    fields = fields,
                    error = event.error,
                    secrets = secrets,
                )
                else -> DiagnosticLogger.info(
                    component = "git_commit",
                    event = "stage",
                    message = event.stage.displayName,
                    fields = fields,
                )
            }
        }
        return try {
            gitService.commitLocalChanges(repositoryDirectory, settings, observer).also { result ->
                val totalMs = (System.nanoTime() - started) / 1_000_000L
                DiagnosticLogger.info(
                    component = "git_commit",
                    event = if (result.committed) "commit_succeeded" else "commit_skipped",
                    fields = mapOf(
                        "runId" to runId,
                        "committed" to result.committed,
                        "commit" to (result.headShortHash ?: ""),
                        "durationMillis" to totalMs,
                    ),
                )
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val totalMs = (System.nanoTime() - started) / 1_000_000L
            val message = "本地提交未完成。${gitUserReason(error)}"
            val previous = settingsStore.loadSyncStatus()
            settingsStore.saveSyncStatus(
                previous.copy(phase = SyncPhase.ERROR, lastError = message),
            )
            SyncFailureNotifier.notifyFailure(applicationContext, "表情仓提交失败", message)
            DiagnosticLogger.error(
                component = "git_commit",
                event = "commit_failed",
                message = message,
                fields = mapOf(
                    "runId" to runId,
                    "stage" to currentStage.name,
                    "durationMillis" to totalMs,
                ),
                error = error,
                secrets = secrets,
            )
            throw GitSyncException(message, error)
        }
    }

    fun run(attempt: Int = 0, commitMessageOverride: String? = null): GitSyncResult {
        val runId = UUID.randomUUID().toString()
        val started = System.nanoTime()
        val loadedSettings = settingsStore.load()
        val settings = commitMessageOverride
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { loadedSettings.copy(commitMessage = it) }
            ?: loadedSettings
        require(settings.setupComplete && File(repositoryDirectory, ".git").isDirectory) {
            "仓库尚未完成配置"
        }
        val previous = settingsStore.loadSyncStatus()
        settingsStore.saveSyncStatus(previous.copy(phase = SyncPhase.RUNNING, lastError = null))
        val token = tokenStore.read()
        val secrets = listOfNotNull(token)
        val telemetryStages = mutableListOf<TelemetryStage>()
        var currentStage = GitSyncStage.PRECHECK
        val observer = GitSyncObserver { event ->
            currentStage = event.stage
            val offsetMs = (System.nanoTime() - started) / 1_000_000L
            synchronized(telemetryStages) {
                telemetryStages += TelemetryStage(
                    name = event.stage.name.lowercase(),
                    outcome = event.outcome.name.lowercase(),
                    durationMs = event.durationMillis,
                    offsetMs = offsetMs,
                    detail = sanitizeTelemetryMap(event.fields, secrets),
                )
            }
            val level = when (event.outcome) {
                GitSyncStageOutcome.WARNING -> DiagnosticLogLevel.WARN
                GitSyncStageOutcome.FAILED -> DiagnosticLogLevel.ERROR
                else -> DiagnosticLogLevel.INFO
            }
            val fields = buildMap<String, Any?> {
                put("runId", runId)
                put("stage", event.stage.name)
                put("outcome", event.outcome.name)
                event.durationMillis?.let { put("durationMillis", it) }
                putAll(event.fields)
            }
            when (level) {
                DiagnosticLogLevel.ERROR -> DiagnosticLogger.error(
                    component = "git_sync",
                    event = "stage_failed",
                    message = event.stage.displayName,
                    fields = fields,
                    error = event.error,
                    secrets = secrets,
                )
                DiagnosticLogLevel.WARN -> DiagnosticLogger.warn(
                    component = "git_sync",
                    event = "stage_warning",
                    message = event.stage.displayName,
                    fields = fields,
                    error = event.error,
                    secrets = secrets,
                )
                else -> DiagnosticLogger.info(
                    component = "git_sync",
                    event = "stage",
                    message = event.stage.displayName,
                    fields = fields,
                )
            }
        }
        DiagnosticLogger.info(
            component = "git_sync",
            event = "sync_started",
            fields = mapOf("runId" to runId, "attempt" to attempt),
        )
        return try {
            gitService.sync(repositoryDirectory, settings, token, observer).also { result ->
                val totalMs = (System.nanoTime() - started) / 1_000_000L
                settingsStore.saveSyncStatus(
                    SyncStatus(
                        phase = SyncPhase.SUCCESS,
                        lastSuccessTime = System.currentTimeMillis(),
                        lastError = null,
                    ),
                )
                SyncFailureNotifier.clear(applicationContext)
                DiagnosticLogger.info(
                    component = "git_sync",
                    event = "sync_succeeded",
                    fields = mapOf(
                        "runId" to runId,
                        "attempt" to attempt,
                        "committed" to result.committed,
                        "pushed" to result.pushed,
                        "hasMoreLocalCommits" to result.hasMoreLocalCommits,
                        "warningCount" to result.warnings.size,
                        "durationMillis" to totalMs,
                    ),
                )
                TelemetryReporter.record(
                    category = TelemetryCategories.GIT_SYNC,
                    outcome = TelemetryOutcomes.SUCCESS,
                    channel = "git_sync",
                    targetPackage = applicationContext.packageName,
                    totalMs = totalMs,
                    stages = synchronized(telemetryStages) { telemetryStages.toList() },
                    context = mapOf(
                        "attempt" to attempt,
                        "committed" to result.committed,
                        "warningCount" to result.warnings.size,
                        "remoteHost" to extractTelemetryRemoteHost(settings.remoteUrl),
                    ),
                    secrets = secrets,
                )
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val totalMs = (System.nanoTime() - started) / 1_000_000L
            val message = syncFailureMessage(currentStage, error)
            settingsStore.saveSyncStatus(
                previous.copy(phase = SyncPhase.ERROR, lastError = message),
            )
            SyncFailureNotifier.notifyFailure(applicationContext, "表情仓同步失败", message)
            DiagnosticLogger.error(
                component = "git_sync",
                event = "sync_failed",
                message = message,
                fields = mapOf(
                    "runId" to runId,
                    "attempt" to attempt,
                    "stage" to currentStage.name,
                    "durationMillis" to totalMs,
                ),
                error = error,
                secrets = secrets,
            )
            TelemetryReporter.record(
                category = TelemetryCategories.GIT_SYNC,
                outcome = TelemetryOutcomes.FAILURE,
                channel = "git_sync",
                targetPackage = applicationContext.packageName,
                totalMs = totalMs,
                stages = synchronized(telemetryStages) { telemetryStages.toList() },
                context = mapOf(
                    "attempt" to attempt,
                    "failedStage" to currentStage.name,
                    "remoteHost" to extractTelemetryRemoteHost(settings.remoteUrl),
                ),
                error = error,
                errorCode = "GIT_SYNC_${currentStage.name}",
                secrets = secrets,
            )
            throw GitSyncException(message, error)
        }
    }
}

class GitSyncException(message: String, cause: Throwable) : Exception(message, cause)

internal fun importCommitWarning(error: Throwable): String =
    "本地提交未完成，稍后会重试。${gitUserReason(error)}"

internal fun syncFailureMessage(stage: GitSyncStage, error: Throwable): String {
    val summary = when (stage) {
        GitSyncStage.FETCH, GitSyncStage.PUSH -> "同步到远端失败，本机已有的表情仍保留"
        GitSyncStage.REBASE -> "无法合并本机与远端的表情仓更新"
        GitSyncStage.VALIDATE -> "同步后检查表情仓失败"
        GitSyncStage.PRECHECK -> "无法继续同步表情仓"
        GitSyncStage.STATUS, GitSyncStage.STAGE, GitSyncStage.COMMIT -> "同步时未能保存本地修改记录"
    }
    return "$summary。${gitUserReason(error)}"
}

private fun gitUserReason(error: Throwable): String =
    repositoryUserReason(error) ?: generateSequence(error, Throwable::cause).firstNotNullOfOrNull {
        val detail = it.message.orEmpty()
        when {
            it is UnknownHostException || it is ConnectException || it is SocketTimeoutException ->
                "请检查网络连接后重试"
            it is SSLException -> "无法验证远端服务器，请检查网络和仓库地址"
            it is org.eclipse.jgit.api.errors.TransportException &&
                ("not authorized" in detail || "not permitted" in detail || "Authentication is required" in detail) ->
                "远端拒绝访问，请检查仓库地址、访问令牌和权限"
            detail == "缺少 Git 作者名或邮箱，无法提交" -> "请在设置中填写提交者的姓名和邮箱"
            else -> null
        }
    } ?: "请在设置中导出诊断日志"
