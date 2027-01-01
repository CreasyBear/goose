package com.noop.prefs

import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.corebridge.VitalsAdapter
import com.noop.sample.SampleContext
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class StressBaselinePreferenceTest {
    @Test fun liveChoiceSurvivesSampleAndRejectsTapsFromAPreviousSession() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val admission = app.writerAdmission
        val generation = admission.currentGeneration()
        val key = NoopPrefs.KEY_STRESS_PERSONAL_BASELINE
        val prefs = NoopPrefs.of(app)
        prefs.edit().remove(key).apply()
        try {
            assertFalse(NoopPrefs.stressPersonalBaseline(app))
            assertTrue(NoopPrefs.setStressPersonalBaseline(app, true, generation))
            assertTrue(prefs.getBoolean(key, false))
            assertTrue(NoopPrefs.stressPersonalBaseline(app))

            val sample = SampleContext.of(app)
            NoopPrefs.of(sample).edit().putBoolean(key, true).apply()
            assertFalse(NoopPrefs.stressPersonalBaseline(sample))
            assertFalse(NoopPrefs.setStressPersonalBaseline(sample, false, generation))
            assertTrue(NoopPrefs.of(sample).getBoolean(key, false))
            assertFalse(VitalsAdapter.stressBaseline(sample = true) { error("Sample read live prefs") })

            val sampleGeneration = admission.enterSampleMode(LocalDate.of(2026, 12, 22))
            assertFalse(NoopPrefs.stressPersonalBaseline(app))
            assertFalse(NoopPrefs.setStressPersonalBaseline(app, false, sampleGeneration))
            assertTrue(prefs.getBoolean(key, false))
            val resumed = admission.exitSampleMode()
            assertFalse(NoopPrefs.setStressPersonalBaseline(app, false, generation))
            assertTrue(NoopPrefs.stressPersonalBaseline(app))
            assertTrue(NoopPrefs.setStressPersonalBaseline(app, false, resumed))
            assertFalse(NoopPrefs.stressPersonalBaseline(app))
            assertFalse(prefs.getBoolean(key, true))
        } finally {
            if (admission.isSampleMode) admission.exitSampleMode()
            prefs.edit().remove(key).apply()
            NoopPrefs.of(SampleContext.of(app)).edit().remove(key).apply()
        }
    }
}
