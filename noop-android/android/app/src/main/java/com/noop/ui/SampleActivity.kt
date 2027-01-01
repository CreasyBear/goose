package com.noop.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.BuildConfig
import com.noop.NoopApplication
import com.noop.StartupScoringReconcileBarrier
import com.noop.core.runCatchingCancellable
import com.noop.domain.AppLanguage
import com.noop.domain.AppLanguagePrefs
import com.noop.domain.logicalDayNow
import com.noop.prefs.NoopPrefs
import com.noop.sample.SampleContext
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.device.GooseArrivalGate
import com.noop.ui.device.GooseArrivalState
import com.noop.ui.device.GooseSampleWayOut
import com.noop.ui.device.GooseStoreUnavailable
import com.noop.ui.device.gooseSourceBackend

/**
 * The sample: the app itself, on the sample person, in a process of its own (`:sample`). The screens, the view model, the
 * core and its two stores are the live ones. Two things differ. Every file and setting is the sample's own
 * ([SampleContext]), and nothing leaves the app.
 *
 * - **Opening it fills it** (`NoopApplication.fillSample`), each time in a new process on new files, because the core
 *   cannot close a store it has open. Nothing of the app is drawn before both stores are full.
 * - **Leaving it ends the process,** and its files go. Coming back to one that Android ended in the meantime shows the
 *   user's own data.
 * - **Coming back after 04:00** fills it again, for the new day.
 *
 * It does not extend [MainActivity]. That one's start belongs to the user's own data: the crash screen, the hand-over of an
 * old store, the schedules, the backups and the check for an update.
 *
 * A gate opens it in a debug build through [GATE_DOOR], with the clock and the dates of the file:
 * `adb shell am start -n <applicationId>/com.noop.ui.SampleGateDoor`
 */
