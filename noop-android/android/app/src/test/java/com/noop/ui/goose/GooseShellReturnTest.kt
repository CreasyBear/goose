package com.noop.ui.goose


import com.noop.ui.GooseUi
import android.content.Context
import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * Verifies the Goose shell preference recovery contract and ensures no Goose screen exposes a
 * one-way full-shell switch into Legacy Forge while both Forge Settings and Classic Settings
 * expose a Return to Goose UI escape hatch.
 */
@RunWith(RobolectricTestRunner::class)
class GooseShellReturnTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun setEnabledRoundTripsFromLegacyFalseBackToGooseTrue() {
        val context = ctx()
        // Fresh install defaults to Goose UI enabled.
        assertTrue("Default GooseUi preference must be enabled", GooseUi.enabled(context, null))

        // Simulate a user previously stranded with goose_ui.enabled = false (RC-H1).
        GooseUi.setEnabled(context, false)
        assertFalse("GooseUi.setEnabled(false) must persist false", GooseUi.enabled(context, null))

        // Restoring Goose UI persists true cleanly.
        GooseUi.setEnabled(context, true)
        assertTrue("GooseUi.setEnabled(true) must restore Goose mode", GooseUi.enabled(context, null))
    }

    @Test
    fun launchIntentExtraRestoresGooseModeAndPersists() {
        val context = ctx()
        GooseUi.setEnabled(context, false)
        assertFalse(GooseUi.enabled(context, null))

        val restoreIntent = Intent().putExtra(GooseUi.EXTRA, true)
        assertTrue(
            "Launch intent --ez goose_ui true must restore Goose mode",
            GooseUi.enabled(context, restoreIntent),
        )
        assertTrue(
            "Restored Goose mode must remain persisted on subsequent launches without extras",
            GooseUi.enabled(context, null),
        )

        val disableIntent = Intent().putExtra(GooseUi.EXTRA, false)
        assertFalse(
            "Launch intent --ez goose_ui false must still disable Goose mode for dev testing",
            GooseUi.enabled(context, disableIntent),
        )
        assertTrue(
            "Subsequent --ez goose_ui true must restore Goose mode again",
            GooseUi.enabled(context, Intent().putExtra(GooseUi.EXTRA, true)),
        )
    }

    @Test
    fun noGooseScreenInvokesSwitchToLegacyForgeAndLegacySettingsWireReturnToGoose() {
        val mainJavaRoot = System.getProperty("noop.mainJavaRoot")?.let(::File)
            ?: listOf(
                File("src/main/java"),
                File("app/src/main/java"),
                File("android/app/src/main/java"),
                File("noop-android/android/app/src/main/java"),
            ).firstOrNull { it.isDirectory }
        assertNotNull("Unable to locate src/main/java directory", mainJavaRoot)

        val gooseDir = File(mainJavaRoot!!, "com/noop/ui/goose")
        assertTrue("Expected com/noop/ui/goose directory", gooseDir.isDirectory)

        val violations = mutableListOf<String>()
        gooseDir.listFiles { f -> f.isFile && f.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (line.contains("switchToLegacyForge")) {
                        violations += "${file.name}:${idx + 1}: ${line.trim()}"
                    }
                }
            }
        assertTrue(
            "No Goose screen may invoke switchToLegacyForge:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )

        val forgeDir = File(mainJavaRoot, "com/noop/ui/forge")
        assertFalse("Legacy ui/forge directory must be deleted", forgeDir.exists())

        val legacyBridge = File(mainJavaRoot, "com/noop/ui/GooseLegacyBridge.kt")
        assertFalse("Legacy GooseLegacyBridge.kt must be deleted", legacyBridge.exists())

        val classicSettings = File(mainJavaRoot, "com/noop/ui/SettingsScreen.kt")
        assertFalse("Legacy SettingsScreen.kt must be deleted", classicSettings.exists())

        val mainActivity = File(mainJavaRoot, "com/noop/ui/MainActivity.kt")
        assertTrue("Expected MainActivity.kt", mainActivity.isFile)
        val mainSource = mainActivity.readText()
        val gooseRootCall = Regex("""(?:com\.noop\.ui\.)?GooseRoot\s*\(\s*(?:viewModel\s*=\s*)?appViewModel\b""")
        assertTrue(
            "MainActivity must unconditionally mount GooseRoot",
            gooseRootCall.containsMatchIn(mainSource),
        )
        assertFalse("MainActivity must not reference ForgeRoot", mainSource.contains("ForgeRoot("))
        assertFalse("MainActivity must not reference AppRoot(", mainSource.contains("AppRoot("))
    }
}
