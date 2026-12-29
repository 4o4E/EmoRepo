package top.e404.emorepo.overlay

import android.app.Activity
import android.os.Bundle

/** 仅用于低版本系统或无障碍未开启时收起下拉控制中心的透明瞬关页。 */
class ShadeCollapseActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_OPEN_PANEL, false) == true) {
            EmoRepoAccessibilityService.openPanelFromQuickTile()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_OPEN_PANEL = "open_panel"
    }
}