class SampleActivity : ComponentActivity() {
    private val app: NoopApplication get() = application as NoopApplication
    private val deepLinks: GooseDeepLinkBus by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguagePrefs.wrap(SampleContext.of(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(app.isSampleProcess) { "SampleActivity runs only in its own ${SampleContext.PROCESS_SUFFIX} process" }
        val filledBefore = app.startupScoringBarrier.currentState != StartupScoringReconcileBarrier.State.IDLE
        if (savedInstanceState != null && !filledBefore) {
            // Android ended the sample while it was away, and now brings back its page. What was in it is gone.
            finish()
            return
        }
        if (savedInstanceState == null && filledBefore) {
            // The process of an earlier opening is still here, with its stores open.
            openAgain()
            return
        }
        ActivityCompat.setPermissionCompatDelegate(NoPermissionQuestions)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val newLanguage = !filledBefore && takeTheLook()
        // The one exported way in is in the debug manifest, and it is the only one that stops the clock.
        val fixedClock = BuildConfig.DEBUG && intent.component?.className == GATE_DOOR
        val filling = app.fillSample(fixedClock)
        if (newLanguage) {
            recreate()
            return
        }
        setContent {
            GooseTheme {
                // Known at once when the page is only made again, so it does not say "loading" twice.
                val filled by produceState(if (filling.isCompleted) !filling.isCancelled else null, filling) {
                    value = runCatchingCancellable { filling.await() }
                        .onFailure { Log.e(TAG, "the sample was not filled", it) }.isSuccess
                }
                when (filled) {
                    null -> GooseSampleWayOut(onExit = { finish() }) { SampleLoading() }
                    false -> GooseSampleWayOut(onExit = { finish() }) {
                        GooseStoreUnavailable(
                            onRestart = { if (!isFinishing && !isDestroyed) openAgain() },
                            title = SAMPLE_UNAVAILABLE_TITLE,
                            body = "Restart Goose to load the sample again, or exit to your own data.",
                        )
                    }
                    true -> SampleShell(deepLinks, onExit = { finish() })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val day = app.sampleDay
        if (day != null && day != logicalDayNow()) openAgain()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) SampleContext.end(app)
    }

    /** Opens the sample again through the same door, in a new process. */
    private fun openAgain() {
        startActivity(Intent(intent).setFlags(0))
        finish()
        Process.killProcess(Process.myPid())
    }

    /**
     * Writes how the user's own app looks into the sample's settings, once, before anything is drawn. True when that gave
     * the app another language than this page was made with.
     */
    @Suppress("DEPRECATION") // Bundle.get: a value is a Boolean or a String
    private fun takeTheLook(): Boolean {
        intent.getBundleExtra(EXTRA_LOOK)?.let { look ->
            val edit = NoopPrefs.of(this).edit()
            for (key in LOOK) {
                when (val value = look.get(key)) {
                    is Boolean -> edit.putBoolean(key, value)
                    is String -> edit.putString(key, value)
                }
            }
            edit.apply()
        }
        val language = AppLanguage.fromStorage(intent.getStringExtra(EXTRA_LANGUAGE))
        if (language == AppLanguagePrefs.selected(this)) return false
        AppLanguagePrefs.set(this, language)
        return true
    }

    // Nothing opens from here but the sample itself: no system page, file picker, share sheet or browser. Android sends
    // every other way to start a page through these. Who waits for an answer hears that the user went back.

    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        if (intent.component == this.intent.component) super.startActivityForResult(intent, requestCode, options)
        else answerCancelled(requestCode)
    }

    override fun startIntentSenderForResult(
        intent: IntentSender,
        requestCode: Int,
        fillInIntent: Intent?,
        flagsMask: Int,
        flagsValues: Int,
        extraFlags: Int,
        options: Bundle?,
    ) = answerCancelled(requestCode)

    override fun startActivities(intents: Array<Intent>, options: Bundle?) = Unit

    private fun answerCancelled(requestCode: Int) {
        Log.i(TAG, "another page is not opened from the sample")
        if (requestCode >= 0) window.decorView.post { onActivityResult(requestCode, Activity.RESULT_CANCELED, null) }
    }

    /** A permission is given to the whole app, so the sample never asks for one. Whoever asks hears no. */
    private object NoPermissionQuestions : ActivityCompat.PermissionCompatDelegate {
        override fun requestPermissions(activity: Activity, permissions: Array<out String>, requestCode: Int): Boolean {
            val no = IntArray(permissions.size) { PackageManager.PERMISSION_DENIED }
            activity.window.decorView.post { activity.onRequestPermissionsResult(requestCode, permissions, no) }
            return true
        }

        override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean = false
    }

    companion object {
        private const val TAG = "SampleActivity"

        /** The gate's door: an alias of this page that only the debug manifest has. */
        private const val GATE_DOOR = "com.noop.ui.SampleGateDoor"

        private const val EXTRA_LOOK = "goose.sample.look"
        private const val EXTRA_LANGUAGE = "goose.sample.language"

        /** The settings that change only how the app looks and sounds. */
        private val LOOK = listOf(
            NoopPrefs.KEY_NUMERAL_STYLE, NoopPrefs.KEY_HIGH_CONTRAST, NoopPrefs.KEY_PURE_OLED,
            NoopPrefs.KEY_GOOSE_TWIN_ENABLED, NoopPrefs.KEY_GOOSE_TWIN_MONO_1BIT, NoopPrefs.KEY_GOOSE_TWIN_SOUND_ENABLED,
        )

        /**
         * Opens the sample. Made in the user's own process, which reads its own settings: how the app looks and its language
         * go along in the intent, so the sample's process never opens a file of the user's, and nothing comes back.
         */
        fun intent(context: Context): Intent {
            val settings = NoopPrefs.of(context).all
            val look = Bundle()
            for (key in LOOK) {
                when (val value = settings[key]) {
                    is Boolean -> look.putBoolean(key, value)
                    is String -> look.putString(key, value)
                }
            }
            return Intent(context, SampleActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP) // a second tap opens nothing more
                .putExtra(EXTRA_LOOK, look)
                .putExtra(EXTRA_LANGUAGE, AppLanguagePrefs.selected(context).storageValue)
        }
    }
}

private const val SAMPLE_LOADING = "Loading sample data"
private const val SAMPLE_UNAVAILABLE_TITLE = "Sample data can’t be opened"

/** The live shell, straight from the arrival gate. In this process every header has the sample's mark. */
@Composable
private fun SampleShell(deepLinks: GooseDeepLinkBus, onExit: () -> Unit) {
    val context = LocalContext.current
    val viewModel: AppViewModel = viewModel()
    val arrival = remember { GooseArrivalState(NoopPrefs.of(context)) }
    val backend = remember(viewModel) { gooseSourceBackend(viewModel) }
    val journalHold by remember { com.noop.data.GooseStoreGateway.journalHoldFlow() }.collectAsStateWithLifecycle()
    GooseArrivalGate(
        state = arrival, presence = LocalDataPresence.Loading, sampleActive = false, backend = backend,
        journalHold = journalHold,
        onEnterSample = {}, onExitSample = onExit,
    ) { entry -> GooseRoot(viewModel = viewModel, deepLinks = deepLinks, entry = entry) }
}

@Composable
private fun SampleLoading() {
    GooseText(
        SAMPLE_LOADING,
        role = GooseType.Body,
        color = GooseTheme.tokens.textSecondary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
