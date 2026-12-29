package top.e404.emorepo.diagnostics

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 持久化 JSONL 待上报队列（每行一条已序列化且脱敏的 TelemetryEvent JSON）。
 * 队列有容量上限，防止长期断网导致本地存储无限增长；裁剪时优先丢弃最旧的普通成功事件。
 */
internal class TelemetryQueueStore(
    private val queueFile: File,
    private val maxQueuedEvents: Int = DEFAULT_MAX_QUEUED_EVENTS,
    private val maxSingleEventBytes: Int = DEFAULT_MAX_SINGLE_EVENT_BYTES,
) {
    private val lock = Any()

    fun enqueue(eventJson: String): Int = synchronized(lock) {
        val singleLine = eventJson.replace('\n', ' ').replace('\r', ' ').trim()
        if (singleLine.isEmpty()) return readLinesLocked().size
        val bounded = if (singleLine.toByteArray(StandardCharsets.UTF_8).size <= maxSingleEventBytes) {
            singleLine
        } else {
            // 超大条目兜底截断保护（正常情况已在构造 TelemetryErrorInfo 时限制堆栈长度）。
            return readLinesLocked().size
        }
        queueFile.parentFile?.mkdirs()
        val lines = readLinesLocked().toMutableList()
        lines += bounded
        if (lines.size > maxQueuedEvents) {
            trimToLimit(lines)
            writeLinesAtomicallyLocked(lines)
        } else {
            queueFile.appendText(bounded + "\n", StandardCharsets.UTF_8)
        }
        lines.size
    }

    fun peekBatch(maxCount: Int, maxBatchBytes: Int): List<String> = synchronized(lock) {
        val lines = readLinesLocked()
        if (lines.isEmpty()) return emptyList()
        val result = mutableListOf<String>()
        // 预留 {"events":[...]} 包装与逗号开销
        var usedBytes = 24
        for (line in lines) {
            if (result.size >= maxCount) break
            val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size + 1
            if (result.isNotEmpty() && usedBytes + lineBytes > maxBatchBytes) break
            result += line
            usedBytes += lineBytes
        }
        result
    }

    fun removeFirst(count: Int): Int = synchronized(lock) {
        if (count <= 0) return readLinesLocked().size
        val lines = readLinesLocked()
        if (lines.isEmpty()) return 0
        val remaining = if (count >= lines.size) emptyList() else lines.drop(count)
        writeLinesAtomicallyLocked(remaining)
        remaining.size
    }

    fun pendingCount(): Int = synchronized(lock) { readLinesLocked().size }

    fun clear() = synchronized(lock) {
        if (queueFile.exists()) queueFile.delete()
    }

    private fun readLinesLocked(): List<String> {
        if (!queueFile.isFile) return emptyList()
        return runCatching {
            queueFile.readLines(StandardCharsets.UTF_8).filter(String::isNotBlank)
        }.getOrDefault(emptyList())
    }

    private fun trimToLimit(lines: MutableList<String>) {
        // 优先丢弃最旧的普通成功事件，尽量保留失败与崩溃现场
        while (lines.size > maxQueuedEvents) {
            val successIdx = lines.indexOfFirst { line ->
                line.contains("\"outcome\":\"success\"") && !line.contains("\"category\":\"crash\"")
            }
            if (successIdx >= 0) {
                lines.removeAt(successIdx)
            } else {
                lines.removeAt(0)
            }
        }
    }

    private fun writeLinesAtomicallyLocked(lines: List<String>) {
        queueFile.parentFile?.mkdirs()
        if (lines.isEmpty()) {
            queueFile.delete()
            return
        }
        val tmp = File(queueFile.parentFile, "${queueFile.name}.tmp")
        tmp.writeText(lines.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
        if (!tmp.renameTo(queueFile)) {
            queueFile.writeText(lines.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        const val DEFAULT_MAX_QUEUED_EVENTS = 200
        const val DEFAULT_MAX_SINGLE_EVENT_BYTES = 96 * 1024
    }
}
