package top.e404.emorepo.protocol.usage

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import top.e404.emorepo.protocol.ProtocolException
import top.e404.emorepo.protocol.ProtocolNames

object UsageHistoryCodec {
    const val TYPE_EVENT = "event"
    const val TYPE_MONTH = "month"
    const val DETAIL_WINDOW_MILLIS = 30L * 24L * 60L * 60L * 1000L

    private val eventFieldNames = setOf("type", "package", "name", "time")
    private val monthFieldNames = setOf("type", "package", "name", "month", "count")
    private val integerPattern = Regex("[1-9][0-9]*")
    private val monthPattern = Regex("([0-9]{4})-(0[1-9]|1[0-2])")
    private val utcTimeZone: TimeZone = TimeZone.getTimeZone("UTC")
    private val gson: Gson = GsonBuilder()
        .disableHtmlEscaping()
        .setStrictness(Strictness.STRICT)
        .create()

    fun decode(content: String): UsageDeviceHistory {
        val months = mutableListOf<UsageMonthRecord>()
        val events = mutableListOf<UsageEventRecord>()
        content.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.removeSuffix("\r")
            if (line.isBlank()) return@forEachIndexed
            val lineNumber = index + 1
            val obj = parseObject(line, lineNumber)
            when (val type = obj.requireString("type", lineNumber)) {
                TYPE_MONTH -> {
                    validateAllowedFields(obj, monthFieldNames, lineNumber)
                    val record = UsageMonthRecord(
                        packageName = obj.requireString("package", lineNumber),
                        name = obj.requireString("name", lineNumber),
                        month = obj.requireString("month", lineNumber),
                        count = obj.requirePositiveLong("count", lineNumber),
                    )
                    validateMonth(record, "usage jsonl line $lineNumber")
                    months += record
                }
                TYPE_EVENT -> {
                    validateAllowedFields(obj, eventFieldNames, lineNumber)
                    val record = UsageEventRecord(
                        packageName = obj.requireString("package", lineNumber),
                        name = obj.requireString("name", lineNumber),
                        time = obj.requirePositiveLong("time", lineNumber),
                    )
                    validateEvent(record, "usage jsonl line $lineNumber")
                    events += record
                }
                else -> throw ProtocolException("usage jsonl line $lineNumber has unsupported type: $type")
            }
        }
        return canonicalize(UsageDeviceHistory(months = months, events = events))
    }

    fun encode(history: UsageDeviceHistory): String {
        val normalized = canonicalize(history)
        if (normalized.isEmpty) return ""
        val lines = ArrayList<String>(normalized.months.size + normalized.events.size)
        normalized.months.forEach { record ->
            val obj = JsonObject().apply {
                addProperty("type", TYPE_MONTH)
                addProperty("package", record.packageName)
                addProperty("name", record.name)
                addProperty("month", record.month)
                addProperty("count", record.count)
            }
            lines += gson.toJson(obj)
        }
        normalized.events.forEach { record ->
            val obj = JsonObject().apply {
                addProperty("type", TYPE_EVENT)
                addProperty("package", record.packageName)
                addProperty("name", record.name)
                addProperty("time", record.time)
            }
            lines += gson.toJson(obj)
        }
        return lines.joinToString(separator = "\n", postfix = "\n")
    }

    fun canonicalize(history: UsageDeviceHistory): UsageDeviceHistory {
        val mergedMonths = LinkedHashMap<Triple<String, String, String>, Long>()
        history.months.forEachIndexed { index, record ->
            validateMonth(record, "month record ${index + 1}")
            val key = Triple(record.month, record.packageName, record.name)
            mergedMonths[key] = (mergedMonths[key] ?: 0L) + record.count
        }
        val normalizedMonths = mergedMonths.entries
            .map { (key, count) ->
                UsageMonthRecord(
                    packageName = key.second,
                    name = key.third,
                    month = key.first,
                    count = count,
                )
            }
            .sortedWith(
                compareBy<UsageMonthRecord> { it.month }
                    .thenBy { it.packageName }
                    .thenBy { it.name },
            )

        val uniqueEvents = LinkedHashSet<UsageEventRecord>()
        history.events.forEachIndexed { index, record ->
            validateEvent(record, "event record ${index + 1}")
            uniqueEvents += record
        }
        val normalizedEvents = uniqueEvents.sortedWith(
            compareBy<UsageEventRecord> { it.time }
                .thenBy { it.packageName }
                .thenBy { it.name },
        )
        return UsageDeviceHistory(months = normalizedMonths, events = normalizedEvents)
    }

    /**
     * 仅对本设备文件执行本地降采样：
     * 将早于 `nowMillis - 30 天` 的 event 明细按 UTC 自然月累加折叠进 month 聚合行。
     */
    fun rollup(history: UsageDeviceHistory, nowMillis: Long): UsageDeviceHistory {
        val cutoff = nowMillis - DETAIL_WINDOW_MILLIS
        val monthCounts = LinkedHashMap<Triple<String, String, String>, Long>()
        history.months.forEach { record ->
            val key = Triple(record.month, record.packageName, record.name)
            monthCounts[key] = (monthCounts[key] ?: 0L) + record.count
        }
        val keptEvents = mutableListOf<UsageEventRecord>()
        history.events.forEach { event ->
            if (event.time < cutoff) {
                val month = formatUtcYearMonth(event.time)
                val key = Triple(month, event.packageName, event.name)
                monthCounts[key] = (monthCounts[key] ?: 0L) + 1L
            } else {
                keptEvents += event
            }
        }
        val rolledMonths = monthCounts.entries.map { (key, count) ->
            UsageMonthRecord(
                packageName = key.second,
                name = key.third,
                month = key.first,
                count = count,
            )
        }
        return canonicalize(UsageDeviceHistory(months = rolledMonths, events = keptEvents))
    }

    /**
     * 单设备文件的结构化三方合并：
     * event 按 (package, name, time) 取并集去重；month 按 (package, name, month) 取较大 count，
     * 保证单设备统计单调且严格幂等，不会在多次 rebase 时重复累加。
     */
    fun mergeConflict(local: UsageDeviceHistory, remote: UsageDeviceHistory): UsageDeviceHistory {
        val mergedMonths = LinkedHashMap<Triple<String, String, String>, Long>()
        (local.months + remote.months).forEach { record ->
            val key = Triple(record.month, record.packageName, record.name)
            val existing = mergedMonths[key]
            mergedMonths[key] = if (existing == null) record.count else maxOf(existing, record.count)
        }
        val months = mergedMonths.entries.map { (key, count) ->
            UsageMonthRecord(
                packageName = key.second,
                name = key.third,
                month = key.first,
                count = count,
            )
        }
        return canonicalize(UsageDeviceHistory(months = months, events = local.events + remote.events))
    }

    /** 合并同一设备改名前后的历史文件（不同文件间累加月计数、明细去重）。 */
    fun mergeForDeviceRename(first: UsageDeviceHistory, second: UsageDeviceHistory): UsageDeviceHistory =
        canonicalize(
            UsageDeviceHistory(
                months = first.months + second.months,
                events = first.events + second.events,
            ),
        )

    fun formatUtcYearMonth(epochMillis: Long): String {
        val calendar = Calendar.getInstance(utcTimeZone).apply {
            timeInMillis = epochMillis
        }
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH) + 1
        return String.format(Locale.ROOT, "%04d-%02d", year, month)
    }

    /** 返回 UTC 自然月月中（15 日 12:00:00 UTC）的 Unix 毫秒时间，用于跨月平滑衰减评分。 */
    fun utcMonthMidpointMillis(month: String): Long {
        val match = monthPattern.matchEntire(month)
            ?: throw ProtocolException("invalid month format: $month")
        val year = match.groupValues[1].toInt()
        val monthValue = match.groupValues[2].toInt()
        val calendar = Calendar.getInstance(utcTimeZone).apply {
            clear()
            set(year, monthValue - 1, 15, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return calendar.timeInMillis
    }

    private fun parseObject(line: String, lineNumber: Int): JsonObject {
        val element = try {
            val reader = JsonReader(StringReader(line)).apply {
                strictness = Strictness.STRICT
            }
            val parsed = JsonParser.parseReader(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw ProtocolException("usage jsonl line $lineNumber contains trailing data")
            }
            parsed
        } catch (error: ProtocolException) {
            throw error
        } catch (error: Exception) {
            throw ProtocolException("usage jsonl line $lineNumber is not valid JSON", error)
        }
        if (!element.isJsonObject) {
            throw ProtocolException("usage jsonl line $lineNumber must be a JSON object")
        }
        return element.asJsonObject
    }

    private fun validateAllowedFields(obj: JsonObject, allowed: Set<String>, lineNumber: Int) {
        val unknown = obj.keySet() - allowed
        if (unknown.isNotEmpty()) {
            throw ProtocolException(
                "usage jsonl line $lineNumber has unknown fields: ${unknown.sorted().joinToString()}",
            )
        }
    }

    private fun validateEvent(record: UsageEventRecord, location: String) {
        ProtocolNames.requireSafeSegment(record.packageName, "$location package")
        ProtocolNames.requireSafeSegment(record.name, "$location name")
        if (record.time <= 0L) {
            throw ProtocolException("$location time must be positive")
        }
    }

    private fun validateMonth(record: UsageMonthRecord, location: String) {
        ProtocolNames.requireSafeSegment(record.packageName, "$location package")
        ProtocolNames.requireSafeSegment(record.name, "$location name")
        if (!monthPattern.matches(record.month)) {
            throw ProtocolException("$location month must match YYYY-MM: ${record.month}")
        }
        if (record.count <= 0L) {
            throw ProtocolException("$location count must be positive")
        }
    }

    private fun JsonObject.requireString(name: String, lineNumber: Int): String {
        val value = get(name) ?: throw ProtocolException("usage jsonl line $lineNumber is missing $name")
        if (!value.isStringPrimitive()) {
            throw ProtocolException("usage jsonl line $lineNumber $name must be a string")
        }
        return value.asString
    }

    private fun JsonObject.requirePositiveLong(name: String, lineNumber: Int): Long {
        val value = get(name) ?: throw ProtocolException("usage jsonl line $lineNumber is missing $name")
        if (!value.isNumberPrimitive() || !integerPattern.matches(value.asString)) {
            throw ProtocolException("usage jsonl line $lineNumber $name must be a positive integer")
        }
        return try {
            value.asString.toLong()
        } catch (error: NumberFormatException) {
            throw ProtocolException("usage jsonl line $lineNumber $name is outside int64 range", error)
        }
    }

    private fun JsonElement.isStringPrimitive(): Boolean =
        isJsonPrimitive && asJsonPrimitive.isString

    private fun JsonElement.isNumberPrimitive(): Boolean =
        isJsonPrimitive && asJsonPrimitive.isNumber
}
