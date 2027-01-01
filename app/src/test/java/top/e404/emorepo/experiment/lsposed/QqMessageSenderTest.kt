package top.e404.emorepo.experiment.lsposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QqMessageSenderTest {
    @Test
    fun `static pictures use custom emoticon subtype in ordinary chats`() {
        assertEquals(7, emoticonPicSubtype(chatType = 1, originalSubtype = 0))
        assertEquals(7, emoticonPicSubtype(chatType = 2, originalSubtype = 0))
    }

    @Test
    fun `existing GIF subtype and guild subtype remain unchanged`() {
        assertEquals(1, emoticonPicSubtype(chatType = 2, originalSubtype = 1))
        assertEquals(4, emoticonPicSubtype(chatType = 2, originalSubtype = 4))
        assertEquals(0, emoticonPicSubtype(chatType = 4, originalSubtype = 0))
    }

    @Test
    fun `only a configured preview replaces the original summary`() {
        val picture = PictureElement()
        val failures = mutableListOf<Throwable>()
        applyEmoticonPictureSummary(picture, null, failures::add)
        assertEquals("[动画表情]", picture.summary)
        applyEmoticonPictureSummary(picture, "猫猫点头", failures::add)
        assertEquals("猫猫点头", picture.summary)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `host without a summary setter can still send`() {
        val failures = mutableListOf<Throwable>()
        applyEmoticonPictureSummary(Any(), "猫猫点头", failures::add)
        assertTrue(failures.single() is NoSuchMethodException)
    }

    class PictureElement(var summary: String = "[动画表情]")
}
