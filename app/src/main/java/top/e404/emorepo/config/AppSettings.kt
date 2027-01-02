package top.e404.emorepo.config

import java.net.URI
import java.text.BreakIterator
import java.util.Locale
import top.e404.emorepo.repository.RecentUsageRepository

enum class QqIntegrationMode {
    DISABLED,
    LSPOSED,
    ACCESSIBILITY,
}

enum class WechatIntegrationMode {
    DISABLED,
    ACCESSIBILITY,
}

enum class OverlayTriggerMode {
    FLOATING_BALL,
    QUICK_TILE,
}

data class FloatingBallPosition(
    val snapRight: Boolean = true,
    val verticalFraction: Float = 0.62f,
)

data class AppSettings(
    val setupComplete: Boolean,
    val remoteUrl: String,
    val authorName: String,
    val authorEmail: String,
    val deviceId: String,
    val recentMaximumRecords: Int = DEFAULT_RECENT_MAXIMUM_RECORDS,
    val recentSyncDelayMinutes: Int = DEFAULT_RECENT_SYNC_DELAY_MINUTES,
    val backgroundSyncIntervalMinutes: Int = DEFAULT_BACKGROUND_SYNC_INTERVAL_MINUTES,
    val commitMessage: String = DEFAULT_COMMIT_MESSAGE,
    val packListColumns: Int = DEFAULT_PACK_LIST_COLUMNS,
    val qqPanelColumns: Int = DEFAULT_QQ_PANEL_COLUMNS,
    val qqPanelScrubWidthPercent: Int = DEFAULT_QQ_PANEL_SCRUB_WIDTH_PERCENT,
    val qqIntegrationMode: QqIntegrationMode = QqIntegrationMode.LSPOSED,
    val wechatIntegrationMode: WechatIntegrationMode = WechatIntegrationMode.DISABLED,
    val qqOverlayTriggerMode: OverlayTriggerMode = OverlayTriggerMode.FLOATING_BALL,
    val wechatOverlayTriggerMode: OverlayTriggerMode = OverlayTriggerMode.FLOATING_BALL,
    val qqAccessibilityStaticToGif: Boolean = false,
    val wechatAccessibilityStaticToGif: Boolean = false,
    val floatingBallLabel: String = DEFAULT_FLOATING_BALL_LABEL,
    val telemetryEnabled: Boolean = true,
    val recordUsageHistory: Boolean = false,
    val sortByFrequency: Boolean = false,
    val sortPacksByFrequency: Boolean = false,
    val qqInputSuggestionEnabled: Boolean = false,
    val qqNamedEmoticonPreviewEnabled: Boolean = false,
) {
    val effectiveQqNamedEmoticonPreviewEnabled: Boolean
        get() = qqIntegrationMode == QqIntegrationMode.LSPOSED && qqNamedEmoticonPreviewEnabled

    /** 实际生效的包内常用排序开关：仅在「记录使用明细」开启时允许启用。 */
    val effectiveSortByFrequency: Boolean
        get() = recordUsageHistory && sortByFrequency

    /** 实际生效的表情包按常用度排序开关：仅在「记录使用明细」开启时允许启用。 */
    val effectiveSortPacksByFrequency: Boolean
        get() = recordUsageHistory && sortPacksByFrequency

    /** QQ 输入框实时联想仅在 QQ 未关闭且联想开关开启时生效。 */
    fun isQqInputSuggestionEnabledFor(mode: QqIntegrationMode): Boolean =
        qqIntegrationMode == mode && mode != QqIntegrationMode.DISABLED && qqInputSuggestionEnabled
    /** 返回该前台包名对应的无障碍悬浮窗唤起方式；未启用无障碍悬浮窗时返回 null。 */
    fun overlayTriggerForPackage(packageName: String): OverlayTriggerMode? = when (packageName) {
        QQ_PACKAGE_NAME ->
            qqOverlayTriggerMode.takeIf { qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY }
        WECHAT_PACKAGE_NAME ->
            wechatOverlayTriggerMode.takeIf { wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY }
        else -> null
    }

    /** 返回该前台包名在无障碍发送静态图时是否应临时转为 GIF 以表情形式渲染。 */
    fun shouldConvertStaticToGif(packageName: String): Boolean = when (packageName) {
        QQ_PACKAGE_NAME ->
            qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY && qqAccessibilityStaticToGif
        WECHAT_PACKAGE_NAME ->
            wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY && wechatAccessibilityStaticToGif
        else -> false
    }

    fun isAccessibilityOverlayEnabledForAnyApp(): Boolean =
        qqIntegrationMode == QqIntegrationMode.ACCESSIBILITY ||
            wechatIntegrationMode == WechatIntegrationMode.ACCESSIBILITY
}

data class SetupInput(
    val remoteUrl: String,
    val authorName: String,
    val authorEmail: String,
    val deviceId: String,
)

fun SetupInput.validated(): SetupInput {
    val normalized = copy(
        remoteUrl = remoteUrl.trim(),
        authorName = authorName.trim(),
        authorEmail = authorEmail.trim(),
        deviceId = deviceId.trim(),
    )
    validateHttpsRemote(normalized.remoteUrl)
    require(normalized.authorName.isNotEmpty()) { "Git 作者名不能为空" }
    require(EMAIL_PATTERN.matches(normalized.authorEmail)) { "Git 作者邮箱格式不正确" }
    RecentUsageRepository.validateDeviceId(normalized.deviceId)
    return normalized
}

