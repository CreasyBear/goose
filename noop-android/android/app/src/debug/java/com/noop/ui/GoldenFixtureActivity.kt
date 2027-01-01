package com.noop.ui

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import com.noop.data.GoldenFixtureBoot
import com.noop.data.GoldenFixtureLoader
import com.noop.ui.designsystem.GooseTheme

/**
 * The golden-fixture door (Gate 1 P0-2). Declared in the debug manifest only, in its own `:golden_fixture` process, so
 * `NoopApplication` has already started nothing by the time this runs: no Bluetooth, no repository, no Room, no
 * WorkManager. It decodes the one snapshot the launch named and mounts the four-door shell over it.
 *
 * It refuses to run anywhere else: in the main process it would share a process with stores that are already open.
 */
class GoldenFixtureActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(GoldenFixtureBoot.isFixtureProcess()) {
            "GoldenFixtureActivity runs only in its own ${GoldenFixtureBoot.PROCESS_SUFFIX} process, on a debug build"
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // A named fixture that cannot be read throws; a launch that named none shows nothing rather than a default.
        val snapshot = GoldenFixtureBoot.requested(this)
        if (snapshot == null) {
            Log.w("GoldenFixtureActivity", "no ${GoldenFixtureLoader.INTENT_EXTRA} extra: nothing to render")
            finish()
            return
        }
        setContent { GooseTheme { GoldenFixtureAppHost(snapshot) } }
    }
}
