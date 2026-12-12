package io.screenly.labs.gapless

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier

/** Hosts one [GaplessPlayer] full screen, for the on-device tests. */
class PlayerTestActivity : ComponentActivity() {
    /** The player's video config. Changing it while playing applies it in place or rebuilds the players. */
    val videoConfig = mutableStateOf(GaplessVideoConfig())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun show(controller: GaplessController) {
        setContent {
            GaplessPlayer(controller, Modifier.fillMaxSize(), videoConfig = videoConfig.value)
        }
    }
}
