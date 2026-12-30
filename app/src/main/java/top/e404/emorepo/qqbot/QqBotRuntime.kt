package top.e404.emorepo.qqbot

import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import top.e404.emorepo.config.SettingsStore
import top.e404.emorepo.diagnostics.DiagnosticLogger
import top.e404.emorepo.diagnostics.DiagnosticSanitizer
import top.e404.emorepo.git.GitSyncExecutor
import top.e404.emorepo.git.GitSyncScheduler
import top.e404.emorepo.ipc.EmoRepoIpcContract
import top.e404.emorepo.overlay.EmoRepoAccessibilityService
import top.e404.emorepo.repository.EmoticonRepository

enum class QqBotRuntimePhase {
    STOPPED,
    WAITING_ACCESSIBILITY,
    CONNECTING,
    RUNNING,
    ERROR,
}

data class QqBotRuntimeState(
    val enabled: Boolean = false,
    val phase: QqBotRuntimePhase = QqBotRuntimePhase.STOPPED,
    val activeHost: QqBotKeepAliveMode? = null,
    val botUsername: String? = null,
    val pendingPairingCode: String? = null,
    val paired: Boolean = false,
    val lastError: String? = null,
)

/**
 * EmoRepo 内置 QQ 官方机器人单例运行时协调器：
 * - 关闭状态下完全不初始化 OkHttp、WebSocket 或协程作用域（零开销）；
 * - Keystore 解密、仓库扫描校验与网关建连全部在后台 IO 协程执行，绝不阻塞主线程；
 * - 按用户自选保活模式在「随无障碍服务」与「独立前台服务」间平滑切换，配置校验失败时自动停止残留前台服务。
 */
object QqBotRuntime {
    private val lock = Any()
    private val sessionEpoch = AtomicLong(0L)
    private val mutableState = MutableStateFlow(QqBotRuntimeState())
    val state: StateFlow<QqBotRuntimeState> = mutableState.asStateFlow()

    private var activeSession: ActiveBotSession? = null
    private var foregroundServiceRunning = false

    /**
     * 进程创建时只恢复无障碍宿主（不从可能处于后台的 Application.onCreate 盲目拉起前台服务，
     * 避免 Android 12+ WorkManager 后台唤醒时触发 ForegroundServiceStartNotAllowedException）。
     */
    fun onAppProcessStarted(context: Context) {
        val appContext = context.applicationContext
        val botSettings = QqBotSettingsStore(appContext).load()
        if (!botSettings.enabled) return
        if (botSettings.keepAliveMode == QqBotKeepAliveMode.ACCESSIBILITY_SERVICE) {
            if (EmoRepoAccessibilityService.isRunning()) {
                onAccessibilityConnected(appContext)
            } else {
                mutableState.value = QqBotRuntimeState(
                    enabled = true,
                    phase = QqBotRuntimePhase.WAITING_ACCESSIBILITY,
                    paired = isAlreadyAuthorized(appContext, botSettings),
                )
            }
        }
    }

    /**
     * Activity 进入前台时，若用户启用了前台服务模式且服务尚未运行，则合法拉起前台服务。
     */
    fun onAppForegrounded(context: Context) {
        val appContext = context.applicationContext
        val botSettings = QqBotSettingsStore(appContext).load()
        if (!botSettings.enabled) return
        if (botSettings.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
            val running = synchronized(lock) { foregroundServiceRunning && activeSession != null }
            if (!running) {
                reconcile(appContext)
            }
        }
    }

    fun onAccessibilityConnected(context: Context) {
        val appContext = context.applicationContext
        val botSettings = QqBotSettingsStore(appContext).load()
        if (!botSettings.enabled || botSettings.keepAliveMode != QqBotKeepAliveMode.ACCESSIBILITY_SERVICE) {
            return
        }
        startSessionAsync(appContext, QqBotKeepAliveMode.ACCESSIBILITY_SERVICE)
    }

    fun onAccessibilityDisconnected() {
        synchronized(lock) {
            if (activeSession?.host == QqBotKeepAliveMode.ACCESSIBILITY_SERVICE) {
                sessionEpoch.incrementAndGet()
                stopSessionInternal()
                mutableState.value = QqBotRuntimeState(
                    enabled = mutableState.value.enabled,
                    phase = QqBotRuntimePhase.WAITING_ACCESSIBILITY,
                    paired = mutableState.value.paired,
                )
            }
        }
    }

