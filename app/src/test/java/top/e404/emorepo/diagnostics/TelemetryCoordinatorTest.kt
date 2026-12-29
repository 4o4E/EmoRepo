package top.e404.emorepo.diagnostics

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryCoordinatorTest {
    private val directExecutor = Executor { command -> command.run() }

    @Test
    fun `batches normal successes until threshold and flushes in one request`() {
        val dir = Files.createTempDirectory("telemetry-batch").toFile()
        val store = TelemetryQueueStore(File(dir, "queue.jsonl"))
        val sentPayloads = mutableListOf<String>()
        var clock = 1_000L
        val coordinator = TelemetryCoordinator(
            endpoint = "https://example.invalid/v1/reports",
            ingestKey = "test-key",
            queueStore = store,
            transport = TelemetryTransport { _, _, payload ->
                sentPayloads += payload
                TelemetryUploadResult.ACCEPTED
            },
            executor = directExecutor,
            isEnabled = { true },
            nowMillis = { clock },
            batchTriggerCount = 3,
            batchMaxAgeMillis = 600_000L,
        )

        coordinator.enqueue(sampleEvent(TelemetryOutcomes.SUCCESS, "e1"))
        coordinator.enqueue(sampleEvent(TelemetryOutcomes.SUCCESS, "e2"))
        assertEquals(0, sentPayloads.size)
        assertEquals(2, store.pendingCount())

        // 第 3 条到达批量阈值，合并为单次数组请求发出并清空队列
        coordinator.enqueue(sampleEvent(TelemetryOutcomes.SUCCESS, "e3"))
        assertEquals(1, sentPayloads.size)
        assertTrue(sentPayloads.single().startsWith("{\"events\":["))
        assertEquals(0, store.pendingCount())
    }

    @Test
    fun `flushes failures and fallback successes immediately and persists crashes for next startup`() {
        val dir = Files.createTempDirectory("telemetry-immediate").toFile()
        val store = TelemetryQueueStore(File(dir, "queue.jsonl"))
        val sentPayloads = mutableListOf<String>()
        val coordinator = TelemetryCoordinator(
            endpoint = "https://example.invalid/v1/reports",
            ingestKey = "test-key",
            queueStore = store,
            transport = TelemetryTransport { _, _, payload ->
                sentPayloads += payload
                TelemetryUploadResult.ACCEPTED
            },
            executor = directExecutor,
            isEnabled = { true },
            batchTriggerCount = 20,
        )

        // 失败事件立即触发单条上报
        coordinator.enqueue(sampleEvent(TelemetryOutcomes.FAILURE, "fail1"))
        assertEquals(1, sentPayloads.size)
        assertFalse(sentPayloads.first().startsWith("{\"events\":["))
        assertEquals(0, store.pendingCount())

        // 兜底校准成功事件同样立即上报
        coordinator.enqueue(sampleEvent(TelemetryOutcomes.FALLBACK_SUCCESS, "fallback1"))
        assertEquals(2, sentPayloads.size)

        // 崩溃事件仅同步落盘不发请求，重启后 flushAsync 补发
        coordinator.enqueue(
            sampleEvent(TelemetryOutcomes.FAILURE, "crash1", category = TelemetryCategories.CRASH),
            persistOnly = true,
        )
        assertEquals(2, sentPayloads.size)
        assertEquals(1, store.pendingCount())

        coordinator.flushAsync(bypassBackoff = true)
        assertEquals(3, sentPayloads.size)
        assertEquals(0, store.pendingCount())
    }

    @Test
    fun `respects disabled switch and preserves failure events when queue trims`() {
        val dir = Files.createTempDirectory("telemetry-trim").toFile()
        val store = TelemetryQueueStore(File(dir, "queue.jsonl"), maxQueuedEvents = 3)
        var enabled = false
        val sentPayloads = mutableListOf<String>()
        val coordinator = TelemetryCoordinator(
            endpoint = "https://example.invalid/v1/reports",
            ingestKey = "test-key",
            queueStore = store,
            transport = TelemetryTransport { _, _, payload ->
                sentPayloads += payload
                TelemetryUploadResult.ACCEPTED
            },
            executor = directExecutor,
            isEnabled = { enabled },
            batchTriggerCount = 20,
        )

        coordinator.enqueue(sampleEvent(TelemetryOutcomes.FAILURE, "dropped_when_disabled"))
        assertEquals(0, store.pendingCount())
        assertEquals(0, sentPayloads.size)

        enabled = true
        // 连续写入 1 条失败 + 3 条成功，超出容量 3 时优先保留失败条目
        store.enqueue(telemetryJson.encodeToString(TelemetryEvent.serializer(), sampleEvent(TelemetryOutcomes.FAILURE, "keep_fail")))
        store.enqueue(telemetryJson.encodeToString(TelemetryEvent.serializer(), sampleEvent(TelemetryOutcomes.SUCCESS, "ok_1")))
        store.enqueue(telemetryJson.encodeToString(TelemetryEvent.serializer(), sampleEvent(TelemetryOutcomes.SUCCESS, "ok_2")))
        store.enqueue(telemetryJson.encodeToString(TelemetryEvent.serializer(), sampleEvent(TelemetryOutcomes.SUCCESS, "ok_3")))

        val kept = store.peekBatch(10, 100_000)
        assertEquals(3, kept.size)
        assertTrue(kept.any { it.contains("keep_fail") })
        assertFalse(kept.any { it.contains("ok_1") })
    }

    @Test
    fun `redacts tokens emails and full remote paths while preserving complete cause chain`() {
        val rootCause = IllegalStateException("auth failed for https://user:secret@github.com/4o4E/private.git?a=1 token=ghp_super_secret")
        val wrapped = RuntimeException("push failed by alice@example.com", rootCause)
        val errorInfo = TelemetryErrorInfo.fromThrowable(
            code = "GIT_SYNC_PUSH",
            error = wrapped,
            secrets = listOf("ghp_super_secret"),
        )
        assertEquals("GIT_SYNC_PUSH", errorInfo.code)
        assertEquals(2, errorInfo.causeChain.size)
        assertTrue(errorInfo.stackTrace.orEmpty().contains("IllegalStateException"))
        assertFalse(errorInfo.stackTrace.orEmpty().contains("ghp_super_secret"))
        assertFalse(errorInfo.stackTrace.orEmpty().contains("alice@example.com"))
        assertEquals("github.com", extractTelemetryRemoteHost("https://github.com/4o4E/private-repo.git"))

        var tick = 100L
        val recorder = TelemetryStageRecorder(startedAtElapsedMs = 100L, clock = { tick })
        tick = 180L
        recorder.record("step1", detail = mapOf("email" to "bob@example.com", "gridTop" to 288))
        val stage = recorder.snapshot().single()
        assertEquals(80L, stage.durationMs)
        assertEquals(80L, stage.offsetMs)
        assertEquals("[邮箱已隐藏]", stage.detail["email"])
        assertEquals("288", stage.detail["gridTop"])
    }

    private fun sampleEvent(
        outcome: String,
        channel: String,
        category: String = TelemetryCategories.OVERLAY_SEND,
    ) = TelemetryEvent(
        timestamp = "2026-12-29T08:00:00Z",
        installId = "install-1",
        category = category,
        outcome = outcome,
        channel = channel,
        totalMs = 123L,
    )
}
