package top.e404.emorepo.overlay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.e404.emorepo.config.AppSettings
import top.e404.emorepo.config.QQ_PACKAGE_NAME
import top.e404.emorepo.config.QqIntegrationMode
import top.e404.emorepo.config.WECHAT_PACKAGE_NAME
import top.e404.emorepo.config.WechatIntegrationMode

class StaticGifEncoderTest {
    @Test
    fun `encodes transparent multi-color image into valid decodable GIF89a with LZW reset`() {
        val width = 180
        val height = 180
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                pixels[idx] = when {
                    x < 40 && y < 40 -> 0x00000000 // 完全透明区
                    x >= 140 && y < 40 -> (0xFF shl 24) or (240 shl 16) or (30 shl 8) or 30 // 亮红
                    else -> {
                        val r = (x * 255) / width
                        val g = (y * 255) / height
                        val b = ((x + y) * 127) / width
                        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
                    }
                }
            }
        }

        val out = ByteArrayOutputStream()
        StaticGifEncoder.encodeArgb(pixels, width, height, out, repeatFrames = 1)
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 100)
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B.toByte(), bytes.last())

        // 用真实 JDK GIFImageReader 解码校验比特流与透明通道完整性
        val decoded = ImageIO.read(ByteArrayInputStream(bytes))
        assertNotNull(decoded)
        assertEquals(width, decoded.width)
        assertEquals(height, decoded.height)

        val transparentPixel = decoded.getRGB(10, 10)
        assertEquals("左上透明区域必须保持 alpha=0", 0, (transparentPixel ushr 24) and 0xFF)

        val redPixel = decoded.getRGB(160, 15)
        assertEquals(255, (redPixel ushr 24) and 0xFF)
        assertTrue(((redPixel ushr 16) and 0xFF) >= 210)
        assertTrue(((redPixel ushr 8) and 0xFF) <= 60)
    }

    @Test
    fun `scales oversized images proportionally and keeps small images untouched`() {
        assertEquals(512 to 256, StaticGifSendCache.computeTargetSize(1024, 512, 512))
        assertEquals(256 to 512, StaticGifSendCache.computeTargetSize(512, 1024, 512))
        assertEquals(240 to 320, StaticGifSendCache.computeTargetSize(240, 320, 512))
    }

    @Test
    fun `static to gif switch only applies to enabled accessibility targets independently`() {
        val defaults = AppSettings(
            setupComplete = true,
            remoteUrl = "https://github.com/4o4E/emorepo-demo.git",
            authorName = "Tester",
            authorEmail = "tester@example.com",
            deviceId = "dev-1",
        )
        assertFalse(defaults.shouldConvertStaticToGif(QQ_PACKAGE_NAME))
        assertFalse(defaults.shouldConvertStaticToGif(WECHAT_PACKAGE_NAME))

        // QQ LSPosed 即使置位也不走静图转 GIF
        val lspWithFlag = defaults.copy(
            qqIntegrationMode = QqIntegrationMode.LSPOSED,
            qqAccessibilityStaticToGif = true,
        )
        assertFalse(lspWithFlag.shouldConvertStaticToGif(QQ_PACKAGE_NAME))

        // QQ 无障碍和微信无障碍相互独立
        val qqOnly = defaults.copy(
            qqIntegrationMode = QqIntegrationMode.ACCESSIBILITY,
            wechatIntegrationMode = WechatIntegrationMode.ACCESSIBILITY,
            qqAccessibilityStaticToGif = true,
            wechatAccessibilityStaticToGif = false,
        )
        assertTrue(qqOnly.shouldConvertStaticToGif(QQ_PACKAGE_NAME))
        assertFalse(qqOnly.shouldConvertStaticToGif(WECHAT_PACKAGE_NAME))
    }
}
