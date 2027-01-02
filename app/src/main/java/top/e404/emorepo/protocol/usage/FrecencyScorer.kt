package top.e404.emorepo.protocol.usage

import kotlin.math.pow
import top.e404.emorepo.protocol.index.EmoticonRecord

data class FrecencyScore(
    val score: Double,
    val lastUsedTime: Long,
)

/**
 * 双半衰期连续指数衰减 Frecency 评分器：
 * - 7 天短期项 + 0.5 × 90 天长期项；
 * - 近 30 天明细按 5 分钟连发窗口折减防刷屏（首条 1.0，窗口内后续每条 0.25，单窗口上限 1.5）；
 * - 超 30 天月度聚合取该月 UTC 15 日 12:00 代入同一条衰减曲线，避免跨月分数跳变。
 */
object FrecencyScorer {
    const val SHORT_HALF_LIFE_DAYS = 7.0
    const val LONG_HALF_LIFE_DAYS = 90.0
    const val LONG_TERM_COEFFICIENT = 0.5
    const val BURST_WINDOW_MILLIS = 5L * 60L * 1000L
    const val BURST_FIRST_WEIGHT = 1.0
    const val BURST_FOLLOWUP_WEIGHT = 0.25
    const val BURST_WINDOW_CAP = 1.5
    private const val MILLIS_PER_DAY = 86_400_000.0

    fun decayWeight(nowMillis: Long, eventTimeMillis: Long): Double {
        val ageDays = ((nowMillis - eventTimeMillis).coerceAtLeast(0L)).toDouble() / MILLIS_PER_DAY
        val shortTerm = 2.0.pow(-ageDays / SHORT_HALF_LIFE_DAYS)
        val longTerm = LONG_TERM_COEFFICIENT * 2.0.pow(-ageDays / LONG_HALF_LIFE_DAYS)
        return shortTerm + longTerm
    }

    fun scoreAll(
        deviceHistories: Collection<UsageDeviceHistory>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Map<UsageKey, FrecencyScore> {
        val eventsByKey = LinkedHashMap<UsageKey, MutableList<Long>>()
        val monthsByKey = LinkedHashMap<UsageKey, MutableList<UsageMonthRecord>>()

        deviceHistories.forEach { history ->
            history.events.forEach { event ->
                val key = UsageKey(event.packageName, event.name)
                eventsByKey.getOrPut(key) { mutableListOf() } += event.time
            }
            history.months.forEach { month ->
                val key = UsageKey(month.packageName, month.name)
                monthsByKey.getOrPut(key) { mutableListOf() } += month
            }
        }

        val allKeys = LinkedHashSet<UsageKey>().apply {
            addAll(eventsByKey.keys)
            addAll(monthsByKey.keys)
        }
        val result = LinkedHashMap<UsageKey, FrecencyScore>(allKeys.size)
        for (key in allKeys) {
            var score = 0.0
            var lastUsedTime = 0L

            val times = eventsByKey[key]
            if (!times.isNullOrEmpty()) {
                times.sort()
                var windowStart = Long.MIN_VALUE
                var windowAccumulated = 0.0
                for (time in times) {
                    if (time > lastUsedTime) lastUsedTime = time
                    val effectiveWeight = if (
                        windowStart == Long.MIN_VALUE ||
                        time - windowStart > BURST_WINDOW_MILLIS
                    ) {
                        windowStart = time
                        windowAccumulated = BURST_FIRST_WEIGHT
                        BURST_FIRST_WEIGHT
                    } else {
                        val remaining = (BURST_WINDOW_CAP - windowAccumulated).coerceAtLeast(0.0)
                        val grant = minOf(BURST_FOLLOWUP_WEIGHT, remaining)
                        windowAccumulated += grant
                        grant
                    }
                    if (effectiveWeight > 0.0) {
                        score += effectiveWeight * decayWeight(nowMillis, time)
                    }
                }
            }

            val months = monthsByKey[key]
            if (!months.isNullOrEmpty()) {
                for (month in months) {
                    val midpoint = UsageHistoryCodec.utcMonthMidpointMillis(month.month)
                    if (midpoint > lastUsedTime) lastUsedTime = midpoint
                    score += month.count.toDouble() * decayWeight(nowMillis, midpoint)
                }
            }

            if (score > 0.0) {
                result[key] = FrecencyScore(score = score, lastUsedTime = lastUsedTime)
            }
        }
        return result
    }

    /**
     * 表情包展示层排序：按包内全部有效表情的 Frecency 总分降序，折叠包始终保持置底；
     * 普通区与折叠区各自按总分降序，同分及 0 分未用包严格保留根目录 index.jsonl 物理行序。
     */
    fun <T> rankPacks(
        packs: List<T>,
        nameOf: (T) -> String,
        collapsedOf: (T) -> Boolean,
        recordNamesOf: (T) -> Collection<String>,
        scores: Map<UsageKey, FrecencyScore>,
    ): List<T> {
        if (packs.size <= 1) return packs
        val packScores = HashMap<Int, Double>(packs.size)
        if (scores.isNotEmpty()) {
            packs.forEachIndexed { index, pack ->
                val packName = nameOf(pack)
                var total = 0.0
                for (recordName in recordNamesOf(pack)) {
                    total += scores[UsageKey(packName, recordName)]?.score ?: 0.0
                }
                if (total > 0.0) packScores[index] = total
            }
        }
        return packs
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<T>> { collapsedOf(it.value) }
                    .thenByDescending { packScores[it.index] ?: 0.0 }
                    .thenBy { it.index },
            )
            .map { it.value }
    }

    /**
     * 包内展示层排序：按 Frecency 降序，同分及 0 分未用项严格保留 index.jsonl 物理行序。
     */
    fun rankPackRecords(
        packName: String,
        records: List<EmoticonRecord>,
        scores: Map<UsageKey, FrecencyScore>,
    ): List<EmoticonRecord> {
        if (records.size <= 1 || scores.isEmpty()) return records
        return records
            .withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<EmoticonRecord>> { indexed ->
                    scores[UsageKey(packName, indexed.value.name)]?.score ?: 0.0
                }.thenBy { it.index },
            )
            .map { it.value }
    }

    /**
     * 顶部「常用表情」分组排序：仅保留得分 > 0 的有效项，按分数降序、最近时间倒序、键升序稳定排列。
     */
    fun <T> rankFrequentItems(
        items: List<T>,
        keyOf: (T) -> UsageKey,
        scores: Map<UsageKey, FrecencyScore>,
        limit: Int,
    ): List<T> {
        if (limit <= 0 || items.isEmpty() || scores.isEmpty()) return emptyList()
        return items
            .mapNotNull { item ->
                val key = keyOf(item)
                val frecency = scores[key] ?: return@mapNotNull null
                if (frecency.score <= 0.0) return@mapNotNull null
                Triple(item, key, frecency)
            }
            .sortedWith(
                compareByDescending<Triple<T, UsageKey, FrecencyScore>> { it.third.score }
                    .thenByDescending { it.third.lastUsedTime }
                    .thenBy { it.second },
            )
            .take(limit)
            .map { it.first }
    }
}
