package com.noop.net

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.impl.Processor
import androidx.work.impl.WorkDatabase
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.constraints.trackers.Trackers
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.noop.ai.AiKeyStore
import com.noop.core.CoreExerciseMedia
import com.noop.core.CoreExerciseProvider
import com.noop.core.CoreHevyImport
import com.noop.data.SecurePrefs
import com.noop.push.SelfHostedPushScheduler
import com.noop.push.SelfHostedPushSettings
import com.noop.ui.BackupSync
import com.noop.ui.CoachBriefScheduler
import com.noop.ui.CoachBriefSettings
import com.noop.prefs.NoopPrefs
import com.noop.update.UpdateWatch
import java.io.IOException
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * wo-net-defaults: every online feature is off in a fresh install and a simulated app start makes no call.
 *
 * Clients found by grep over app/src/main (outbound HTTP/download code): AiCoach (OkHttp; Anthropic, OpenAI-compatible, Gemini,
 * custom URL) with CoachBriefScheduler's daily brief; push (PushHttpTransport via SelfHostedPushScheduler); Hevy (CoreHevyImport,
 * Swift core); food product data (ForgeFood fetchManifest/downloadPack, CoreFood.onlineSearch/barcode); exercise-media pack
 * (CoreExerciseMedia, DownloadManager); update check (UpdateWatch, removed by wo-net-update); ExerciseDB provider (Swift core
 * ExerciseDBProviderClient, https://oss.exercisedb.dev/api/v1/exercises by default, op provider.preview, only from the load button in
 * ForgeExerciseProvider; no stored key fresh); project relay (Swift core ProjectService/ProjectReport: project.vote, suggest, report,
 * reportLog, thread, withdraw, counts) and raw-data donation upload (CoreDonation RawDonationUploader, op donation.send), both gated on
 * the cached feed `service`, which nothing fetches since wo-net-update (canWrite false). Oura is BLE only: no HTTP client.
 * The fake HTTP client is the JVM ProxySelector, which every java.net and OkHttp connection consults before connecting; it records the
 * call and routes it to a closed loopback port so OkHttp fails once instead of retrying.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class NetworkDefaultsTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(120)

    private val calls = mutableListOf<URI>()
    private lateinit var saved: ProxySelector

    @Before
    fun setUp() {
        saved = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            // Record, then route to a closed loopback port: the call fails once. Throwing here instead makes OkHttp retry forever.
            override fun select(uri: URI): List<java.net.Proxy> {
                calls += uri
                return listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress("127.0.0.1", 9)))
            }
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
        })
        // No Android Keystore under Robolectric: back the encrypted stores with plain, empty (fresh-install) prefs.
        val cache = SecurePrefs::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .get(SecurePrefs) as ConcurrentHashMap<String, android.content.SharedPreferences>
        for (name in listOf("noop_ai_secure_prefs", "noop_hevy_secure_prefs", "self_hosted_push_secrets", "noop_exercise_provider_credentials")) {
            cache[name] = ctx().getSharedPreferences("test_$name", Context.MODE_PRIVATE)
        }
        // The shared WorkManager initialiser reads a test-flag resource that Config.NONE does not supply: build one over an in-memory db.
        val config = Configuration.Builder().build()
        val executor = WorkManagerTaskExecutor(config.taskExecutor)
        val db = WorkDatabase.create(ctx(), executor.serialTaskExecutor, config.clock, true)
        WorkManagerImpl.setDelegate(WorkManagerImpl(ctx(), config, executor, db, emptyList(),
            Processor(ctx(), config, executor, db), Trackers(ctx(), executor)))
    }

    @After
    fun tearDown() = ProxySelector.setDefault(saved)

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    private fun scheduledWork(): List<String> = WorkManager.getInstance(ctx())
        .getWorkInfos(WorkQuery.fromStates(WorkInfo.State.values().toList())).get().map { it.tags.toString() }

    @Test
    fun `every online feature reports disabled on a fresh install`() {
        val c = ctx()
        NoopPrefs.migrateCoachEnabledDefault(c)
        assertFalse("AI coach", NoopPrefs.coachEnabled(c))
        assertFalse("AI coach brief", CoachBriefSettings.from(c).enabled)
        assertFalse("AI data consent", AiKeyStore.readConsent(c))
        assertFalse("AI key", AiKeyStore.hasKey(c))
        assertFalse("coach signals", NoopPrefs.coachSignals(c))
        val push = SelfHostedPushSettings.from(c)
        assertFalse("push", push.snapshot().enabled)
        assertNull("push endpoint", push.enabledEndpoint())
        assertFalse("push token", push.snapshot().hasToken)
        assertFalse("Hevy", CoreHevyImport.connected(c))
        assertNull("Hevy key", CoreHevyImport.apiKey(c))
        assertTrue("exercise media download", CoreExerciseMedia.downloadId(c) <= 0)
        assertFalse("update check", UpdateWatch.isEnabled(c))
        assertFalse("ExerciseDB provider key", CoreExerciseProvider.hasKey(c))
    }

    @Test
    fun `simulated app start makes no network call and schedules no network work`() {
        val c = ctx()
        NoopPrefs.migrateCoachEnabledDefault(c)
        CoachBriefScheduler.reschedule(c)
        SelfHostedPushScheduler.enqueueLaunchCatchUp(c)
        BackupSync.reschedule(c)
        assertTrue("connections: $calls", calls.isEmpty())
        assertEquals("work queued by start: ${scheduledWork()}", emptyList<String>(), scheduledWork())
    }
}
