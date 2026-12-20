package io.screenly.labs.gapless.devicetest

import org.junit.Assert.fail
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Every playback scenario, played and measured on the device. A test fails when playback broke:
 * an asset that never started, an error on a file that should play, a cut made the wrong way, a
 * clip that never reached the screen, events out of order, or a decoder left open. How well it
 * played, the numbers, goes to the results that devicetest/run.py compares with the device's
 * baseline.
 *
 * The test runs once per scenario, named after it. Every scenario in [Scenario.all] runs, in its
 * order, unless the instrumentation is given `scenarios` (names, comma-separated) or `quick=true`
 * (those marked [Scenario.quick]).
 */
@RunWith(Parameterized::class)
class Scenarios(private val name: String) {

    @Test fun scenario() = check(name)

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun names(): List<String> {
            val args = InstrumentationRegistry.getArguments()
            args.getString("scenarios")?.let { asked ->
                val names = asked.split(',').map(String::trim).filter(String::isNotEmpty)
                val unknown = names.filterNot(Scenario.all::containsKey)
                require(unknown.isEmpty()) { "no scenario named ${unknown.joinToString()}" }
                return names
            }
            val quick = args.getString("quick") == "true"
            return Scenario.all.values.filter { !quick || it.quick }.map { it.name }
        }
    }

    private fun check(name: String) {
        val scenario = Scenario.all.getValue(name)
        Results.clear(name)
        assumeTrue(
            "can leave the decoders broken until a reboot: run it on its own with --risky",
            !scenario.risky || InstrumentationRegistry.getArguments().getString("risky") == "true",
        )
        val missing = scenario.needs.filterNot(Media::canDecode)
        assumeTrue("no decoder declares it can play $missing", missing.isEmpty())

        val run = ScenarioRunner(scenario).run()
        val analysis = Analysis(scenario, run)
        val failures = run.problems +
            analysis.unexpectedErrors.map { "error: $it" } +
            analysis.wrongCuts.map { "wrong cut: $it" } +
            analysis.unseenClips.map { "never on screen: $it" } +
            analysis.eventOrder.map { "events: $it" } +
            (if (run.decodersLeftOpen > 0) listOf("${run.decodersLeftOpen} decoders left open after the player closed") else emptyList()) +
            scenario.check(analysis)
        Results.write(scenario, run, analysis, failures, scenario.limits(analysis))
        val issue = scenario.knownIssue
        when {
            issue == null -> if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
            // A known bug: expected to fail until it's fixed, then the mark comes off.
            failures.isEmpty() -> fail("#$issue looks fixed: this scenario no longer fails, so take its knownIssue off")
        }
    }
}
