package top.e404.emorepo.qqbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import top.e404.emorepo.MainActivity
import top.e404.emorepo.R

/**
 * 可选独立前台保活服务（remoteMessaging 类型，规避 Android 15+ dataSync 6 小时时长上限）。
 * 仅当用户主动开启 QQ 机器人并选择「前台服务」模式时启动，关闭时立即停止并撤掉通知。
 */
class QqBotForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        val notification = buildNotification(this, QqBotRuntime.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        QqBotRuntime.onForegroundServiceStarted(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        QqBotRuntime.onForegroundServiceDestroyed()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "emorepo_qqbot_status"
        private const val NOTIFICATION_ID = 4041

        fun updateNotification(context: Context, state: QqBotRuntimeState) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureChannel(context)
            manager.notify(NOTIFICATION_ID, buildNotification(context, state))
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "QQ 官方机器人收录",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "保持 QQ 官方机器人私聊监听在线"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun buildNotification(context: Context, state: QqBotRuntimeState): Notification {
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val statusText = when (state.phase) {
                QqBotRuntimePhase.RUNNING -> buildString {
                    append("已连接")
                    state.botUsername?.let { append("（$it）") }
                    if (!state.paired && state.pendingPairingCode != null) {
                        append(" · 等待配对")
                    }
                }
                QqBotRuntimePhase.CONNECTING -> "正在连接 QQ 网关..."
                QqBotRuntimePhase.ERROR -> state.lastError ?: "连接异常，等待重连"
                QqBotRuntimePhase.WAITING_ACCESSIBILITY -> "等待无障碍服务"
                QqBotRuntimePhase.STOPPED -> "已停止"
            }
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_emorepo)
                .setContentTitle("表情仓 QQ 机器人")
                .setContentText(statusText)
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(pendingIntent)
                .build()
        }
    }
}
