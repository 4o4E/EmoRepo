package top.e404.emorepo.protocol.search

import com.github.promeg.pinyinhelper.Pinyin
import java.util.Locale
import top.e404.emorepo.protocol.ProtocolNames

/**
 * 搜索匹配优先级（ordinal 越小优先级越高）：
 * 面板搜索优先展示 label 命中，再展示仅包名命中；输入框联想仅使用 LABEL_* 分级。
 */
enum class SearchMatchTier {
    LABEL_EXACT,
    LABEL_PREFIX,
    LABEL_CONTAINS,
    PACK_EXACT,
    PACK_PREFIX,
    PACK_CONTAINS,
}

data class SearchIndexEntry(
    val lowerRaw: String,
    val compactRaw: String,
    val fullPinyin: String,
    val initials: String,
)

/**
 * 离线表情检索匹配器（基于 TinyPinyin）：
 * 支持原文不区分大小写子串、汉语拼音全拼及拼音/英文词首字母缩写匹配。
 */
object EmoticonSearchMatcher {
    private const val MAX_PARTIAL_SUGGESTION_QUERY_LENGTH = 10

    fun isInputSuggestionQuery(query: String): Boolean = query.length in 1..ProtocolNames.MAX_LABEL_LENGTH

    fun buildIndex(text: String): SearchIndexEntry {
        val trimmed = text.trim()
        val lowerRaw = trimmed.lowercase(Locale.ROOT)
        val compactRaw = buildString(lowerRaw.length) {
            for (ch in lowerRaw) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        val fullPinyin = StringBuilder(trimmed.length * 3)
        val initials = StringBuilder(trimmed.length)
        var prevWasAsciiAlnum = false
        for (ch in trimmed) {
            when {
                ch.isWhitespace() -> {
                    prevWasAsciiAlnum = false
                }
                Pinyin.isChinese(ch) -> {
                    val py = Pinyin.toPinyin(ch).lowercase(Locale.ROOT)
                    if (py.isNotEmpty()) {
                        fullPinyin.append(py)
                        initials.append(py[0])
                    }
                    prevWasAsciiAlnum = false
                }
                ch.isLetterOrDigit() -> {
                    val lower = ch.lowercaseChar()
                    fullPinyin.append(lower)
                    if (!prevWasAsciiAlnum) {
                        initials.append(lower)
                    }
                    prevWasAsciiAlnum = true
                }
                else -> {
                    prevWasAsciiAlnum = false
                }
            }
        }
        return SearchIndexEntry(
            lowerRaw = lowerRaw,
            compactRaw = compactRaw,
            fullPinyin = fullPinyin.toString(),
            initials = initials.toString(),
        )
    }

    /** 面板内搜索：同时匹配单张表情 label 与所属表情包名，label 命中始终优先于包名命中。 */
    fun matchPanelItem(
        label: String?,
        packName: String,
        query: String,
    ): SearchMatchTier? {
        val normalized = normalizeQuery(query) ?: return null
        if (!label.isNullOrBlank()) {
            matchField(buildIndex(label), normalized)?.let { tier ->
                return when (tier) {
                    FieldTier.EXACT -> SearchMatchTier.LABEL_EXACT
                    FieldTier.PREFIX -> SearchMatchTier.LABEL_PREFIX
                    FieldTier.CONTAINS -> SearchMatchTier.LABEL_CONTAINS
                }
            }
        }
        if (packName.isNotBlank()) {
            matchField(buildIndex(packName), normalized)?.let { tier ->
                return when (tier) {
                    FieldTier.EXACT -> SearchMatchTier.PACK_EXACT
                    FieldTier.PREFIX -> SearchMatchTier.PACK_PREFIX
                    FieldTier.CONTAINS -> SearchMatchTier.PACK_CONTAINS
                }
            }
        }
        return null
    }

    /** QQ 联想对短输入支持部分匹配，较长的聊天内容只有完整命中表情名称才展示。 */
    fun matchInputSuggestion(
        label: String?,
        query: String,
    ): SearchMatchTier? {
        val trimmed = query.trim()
        if (!isInputSuggestionQuery(trimmed) || label.isNullOrBlank()) return null
        if (trimmed.length > MAX_PARTIAL_SUGGESTION_QUERY_LENGTH) {
            return SearchMatchTier.LABEL_EXACT.takeIf { label.equals(trimmed, ignoreCase = true) }
        }
        val normalized = normalizeQuery(trimmed) ?: return null
        return when (matchField(buildIndex(label), normalized)) {
            FieldTier.EXACT -> SearchMatchTier.LABEL_EXACT
            FieldTier.PREFIX -> SearchMatchTier.LABEL_PREFIX
            FieldTier.CONTAINS -> SearchMatchTier.LABEL_CONTAINS
            null -> null
        }
    }

    private enum class FieldTier {
        EXACT,
        PREFIX,
        CONTAINS,
    }

    private data class NormalizedQuery(
        val lowerRaw: String,
        val compactRaw: String,
        val asciiAlphaOnly: Boolean,
    )

    private fun normalizeQuery(raw: String): NormalizedQuery? {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return null
        val compact = buildString(lower.length) {
            for (ch in lower) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        if (compact.isEmpty()) return null
        val asciiAlphaOnly = compact.all { it in 'a'..'z' || it in '0'..'9' }
        return NormalizedQuery(
            lowerRaw = lower,
            compactRaw = compact,
            asciiAlphaOnly = asciiAlphaOnly,
        )
    }

    private fun matchField(entry: SearchIndexEntry, query: NormalizedQuery): FieldTier? {
        if (entry.lowerRaw.isEmpty()) return null
        if (
            entry.lowerRaw == query.lowerRaw ||
            entry.compactRaw == query.compactRaw ||
            (query.asciiAlphaOnly && (entry.fullPinyin == query.compactRaw || entry.initials == query.compactRaw))
        ) {
            return FieldTier.EXACT
        }
        if (
            entry.lowerRaw.startsWith(query.lowerRaw) ||
            entry.compactRaw.startsWith(query.compactRaw) ||
            (query.asciiAlphaOnly && (entry.fullPinyin.startsWith(query.compactRaw) || entry.initials.startsWith(query.compactRaw)))
        ) {
            return FieldTier.PREFIX
        }
        if (
            entry.lowerRaw.contains(query.lowerRaw) ||
            entry.compactRaw.contains(query.compactRaw) ||
            (query.asciiAlphaOnly && (entry.fullPinyin.contains(query.compactRaw) || entry.initials.contains(query.compactRaw)))
        ) {
            return FieldTier.CONTAINS
        }
        return null
    }
}
