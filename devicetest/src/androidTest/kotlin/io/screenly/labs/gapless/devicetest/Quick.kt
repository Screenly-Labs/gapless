package io.screenly.labs.gapless.devicetest

/** A scenario of the quick run, which `run.py --quick` runs alone. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Quick
