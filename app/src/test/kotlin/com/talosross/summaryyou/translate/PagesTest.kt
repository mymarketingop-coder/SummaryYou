package com.talosross.summaryyou.translate

import org.junit.Assert.assertEquals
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
}
