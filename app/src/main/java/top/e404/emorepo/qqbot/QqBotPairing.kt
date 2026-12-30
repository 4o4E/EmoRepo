package top.e404.emorepo.qqbot

import java.security.SecureRandom

private const val PAIRING_CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
private val PAIRING_RANDOM = SecureRandom()

fun generateOneTimePairingCode(): String {
    val chars = CharArray(8) {
        PAIRING_CODE_ALPHABET[PAIRING_RANDOM.nextInt(PAIRING_CODE_ALPHABET.length)]
    }
    return "${String(chars, 0, 4)}-${String(chars, 4, 4)}"
}

enum class QqBotAuthMode {
    ENV_ALLOWLIST,
    PAIRED_SAVED,
    PENDING_PAIRING,
}

/**
 * 一次性内存配对码与私聊授权状态机：
 * 1. 若显式填写了白名单，直接使用白名单且不生成配对码；
 * 2. 否则若已持久化绑定过 user_openid，直接加载且不生成配对码；
 * 3. 均未绑定时仅在内存中生成一次性随机配对码，私聊发码匹配后落盘并销毁内存码。
 */
class QqBotPairingSession(
    allowedOpenids: List<String>,
    savedPairedOpenid: String?,
    private val persistPairedOpenid: (String) -> Unit,
    codeGenerator: () -> String = ::generateOneTimePairingCode,
) {
    private val lock = Any()
    private val authorized = LinkedHashSet<String>()
    private var pendingCode: String? = null
    private var currentMode: QqBotAuthMode

    init {
        val cleanedAllowed = allowedOpenids.map(String::trim).filter(String::isNotEmpty)
        val cleanedSaved = savedPairedOpenid?.trim()?.takeIf(String::isNotEmpty)
        when {
            cleanedAllowed.isNotEmpty() -> {
                authorized.addAll(cleanedAllowed)
                currentMode = QqBotAuthMode.ENV_ALLOWLIST
            }
            cleanedSaved != null -> {
                authorized.add(cleanedSaved)
                currentMode = QqBotAuthMode.PAIRED_SAVED
            }
            else -> {
                pendingCode = codeGenerator()
                currentMode = QqBotAuthMode.PENDING_PAIRING
            }
        }
    }

    val mode: QqBotAuthMode
        get() = synchronized(lock) { currentMode }

    fun isPaired(): Boolean = synchronized(lock) { authorized.isNotEmpty() }

    fun pendingPairingCode(): String? = synchronized(lock) { pendingCode }

    fun isAuthorized(openid: String): Boolean = synchronized(lock) {
        openid.isNotEmpty() && openid in authorized
    }

    fun tryPair(openid: String, content: String): Boolean = synchronized(lock) {
        val expected = pendingCode ?: return false
        val normalizedOpenid = openid.trim()
        if (normalizedOpenid.isEmpty()) return false
        val candidate = content.trim().replace('－', '-').uppercase()
        if (candidate != expected.uppercase()) return false
        persistPairedOpenid(normalizedOpenid)
        authorized.add(normalizedOpenid)
        pendingCode = null
        currentMode = QqBotAuthMode.PAIRED_SAVED
        true
    }
}
