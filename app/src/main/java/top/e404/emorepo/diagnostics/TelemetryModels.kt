package top.e404.emorepo.diagnostics

import android.os.SystemClock
import java.net.URI
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object TelemetryCategories {
    const val OVERLAY_SEND = "overlay_send"
    const val QQ_HOOK = "qq_hook"
    const val GIT_SYNC = "git_sync"
    const val CRASH = "crash"
    const val APP_ERROR = "app_error"
}

object TelemetryOutcomes {
    const val SUCCESS = "success"
    const val FALLBACK_SUCCESS = "fallback_success"
    const val FAILURE = "failure"
}

@Serializable
data class TelemetryAppInfo(
    val versionName: String,
    val versionCode: Int,
    val debuggable: Boolean,
)

@Serializable
data class TelemetryDeviceInfo(
    val androidApi: Int,
    val androidRelease: String,
    val brand: String,
    val manufacturer: String,
    val model: String,
    val abis: String,
)

@Serializable
data class TelemetryTargetInfo(
    val packageName: String? = null,
    val versionName: String? = null,
    val versionCode: Long? = null,
)

@Serializable
data class TelemetryStage(
    val name: String,
    val outcome: String,
    val durationMs: Long? = null,
    val offsetMs: Long? = null,
    val detail: Map<String, String> = emptyMap(),
)

@Serializable
data class TelemetryErrorInfo(
    val code: String? = null,
    val type: String? = null,
    val message: String? = null,
    val causeChain: List<String> = emptyList(),
    val stackTrace: String? = null,
) {
    companion object {
        private const val MAXIMUM_MESSAGE_CHARS = 2_000
        private const val MAXIMUM_STACK_CHARS = 16_000

        fun fromThrowable(
            code: String?,
            error: Throwable,
            secrets: Collection<String> = emptyList(),
        ): TelemetryErrorInfo {
            val causes = generateSequence(error) { current -> current.cause }
                .take(16)
                .map { item ->
                    val name = item.javaClass.name
                    val msg = DiagnosticSanitizer.sanitize(item.message, secrets)
                        ?.take(500)
                        ?.takeIf(String::isNotBlank)
                    if (msg == null) name else "$name: $msg"
                }
                .toList()
            val sanitizedStack = DiagnosticSanitizer.sanitize(error.stackTraceToString(), secrets)
                ?.take(MAXIMUM_STACK_CHARS)
            return TelemetryErrorInfo(
                code = code?.take(80),
                type = error.javaClass.name.take(240),
                message = DiagnosticSanitizer.sanitize(error.message, secrets)?.take(MAXIMUM_MESSAGE_CHARS),
                causeChain = causes,
                stackTrace = sanitizedStack,
            )
        }

        fun fromParts(
            code: String? = null,
            type: String? = null,
            message: String? = null,
            stackTrace: String? = null,
            secrets: Collection<String> = emptyList(),
        ): TelemetryErrorInfo = TelemetryErrorInfo(
            code = code?.take(80),
            type = type?.take(240),
            message = DiagnosticSanitizer.sanitize(message, secrets)?.take(MAXIMUM_MESSAGE_CHARS),
            stackTrace = DiagnosticSanitizer.sanitize(stackTrace, secrets)?.take(MAXIMUM_STACK_CHARS),
        )
    }
}

@Serializable
data class TelemetryEvent(
    val timestamp: String,
    val installId: String? = null,
    val category: String,
    val outcome: String,
    val channel: String? = null,
    val app: TelemetryAppInfo? = null,
    val device: TelemetryDeviceInfo? = null,
    val target: TelemetryTargetInfo? = null,
    val totalMs: Long? = null,
    val stages: List<TelemetryStage> = emptyList(),
    val context: Map<String, String> = emptyMap(),
    val error: TelemetryErrorInfo? = null,
) {
    /** 失败、崩溃或触发兜底校准的事件需要立即上报，普通成功事件走批量聚合。 */
    fun shouldFlushImmediately(): Boolean =
        outcome == TelemetryOutcomes.FAILURE ||
            outcome == TelemetryOutcomes.FALLBACK_SUCCESS ||
            category == TelemetryCategories.CRASH
}

/** 轻量线程安全阶段记录器，用于在单次多阶段任务中按顺序记录每步耗时与关键调试参数。 */
class TelemetryStageRecorder(
    private val startedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val lock = Any()
    private val recorded = mutableListOf<TelemetryStage>()
    private var lastMarkMs: Long = startedAtElapsedMs

    fun record(
        name: String,
        outcome: String = TelemetryOutcomes.SUCCESS,
        durationMs: Long? = null,
        detail: Map<String, Any?> = emptyMap(),
        secrets: Collection<String> = emptyList(),
    ) {
        synchronized(lock) {
            val now = clock()
            val offset = (now - startedAtElapsedMs).coerceAtLeast(0L)
            val computedDuration = durationMs ?: (now - lastMarkMs).coerceAtLeast(0L)
            lastMarkMs = now
            recorded += TelemetryStage(
                name = name.take(80),
                outcome = outcome.take(32),
                durationMs = computedDuration,
                offsetMs = offset,
                detail = sanitizeTelemetryMap(detail, secrets),
            )
        }
    }

    fun snapshot(): List<TelemetryStage> = synchronized(lock) { recorded.toList() }

    fun totalElapsedMs(): Long = (clock() - startedAtElapsedMs).coerceAtLeast(0L)
}

internal val telemetryJson = Json {
    encodeDefaults = false
    ignoreUnknownKeys = true
}

internal fun sanitizeTelemetryMap(
    raw: Map<String, Any?>,
    secrets: Collection<String> = emptyList(),
): Map<String, String> = buildMap {
    for ((key, value) in raw) {
        if (value == null) continue
        val safeKey = key.trim().take(64)
        if (safeKey.isEmpty()) continue
        val safeValue = DiagnosticSanitizer.sanitize(value.toString(), secrets)
            ?.take(500)
            .orEmpty()
        if (safeValue.isNotEmpty()) {
            put(safeKey, safeValue)
        }
    }
}

/** 仅提取远端 HTTPS 仓库的主机名（不暴露私有仓库路径或用户名）。 */
internal fun extractTelemetryRemoteHost(remoteUrl: String?): String? = runCatching {
    remoteUrl?.trim()?.takeIf(String::isNotEmpty)?.let { URI(it).host }
}.getOrNull()
