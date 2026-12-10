package io.screenly.labs.gapless.internal.video

import android.os.Looper
import android.os.Process
import java.util.concurrent.CountDownLatch

/**
 * A thread for one ExoPlayer's playback work that survives an exception thrown on it.
 *
 * ExoPlayer turns its own failures into player errors, but a part of Media3 that posts to the
 * playback thread by itself, such as the RTSP client, can throw past that. On ExoPlayer's own
 * thread that ends the process. Here it is caught and handed to [onCrash], and the thread goes on
 * handling messages so that the broken player can still be released.
 *
 * [onCrash] runs on this thread.
 */
internal class PlaybackThread(name: String, private val onCrash: (Throwable) -> Unit) : Thread(name) {
    private val ready = CountDownLatch(1)
    private lateinit var threadLooper: Looper

    /** The looper to give to `ExoPlayer.Builder.setPlaybackLooper`. Starts the thread on first use. */
    val looper: Looper by lazy {
        start()
        ready.await()
        threadLooper
    }

    override fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        Looper.prepare()
        threadLooper = Looper.myLooper()!!
        ready.countDown()
        while (true) {
            try {
                Looper.loop()
                return // quit() was called
            } catch (e: Exception) {
                onCrash(e)
            }
        }
    }

    /** Ends the thread once the messages already due have run. */
    fun quit() {
        if (ready.count == 0L) threadLooper.quitSafely()
    }
}
