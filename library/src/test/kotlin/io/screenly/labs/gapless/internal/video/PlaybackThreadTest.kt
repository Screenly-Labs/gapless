package io.screenly.labs.gapless.internal.video

import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackThreadTest {

    @Test
    fun `an exception thrown on the thread is handed over and the thread keeps working`() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val thread = PlaybackThread("test") { crashes += it }
        val handler = Handler(thread.looper)
        val after = CountDownLatch(1)

        handler.post { throw IllegalStateException("boom") }
        handler.post { after.countDown() }

        assertTrue("a message posted after the exception still runs", after.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("boom"), crashes.map { it.message })
        assertTrue(thread.isAlive)

        thread.quit()
        thread.join(5_000)
        assertFalse("quit ends the thread", thread.isAlive)
    }
}
