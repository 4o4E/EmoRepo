package top.e404.emorepo.qqbot

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import top.e404.emorepo.protocol.ProtocolNames
import top.e404.emorepo.security.KeystoreAesGcmStore

enum class QqBotKeepAliveMode {
    ACCESSIBILITY_SERVICE,
    FOREGROUND_SERVICE,
}

data class QqBotSettings(
    val enabled: Boolean = false,
    val keepAliveMode: QqBotKeepAliveMode = QqBotKeepAliveMode.ACCESSIBILITY_SERVICE,
    val autoStartOnBoot: Boolean = false,
    val appId: String = "",
    val defaultPackage: String = "",
    val allowedUserOpenids: String = "",
    val commitMessage: String = DEFAULT_BOT_COMMIT_MESSAGE,
    val msgOnAdded: String = DEFAULT_MSG_ON_ADDED,
    val msgOnDuplicate: String = DEFAULT_MSG_ON_DUPLICATE,
    val msgUnsupported: String = DEFAULT_MSG_UNSUPPORTED,
    val msgOnError: String = DEFAULT_MSG_ON_ERROR,
    val msgPairingSuccess: String = DEFAULT_MSG_PAIRING_SUCCESS,
) {
    fun parsedAllowedOpenids(): List<String> = allowedUserOpenids
        .split(',')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()

    /**
     * 开启机器人前的严格 fast-fail 校验：缺失必填项、非法包名或目标表情包不存在时直接抛出明确异常。
     */
    fun validateForActivation(
        hasSecret: Boolean,
        setupComplete: Boolean,
        existingPackNames: Set<String>,
    ): QqBotSettings {
        require(setupComplete) { "请先完成 Git 表情仓库配置" }
        val trimmedAppId = appId.trim()
        require(trimmedAppId.isNotEmpty()) { "请填写 QQ 机器人 AppID" }
        require(hasSecret) { "请先保存 QQ 机器人 AppSecret" }
        val trimmedPack = defaultPackage.trim()
        require(trimmedPack.isNotEmpty()) { "请选择默认目标表情包" }
        ProtocolNames.requireSafeSegment(trimmedPack, "默认表情包")
        require(trimmedPack != "recent" && trimmedPack != ".git" && !trimmedPack.startsWith(".")) {
            "默认表情包名不合法：$trimmedPack"
        }
        require(trimmedPack in existingPackNames) {
            "默认表情包「$trimmedPack」不存在于仓库中，请先在首页新建或重新选择"
        }
        val trimmedCommit = commitMessage.trim()
        require(trimmedCommit.isNotEmpty()) { "Git 提交说明不能为空" }
        return copy(
            appId = trimmedAppId,
            defaultPackage = trimmedPack,
            allowedUserOpenids = allowedUserOpenids.trim(),
            commitMessage = trimmedCommit,
            msgOnAdded = msgOnAdded.trim(),
            msgOnDuplicate = msgOnDuplicate.trim(),
            msgUnsupported = msgUnsupported.trim(),
            msgOnError = msgOnError.trim(),
            msgPairingSuccess = msgPairingSuccess.trim(),
        )
    }
}

private val PLACEHOLDER_PATTERN = Regex("<(package|count|duplicate_count|filename|commit|error)>")

/**
 * 渲染消息或提交说明占位符；模板为空字符串时直接返回空字符串（表示跳过该阶段发送）。
 */
fun renderQqBotTemplate(template: String, values: Map<String, String>): String {
    if (template.isEmpty()) return ""
    return PLACEHOLDER_PATTERN.replace(template) { match ->
        values[match.groupValues[1]].orEmpty()
    }
}

/**
 * 将旧版（msg_on_added + msg_on_pushed + 独立防抖秒数）配置直接更新为统一路径配置：
 * - 若旧 msg_on_added 为空且旧 msg_on_pushed 非空，自动把旧文案搬到 msg_on_added；
 * - 若两者都显式留空，尊重用户配置继续留空；
 * - 清理废弃键，避免后续重复触发。
 */
