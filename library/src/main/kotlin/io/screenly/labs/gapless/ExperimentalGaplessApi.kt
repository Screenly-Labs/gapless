package io.screenly.labs.gapless

/**
 * Marks API that is experimental: it works and is tested, but its shape and behaviour may change
 * in any release, without a deprecation cycle. Today that is synced playback, playing video on a
 * start time ([GaplessController.play] with `startAtMs`) and the [GaplessClock] it is kept to, and
 * the compositor ([GaplessVideoConfig.compositor]).
 *
 * Kotlin doesn't ask for the opt-in where a constructor argument is passed, so setting
 * `compositor = true` compiles without it; reading the property needs it.
 *
 * Opt in with `@OptIn(ExperimentalGaplessApi::class)` where you use it.
 */
@RequiresOptIn(
    message = "This API is experimental (synced playback, the compositor); it may change in any release.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.PROPERTY)
public annotation class ExperimentalGaplessApi
