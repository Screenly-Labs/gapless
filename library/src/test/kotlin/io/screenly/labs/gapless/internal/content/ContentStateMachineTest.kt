package io.screenly.labs.gapless.internal.content

import io.screenly.labs.gapless.internal.PlaybackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ContentStateMachineTest {
    private val shown = mutableListOf<UUID>()
    private val machine = ContentStateMachine().also { it.onShown = { id -> shown += id } }

    private fun item() = PlaybackItem.Content(content = {})

    @Test
    fun `staged content is ready once laid out`() {
        val next = item()
        machine.prepare(next)
        assertFalse(machine.isStagedReady)
        machine.onLaidOut(next.playbackId)
        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `staged content goes in the slot not on screen and is shown at its cut`() {
        val first = item()
        machine.play(first)
        val active = machine.renderState.activeSlot
        val next = item()
        machine.prepare(next)
        assertEquals(first.playbackId, machine.renderState.slots[active]?.playbackId)
        assertEquals(next.playbackId, machine.renderState.slots[1 - active]?.playbackId)

        machine.play(next)
        assertEquals(1 - active, machine.renderState.activeSlot)
        assertEquals(next.playbackId, machine.renderState.showing)
    }

    @Test
    fun `started once drawn, and only once`() {
        val first = item()
        machine.play(first)
        assertTrue(shown.isEmpty())
        machine.onDrawn(first.playbackId)
        machine.onDrawn(first.playbackId)
        assertEquals(listOf(first.playbackId), shown)
    }

    @Test
    fun `a draw for content no longer showing is ignored`() {
        val first = item()
        machine.play(first)
        machine.play(item())
        machine.onDrawn(first.playbackId)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `content cut away from is dropped once the new one is drawn`() {
        val first = item()
        machine.play(first)
        machine.onDrawn(first.playbackId)
        val next = item()
        machine.play(next)
        machine.onDrawn(next.playbackId)
        assertNull(machine.renderState.slots[1 - machine.renderState.activeSlot])
    }

    @Test
    fun `content staged before the current one is drawn keeps its slot`() {
        val first = item()
        machine.play(first)
        val next = item()
        machine.prepare(next)
        machine.onDrawn(first.playbackId)
        assertEquals(next.playbackId, machine.renderState.slots[1 - machine.renderState.activeSlot]?.playbackId)
    }

    @Test
    fun `content played without being staged goes in the slot not on screen`() {
        val first = item()
        machine.play(first)
        val active = machine.renderState.activeSlot
        val cold = item()
        machine.play(cold)
        assertEquals(1 - active, machine.renderState.activeSlot)
        assertEquals(cold.playbackId, machine.renderState.slots[1 - active]?.playbackId)
        assertEquals("the outgoing content stays until the new one is drawn", first.playbackId, machine.renderState.slots[active]?.playbackId)
    }

    @Test
    fun `staging again replaces what was staged`() {
        val first = item()
        machine.play(first)
        val a = item()
        machine.prepare(a)
        machine.onLaidOut(a.playbackId)
        val b = item()
        machine.prepare(b)
        assertFalse("b isn't laid out yet", machine.isStagedReady)
        assertEquals(b.playbackId, machine.renderState.slots[1 - machine.renderState.activeSlot]?.playbackId)
        machine.onLaidOut(b.playbackId)
        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `content staged a while ago is still ready when staged again`() {
        val a = item()
        machine.prepare(a)
        machine.onLaidOut(a.playbackId)
        // Three more laid out in between: the four most recent are remembered.
        repeat(3) { machine.onLaidOut(item().playbackId) }
        machine.prepare(a)
        assertTrue(machine.isStagedReady)
        repeat(4) { machine.onLaidOut(item().playbackId) }
        assertFalse("forgotten after four others", machine.isStagedReady)
    }

    @Test
    fun `content played again after a cut is reported shown again`() {
        val a = item()
        machine.play(a)
        machine.onDrawn(a.playbackId)
        val b = item()
        machine.play(b)
        machine.onDrawn(b.playbackId)
        val again = item()
        machine.play(again)
        machine.onDrawn(again.playbackId)
        assertEquals(listOf(a.playbackId, b.playbackId, again.playbackId), shown)
    }

    @Test
    fun `nothing is reported after clear`() {
        val a = item()
        machine.play(a)
        machine.clear()
        machine.onDrawn(a.playbackId)
        assertTrue(shown.isEmpty())
        assertNull(machine.renderState.showing)
    }

    @Test
    fun `clear empties both slots`() {
        machine.play(item())
        machine.prepare(item())
        machine.clear()
        assertTrue(machine.renderState.slots.all { it == null })
        assertFalse(machine.isStagedReady)
    }
}