fun AppSettings.validated(): AppSettings {
    val setup = SetupInput(remoteUrl, authorName, authorEmail, deviceId).validated()
    require(recentMaximumRecords >= 0) { "最近使用数量不能小于 0" }
    require(recentSyncDelayMinutes >= 0) { "使用记录同步延迟不能小于 0" }
    require(
        backgroundSyncIntervalMinutes == 0 ||
            backgroundSyncIntervalMinutes >= MINIMUM_BACKGROUND_SYNC_INTERVAL_MINUTES,
    ) { "后台同步间隔必须为 0 或至少 15 分钟" }
    require(commitMessage.isNotBlank()) { "提交信息不能为空" }
    require(packListColumns in MINIMUM_PACK_LIST_COLUMNS..MAXIMUM_PACK_LIST_COLUMNS) {
        "表情包列表每行数量必须为 2 到 6"
    }
    require(qqPanelColumns in MINIMUM_QQ_PANEL_COLUMNS..MAXIMUM_QQ_PANEL_COLUMNS) {
        "QQ 面板每行表情数量必须为 3 到 8"
    }
    require(qqPanelScrubWidthPercent in MINIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT..MAXIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT) {
        "底栏快选滑动条宽度比例必须为 50% 到 100%"
    }
    val normalizedLabel = validateFloatingBallLabel(floatingBallLabel)
    return copy(
        remoteUrl = setup.remoteUrl,
        authorName = setup.authorName,
        authorEmail = setup.authorEmail,
        deviceId = setup.deviceId,
        commitMessage = commitMessage.trim(),
        floatingBallLabel = normalizedLabel,
        sortByFrequency = recordUsageHistory && sortByFrequency,
        sortPacksByFrequency = recordUsageHistory && sortPacksByFrequency,
    )
}

/** 校验悬浮球显示内容：允许 1 到 2 个用户感知字符（支持多码点 Emoji 组合，不允许换行或控制字符）。 */
fun validateFloatingBallLabel(raw: String): String {
    require(raw.none { ch -> ch == '\n' || ch == '\r' || ch == '\t' || Character.isISOControl(ch) }) {
        "悬浮球显示内容不能包含换行或控制字符"
    }
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "悬浮球显示内容不能为空" }
    val count = countGraphemeClusters(trimmed)
    require(count in 1..MAXIMUM_FLOATING_BALL_LABEL_GRAPHEMES) {
        "悬浮球显示内容最多 $MAXIMUM_FLOATING_BALL_LABEL_GRAPHEMES 个字或表情"
    }
    return trimmed
}

fun countGraphemeClusters(text: String): Int {
    if (text.isEmpty()) return 0
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var count = 0
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        if (end > start) count++
        start = end
        end = iterator.next()
    }
    return count
}

fun isEmojiFloatingBallLabel(label: String): Boolean {
    var index = 0
    while (index < label.length) {
        val codePoint = label.codePointAt(index)
        if (
            codePoint >= 0x1F000 ||
            codePoint == 0xFE0F ||
            Character.getType(codePoint) == Character.OTHER_SYMBOL.toInt()
        ) {
            return true
        }
        index += Character.charCount(codePoint)
    }
    return false
}

fun validateHttpsRemote(value: String) {
    val uri = runCatching { URI(value) }.getOrNull()
    require(uri != null && uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) {
        "远端地址必须是有效的 HTTPS URL"
    }
    require(uri.userInfo == null) { "远端地址不能包含用户名或密码" }
    require(uri.rawQuery == null) { "远端地址不能包含查询参数" }
    require(uri.rawFragment == null) { "远端地址不能包含片段" }
}

const val DEFAULT_RECENT_MAXIMUM_RECORDS = RecentUsageRepository.DEFAULT_MAXIMUM_RECORDS
const val DEFAULT_RECENT_SYNC_DELAY_MINUTES = 30
const val DEFAULT_BACKGROUND_SYNC_INTERVAL_MINUTES = 30
const val MINIMUM_BACKGROUND_SYNC_INTERVAL_MINUTES = 15
const val DEFAULT_COMMIT_MESSAGE = "Update local emoticons"
const val DEFAULT_PACK_LIST_COLUMNS = 3
const val MINIMUM_PACK_LIST_COLUMNS = 2
const val MAXIMUM_PACK_LIST_COLUMNS = 6
const val DEFAULT_QQ_PANEL_COLUMNS = 4
const val MINIMUM_QQ_PANEL_COLUMNS = 3
const val MAXIMUM_QQ_PANEL_COLUMNS = 8
const val DEFAULT_QQ_PANEL_SCRUB_WIDTH_PERCENT = 80
const val MINIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT = 50
const val MAXIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT = 100
const val QQ_PANEL_SCRUB_WIDTH_STEP_PERCENT = 5
const val DEFAULT_FLOATING_BALL_LABEL = "😀"
const val MAXIMUM_FLOATING_BALL_LABEL_GRAPHEMES = 2
val FLOATING_BALL_LABEL_PRESETS = listOf("😀", "😊", "🐱", "✨", "🔥", "表")
const val QQ_PACKAGE_NAME = "com.tencent.mobileqq"
const val WECHAT_PACKAGE_NAME = "com.tencent.mm"

private val EMAIL_PATTERN = Regex("^[^\\s@]+@[^\\s@]+$")
