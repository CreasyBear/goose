package com.noop.core

import java.util.Collections
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CoreGooseSpacetimeTest {
    private val calls = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val callThreads = Collections.synchronizedList(mutableListOf<Pair<String, Thread>>())

    @After
    fun clearSeam() {
        CoreGooseSpacetime.callSeam = null
    }

    @Test
    fun bothSpacetimeOpsCrossToIoOffCallerThreadAndRoundTripWire() {
        val microAnswer = CoreGooseSpacetime.SpacetimeMicroWire(
            primary = CoreGooseSpacetime.MicroNightTraceWire(
                title = "Tonight",
                subtitle = "Deep · Demo",
                windowStartSec = 1_763_604_000L,
                windowDurationSec = 3600.0,
                beats = listOf(CoreGooseSpacetime.MicroRrBeatWire(1.0, 950.0, 0.02)),
                gaps = listOf(CoreGooseSpacetime.MicroSignalGapWire(9.0, 25.0)),
                epochs = listOf(CoreGooseSpacetime.MicroSleepEpochWire(0.0, 30.0, CoreGooseSpacetime.MicroStageWire.DEEP)),
                hrPerMin = listOf(62.0, null, 60.0),
                clearance = CoreGooseSpacetime.MicroClearanceWire("CAF", "mg", listOf(22.0, 20.0), isAlcohol = false),
                summaryRmssdMs = 54.2,
                isDemo = true,
            ),
            compare = null,
            contactPrint = CoreGooseSpacetime.MicroContactPrintWire(
                epochSec = 1_763_604_004L,
                offsetSec = 4.0,
                stage = CoreGooseSpacetime.MicroStageWire.DEEP,
                primaryHrBpm = 62.0,
                compareHrBpm = null,
                primaryRmssdMs = 54.2,
                compareRmssdMs = null,
                primaryLoad = 21.5,
                primaryLoadLabel = "CAF",
                primaryLoadUnit = "mg",
                compareLoad = null,
                compareLoadLabel = null,
                compareLoadUnit = null,
                isNoSignalGap = false,
            ),
            phaseSchedule = listOf(CoreGooseSpacetime.PhaseEngineBeatEventWire(0.0, true, 950.0)),
        )
        val phaseAnswer = CoreGooseSpacetime.PhaseLockWire(
            trigger = CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET,
            historicalCurves = listOf(floatArrayOf(Float.NaN, 55.5f, 52.0f)),
            latestCurve = floatArrayOf(58.0f, Float.NaN, 50.0f),
            latestNadirRelMin = 240,
            medianNadirRelMin = 210,
            nadirDeltaMin = 30,
            latestNadirBpm = 50.0,
            validNightCount = 2,
            totalNightCount = 2,
            isSummaryAnchor = false,
            minBpm = 45f,
            maxBpm = 65f,
        )
        val answers = mapOf(
            CoreGooseSpacetime.SPACETIME_MICRO to CoreGooseSpacetime.encode(microAnswer).toString(),
            CoreGooseSpacetime.PHASE_LOCK to CoreGooseSpacetime.encode(phaseAnswer).toString(),
        )
        CoreGooseSpacetime.callSeam = { op, args ->
            calls.add(op to args)
            callThreads.add(op to Thread.currentThread())
            answers.getValue(op)
        }

        val single = Executors.newSingleThreadExecutor { r -> Thread(r, "caller-main-stand-in") }
        val dispatcher = single.asCoroutineDispatcher()
        try {
            val (caller, micro, phase) = runBlocking {
                withContext(dispatcher) {
                    val m = CoreGooseSpacetime.spacetimeMicro(
                        CoreGooseSpacetime.SpacetimeMicroArgs(
                            demo = true,
                            windowStartSec = 1_763_604_000L,
                            offsetSec = 4.0,
                        ),
                    )
                    val p = CoreGooseSpacetime.phaseLock(
                        CoreGooseSpacetime.PhaseLockArgs(
                            trigger = CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET,
                            nights = listOf(
                                CoreGooseSpacetime.PhaseLockNightArg(
                                    dayIso = "2026-11-20",
                                    triggerEpochs = mapOf(CoreGooseSpacetime.PhaseLockTriggerWire.SLEEP_ONSET to 1_763_600_000L),
                                    restingHrBpm = 50.0,
                                    hrEpochs = listOf(1_763_600_000L),
                                    hrBpms = listOf(58.0),
                                ),
                            ),
                        ),
                    )
                    listOf(Thread.currentThread(), m, p)
                }
            }
            val callerThread = caller as Thread
            assertEquals("caller-main-stand-in", callerThread.name)
            assertEquals(
                listOf(
                    CoreGooseSpacetime.SPACETIME_MICRO,
                    CoreGooseSpacetime.PHASE_LOCK,
                ),
                callThreads.map { it.first },
            )
            for ((op, thread) in callThreads) {
                assertNotEquals("$op ran on caller thread", callerThread, thread)
            }

            val m = micro as CoreGooseSpacetime.SpacetimeMicroWire
            assertEquals("Tonight", m.primary.title)
            assertEquals(CoreGooseSpacetime.MicroStageWire.DEEP, m.contactPrint?.stage)
            assertEquals(54.2, m.primary.summaryRmssdMs ?: 0.0, 1e-6)
            assertEquals(1, m.phaseSchedule?.size)

            val p = phase as CoreGooseSpacetime.PhaseLockWire
            assertEquals(phaseAnswer, p)
            assertTrue(p.latestCurve[1].isNaN())
            assertEquals(30, p.nadirDeltaMin)
        } finally {
            dispatcher.close()
        }
    }
}
