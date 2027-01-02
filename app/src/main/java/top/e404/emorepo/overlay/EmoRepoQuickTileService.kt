package top.e404.emorepo.overlay

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import top.e404.emorepo.config.SettingsStore

/**
 * 下拉控制中心快捷开关（Quick Settings Tile）：
 * 点击后收起下拉栏并在当前已启用无障碍模式的微信或 QQ 聊天页展开一次表情面板。
 */
class EmoRepoQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        val action: () -> Unit = {
            if (EmoRepoAccessibilityService.isRunning()) {
                if (Build.VERSION.SDK_INT >= 31) {
                    EmoRepoAccessibilityService.openPanelFromQuickTile()
                } else {
                    launchShadeCollapse(openPanelAfter = true)
                }
            } else {
                launchShadeCollapse(openPanelAfter = false)
                val message = when (EmoRepoAccessibilityService.currentState(applicationContext)) {
                    AccessibilityServiceState.MALFUNCTIONING ->
                        "无障碍服务出现故障，请前往系统无障碍设置关闭后重新开启"
                    else -> "请先在 EmoRepo 设置中开启无障碍服务"
                }
                Toast.makeText(
                    applicationContext,
                    message,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        if (isLocked) unlockAndRun(action) else action()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val settings = SettingsStore(applicationContext).load()
        val serviceState = EmoRepoAccessibilityService.currentState(applicationContext)
        val active = serviceState == AccessibilityServiceState.RUNNING &&
            settings.isAccessibilityOverlayEnabledForAnyApp()
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                serviceState == AccessibilityServiceState.MALFUNCTIONING -> "无障碍故障"
                serviceState != AccessibilityServiceState.RUNNING -> "未开启无障碍"
                !settings.isAccessibilityOverlayEnabledForAnyApp() -> "未启用应用"
                else -> "展开表情面板"
            }
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun launchShadeCollapse(openPanelAfter: Boolean) {
        val intent = Intent(this, ShadeCollapseActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            .putExtra(ShadeCollapseActivity.EXTRA_OPEN_PANEL, openPanelAfter)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapseModern(intent)
        } else {
            startActivityAndCollapse(intent)
        }
    }

    @TargetApi(34)
    private fun startActivityAndCollapseModern(intent: Intent) {
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_SHADE_COLLAPSE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        startActivityAndCollapse(pendingIntent)
    }

    private companion object {
        const val REQUEST_CODE_SHADE_COLLAPSE = 0xE405
    }
}
