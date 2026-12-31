package top.e404.emorepo.git

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import top.e404.emorepo.MainActivity
import top.e404.emorepo.R
import top.e404.emorepo.diagnostics.DiagnosticLogger

/**
 * 负责以 Android 系统通知展示 Git 本地提交与远端同步/推送失败（不使用短暂 Toast），
 * 采用固定通知 ID 原地更新避免重试刷屏，并在同步成功时自动清除。
 */
object SyncFailureNotifier {
    private const val CHANNEL_ID = "emorepo_sync_alerts"
    private const val NOTIFICATION_ID = 4042

    fun notifyFailure(context: Context, title: String, message: String) {
        val appContext = context.applicationContext
        val sanitized = message.trim().ifEmpty { "请打开 EmoRepo 查看同步状态" }
        if (!canPostNotifications(appContext)) {
            DiagnosticLogger.warn(
                component = "sync_notifier",
                event = "notification_permission_missing",
                message = "未授予通知权限，跳过系统失败通知",
                fields = mapOf("title" to title),
            )
            return
        }
        runCatching {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            ensureChannel(manager)
            val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                appContext,
                NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_emorepo)
                .setContentTitle(title)
                .setContentText(sanitized)
                .setStyle(NotificationCompat.BigTextStyle().bigText(sanitized))
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        }.onFailure { error ->
            DiagnosticLogger.warn(
                component = "sync_notifier",
                event = "notification_post_failed",
                message = error.message,
                error = error,
            )
        }
    }

    fun clear(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            manager.cancel(NOTIFICATION_ID)
        }
    }

    private fun canPostNotifications(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "同步异常提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "本地提交或远端推送失败时发出提醒"
        }
        manager.createNotificationChannel(channel)
    }
}
