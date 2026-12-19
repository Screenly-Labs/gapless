package io.screenly.labs.gapless.internal.web

import io.screenly.labs.gapless.internal.ContentSize

/**
 * Lays the page out [viewport] CSS pixels wide, whatever its own viewport tag says: sets
 * every viewport tag to that width, adds one if there is none, and keeps them so if the page
 * changes them. With wide viewport and overview mode on, WebView then zooms the page to the
 * view's width. The view has the viewport's shape, so the height comes out right too.
 */
internal fun viewportScript(viewport: ContentSize): String {
    val content = "width=${viewport.width.toInt()}"
    return """
        (function () {
          if (window !== window.top) return;
          var content = '$content';
          function apply() {
            var tags = document.querySelectorAll('meta[name="viewport"]');
            if (!tags.length) {
              var tag = document.createElement('meta');
              tag.name = 'viewport';
              (document.head || document.documentElement).appendChild(tag);
              tags = [tag];
            }
            for (var i = 0; i < tags.length; i++) if (tags[i].content !== content) tags[i].content = content;
          }
          apply();
          new MutationObserver(apply).observe(document.documentElement,
              { childList: true, subtree: true, attributes: true, attributeFilter: ['content'] });
        })();
    """.trimIndent()
}

/**
 * Tells a page the screen is turned [degrees] clockwise, as the player shows it.
 *
 * WebView only knows the display, so in a player turned 90 or 270 degrees a page laid out portrait
 * still read a landscape `screen.width` and `screen.height`, `screen.orientation` and
 * `window.orientation`. This swaps the screen's width and height for a quarter turn and moves the
 * orientation on by [degrees]: on a landscape TV, 90 reads `portrait-primary` and 180
 * `landscape-secondary`. Media queries on the device's size can't be changed from a script and
 * still describe the display; `orientation` and the other viewport queries were already right.
 */
internal fun screenRotationScript(degrees: Int): String {
    val turn = ((degrees / 90) % 4 + 4) % 4
    return """
        (function () {
          var turn = $turn;
          if (!turn) return;
          function getter(obj, name) {
            for (var p = obj; p; p = Object.getPrototypeOf(p)) {
              var d = Object.getOwnPropertyDescriptor(p, name);
              if (d && d.get) return function () { return d.get.call(obj); };
            }
            return null;
          }
          function define(obj, name, get) {
            try { Object.defineProperty(obj, name, { get: get, configurable: true, enumerable: true }); } catch (e) {}
          }
          var s = window.screen;
          if (turn % 2) {
            var w = getter(s, 'width'), h = getter(s, 'height');
            var aw = getter(s, 'availWidth'), ah = getter(s, 'availHeight');
            if (w && h) { define(s, 'width', h); define(s, 'height', w); }
            if (aw && ah) { define(s, 'availWidth', ah); define(s, 'availHeight', aw); }
          }
          var types = ['landscape-primary', 'portrait-primary', 'landscape-secondary', 'portrait-secondary'];
          var o = s.orientation, type = o && getter(o, 'type'), angle = o && getter(o, 'angle');
          if (type && angle) {
            define(o, 'type', function () {
              var i = types.indexOf(type());
              return i < 0 ? type() : types[(i + turn) % 4];
            });
            define(o, 'angle', function () { return (angle() + turn * 90) % 360; });
          }
          var wo = typeof window.orientation === 'number' && getter(window, 'orientation');
          if (wo) {
            define(window, 'orientation', function () {
              var a = (wo() + turn * 90) % 360;
              return a > 180 ? a - 360 : a;
            });
          }
        })();
    """.trimIndent()
}
