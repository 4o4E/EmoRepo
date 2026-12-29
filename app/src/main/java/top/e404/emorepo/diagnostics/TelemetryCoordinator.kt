package top.e404.emorepo.diagnostics

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.encodeToString

/**
 * 遥测事件调度与聚合协调器：
 * - 失败 / 崩溃 / 兜底自校准事件：立即触发单条或顺带刷盘；
 * - 普通成功事件：落本地持久化队列，凑满 20 条、距上次发送满 10 分钟或切入后台时批量合并发送。
 */
internal class TelemetryCoordinator(
    private val endpoint: String,
    private val ingestKey: String,
    private val queueStore: TelemetryQueueStore,
    private val transport: TelemetryTransport,
    private val executor: Executor,
    private val isEnabled: () -> Boolean,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val batchTriggerCount: Int = DEFAULT_BATCH_TRIGGER_COUNT,
    private val batchMaxAgeMillis: Long = DEFAULT_BATCH_MAX_AGE_MILLIS,
    private val retryBackoffMillis: Long = DEFAULT_RETRY_BACKOFF_MILLIS,
) {
    private val configured: Boolean = endpoint.isNotBlank() && ingestKey.isNotBlank()
    private val flushRunning = AtomicBoolean(false)
    private val flushRequestedAgain = AtomicBoolean(false)
    private val lastFlushSuccessMs = AtomicLong(nowMillis())
    private val lastFailureAttemptMs = AtomicLong(0L)

    fun isActive(): Boolean = configured && isEnabled()

    /** 入队事件；当 persistOnly = true（例如未捕获崩溃现场）时仅同步落盘，不发起网络请求。 */
    fun enqueue(event: TelemetryEvent, persistOnly: Boolean = false) {
        if (!isActive()) return
        val serialized = encodeBounded(event) ?: return
        val pending = runCatching { queueStore.enqueue(serialized) }.getOrDefault(0)
        if (persistOnly || pending <= 0) return

        val immediate = event.shouldFlushImmediately()
        val ageExceeded = (nowMillis() - lastFlushSuccessMs.get()) >= batchMaxAgeMillis
        if (immediate || pending >= batchTriggerCount || ageExceeded) {
            scheduleFlush(bypassBackoff = immediate)
        }
    }

    private fun encodeBounded(event: TelemetryEvent): String? {
        val raw = runCatching { telemetryJson.encodeToString(event) }.getOrNull() ?: return null
        if (raw.toByteArray(Charsets.UTF_8).size <= TelemetryQueueStore.DEFAULT_MAX_SINGLE_EVENT_BYTES) {
            return raw
        }
        // 极端多字节堆栈超限时主动裁短堆栈，避免整条崩溃/错误记录被丢弃。
        val compact = event.copy(
            error = event.error?.copy(stackTrace = event.error.stackTrace?.take(8_000)),
        )
        return runCatching { telemetryJson.encodeToString(compact) }.getOrNull()
    }

    fun flushAsync(bypassBackoff: Boolean = false) {
        if (!isActive()) return
        if (queueStore.pendingCount() <= 0) return
        scheduleFlush(bypassBackoff = bypassBackoff)
    }

    private fun scheduleFlush(bypassBackoff: Boolean) {
        val now = nowMillis()
        val lastFail = lastFailureAttemptMs.get()
        if (!bypassBackoff && lastFail > 0L && (now - lastFail) < retryBackoffMillis) return
        if (!flushRunning.compareAndSet(false, true)) {
            if (bypassBackoff) flushRequestedAgain.set(true)
            return
        }
        executor.execute {
            try {
                drainQueueLocked()
            } finally {
                flushRunning.set(false)
                if (flushRequestedAgain.getAndSet(false) && isActive() && queueStore.pendingCount() > 0) {
                    scheduleFlush(bypassBackoff = true)
                }
            }
        }
    }

    private fun drainQueueLocked() {
        while (isActive()) {
            val batch = queueStore.peekBatch(
                maxCount = MAX_EVENTS_PER_REQUEST,
                maxBatchBytes = MAX_BATCH_BYTES,
            )
            if (batch.isEmpty()) break
            val payload = if (batch.size == 1) {
                batch.first()
            } else {
                buildString(batch.sumOf(String::length) + 32) {
                    append("{\"events\":[")
                    batch.forEachIndexed { index, item ->
                        if (index > 0) append(',')
                        append(item)
                    }
                    append("]}")
                }
            }
            when (transport.postBatch(endpoint, ingestKey, payload)) {
                TelemetryUploadResult.ACCEPTED -> {
                    queueStore.removeFirst(batch.size)
                    lastFlushSuccessMs.set(nowMillis())
                    lastFailureAttemptMs.set(0L)
                }
                TelemetryUploadResult.REJECTED_CLIENT_ERROR -> {
                    // 服务端明确判定格式或体积非法，丢弃该批避免阻塞后续上报
                    queueStore.removeFirst(batch.size)
                }
                TelemetryUploadResult.RETRYABLE_FAILURE -> {
                    lastFailureAttemptMs.set(nowMillis())
                    break
                }
            }
        }
    }

    companion object {
        const val DEFAULT_BATCH_TRIGGER_COUNT = 20
        const val DEFAULT_BATCH_MAX_AGE_MILLIS = 10L * 60L * 1000L
        const val DEFAULT_RETRY_BACKOFF_MILLIS = 30_000L
        const val MAX_EVENTS_PER_REQUEST = 50
        const val MAX_BATCH_BYTES = 110 * 1024
    }
}
