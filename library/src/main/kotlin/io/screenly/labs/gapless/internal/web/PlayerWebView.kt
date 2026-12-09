package io.screenly.labs.gapless.internal.web

import android.content.Context
import android.webkit.WebView

/**
 * A WebView that never reports itself as reaching below the bottom of its window.
 *
 * WebView takes `getLocationInWindow().y + height` minus the window's height as the part of the
 * page a soft keyboard covers, and leaves it out of the page's visual viewport. A rotated player
 * lays its WebView out at the swapped size and Compose draws the rotation, so the View keeps its
 * unrotated frame: at 90 degrees a 720x1280 WebView in a 1280x720 window, whose bottom WebView
 * places 560 px below the window. The page then lost that much of its visual viewport, and all of
 * it at 180 and 270 degrees, where the frame starts at the bottom edge. `visualViewport.height`
 * came out short or zero, and a focused element scrolled the page to keep itself inside what was
 * left.
 *
 * Moving the reported location up until the bottom meets the window's edge gives no inset without
 * a keyboard and the keyboard's height with one. A WebView that fits inside its window, as an
 * unrotated player does, is reported where it is.
 */
internal class PlayerWebView(context: Context) : WebView(context) {
    override fun getLocationInWindow(outLocation: IntArray) {
        super.getLocationInWindow(outLocation)
        outLocation[1] = topInsideWindow(outLocation[1], height, rootView.height)
    }
}

/**
 * The top a view of [height] at [top] in a window of [windowHeight] is reported at: moved up so it
 * doesn't reach below the window, or [top] when it doesn't. A view taller than the window starts
 * above it.
 */
internal fun topInsideWindow(top: Int, height: Int, windowHeight: Int): Int =
    if (windowHeight > 0 && top + height > windowHeight) windowHeight - height else top
