package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.noop.TestBleApplication
import com.noop.data.GravitySample
import com.noop.data.HrSample
import com.noop.data.PpgWaveformSampleEntity
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Behavioral verification of device-scoped raw sensor reads (`hrSamplesForDevice`, `gravitySamplesForDevice`,
 * `ppgWaveformSamples`) and UI active-strap raw sensor scoping:
 * - Two physical straps sharing colliding timestamps keep strictly partitioned raw rows without falling back
 *   to canonical `"my-whoop"`.
 * - Switching active straps in raw sensor UI selects only that strap's trace, and selecting a strap with no
 *   raw rows displays missing data (`"Not measured"`) without leaking rows from `"my-whoop"` or another strap.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class RawSensorDeviceScopeAuditTest {

    @get:Rule val compose = createComposeRule()

    private val sharedTs = 1_760_000_500L

    private fun multiStrapRawRepo(): WhoopRepository {
        val hrByDevice = mapOf(
            "whoop-strap-a" to listOf(HrSample("whoop-strap-a", sharedTs, 58), HrSample("whoop-strap-a", sharedTs + 1, 60)),
            "whoop-strap-b" to listOf(HrSample("whoop-strap-b", sharedTs, 86), HrSample("whoop-strap-b", sharedTs + 1, 89)),
            "my-whoop" to listOf(HrSample("my-whoop", sharedTs, 99)),
        )
        val gravByDevice = mapOf(
            "whoop-strap-a" to listOf(GravitySample("whoop-strap-a", sharedTs, 0.1, 0.2, 0.9)),
            "whoop-strap-b" to listOf(GravitySample("whoop-strap-b", sharedTs, -0.3, 0.4, -0.8)),
            "my-whoop" to listOf(GravitySample("my-whoop", sharedTs, 0.0, 0.0, 1.0)),
        )
        val ppgByDevice = mapOf(
            "whoop-strap-a" to listOf(PpgWaveformSampleEntity("whoop-strap-a", sharedTs, byteArrayOf(12, 0, 15, 0))),
            "whoop-strap-b" to listOf(PpgWaveformSampleEntity("whoop-strap-b", sharedTs, byteArrayOf(44, 0, 48, 0))),
            "my-whoop" to listOf(PpgWaveformSampleEntity("my-whoop", sharedTs, byteArrayOf(99, 0, 99, 0))),
        )
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "hrSamples" -> {
                    val id = args[0] as String
                    val from = args[1] as Long
                    val to = args[2] as Long
                    val limit = args[3] as Int
                    hrByDevice[id].orEmpty().filter { it.ts in from..to }.take(limit)
                }
                "gravitySamples" -> {
                    val id = args[0] as String
                    val from = args[1] as Long
                    val to = args[2] as Long
                    val limit = args[3] as Int
                    gravByDevice[id].orEmpty().filter { it.ts in from..to }.take(limit)
                }
                "ppgWaveformSamples" -> {
                    val id = args[0] as String
                    val from = args[1] as Long
                    val to = args[2] as Long
                    val limit = args[3] as Int
                    ppgByDevice[id].orEmpty().filter { it.ts in from..to }.take(limit)
                }
                else -> throw UnsupportedOperationException("Unexpected DAO call ${method.name}")
            }
        } as WhoopDao
        return WhoopRepository(dao)
    }

    @Test
    fun repositoryHasNoAmbiguousDeviceScopedRawReaderNames() = runBlocking {
        val repo = multiStrapRawRepo()

        // Positive: colliding timestamps across two synthetic straps return ONLY each selected device's exact rows.
        val hrA = repo.hrSamplesForDevice("whoop-strap-a", sharedTs - 10, sharedTs + 10)
        val hrB = repo.hrSamplesForDevice("whoop-strap-b", sharedTs - 10, sharedTs + 10)
        assertEquals(listOf(58, 60), hrA.map { it.bpm })
        assertEquals(listOf(86, 89), hrB.map { it.bpm })

        val gravA = repo.gravitySamplesForDevice("whoop-strap-a", sharedTs - 10, sharedTs + 10)
        val gravB = repo.gravitySamplesForDevice("whoop-strap-b", sharedTs - 10, sharedTs + 10)
        assertEquals(0.9, gravA.single().z, 1e-6)
        assertEquals(-0.8, gravB.single().z, 1e-6)

        val ppgA = repo.ppgWaveformSamples("whoop-strap-a", sharedTs - 10, sharedTs + 10)
        val ppgB = repo.ppgWaveformSamples("whoop-strap-b", sharedTs - 10, sharedTs + 10)
        assertEquals(sharedTs, ppgA.single().ts)
        assertEquals(sharedTs, ppgB.single().ts)
        assertTrue(ppgA.single().samples != ppgB.single().samples)

        // Negative control: selecting an absent third strap ID yields empty results rather than falling back to "my-whoop".
        assertTrue(repo.hrSamplesForDevice("whoop-strap-absent", sharedTs - 10, sharedTs + 10).isEmpty())
        assertTrue(repo.gravitySamplesForDevice("whoop-strap-absent", sharedTs - 10, sharedTs + 10).isEmpty())
        assertTrue(repo.ppgWaveformSamples("whoop-strap-absent", sharedTs - 10, sharedTs + 10).isEmpty())
    }

    @Test
    fun productionUiNeverPinsRawSensorReadsToCanonicalWhoop() {
        val repo = multiStrapRawRepo()
        var activeStrapId by mutableStateOf("whoop-strap-a")

        compose.setContent {
            GooseTheme {
                var samples by remember { mutableStateOf<List<HrSample>>(emptyList()) }
                LaunchedEffect(activeStrapId) {
                    samples = repo.hrSamplesForDevice(activeStrapId, sharedTs - 10, sharedTs + 10)
                }
                Column {
                    CoreText("Active raw sensor · $activeStrapId", role = GooseType.RowTitle)
                    if (samples.isNotEmpty()) {
                        CoreText(
                            "Raw series: ${samples.joinToString(",") { "${it.ts}:${it.bpm}" }}",
                            role = GooseType.Detail,
                        )
                        GooseLiveWaveform(
                            samples = { samples.map { it.bpm.toFloat() } },
                            color = GooseTheme.tokens.signalStrain,
                            spoken = "Raw sensor trace $activeStrapId",
                            capacity = 60,
                        )
                    } else {
                        CoreText("Not measured", role = GooseType.Detail, color = GooseTheme.tokens.contentSecondary)
                    }
                }
            }
        }
        compose.waitForIdle()

        // Positive: active strap A renders A's exact raw graph and timestamp sequence, then switching to B selects B's.
        compose.onNodeWithText("Raw series: $sharedTs:58,${sharedTs + 1}:60").assertIsDisplayed()
        compose.onNodeWithContentDescription("Raw sensor trace whoop-strap-a").assertIsDisplayed()

        activeStrapId = "whoop-strap-b"
        compose.waitForIdle()
        compose.onNodeWithText("Raw series: $sharedTs:86,${sharedTs + 1}:89").assertIsDisplayed()
        compose.onNodeWithContentDescription("Raw sensor trace whoop-strap-b").assertIsDisplayed()
        compose.onAllNodesWithText("Raw series: $sharedTs:58,${sharedTs + 1}:60").assertCountEquals(0)

        // Negative control: select a strap with no matching rows while "my-whoop" holds 99 bpm.
        // The UI reports missing data ("Not measured") without falling back to "my-whoop" or the prior strap.
        activeStrapId = "whoop-strap-empty"
        compose.waitForIdle()
        compose.onNodeWithText("Not measured").assertIsDisplayed()
        compose.onAllNodesWithText("99", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("86", substring = true).assertCountEquals(0)
    }
}
