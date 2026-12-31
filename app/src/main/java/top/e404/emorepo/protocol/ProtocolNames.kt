package top.e404.emorepo.protocol

internal object ProtocolNames {
    const val VERSION_FILE_NAME = "__emorepo_version.json"
    const val ROOT_INDEX_FILE_NAME = "index.jsonl"
    const val RECENT_DIRECTORY_NAME = "__emorepo_recent"
    const val USAGE_DIRECTORY_NAME = "__emorepo_usage"
    const val LEGACY_VERSION_FILE_NAME = "version.json"
    const val LEGACY_RECENT_DIRECTORY_NAME = "recent"
    const val LEGACY_USAGE_DIRECTORY_NAME = "usage"
    const val MAX_LABEL_LENGTH = 64

    val RESERVED_ROOT_NAMES: Set<String> = setOf(
        VERSION_FILE_NAME,
        ROOT_INDEX_FILE_NAME,
        RECENT_DIRECTORY_NAME,
        USAGE_DIRECTORY_NAME,
        LEGACY_RECENT_DIRECTORY_NAME,
        ".git",
    )

    fun isReservedRootName(value: String): Boolean =
        value in RESERVED_ROOT_NAMES || value.startsWith(".")

    fun requireSafeSegment(value: String, field: String) {
        if (
            value.isEmpty() ||
            value == "." ||
            value == ".." ||
            value.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }
        ) {
            throw ProtocolException("$field must be a safe path segment")
        }
    }

    /** 规范化用户输入的单张表情名称：去首尾空白，空串返回 null；非法控制字符或超长时抛出异常。 */
    fun normalizeOptionalLabel(raw: String?, field: String = "label"): String? {
        if (raw == null) return null
        if (raw.any { ch -> ch == '\n' || ch == '\r' || ch == '\u0000' || ch.isISOControl() }) {
            throw ProtocolException("$field must not contain line breaks or control characters")
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_LABEL_LENGTH) {
            throw ProtocolException("$field must be at most $MAX_LABEL_LENGTH characters")
        }
        return trimmed
    }

    /** 严格校验协议中的 label 字段（存在时必须已去首尾空白、非空且合法）。 */
    fun validateStoredLabel(value: String, field: String) {
        if (value.isEmpty() || value != value.trim()) {
            throw ProtocolException("$field must be trimmed and non-empty when present")
        }
        if (value.any { ch -> ch == '\n' || ch == '\r' || ch == '\u0000' || ch.isISOControl() }) {
            throw ProtocolException("$field must not contain line breaks or control characters")
        }
        if (value.length > MAX_LABEL_LENGTH) {
            throw ProtocolException("$field must be at most $MAX_LABEL_LENGTH characters")
        }
    }
}
