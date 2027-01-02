package top.e404.emorepo.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.util.concurrent.Executors

/**
 * 在 Android 11+ 上记录上次进程的系统退出原因（ApplicationExitInfo），
 * 用于在无 Java/Kotlin 崩溃栈时区分 ColorOS/ROM 后台冻结强杀、内存回收、ANR 或 Native 崩溃。
 */
internal object ProcessExitDiagnostics {
    private const val PREFS_NAME = "emorepo_diagnostics_meta"
    private const val KEY_LAST_LOGGED_EXIT_TIMESTAMP = "last_logged_exit_timestamp"
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EmoRepo-ExitDiag").apply { isDaemon = true }
    }

    fun recordPreviousExitAsync(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appContext = context.applicationContext
        worker.execute {
            runCatching { recordPreviousExitSync(appContext) }
        }
    }

    private fun recordPreviousExitSync(appContext: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val latest = activityManager.getHistoricalProcessExitReasons(appContext.packageName, 0, 1)
            .firstOrNull() ?: return
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastTimestamp = prefs.getLong(KEY_LAST_LOGGED_EXIT_TIMESTAMP, 0L)
        if (latest.timestamp <= lastTimestamp) return
        prefs.edit().putLong(KEY_LAST_LOGGED_EXIT_TIMESTAMP, latest.timestamp).apply()

        val reasonName = processExitReasonName(latest.reason)
        val fields = buildMap<String, Any?> {
            put("reason", reasonName)
            put("reasonCode", latest.reason)
            put("status", latest.status)
            put("importance", latest.importance)
            put("pssKb", latest.pss)
            put("rssKb", latest.rss)
            put("exitTimestamp", latest.timestamp)
        }
        val description = latest.description?.takeIf(String::isNotBlank)
        if (isAbnormalProcessExitReason(latest.reason)) {
            DiagnosticLogger.warn(
                component = "application",
                event = "previous_process_exit",
                message = description ?: "上次进程异常终止：$reasonName",
                fields = fields,
            )
        } else {
            DiagnosticLogger.info(
                component = "application",
                event = "previous_process_exit",
                message = description ?: "上次进程退出：$reasonName",
                fields = fields,
            )
        }
    }

    internal fun processExitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "UNKNOWN($reason)"
    }

    internal fun isAbnormalProcessExitReason(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF,
        ApplicationExitInfo.REASON_USER_REQUESTED,
        ApplicationExitInfo.REASON_USER_STOPPED,
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
        ApplicationExitInfo.REASON_PACKAGE_UPDATED,
        -> false
        else -> true
    }
}
