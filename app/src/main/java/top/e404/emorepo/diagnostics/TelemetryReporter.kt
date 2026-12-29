package top.e404.emorepo.diagnostics

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import top.e404.emorepo.BuildConfig
import top.e404.emorepo.config.SettingsStore

/**
 * 客户端全链路诊断与遥测上报入口（单例）。
 * 负责填充设备/应用/目标应用版本元数据、崩溃同步落盘以及按策略异步发送。
 */
object TelemetryReporter {
    private val initLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var coordinator: TelemetryCoordinator? = null

    @Volatile
    private var enabled: Boolean = true

    @Volatile
    private var installId: String? = null

    @Volatile
    private var appInfo: TelemetryAppInfo? = null

    @Volatile
    private var deviceInfo: TelemetryDeviceInfo? = null

    private val targetInfoCache = ConcurrentHashMap<String, TelemetryTargetInfo>()

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        if (coordinator == null) {
            synchronized(initLock) {
                if (coordinator == null) {
                    appContext = ctx
                    val store = SettingsStore(ctx)
                    enabled = store.load().telemetryEnabled
                    installId = store.loadOrCreateTelemetryInstallId()
                    val isDebuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    appInfo = TelemetryAppInfo(
                        versionName = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE,
                        debuggable = isDebuggable,
                    )
                    deviceInfo = TelemetryDeviceInfo(
                        androidApi = Build.VERSION.SDK_INT,
                        androidRelease = Build.VERSION.RELEASE.orEmpty(),
                        brand = Build.BRAND.orEmpty(),
                        manufacturer = Build.MANUFACTURER.orEmpty(),
                        model = Build.MODEL.orEmpty(),
                        abis = Build.SUPPORTED_ABIS.joinToString(","),
                    )
                    val queueStore = TelemetryQueueStore(File(ctx.filesDir, "logs/telemetry_queue.jsonl"))
                    val executor = Executors.newSingleThreadExecutor { runnable ->
                        Thread(runnable, "EmoRepo-Telemetry").apply { isDaemon = true }
                    }
                    coordinator = TelemetryCoordinator(
                        endpoint = BuildConfig.TELEMETRY_ENDPOINT,
                        ingestKey = BuildConfig.TELEMETRY_INGEST_KEY,
                        queueStore = queueStore,
                        transport = HttpTelemetryTransport,
                        executor = executor,
                        isEnabled = { enabled },
                    )
                }
            }
        }
        // 启动时自动补发上次未发出的崩溃或离线队列
        coordinator?.flushAsync(bypassBackoff = true)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) {
            coordinator?.flushAsync(bypassBackoff = true)
        }
    }

    fun isConfigured(): Boolean =
        BuildConfig.TELEMETRY_ENDPOINT.isNotBlank() && BuildConfig.TELEMETRY_INGEST_KEY.isNotBlank()

    fun onAppBackgrounded() {
        coordinator?.flushAsync(bypassBackoff = false)
    }

    fun record(
        category: String,
        outcome: String,
        channel: String? = null,
        targetPackage: String? = null,
        totalMs: Long? = null,
        stages: List<TelemetryStage> = emptyList(),
        context: Map<String, Any?> = emptyMap(),
        error: Throwable? = null,
        errorCode: String? = null,
        errorMessage: String? = null,
        errorType: String? = null,
        errorStackTrace: String? = null,
        secrets: Collection<String> = emptyList(),
    ) {
        val activeCoordinator = coordinator ?: return
        if (!activeCoordinator.isActive()) return
        val errorInfo = when {
            error != null -> TelemetryErrorInfo.fromThrowable(errorCode, error, secrets)
            errorCode != null || errorMessage != null || errorStackTrace != null || errorType != null ->
                TelemetryErrorInfo.fromParts(
                    code = errorCode,
                    type = errorType,
                    message = errorMessage,
                    stackTrace = errorStackTrace,
                    secrets = secrets,
                )
            else -> null
        }
        val event = TelemetryEvent(
            timestamp = diagnosticTimestamp(),
            installId = installId,
            category = category,
            outcome = outcome,
            channel = channel,
            app = appInfo,
            device = deviceInfo,
            target = resolveTargetInfo(targetPackage),
            totalMs = totalMs,
            stages = stages,
            context = sanitizeTelemetryMap(context, secrets),
            error = errorInfo,
        )
        activeCoordinator.enqueue(event, persistOnly = false)
    }

    /** 崩溃瞬间同步落盘待发队列（不阻塞崩溃进程退出，下次启动自动补发）。 */
    fun recordCrashSync(threadName: String, error: Throwable) {
        val activeCoordinator = coordinator ?: return
        if (!activeCoordinator.isActive()) return
        val event = TelemetryEvent(
            timestamp = diagnosticTimestamp(),
            installId = installId,
            category = TelemetryCategories.CRASH,
            outcome = TelemetryOutcomes.FAILURE,
            channel = "uncaught_exception",
            app = appInfo,
            device = deviceInfo,
            target = TelemetryTargetInfo(packageName = appContext?.packageName),
            context = sanitizeTelemetryMap(mapOf("crashedThread" to threadName)),
            error = TelemetryErrorInfo.fromThrowable("UNCAUGHT_EXCEPTION", error),
        )
        activeCoordinator.enqueue(event, persistOnly = true)
    }

    private fun resolveTargetInfo(packageName: String?): TelemetryTargetInfo? {
        val pkg = packageName?.takeIf(String::isNotBlank) ?: return null
        return targetInfoCache.computeIfAbsent(pkg) { targetPkg ->
            val ctx = appContext
            if (ctx == null) {
                TelemetryTargetInfo(packageName = targetPkg)
            } else {
                runCatching {
                    val info = ctx.packageManager.getPackageInfo(targetPkg, 0)
                    val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                        info.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        info.versionCode.toLong()
                    }
                    TelemetryTargetInfo(
                        packageName = targetPkg,
                        versionName = info.versionName,
                        versionCode = versionCode,
                    )
                }.getOrDefault(TelemetryTargetInfo(packageName = targetPkg))
            }
        }
    }
}
