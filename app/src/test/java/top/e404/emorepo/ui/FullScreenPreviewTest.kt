package top.e404.emorepo.ui

import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Test

class FullScreenPreviewTest {
    @Test
    fun `places the name below the fitted image when there is room`() {
        val imageBottom = fittedPreviewImageBottom(IntSize(400, 800), IntSize(800, 400), padding = 12)

        assertEquals(502, previewLabelTop(availableHeight = 776, labelHeight = 48,
            imageBottom = imageBottom?.roundToInt(), gap = 8, bottomMargin = 16))
    }

    @Test
    fun `uses the inset bottom position for a tall image or when the keyboard covers the gap`() {
        val viewport = IntSize(400, 800)
        val tallImageBottom = fittedPreviewImageBottom(viewport, IntSize(400, 1100), padding = 12)
        val squareImageBottom = fittedPreviewImageBottom(viewport, IntSize(400, 400), padding = 12)

        assertEquals(712, previewLabelTop(availableHeight = 776, labelHeight = 48,
            imageBottom = tallImageBottom?.roundToInt(), gap = 8, bottomMargin = 16))
        assertEquals(436, previewLabelTop(availableHeight = 500, labelHeight = 48,
            imageBottom = squareImageBottom?.roundToInt(), gap = 8, bottomMargin = 16))
    }

    @Test
    fun `uses original image mime type when forwarding`() {
        assertEquals("image/png", imageMimeType("png"))
        assertEquals("image/jpeg", imageMimeType("jpeg"))
        assertEquals("image/gif", imageMimeType("GIF"))
        assertEquals("image/webp", imageMimeType("webp"))
    }
}
