package com.talosross.summaryyou.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PagesTest {

    @Test
    fun `pages keep their numbers, even blank ones`() {
        val pages = splitPages("@@PAGE 1\nOne\n@@PAGE 2\n@@PAGE 3\nThree")
        assertEquals(mapOf(1 to "One", 2 to "", 3 to "Three"), pages)
    }

    @Test
    fun `a picture keeps its place among the paragraphs`() {
        val page = readPage("Before\n@@PHOTO 500 140 660 500\nAfter")
        assertEquals(listOf(BlockKind.TEXT, BlockKind.PHOTO, BlockKind.TEXT), page.body.map { it.kind })
        assertEquals(listOf(500, 140, 660, 500), page.body[1].box)
    }

    @Test
    fun `notes are kept apart from the text`() {
        val page = readPage("@@NUMBER 12\n@@HEADER Chapter 2\n# Title\nText (1)\n@@NOTES\n(1) A note")
        assertEquals("12", page.printedNumber)
        assertEquals("Chapter 2", page.header)
        assertEquals(listOf(BlockKind.TITLE, BlockKind.TEXT), page.body.map { it.kind })
        assertEquals(listOf("(1) A note"), page.notes.map { it.text })
    }

    @Test
    fun `a picture marker never shows as text, even with direction signs`() {
        val page = readPage("\u200F@@PHOTO 1 2 3 4\nPHOTO@@\n`@@photos`")
        assertEquals(listOf(BlockKind.PHOTO, BlockKind.PHOTO, BlockKind.PHOTO), page.body.map { it.kind })
    }

    @Test
    fun `a page left empty or in its own language is not translated`() {
        val english = "The author said that the great days of freedom had come to everyone."
        assertFalse(isTranslated(english, arabic = true, inked = true))
        assertFalse(isTranslated("", arabic = true, inked = true))
        assertTrue(isTranslated("", arabic = true, inked = false))
        assertTrue(isTranslated("قال المؤلف إن أيام الحرية العظيمة قد أقبلت على الناس جميعا.", true, true))
    }

    @Test
    fun `centred lines are marked and stray writing is refused`() {
        val page = readPage(">> # Chaos\n# >> Signs\nText")
        assertEquals(listOf(true, true, false), page.body.map { it.centered })
        assertEquals(listOf("Chaos", "Signs", "Text"), page.body.map { it.text })
        assertFalse(isTranslated("قال ใคร ไม่ المؤلف", arabic = true, inked = true))
    }
}
