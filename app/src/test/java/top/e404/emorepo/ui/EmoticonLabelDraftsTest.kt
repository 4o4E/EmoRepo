package top.e404.emorepo.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmoticonLabelDraftsTest {
    private val drafts = EmoticonLabelDrafts()
    private val saved = mutableListOf<String>()

    @Test
    fun `submitting the outgoing emoticon leaves the next emoticon untouched`() {
        drafts.edit("a", "旧名", "新名")

        assertEquals("乙", drafts.text("b", "乙"))
        assertTrue(drafts.submit("b", "乙", saved::add))
        assertTrue(saved.isEmpty())
        assertTrue(drafts.submit("a", "旧名", saved::add))
        assertEquals(listOf("新名"), saved)
        assertEquals("乙", drafts.text("b", "乙"))
        drafts.onSaved("a")
        assertEquals("新名", drafts.text("a", "新名"))
    }

    @Test
    fun `clearing a name is submitted while whitespace only changes are not`() {
        drafts.edit("a", "旧名", " 旧名 ")
        assertTrue(drafts.submit("a", "旧名", saved::add))
        assertTrue(saved.isEmpty())
        assertEquals("旧名", drafts.text("a", "旧名"))

        drafts.edit("a", "旧名", "")
        assertTrue(drafts.submit("a", "旧名", saved::add))
        assertEquals(listOf(""), saved)
    }

    @Test
    fun `invalid name is not submitted and keeps the draft`() {
        val tooLong = "名".repeat(1_000)
        drafts.edit("a", null, tooLong)

        assertFalse(drafts.submit("a", null, saved::add))
        assertTrue(saved.isEmpty())
        assertNotNull(drafts.error("a"))
        assertEquals(tooLong, drafts.text("a", null))

        drafts.edit("a", null, "短名")
        assertNull(drafts.error("a"))
    }

    @Test
    fun `failed save keeps the draft for retry`() {
        drafts.edit("a", null, "新名")
        drafts.submit("a", null, saved::add)
        assertFalse(drafts.submit("a", null, saved::add))
        drafts.onSaveFailed("a", "写入失败")

        assertEquals("写入失败", drafts.error("a"))
        assertTrue(drafts.isDirty("a", null))
        assertTrue(drafts.submit("a", null, saved::add))
        assertEquals(listOf("新名", "新名"), saved)
    }

    @Test
    fun `edits made during a save survive its completion`() {
        drafts.edit("a", "旧名", "新名")
        drafts.submit("a", "旧名", saved::add)
        drafts.edit("a", "旧名", "旧名")
        drafts.onSaved("a")

        assertEquals("旧名", drafts.text("a", "新名"))
        assertTrue(drafts.isDirty("a", "新名"))

        drafts.submit("a", "新名", saved::add)
        drafts.onSaved("a")
        assertEquals("旧名", drafts.text("a", "旧名"))
        assertFalse(drafts.isDirty("a", "旧名"))
    }
}
