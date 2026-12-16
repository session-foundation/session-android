package org.thoughtcrime.securesms.home

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

@RunWith(JUnit4::class)
class HeroImageDialogFitTest {

    private val heights = mapOf("full" to 700, "compact" to 640, "smallest" to 580)
    private val candidates = listOf("full", "compact", "smallest")

    @Test
    fun `the full layout is used when it fits`() {
        assertEquals("full", firstThatFits(candidates, 800) { heights.getValue(it) })
    }

    @Test
    fun `a layout exactly as tall as the space fits`() {
        assertEquals("full", firstThatFits(candidates, 700) { heights.getValue(it) })
    }

    @Test
    fun `the compact layout is used when only it and smaller fit`() {
        assertEquals("compact", firstThatFits(candidates, 650) { heights.getValue(it) })
    }

    @Test
    fun `the smallest layout is used when only it fits`() {
        assertEquals("smallest", firstThatFits(candidates, 600) { heights.getValue(it) })
    }

    @Test
    fun `the smallest layout is used, scrolling, when none fits`() {
        assertEquals("smallest", firstThatFits(candidates, 300) { heights.getValue(it) })
    }

    @Test
    fun `layouts after the first that fits are not measured`() {
        val measured = mutableListOf<String>()

        firstThatFits(candidates, 650) { measured += it; heights.getValue(it) }

        assertEquals(listOf("full", "compact"), measured)
    }
}
