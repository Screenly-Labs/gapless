package io.screenly.labs.gapless.devicetest

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessPlayer
import io.screenly.labs.gapless.GaplessRotation
import io.screenly.labs.gapless.GaplessVideoConfig

/** Hosts one [GaplessPlayer] full screen for a scenario, with nothing else drawn. */
@OptIn(GaplessDiagnosticsApi::class)
class ScenarioActivity : ComponentActivity() {
    /** The player's video config. Changing it while playing applies it in place or rebuilds the players. */
    val videoConfig = mutableStateOf(GaplessVideoConfig())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun show(
        controller: GaplessController,
        diagnostics: GaplessDiagnostics,
        rotation: GaplessRotation = GaplessRotation.Deg0,
        layerKinds: Map<Int, Set<GaplessAsset.Kind>> = emptyMap(),
    ) {
        setContent {
            GaplessPlayer(
                controller, diagnostics, Modifier.fillMaxSize(),
                rotation = rotation, videoConfig = videoConfig.value, layerKinds = layerKinds,
            )
        }
    }
}