internal fun resolveMigratedAddedMessage(
    hasLegacyPushedKey: Boolean,
    storedAdded: String?,
    storedLegacyPushed: String?,
): String {
    val trimmedAdded = storedAdded?.trim()
    val trimmedPushed = storedLegacyPushed?.trim()
    if (!hasLegacyPushedKey) {
        return trimmedAdded ?: DEFAULT_MSG_ON_ADDED
    }
    if (!trimmedAdded.isNullOrEmpty()) {
        return trimmedAdded
    }
    if (!trimmedPushed.isNullOrEmpty()) {
        return trimmedPushed
    }
    return ""
}

class QqBotSettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(): QqBotSettings {
        migrateLegacyPreferencesIfNeeded(preferences)
        return QqBotSettings(
            enabled = preferences.getBoolean(KEY_ENABLED, false),
            keepAliveMode = preferences.getString(KEY_KEEP_ALIVE_MODE, null)
                ?.let { raw -> runCatching { QqBotKeepAliveMode.valueOf(raw) }.getOrNull() }
                ?: QqBotKeepAliveMode.ACCESSIBILITY_SERVICE,
            autoStartOnBoot = preferences.getBoolean(KEY_AUTO_START_ON_BOOT, false),
            appId = preferences.getString(KEY_APP_ID, "").orEmpty(),
            defaultPackage = preferences.getString(KEY_DEFAULT_PACKAGE, "").orEmpty(),
            allowedUserOpenids = preferences.getString(KEY_ALLOWED_OPENIDS, "").orEmpty(),
            commitMessage = preferences.getString(KEY_COMMIT_MESSAGE, DEFAULT_BOT_COMMIT_MESSAGE)
                ?: DEFAULT_BOT_COMMIT_MESSAGE,
            msgOnAdded = readOptionalMessage(KEY_MSG_ON_ADDED, DEFAULT_MSG_ON_ADDED),
            msgOnDuplicate = readOptionalMessage(KEY_MSG_ON_DUPLICATE, DEFAULT_MSG_ON_DUPLICATE),
            msgUnsupported = readOptionalMessage(KEY_MSG_UNSUPPORTED, DEFAULT_MSG_UNSUPPORTED),
            msgOnError = readOptionalMessage(KEY_MSG_ON_ERROR, DEFAULT_MSG_ON_ERROR),
            msgPairingSuccess = readOptionalMessage(KEY_MSG_PAIRING_SUCCESS, DEFAULT_MSG_PAIRING_SUCCESS),
        )
    }

    fun save(settings: QqBotSettings) {
        preferences.edit(commit = true) {
            putBoolean(KEY_ENABLED, settings.enabled)
            putString(KEY_KEEP_ALIVE_MODE, settings.keepAliveMode.name)
            putBoolean(KEY_AUTO_START_ON_BOOT, settings.autoStartOnBoot)
            putString(KEY_APP_ID, settings.appId.trim())
            putString(KEY_DEFAULT_PACKAGE, settings.defaultPackage.trim())
            putString(KEY_ALLOWED_OPENIDS, settings.allowedUserOpenids.trim())
            putString(KEY_COMMIT_MESSAGE, settings.commitMessage.trim().ifEmpty { DEFAULT_BOT_COMMIT_MESSAGE })
            putString(KEY_MSG_ON_ADDED, settings.msgOnAdded.trim())
            putString(KEY_MSG_ON_DUPLICATE, settings.msgOnDuplicate.trim())
            putString(KEY_MSG_UNSUPPORTED, settings.msgUnsupported.trim())
            putString(KEY_MSG_ON_ERROR, settings.msgOnError.trim())
            putString(KEY_MSG_PAIRING_SUCCESS, settings.msgPairingSuccess.trim())
            remove(KEY_LEGACY_DEBOUNCE_SECONDS)
            remove(KEY_LEGACY_MSG_ON_PUSHED)
        }
    }

    fun loadPairedUserOpenid(): String? =
        preferences.getString(KEY_PAIRED_OPENID, null)?.trim()?.takeIf(String::isNotEmpty)

    fun savePairedUserOpenid(openid: String?) {
        val value = openid?.trim().orEmpty()
        preferences.edit(commit = true) {
            if (value.isEmpty()) remove(KEY_PAIRED_OPENID) else putString(KEY_PAIRED_OPENID, value)
        }
    }

    private fun readOptionalMessage(key: String, defaultValue: String): String =
        if (preferences.contains(key)) preferences.getString(key, "").orEmpty() else defaultValue

    private fun migrateLegacyPreferencesIfNeeded(prefs: SharedPreferences) {
        val hasLegacyPushed = prefs.contains(KEY_LEGACY_MSG_ON_PUSHED)
        val hasLegacyDebounce = prefs.contains(KEY_LEGACY_DEBOUNCE_SECONDS)
        if (!hasLegacyPushed && !hasLegacyDebounce) return
        val migratedAdded = resolveMigratedAddedMessage(
            hasLegacyPushedKey = hasLegacyPushed,
            storedAdded = if (prefs.contains(KEY_MSG_ON_ADDED)) prefs.getString(KEY_MSG_ON_ADDED, "") else null,
            storedLegacyPushed = if (hasLegacyPushed) prefs.getString(KEY_LEGACY_MSG_ON_PUSHED, "") else null,
        )
        prefs.edit(commit = true) {
            if (hasLegacyPushed) {
                putString(KEY_MSG_ON_ADDED, migratedAdded)
                remove(KEY_LEGACY_MSG_ON_PUSHED)
            }
            if (hasLegacyDebounce) {
                remove(KEY_LEGACY_DEBOUNCE_SECONDS)
            }
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "emorepo_qqbot_settings"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_KEEP_ALIVE_MODE = "keep_alive_mode"
        private const val KEY_AUTO_START_ON_BOOT = "auto_start_on_boot"
        private const val KEY_APP_ID = "app_id"
        private const val KEY_DEFAULT_PACKAGE = "default_package"
        private const val KEY_ALLOWED_OPENIDS = "allowed_openids"
        private const val KEY_COMMIT_MESSAGE = "commit_message"
        private const val KEY_MSG_ON_ADDED = "msg_on_added"
        private const val KEY_MSG_ON_DUPLICATE = "msg_on_duplicate"
        private const val KEY_MSG_UNSUPPORTED = "msg_unsupported"
        private const val KEY_MSG_ON_ERROR = "msg_on_error"
        private const val KEY_MSG_PAIRING_SUCCESS = "msg_pairing_success"
        private const val KEY_PAIRED_OPENID = "paired_openid"
        private const val KEY_LEGACY_DEBOUNCE_SECONDS = "debounce_seconds"
        private const val KEY_LEGACY_MSG_ON_PUSHED = "msg_on_pushed"
    }
}

