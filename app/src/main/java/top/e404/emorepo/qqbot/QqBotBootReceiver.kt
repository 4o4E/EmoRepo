package top.e404.emorepo.qqbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 仅当用户同时开启了「QQ 机器人总开关 + 前台服务模式 + 开机自动启动」时，才在设备重启后拉起前台服务；
 * 任一条件不满足则直接返回，不产生任何后台开销。
 */
class QqBotBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        val settings = QqBotSettingsStore(appContext).load()
        if (
            settings.enabled &&
            settings.keepAliveMode == QqBotKeepAliveMode.FOREGROUND_SERVICE &&
            settings.autoStartOnBoot
        ) {
            QqBotRuntime.reconcile(appContext)
        }
    }
}
