package top.e404.emorepo.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppSettingsTest {
    @Test
    fun `accepts a public HTTPS repository without credentials in settings`() {
        val valid = settings().validated()
        assertEquals("https://example.com/owner/repository.git", valid.remoteUrl)
        assertEquals(30, valid.recentMaximumRecords)
    }

    @Test
    fun `rejects credentials and queries embedded in remote URL`() {
        assertThrows(IllegalArgumentException::class.java) {
            settings(remoteUrl = "https://token@example.com/repository.git").validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings(remoteUrl = "https://example.com/repository.git?token=secret").validated()
        }
    }

    @Test
    fun `requires effective background interval and identity`() {
        assertThrows(IllegalArgumentException::class.java) {
            settings(backgroundInterval = 10).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings(authorEmail = "invalid").validated()
        }
    }

    @Test
    fun `requires pack list columns between two and six`() {
        assertEquals(DEFAULT_PACK_LIST_COLUMNS, settings().validated().packListColumns)
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(packListColumns = 1).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(packListColumns = 7).validated()
        }
        assertEquals(2, settings().copy(packListColumns = 2).validated().packListColumns)
        assertEquals(6, settings().copy(packListColumns = 6).validated().packListColumns)
    }

    @Test
    fun `requires QQ panel scrub width percent between fifty and one hundred`() {
        assertEquals(DEFAULT_QQ_PANEL_SCRUB_WIDTH_PERCENT, settings().validated().qqPanelScrubWidthPercent)
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(qqPanelScrubWidthPercent = 45).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(qqPanelScrubWidthPercent = 105).validated()
        }
        assertEquals(50, settings().copy(qqPanelScrubWidthPercent = 50).validated().qqPanelScrubWidthPercent)
        assertEquals(100, settings().copy(qqPanelScrubWidthPercent = 100).validated().qqPanelScrubWidthPercent)
    }

    @Test
    fun `requires QQ panel columns between three and eight`() {
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(qqPanelColumns = 2).validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(qqPanelColumns = 9).validated()
        }
        assertEquals(3, settings().copy(qqPanelColumns = 3).validated().qqPanelColumns)
        assertEquals(8, settings().copy(qqPanelColumns = 8).validated().qqPanelColumns)
    }

    @Test
    fun `defaults preserve QQ LSPosed and isolate per-app overlay trigger modes`() {
        val defaults = settings().validated()
        assertEquals(QqIntegrationMode.LSPOSED, defaults.qqIntegrationMode)
        assertEquals(WechatIntegrationMode.DISABLED, defaults.wechatIntegrationMode)
        assertEquals(null, defaults.overlayTriggerForPackage(QQ_PACKAGE_NAME))
        assertEquals(null, defaults.overlayTriggerForPackage(WECHAT_PACKAGE_NAME))

        val mixed = defaults.copy(
            qqIntegrationMode = QqIntegrationMode.ACCESSIBILITY,
            qqOverlayTriggerMode = OverlayTriggerMode.QUICK_TILE,
            wechatIntegrationMode = WechatIntegrationMode.ACCESSIBILITY,
            wechatOverlayTriggerMode = OverlayTriggerMode.FLOATING_BALL,
        ).validated()
        assertEquals(OverlayTriggerMode.QUICK_TILE, mixed.overlayTriggerForPackage(QQ_PACKAGE_NAME))
        assertEquals(OverlayTriggerMode.FLOATING_BALL, mixed.overlayTriggerForPackage(WECHAT_PACKAGE_NAME))
        assertEquals(null, mixed.overlayTriggerForPackage("com.example.other"))
    }

    @Test
    fun `validates floating ball emoji and short text labels by grapheme clusters`() {
        assertEquals("😀", settings().validated().floatingBallLabel)
        assertEquals("🐱", settings().copy(floatingBallLabel = " 🐱 ").validated().floatingBallLabel)
        assertEquals("❤️", settings().copy(floatingBallLabel = "❤️").validated().floatingBallLabel)
        assertEquals("表情", settings().copy(floatingBallLabel = "表情").validated().floatingBallLabel)
        assertEquals(true, isEmojiFloatingBallLabel("😀"))
        assertEquals(true, isEmojiFloatingBallLabel("❤️"))
        assertEquals(false, isEmojiFloatingBallLabel("表"))

        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(floatingBallLabel = "   ").validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(floatingBallLabel = "表情仓").validated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            settings().copy(floatingBallLabel = "😀\n").validated()
        }
    }

    @Test
    fun `gates pack frequency sorting independently on recordUsageHistory`() {
        val disabledHistory = settings().copy(
            recordUsageHistory = false,
            sortByFrequency = true,
            sortPacksByFrequency = true,
        ).validated()
        assertEquals(false, disabledHistory.effectiveSortByFrequency)
        assertEquals(false, disabledHistory.effectiveSortPacksByFrequency)

        val onlyPacks = settings().copy(
            recordUsageHistory = true,
            sortByFrequency = false,
            sortPacksByFrequency = true,
        ).validated()
        assertEquals(false, onlyPacks.effectiveSortByFrequency)
        assertEquals(true, onlyPacks.effectiveSortPacksByFrequency)
    }

    private fun settings(
        remoteUrl: String = "https://example.com/owner/repository.git",
        authorEmail: String = "user@example.com",
        backgroundInterval: Int = 30,
    ) = AppSettings(
        setupComplete = true,
        remoteUrl = remoteUrl,
        authorName = "User",
        authorEmail = authorEmail,
        deviceId = "android-test1234",
        backgroundSyncIntervalMinutes = backgroundInterval,
    )
}
