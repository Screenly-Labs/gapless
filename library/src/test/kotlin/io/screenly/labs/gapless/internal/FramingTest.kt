package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.GaplessPlacement
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FramingTest {

    @Test
    fun `contain fits inside the box`() {
        assertEquals(1440 to 1080, fittedSize(1920, 1080, 4f / 3, cover = false)) // pillarbox
        assertEquals(1920 to 800, fittedSize(1920, 1080, 2.4f, cover = false)) // letterbox
        assertEquals(1080 to 608, fittedSize(1080, 1920, 16f / 9, cover = false)) // portrait screen
    }

    @Test
    fun `cover fills the box and spills over one side`() {
        assertEquals(1920 to 1440, fittedSize(1920, 1080, 4f / 3, cover = true))
        assertEquals(2592 to 1080, fittedSize(1920, 1080, 2.4f, cover = true))
        assertEquals(3413 to 1920, fittedSize(1080, 1920, 16f / 9, cover = true))
    }

    @Test
    fun `display size squares non-square pixels`() {
        assertEquals(ContentSize(1024f, 576f), ContentSize.of(720 * (1024f / 720), 576))
        assertEquals(null, ContentSize.of(0, 1080))
        assertEquals(null, ContentSize.of(1920, null))
    }

    @Test
    fun `content of the box's own shape fills it either way`() {
        assertEquals(1920 to 1080, fittedSize(1920, 1080, 16f / 9, cover = false))
        assertEquals(1920 to 1080, fittedSize(1920, 1080, 16f / 9, cover = true))
    }

    @Test
    fun `original keeps the content's own size, larger or smaller than the box`() {
        assertEquals(3840 to 2160, contentBox(1920, 1080, ContentSize(3840f, 2160f), GaplessFit.Original))
        assertEquals(640 to 480, contentBox(1920, 1080, ContentSize(640f, 480f), GaplessFit.Original))
    }

    @Test
    fun `each fit lays out 4 by 3 content in a 16 by 9 box`() {
        val size = ContentSize(800f, 600f)
        assertEquals(1440 to 1080, contentBox(1920, 1080, size, GaplessFit.Contain))
        assertEquals(1920 to 1440, contentBox(1920, 1080, size, GaplessFit.Cover))
        assertEquals(800 to 600, contentBox(1920, 1080, size, GaplessFit.Original))
        assertNull(contentBox(1920, 1080, size, GaplessFit.Stretch))
    }

    @Test
    fun `content of unknown size fills the box whatever the fit`() {
        for (fit in GaplessFit.entries) assertNull(contentBox(1920, 1080, null, fit))
    }

    @Test
    fun `a placement covers its share of the player in pixels`() {
        assertArrayEquals(intArrayOf(0, 0, 1920, 1080), placedBox(1920, 1080, GaplessPlacement.Full))
        assertArrayEquals(intArrayOf(0, 864, 1920, 216), placedBox(1920, 1080, GaplessPlacement(0f, 0.8f, 1f, 0.2f)))
        assertArrayEquals(intArrayOf(960, 0, 960, 1080), placedBox(1920, 1080, GaplessPlacement(0.5f, 0f, 0.5f, 1f)))
    }

    @Test
    fun `placements that meet as fractions meet in pixels`() {
        val third = 1f / 3
        val boxes = (0..2).map { placedBox(1280, 720, GaplessPlacement(x = it * third, width = third)) }
        assertEquals(0, boxes[0][0])
        assertEquals(boxes[0][0] + boxes[0][2], boxes[1][0])
        assertEquals(boxes[1][0] + boxes[1][2], boxes[2][0])
        assertEquals(1280, boxes[2][0] + boxes[2][2])
    }

    @Test
    fun `a placement must be inside the player and not empty`() {
        assertThrows<IllegalArgumentException> { GaplessPlacement(width = 0f) }
        assertThrows<IllegalArgumentException> { GaplessPlacement(x = -0.1f) }
        assertThrows<IllegalArgumentException> { GaplessPlacement(x = 0.6f, width = 0.5f) }
        assertThrows<IllegalArgumentException> { GaplessPlacement(y = 0.9f, height = 0.2f) }
    }

    @Test
    fun `content too large for Compose to lay out is scaled down to the limit, keeping its shape`() {
        // A 1920 x 1 page covering a 1920 x 1080 player would be 2,073,600 x 1080.
        val (w, h) = contentBox(1920, 1080, ContentSize(1920f, 1f), GaplessFit.Cover)!!
        assertEquals(MAX_LAYOUT_SIDE, w)
        assertEquals(4, h)
        assertEquals(MAX_LAYOUT_SIDE to 4096, contentBox(1920, 1080, ContentSize(70_000f, 35_000f), GaplessFit.Original))
    }
}