/**
 * 使用 Android Keystore AES/GCM 加密保存 QQ 机器人 AppSecret，永不回显且不写入仓库或备份。
 */
class KeystoreQqBotSecretStore(context: Context) {
    private val delegate = KeystoreAesGcmStore(
        context = context,
        preferencesName = PREFERENCES_NAME,
        keyAlias = KEY_ALIAS,
        cipherTextKey = KEY_CIPHER_TEXT,
        ivKey = KEY_IV,
        decryptErrorMessage = "无法解密 QQ 机器人 AppSecret，请重新输入",
    )

    fun hasSecret(): Boolean = delegate.hasValue()

    fun read(): String? = delegate.read()

    fun save(secret: String?) = delegate.save(secret)

    fun clear() = delegate.clear()

    companion object {
        private const val PREFERENCES_NAME = "emorepo_qqbot_credentials"
        private const val KEY_CIPHER_TEXT = "qqbot_secret_cipher_text"
        private const val KEY_IV = "qqbot_secret_iv"
        private const val KEY_ALIAS = "top.e404.emorepo.qqbot-secret"
    }
}

const val DEFAULT_BOT_COMMIT_MESSAGE = "更新表情"
const val DEFAULT_MSG_ON_ADDED = "已添加到<package>表情包中"
const val DEFAULT_MSG_ON_DUPLICATE = "该表情已存在于<package>表情包中"
const val DEFAULT_MSG_UNSUPPORTED = "暂不支持该消息或图片类型"
const val DEFAULT_MSG_ON_ERROR = "添加失败：<error>"
const val DEFAULT_MSG_PAIRING_SUCCESS = "配对成功，现在可以向我发送或转发表情了"
const val QQ_API_BASE_URL = "https://api.sgroup.qq.com"
const val QQ_TOKEN_URL = "https://bots.qq.com/app/getAppAccessToken"
