package com.talosross.summaryyou.translate

import org.junit.Assert.assertEquals
import org.junit.Test

class PageLookTest {
    private val width = 400
    private val height = 600
    private val ink = BooleanArray(width * height)

    private fun fill(left: Int, top: Int, right: Int, bottom: Int, step: Int = 1) {
        for (y in top until bottom) for (x in left until right step step) ink[y * width + x] = true
    }

    @Test
    fun `lines give the margins and a solid block is a picture`() {
        for (i in 0 until 8) fill(48, 60 + i * 16, 352, 70 + i * 16, step = 3)
        fill(100, 220, 300, 340)
        val look = lookOf(width, height, ink)
        assertEquals(0.12f, look.left, 0.01f)
        assertEquals(10f / height, look.line!!, 0.001f)
        assertEquals(listOf(Area(0.25f, 220f / height, 0.75f, 340f / height)), look.pictures)
    }

    @Test
    fun `the frame of a table is not a picture`() {
        fill(50, 100, 52, 300)
        fill(350, 100, 352, 300)
        assertEquals(emptyList<Area>(), lookOf(width, height, ink).pictures)
    }
}