    internal fun onForegroundServiceStarted(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            foregroundServiceRunning = true
        }
        val botSettings = QqBotSettingsStore(appContext).load()
        if (!botSettings.enabled || botSettings.keepAliveMode != QqBotKeepAliveMode.FOREGROUND_SERVICE) {
            stopForegroundService(appContext)
            return
        }
        startSessionAsync(appContext, QqBotKeepAliveMode.FOREGROUND_SERVICE)
    }

    internal fun onForegroundServiceDestroyed() {
        synchronized(lock) {
            foregroundServiceRunning = false
            if (activeSession?.host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                sessionEpoch.incrementAndGet()
                stopSessionInternal()
                mutableState.value = mutableState.value.copy(
                    phase = QqBotRuntimePhase.STOPPED,
                    activeHost = null,
                    pendingPairingCode = null,
                )
            }
        }
    }

    /**
     * 按最新持久化配置同步运行时状态：
     * - 关闭总开关：立刻停止会话、停止前台服务、清理内存配对码；
     * - 前台服务模式：启动或重启前台服务；
     * - 无障碍模式：停止前台服务，无障碍在线时立即运行，否则进入等待无障碍状态。
     */
    fun reconcile(context: Context) {
        val appContext = context.applicationContext
        val botSettings = QqBotSettingsStore(appContext).load()
        if (!botSettings.enabled) {
            synchronized(lock) {
                sessionEpoch.incrementAndGet()
                stopSessionInternal()
            }
            stopForegroundService(appContext)
            mutableState.value = QqBotRuntimeState(
                enabled = false,
                phase = QqBotRuntimePhase.STOPPED,
                paired = isAlreadyAuthorized(appContext, botSettings),
            )
            return
        }

        when (botSettings.keepAliveMode) {
            QqBotKeepAliveMode.FOREGROUND_SERVICE -> {
                val alreadyForeground = synchronized(lock) { foregroundServiceRunning }
                if (alreadyForeground) {
                    startSessionAsync(appContext, QqBotKeepAliveMode.FOREGROUND_SERVICE)
                } else {
                    synchronized(lock) {
                        sessionEpoch.incrementAndGet()
                        stopSessionInternal()
                    }
                    startForegroundService(appContext)
                }
            }

            QqBotKeepAliveMode.ACCESSIBILITY_SERVICE -> {
                stopForegroundService(appContext)
                if (EmoRepoAccessibilityService.isRunning()) {
                    startSessionAsync(appContext, QqBotKeepAliveMode.ACCESSIBILITY_SERVICE)
                } else {
                    synchronized(lock) {
                        sessionEpoch.incrementAndGet()
                        stopSessionInternal()
                    }
                    mutableState.value = QqBotRuntimeState(
                        enabled = true,
                        phase = QqBotRuntimePhase.WAITING_ACCESSIBILITY,
                        paired = isAlreadyAuthorized(appContext, botSettings),
                    )
                }
            }
        }
    }

    /**
     * 主线程仅递增代次、关闭旧会话并置 CONNECTING；Keystore 解密、仓库扫描校验和网络建连全部在 IO 协程完成。
     */
    private fun startSessionAsync(appContext: Context, host: QqBotKeepAliveMode) {
        val epoch: Long
        val bootstrapScope: CoroutineScope
        val rawBotSettings = QqBotSettingsStore(appContext).load()
        synchronized(lock) {
            epoch = sessionEpoch.incrementAndGet()
            stopSessionInternal()
            bootstrapScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            activeSession = ActiveBotSession(
                epoch = epoch,
                host = host,
                scope = bootstrapScope,
                apiClient = null,
                processor = null,
                gateway = null,
            )
        }
        mutableState.value = QqBotRuntimeState(
            enabled = true,
            phase = QqBotRuntimePhase.CONNECTING,
            activeHost = host,
            paired = isAlreadyAuthorized(appContext, rawBotSettings),
            lastError = null,
        )
        if (host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
            QqBotForegroundService.updateNotification(appContext, mutableState.value)
        }

        bootstrapScope.launch {
            val settingsStore = QqBotSettingsStore(appContext)
            val secretStore = KeystoreQqBotSecretStore(appContext)
            val appSettings = SettingsStore(appContext).load()
            val latestBotSettings = settingsStore.load()
            val secret = runCatching { secretStore.read() }.getOrNull().orEmpty()
            val repositoryDirectory = File(appContext.filesDir, "repository")
            val repository = EmoticonRepository(repositoryDirectory)
            val existingPacks = runCatching { repository.listPacks().map { it.name }.toSet() }.getOrDefault(emptySet())

            val validSettings = try {
                latestBotSettings.validateForActivation(
                    hasSecret = secret.isNotBlank(),
                    setupComplete = appSettings.setupComplete && File(repositoryDirectory, ".git").isDirectory,
                    existingPackNames = existingPacks,
                )
            } catch (error: Exception) {
                val message = error.message ?: "QQ 机器人配置校验失败"
                DiagnosticLogger.warn("qqbot_runtime", "activation_rejected", message = message)
                synchronized(lock) {
                    if (sessionEpoch.get() != epoch) return@launch
                    stopSessionInternal()
                }
                mutableState.value = QqBotRuntimeState(
                    enabled = true,
                    phase = QqBotRuntimePhase.ERROR,
                    activeHost = null,
                    paired = isAlreadyAuthorized(appContext, latestBotSettings),
                    lastError = message,
                )
                // 配置不可自恢复（如默认表情包被删除），自动撤掉残留前台服务通知
                if (host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                    stopForegroundService(appContext)
                }
                return@launch
            }

            if (sessionEpoch.get() != epoch) return@launch

            val pairing = QqBotPairingSession(
                allowedOpenids = validSettings.parsedAllowedOpenids(),
                savedPairedOpenid = settingsStore.loadPairedUserOpenid(),
                persistPairedOpenid = { openid -> settingsStore.savePairedUserOpenid(openid) },
            )
            val secrets = listOf(secret)
            val apiClient = OkHttpQqBotApiClient(
                appId = validSettings.appId,
                appSecret = secret,
            )
            val processor = QqBotProcessor(
                settings = validSettings,
                pairing = pairing,
                repository = repository,
                transport = apiClient,
                scope = bootstrapScope,
                secrets = secrets,
                syncRunner = { commitMessage ->
                    GitSyncExecutor(appContext).run(commitMessageOverride = commitMessage)
                },
                onLocalRepositoryChanged = {
                    appContext.contentResolver.notifyChange(EmoRepoIpcContract.REVISION_URI, null)
                },
                onPairedChanged = {
                    if (sessionEpoch.get() == epoch) {
                        mutableState.value = mutableState.value.copy(
                            pendingPairingCode = pairing.pendingPairingCode(),
                            paired = pairing.isPaired(),
                        )
                        if (host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                            QqBotForegroundService.updateNotification(appContext, mutableState.value)
                        }
                    }
                },
                onActivityError = { message ->
                    if (sessionEpoch.get() == epoch) {
                        mutableState.value = mutableState.value.copy(lastError = message)
                    }
                },
                onSyncFailedForRetry = {
                    GitSyncScheduler.requestAfterModification(appContext)
                },
            )
            val gateway = QqBotGatewayClient(
                apiClient = apiClient,
                scope = bootstrapScope,
                secrets = secrets,
                onStatusChanged = { connected, botUsername, error ->
                    if (sessionEpoch.get() != epoch) return@QqBotGatewayClient
                    val phase = when {
                        connected -> QqBotRuntimePhase.RUNNING
                        !error.isNullOrBlank() -> QqBotRuntimePhase.ERROR
                        else -> QqBotRuntimePhase.CONNECTING
                    }
                    mutableState.value = QqBotRuntimeState(
                        enabled = true,
                        phase = phase,
                        activeHost = host,
                        botUsername = botUsername ?: mutableState.value.botUsername,
                        pendingPairingCode = pairing.pendingPairingCode(),
                        paired = pairing.isPaired(),
                        lastError = error,
                    )
                    if (host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                        QqBotForegroundService.updateNotification(appContext, mutableState.value)
                    }
                },
                onC2cMessage = { event -> processor.handleMessage(event) },
            )

            val attached = synchronized(lock) {
                if (sessionEpoch.get() != epoch) {
                    false
                } else {
                    activeSession = ActiveBotSession(
                        epoch = epoch,
                        host = host,
                        scope = bootstrapScope,
                        apiClient = apiClient,
                        processor = processor,
                        gateway = gateway,
                    )
                    true
                }
            }
            if (!attached) {
                runCatching { processor.close() }
                runCatching { apiClient.close() }
                return@launch
            }

            mutableState.value = mutableState.value.copy(
                pendingPairingCode = pairing.pendingPairingCode(),
                paired = pairing.isPaired(),
            )
            if (host == QqBotKeepAliveMode.FOREGROUND_SERVICE) {
                QqBotForegroundService.updateNotification(appContext, mutableState.value)
            }
            gateway.start()
        }
    }

    private fun stopSessionInternal() {
        val current = activeSession ?: return
        activeSession = null
        runCatching { current.gateway?.stop() }
        runCatching { current.processor?.close() }
        runCatching { current.scope.cancel() }
        runCatching { current.apiClient?.close() }
    }

    private fun startForegroundService(context: Context) {
        val intent = Intent(context, QqBotForegroundService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (error: Exception) {
            val safeError = DiagnosticSanitizer.mostSpecificMessage(error)
            DiagnosticLogger.error("qqbot_runtime", "start_foreground_failed", message = safeError, error = error)
            mutableState.value = mutableState.value.copy(
                enabled = true,
                phase = QqBotRuntimePhase.ERROR,
                lastError = "无法启动前台服务：$safeError",
            )
        }
    }

    private fun stopForegroundService(context: Context) {
        runCatching { context.stopService(Intent(context, QqBotForegroundService::class.java)) }
    }

    private fun isAlreadyAuthorized(context: Context, settings: QqBotSettings): Boolean {
        if (settings.parsedAllowedOpenids().isNotEmpty()) return true
        return QqBotSettingsStore(context).loadPairedUserOpenid() != null
    }

    private data class ActiveBotSession(
        val epoch: Long,
        val host: QqBotKeepAliveMode,
        val scope: CoroutineScope,
        val apiClient: OkHttpQqBotApiClient?,
        val processor: QqBotProcessor?,
        val gateway: QqBotGatewayClient?,
    )
}
