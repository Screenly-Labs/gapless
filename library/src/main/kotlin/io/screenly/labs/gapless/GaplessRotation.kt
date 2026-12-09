package io.screenly.labs.gapless

/**
 * Screen rotation applied to all rendered content inside [GaplessPlayer], clockwise.
 *
 * Web pages are told the screen is turned too: `screen.width` and `screen.height`,
 * `screen.orientation` and `window.orientation` describe the screen as the viewer sees it, so a
 * page in a player turned 90 degrees on a landscape TV reads a portrait screen. A change applies to
 * pages loaded after it. Media queries on the device's size, such as `device-aspect-ratio`, still
 * describe the display.
 */
public enum class GaplessRotation(internal val degrees: Int) {
    Deg0(0),
    Deg90(90),
    Deg180(180),
    Deg270(270)
}
