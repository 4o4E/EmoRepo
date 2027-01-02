package top.e404.emorepo.config

import android.content.Context
import androidx.core.content.edit
import java.util.UUID
import top.e404.emorepo.repository.RecentUsageRepository
import top.e404.emorepo.repository.storedRepositoryErrorMessage

enum class SyncPhase {
    IDLE,
    RUNNING,
    SUCCESS,
    ERROR,
}

data class SyncStatus(
    val phase: SyncPhase = SyncPhase.IDLE,
    val lastSuccessTime: Long? = null,
    val lastError: String? = null,
)

enum class MaintenancePhase {
    IDLE,
    QUEUED,
    RUNNING,
    SUCCESS,
    SKIPPED,
    ERROR,
}

data class RepositoryMaintenanceStatus(
    val phase: MaintenancePhase = MaintenancePhase.IDLE,
    val lastRunTime: Long? = null,
    val beforeBytes: Long? = null,
    val afterBytes: Long? = null,
    val message: String? = null,
)

class SettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val deviceId = preferences.getString(KEY_DEVICE_ID, null)
            ?: RecentUsageRepository.generateDeviceId().also { generated ->
                preferences.edit(commit = true) { putString(KEY_DEVICE_ID, generated) }
            }
        return AppSettings(
            setupComplete = preferences.getBoolean(KEY_SETUP_COMPLETE, false),
            remoteUrl = preferences.getString(KEY_REMOTE_URL, "").orEmpty(),
            authorName = preferences.getString(KEY_AUTHOR_NAME, "").orEmpty(),
            authorEmail = preferences.getString(KEY_AUTHOR_EMAIL, "").orEmpty(),
            deviceId = deviceId,
            recentMaximumRecords = preferences.getInt(
                KEY_RECENT_MAXIMUM_RECORDS,
                DEFAULT_RECENT_MAXIMUM_RECORDS,
            ),
            recentSyncDelayMinutes = preferences.getInt(
                KEY_RECENT_SYNC_DELAY_MINUTES,
                DEFAULT_RECENT_SYNC_DELAY_MINUTES,
            ),
            backgroundSyncIntervalMinutes = preferences.getInt(
                KEY_BACKGROUND_SYNC_INTERVAL_MINUTES,
                DEFAULT_BACKGROUND_SYNC_INTERVAL_MINUTES,
            ),
            commitMessage = preferences.getString(KEY_COMMIT_MESSAGE, DEFAULT_COMMIT_MESSAGE)
                ?: DEFAULT_COMMIT_MESSAGE,
            packListColumns = preferences.getInt(KEY_PACK_LIST_COLUMNS, DEFAULT_PACK_LIST_COLUMNS)
                .coerceIn(MINIMUM_PACK_LIST_COLUMNS, MAXIMUM_PACK_LIST_COLUMNS),
            qqPanelColumns = preferences.getInt(KEY_QQ_PANEL_COLUMNS, DEFAULT_QQ_PANEL_COLUMNS),
            qqPanelScrubWidthPercent = preferences.getInt(
                KEY_QQ_PANEL_SCRUB_WIDTH_PERCENT,
                DEFAULT_QQ_PANEL_SCRUB_WIDTH_PERCENT,
            ).coerceIn(MINIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT, MAXIMUM_QQ_PANEL_SCRUB_WIDTH_PERCENT),
            qqIntegrationMode = parseEnum(
                preferences.getString(KEY_QQ_INTEGRATION_MODE, null),
                QqIntegrationMode.LSPOSED,
            ),
            wechatIntegrationMode = parseEnum(
                preferences.getString(KEY_WECHAT_INTEGRATION_MODE, null),
                WechatIntegrationMode.DISABLED,
            ),
            qqOverlayTriggerMode = parseEnum(
                preferences.getString(KEY_QQ_OVERLAY_TRIGGER_MODE, null),
                OverlayTriggerMode.FLOATING_BALL,
            ),
            wechatOverlayTriggerMode = parseEnum(
                preferences.getString(KEY_WECHAT_OVERLAY_TRIGGER_MODE, null),
                OverlayTriggerMode.FLOATING_BALL,
            ),
            qqAccessibilityStaticToGif = preferences.getBoolean(KEY_QQ_ACCESSIBILITY_STATIC_TO_GIF, false),
            wechatAccessibilityStaticToGif = preferences.getBoolean(KEY_WECHAT_ACCESSIBILITY_STATIC_TO_GIF, false),
            floatingBallLabel = preferences.getString(KEY_FLOATING_BALL_LABEL, null)
                ?.let { raw -> runCatching { validateFloatingBallLabel(raw) }.getOrNull() }
                ?: DEFAULT_FLOATING_BALL_LABEL,
            telemetryEnabled = preferences.getBoolean(KEY_TELEMETRY_ENABLED, true),
            recordUsageHistory = preferences.getBoolean(KEY_RECORD_USAGE_HISTORY, false),
            sortByFrequency = preferences.getBoolean(KEY_RECORD_USAGE_HISTORY, false) &&
                preferences.getBoolean(KEY_SORT_BY_FREQUENCY, false),
            sortPacksByFrequency = preferences.getBoolean(KEY_RECORD_USAGE_HISTORY, false) &&
                preferences.getBoolean(KEY_SORT_PACKS_BY_FREQUENCY, false),
            qqInputSuggestionEnabled = preferences.getBoolean(KEY_QQ_INPUT_SUGGESTION_ENABLED, false),
            qqNamedEmoticonPreviewEnabled = preferences.getBoolean(KEY_QQ_NAMED_EMOTICON_PREVIEW_ENABLED, false),
        )
    }

    fun save(settings: AppSettings) {
        val valid = settings.validated()
        preferences.edit(commit = true) {
            putBoolean(KEY_SETUP_COMPLETE, valid.setupComplete)
            putString(KEY_REMOTE_URL, valid.remoteUrl)
            putString(KEY_AUTHOR_NAME, valid.authorName)
            putString(KEY_AUTHOR_EMAIL, valid.authorEmail)
            putString(KEY_DEVICE_ID, valid.deviceId)
            putInt(KEY_RECENT_MAXIMUM_RECORDS, valid.recentMaximumRecords)
            putInt(KEY_RECENT_SYNC_DELAY_MINUTES, valid.recentSyncDelayMinutes)
            putInt(KEY_BACKGROUND_SYNC_INTERVAL_MINUTES, valid.backgroundSyncIntervalMinutes)
            putString(KEY_COMMIT_MESSAGE, valid.commitMessage)
            putInt(KEY_PACK_LIST_COLUMNS, valid.packListColumns)
            putInt(KEY_QQ_PANEL_COLUMNS, valid.qqPanelColumns)
            putInt(KEY_QQ_PANEL_SCRUB_WIDTH_PERCENT, valid.qqPanelScrubWidthPercent)
            putString(KEY_QQ_INTEGRATION_MODE, valid.qqIntegrationMode.name)
            putString(KEY_WECHAT_INTEGRATION_MODE, valid.wechatIntegrationMode.name)
            putString(KEY_QQ_OVERLAY_TRIGGER_MODE, valid.qqOverlayTriggerMode.name)
            putString(KEY_WECHAT_OVERLAY_TRIGGER_MODE, valid.wechatOverlayTriggerMode.name)
            putBoolean(KEY_QQ_ACCESSIBILITY_STATIC_TO_GIF, valid.qqAccessibilityStaticToGif)
            putBoolean(KEY_WECHAT_ACCESSIBILITY_STATIC_TO_GIF, valid.wechatAccessibilityStaticToGif)
            putString(KEY_FLOATING_BALL_LABEL, valid.floatingBallLabel)
            putBoolean(KEY_TELEMETRY_ENABLED, valid.telemetryEnabled)
            putBoolean(KEY_RECORD_USAGE_HISTORY, valid.recordUsageHistory)
            putBoolean(KEY_SORT_BY_FREQUENCY, valid.effectiveSortByFrequency)
            putBoolean(KEY_SORT_PACKS_BY_FREQUENCY, valid.effectiveSortPacksByFrequency)
            putBoolean(KEY_QQ_INPUT_SUGGESTION_ENABLED, valid.qqInputSuggestionEnabled)
        }
    }

    /** 单独保存即时生效的开关，避免异步保存其他设置时覆盖它。 */
    fun saveQqNamedEmoticonPreviewEnabled(enabled: Boolean) {
        preferences.edit { putBoolean(KEY_QQ_NAMED_EMOTICON_PREVIEW_ENABLED, enabled) }
    }

    /** 仅用于本地无障碍或遥测开关即时切换，不要求已完成仓库配置。 */
    fun saveTelemetryEnabled(enabled: Boolean) {
        preferences.edit(commit = true) {
            putBoolean(KEY_TELEMETRY_ENABLED, enabled)
        }
    }

    fun loadOrCreateTelemetryInstallId(): String {
        val existing = preferences.getString(KEY_TELEMETRY_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString()
        preferences.edit(commit = true) {
            putString(KEY_TELEMETRY_INSTALL_ID, generated)
        }
        return generated
    }

    fun loadFloatingBallPosition(): FloatingBallPosition = FloatingBallPosition(
        snapRight = preferences.getBoolean(KEY_FLOATING_BALL_SNAP_RIGHT, true),
        verticalFraction = preferences.getFloat(KEY_FLOATING_BALL_VERTICAL_FRACTION, 0.62f)
            .coerceIn(0.08f, 0.90f),
    )

    fun saveFloatingBallPosition(position: FloatingBallPosition) {
        preferences.edit(commit = true) {
            putBoolean(KEY_FLOATING_BALL_SNAP_RIGHT, position.snapRight)
            putFloat(KEY_FLOATING_BALL_VERTICAL_FRACTION, position.verticalFraction.coerceIn(0.08f, 0.90f))
        }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T =
        raw?.let { value -> runCatching { enumValueOf<T>(value) }.getOrNull() } ?: fallback

    fun loadSyncStatus(): SyncStatus = SyncStatus(
        phase = runCatching {
            SyncPhase.valueOf(preferences.getString(KEY_SYNC_PHASE, SyncPhase.IDLE.name).orEmpty())
        }.getOrDefault(SyncPhase.IDLE),
        lastSuccessTime = preferences.getLong(KEY_LAST_SUCCESS_TIME, 0L).takeIf { it > 0L },
        lastError = preferences.getString(KEY_LAST_ERROR, null)?.let(::storedRepositoryErrorMessage),
    )

    fun saveSyncStatus(status: SyncStatus) {
        preferences.edit(commit = true) {
            putString(KEY_SYNC_PHASE, status.phase.name)
            if (status.lastSuccessTime == null) remove(KEY_LAST_SUCCESS_TIME)
            else putLong(KEY_LAST_SUCCESS_TIME, status.lastSuccessTime)
            if (status.lastError == null) remove(KEY_LAST_ERROR)
            else putString(KEY_LAST_ERROR, status.lastError)
        }
    }

    fun loadMaintenanceStatus(): RepositoryMaintenanceStatus = RepositoryMaintenanceStatus(
        phase = runCatching {
            MaintenancePhase.valueOf(
                preferences.getString(KEY_MAINTENANCE_PHASE, MaintenancePhase.IDLE.name).orEmpty(),
            )
        }.getOrDefault(MaintenancePhase.IDLE),
        lastRunTime = preferences.getLong(KEY_MAINTENANCE_TIME, 0L).takeIf { it > 0L },
        beforeBytes = preferences.getLong(KEY_MAINTENANCE_BEFORE_BYTES, -1L).takeIf { it >= 0L },
        afterBytes = preferences.getLong(KEY_MAINTENANCE_AFTER_BYTES, -1L).takeIf { it >= 0L },
        message = preferences.getString(KEY_MAINTENANCE_MESSAGE, null),
    )

    fun saveMaintenanceStatus(status: RepositoryMaintenanceStatus) {
        preferences.edit(commit = true) {
            putString(KEY_MAINTENANCE_PHASE, status.phase.name)
            if (status.lastRunTime == null) remove(KEY_MAINTENANCE_TIME)
            else putLong(KEY_MAINTENANCE_TIME, status.lastRunTime)
            if (status.beforeBytes == null) remove(KEY_MAINTENANCE_BEFORE_BYTES)
            else putLong(KEY_MAINTENANCE_BEFORE_BYTES, status.beforeBytes)
            if (status.afterBytes == null) remove(KEY_MAINTENANCE_AFTER_BYTES)
            else putLong(KEY_MAINTENANCE_AFTER_BYTES, status.afterBytes)
            if (status.message == null) remove(KEY_MAINTENANCE_MESSAGE)
            else putString(KEY_MAINTENANCE_MESSAGE, status.message)
        }
    }

    companion object {
        private const val PREFERENCES_NAME = "emorepo_settings"
        private const val KEY_SETUP_COMPLETE = "setup_complete"
        private const val KEY_REMOTE_URL = "remote_url"
        private const val KEY_AUTHOR_NAME = "author_name"
        private const val KEY_AUTHOR_EMAIL = "author_email"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_RECENT_MAXIMUM_RECORDS = "recent_maximum_records"
        private const val KEY_RECENT_SYNC_DELAY_MINUTES = "recent_sync_delay_minutes"
        private const val KEY_BACKGROUND_SYNC_INTERVAL_MINUTES = "background_sync_interval_minutes"
        private const val KEY_COMMIT_MESSAGE = "commit_message"
        private const val KEY_PACK_LIST_COLUMNS = "pack_list_columns"
        private const val KEY_QQ_PANEL_COLUMNS = "qq_panel_columns"
        private const val KEY_QQ_PANEL_SCRUB_WIDTH_PERCENT = "qq_panel_scrub_width_percent"
        private const val KEY_QQ_INTEGRATION_MODE = "qq_integration_mode"
        private const val KEY_WECHAT_INTEGRATION_MODE = "wechat_integration_mode"
        private const val KEY_QQ_OVERLAY_TRIGGER_MODE = "qq_overlay_trigger_mode"
        private const val KEY_WECHAT_OVERLAY_TRIGGER_MODE = "wechat_overlay_trigger_mode"
        private const val KEY_QQ_ACCESSIBILITY_STATIC_TO_GIF = "qq_accessibility_static_to_gif"
        private const val KEY_WECHAT_ACCESSIBILITY_STATIC_TO_GIF = "wechat_accessibility_static_to_gif"
        private const val KEY_FLOATING_BALL_LABEL = "floating_ball_label"
        private const val KEY_TELEMETRY_ENABLED = "telemetry_enabled"
        private const val KEY_RECORD_USAGE_HISTORY = "record_usage_history"
        private const val KEY_SORT_BY_FREQUENCY = "sort_by_frequency"
        private const val KEY_SORT_PACKS_BY_FREQUENCY = "sort_packs_by_frequency"
        private const val KEY_QQ_INPUT_SUGGESTION_ENABLED = "qq_input_suggestion_enabled"
        private const val KEY_QQ_NAMED_EMOTICON_PREVIEW_ENABLED = "qq_named_emoticon_preview_enabled"
        private const val KEY_TELEMETRY_INSTALL_ID = "telemetry_install_id"
        private const val KEY_FLOATING_BALL_SNAP_RIGHT = "floating_ball_snap_right"
        private const val KEY_FLOATING_BALL_VERTICAL_FRACTION = "floating_ball_vertical_fraction"
        private const val KEY_SYNC_PHASE = "sync_phase"
        private const val KEY_LAST_SUCCESS_TIME = "last_success_time"
        private const val KEY_LAST_ERROR = "last_error"
        private const val KEY_MAINTENANCE_PHASE = "maintenance_phase"
        private const val KEY_MAINTENANCE_TIME = "maintenance_time"
        private const val KEY_MAINTENANCE_BEFORE_BYTES = "maintenance_before_bytes"
        private const val KEY_MAINTENANCE_AFTER_BYTES = "maintenance_after_bytes"
        private const val KEY_MAINTENANCE_MESSAGE = "maintenance_message"
    }
}
