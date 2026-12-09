package io.screenly.labs.gapless.internal.web

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerWebViewTest {
    @Test
    fun `a view taller than its window ends at the window's bottom`() {
        // A portrait page in a player turned 90 degrees on a 1280x720 screen.
        assertEquals(720 - 1280, topInsideWindow(top = 0, height = 1280, windowHeight = 720))
        // At 180 and 270 degrees the unrotated frame starts at the window's bottom edge.
        assertEquals(720 - 1280, topInsideWindow(top = 720, height = 1280, windowHeight = 720))
    }

    @Test
    fun `a view that fits its window is where it is`() {
        assertEquals(0, topInsideWindow(top = 0, height = 720, windowHeight = 720))
        assertEquals(100, topInsideWindow(top = 100, height = 400, windowHeight = 720))
    }

    @Test
    fun `a view that hangs off the bottom is moved up only as far as it has to`() {
        assertEquals(320, topInsideWindow(top = 500, height = 400, windowHeight = 720))
    }

    @Test
    fun `a view not yet in a window is left alone`() {
        assertEquals(0, topInsideWindow(top = 0, height = 1280, windowHeight = 0))
    }
}
