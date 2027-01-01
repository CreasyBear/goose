package com.noop.biohack

import android.app.Application
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedEffectSpec
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackBackupRoundTripTest {

    private fun seedAllCollections(store: BiohackStore) {
        store.upsertStackCompound(
            StackCompound("mag_threonate", "Mg L-Threonate", 144.0, 6.0, "45m pre-bed", active = true),
        )
        store.logDose(
            DoseEvent(
                id = "dose-1",
                compoundId = "mag_threonate",
                compoundName = "Mg L-Threonate",
                doseMg = 144.0,
                takenAtEpochSec = 1_750_000_000L,
                halfLifeHours = 6.0,
            ),
        )
        store.logDose(
            DoseEvent(
                id = "dose-2",
                compoundId = "semaglutide_sc",
                compoundName = "Semaglutide (SC Weekly)",
                doseMg = 0.5,
                takenAtEpochSec = 1_750_010_000L,
                halfLifeHours = 168.0,
                doseAmount = 500.0,
                doseUnit = DoseUnit.MCG,
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                fedState = FedState.FASTED,
                scheduleId = "sched-glp1-1",
                doseUnknown = false,
                note = "Week 5 injection",
                overrideHalfLifeHours = 172.0,
            ),
        )

        store.upsertSchedule(
            DoseSchedule(
                id = "sched-glp1-1",
                compoundId = "semaglutide_sc",
                startEpochSec = 1_747_000_000L,
                active = true,
                steps = listOf(
                    TitrationStep(0, DoseQuantity(0.25, DoseUnit.MG), 168.0, 28, "0.25 mg weekly"),
                    TitrationStep(1, DoseQuantity(0.5, DoseUnit.MG), 168.0, 28, "0.5 mg weekly"),
                ),
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                note = "Synthetic weekly cadence",
            ),
        )

        store.upsertCustomCompound(
            PkCompoundSpec(
                id = "custom_paraxanthine",
                name = "Paraxanthine",
                category = PkCompoundCategory.CUSTOM,
                defaultRoute = Route.ORAL,
                defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                unitFamily = UnitFamily.MASS,
                defaultDose = DoseQuantity(200.0, DoseUnit.MG),
                model = KineticModel.Bateman1Comp(
                    halfLifeHours = 3.1,
                    timeToPeakHours = 1.0,
                    bioavailability = 0.95,
                    fedEffect = FedEffectSpec(tmaxMultiplier = 1.5, lagHours = 0.25, note = "Meal delay"),
                ),
                provenance = PkProvenance(
                    sourceTier = PkProvenanceTier.USER_CUSTOM,
                    citation = "User-entered pharmacokinetic reference",
                    halfLifeRangeHours = 2.5..4.0,
                    tmaxRangeHours = 0.75..1.5,
                ),
                qualitativeNotes = "Primary caffeine metabolite.",
                aliases = setOf("enfinity"),
            ),
        )

        store.upsertCompoundOverride(
            PkCompoundOverride(
                compoundId = "caffeine",
                overrideHalfLifeHours = 6.8,
                note = "Personal slow-metabolizer override",
                updatedAtEpochSec = 1_750_020_000L,
            ),
        )

        var trial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-500",
            hypothesisId = "H-500",
            hypothesisStatement = "144 mg Mg L-Threonate lifts nocturnal HRV by >= 3 ms",
            competingHypothesis = "H0: Training taper explains HRV shift",
            compound = "Mg L-Threonate",
            doseMg = 144.0,
            timingRule = "45 min pre-bed",
            primaryMetric = PrimaryMetric.HRV_MS,
            expectedDirection = EffectDirection.INCREASE,
            baselineDaysRequired = 7,
            activeDaysRequired = 14,
            washoutDays = 7,
            frozenAtEpochSec = 1_750_000_000L,
        )
        trial = Nof1ProtocolEngine.beginBaselineGate(trial, 1_750_000_100L)
        trial = Nof1ProtocolEngine.recordObservation(
            trial,
            DailyTrialObservation("2026-10-01", 68.5, doseTaken = false),
        )
        trial = Nof1ProtocolEngine.recordObservation(
            trial,
            DailyTrialObservation("2026-10-02", 71.0, doseTaken = false, confounders = setOf(ConfounderType.LATE_MEAL)),
        )
        store.saveTrial(trial)

        store.saveEvidence(
            EvidenceEntry(
                evidenceId = "E-500",
                trialId = "T-499",
                hypothesisId = "H-499",
                compound = "Tart Cherry",
                doseMg = 480.0,
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                verdict = ProtocolState.NEGATIVE,
                effect = BlockBootstrapResult(
                    metric = PrimaryMetric.HRV_MS,
                    pointEstimate = -0.7,
                    ciLower95 = -2.9,
                    ciUpper95 = 1.2,
                    baselineMeanResidual = 0.1,
                    activeMeanResidual = -0.6,
                    baselineCount = 14,
                    activeCount = 14,
                    blockLengthDays = 3,
                    bootstrapIterations = 2000,
                    practicalThreshold = 3.0,
                ),
                adherencePct = 95.0,
                confounderOverlapPct = 5.0,
                observedConfounders = setOf(ConfounderType.ALCOHOL),
                washoutCleanDays = 7,
                auditedAtEpochSec = 1_749_000_000L,
                rationale = "Preserved negative trial",
            ),
        )

        store.saveMetabolicLog(
            MetabolicDayLog(
                date = "2026-10-02",
                lastMealEpochSec = 1_750_010_000L,
                bedtimeEpochSec = 1_750_022_000L,
                alcoholUnits = 0.0,
                electrolytesMg = 1000.0,
                rhrNadirOffsetHours = 3.4,
                confounders = setOf(ConfounderType.LATE_MEAL),
            ),
        )

        val hrSamples = (0 until 3600 step 10).map { offset ->
            HrRrSample(1_750_050_000L + offset, 122.0 + (offset % 18))
        }
        val sailingReport = SailingTelemetryEngine.analyze(
            sessionId = "sail-500",
            title = "Offshore Reach Synthetic",
            hrSamples = hrSamples,
            maxHr = 190,
            ambientTempC = 24.0,
            priorDailyLoads = List(14) { 120.0 },
        )
        store.saveSailingSession(StoredSailingSession(sailingReport, listOf(120.0, 134.0, 148.0)))

        store.saveBiomarkerPanel(
            BiomarkerPanel(
                panelId = "panel-2026-10",
                date = "2026-10-02",
                labName = "Synthetic Diagnostics",
                readings = listOf(
                    BiomarkerReading("apob", "ApoB", 74.0, "mg/dL", "2026-10-02", "Synthetic Diagnostics", ""),
                    BiomarkerReading("hscrp", "hs-CRP", 0.4, "mg/L", "2026-10-02", "Synthetic Diagnostics", ""),
                ),
            ),
        )
    }

    private fun runAgainstBoth(block: (source: BiohackStore, target: BiohackStore) -> Unit) {
        FakeCoreBiohackSeam.install()
        block(InMemoryBiohackStore(), InMemoryBiohackStore())

        val ctx = RuntimeEnvironment.getApplication()
        val src = FakeCoreBiohackSeam.openStore(ctx, "biohack_src_${UUID.randomUUID()}.sqlite")
        val dst = FakeCoreBiohackSeam.openStore(ctx, "biohack_dst_${UUID.randomUUID()}.sqlite")
        try {
            block(src, dst)
        } finally {
            src.close()
            dst.close()
        }
    }

    @Test
    fun `v2 export schema, tamper SHA-256 rejection, and idempotent restore pass across InMemory and SQLite`() =
        runAgainstBoth { src, dst ->
            seedAllCollections(src)
            val nowMs = 1_800_000_000_000L
            val exported = src.exportBackupJson(nowMs)

            // Verify current vault schema headers & deterministic re-export
            assertEquals(exported, src.exportBackupJson(nowMs))
            val root = JSONObject(exported)
            assertEquals(FakeCoreBiohackSeam.BACKUP_FORMAT, root.getString("format"))
            assertEquals(FakeCoreBiohackSeam.BACKUP_SCHEMA_VERSION, root.getInt("schemaVersion"))
            assertEquals(nowMs, root.getLong("exportedAtMs"))
            assertEquals(64, root.getString("sha256").length)
            val payload = root.getJSONObject("payload")
            assertTrue(payload.has("protocols"))
            assertTrue(payload.has("observations"))
            assertTrue(payload.has("evidenceLedger"))
            assertTrue(payload.has("metabolicLogs"))
            assertTrue(payload.has("sailingSessions"))
            assertTrue(payload.has("biomarkerPanels"))
            assertTrue(payload.has("schedules"))
            assertTrue(payload.has("customCompounds"))
            assertTrue(payload.has("compoundOverrides"))

            // Seed one sentinel record in destination before attempting tampered/malformed imports
            dst.saveMetabolicLog(MetabolicDayLog(date = "2026-01-01", electrolytesMg = 500.0))

            // Tampered payload MUST fail SHA-256 verification without mutating existing rows
            val tampered = exported.replace("Synthetic Diagnostics", "Tampered Diagnostics")
            try {
                dst.importBackupJson(tampered)
                fail("Expected tampered JSON to be rejected")
            } catch (e: BiohackBackupException) {
                assertTrue(e.message!!.contains("checksum mismatch", ignoreCase = true))
            }
            assertEquals(1, dst.listMetabolicLogs().size)
            assertEquals("2026-01-01", dst.listMetabolicLogs().single().date)
            assertTrue(dst.listTrials().isEmpty())
            assertTrue(dst.listSchedules().isEmpty())

            // Malformed JSON MUST fail cleanly without mutating existing rows
            try {
                dst.importBackupJson("{not valid json")
                fail("Expected malformed JSON to fail")
            } catch (_: BiohackBackupException) {
                // expected
            }
            assertEquals(1, dst.listMetabolicLogs().size)

            // Valid restore into fresh store
            dst.clearAll()
            val firstSummary = dst.importBackupJson(exported)
            assertEquals(FakeCoreBiohackSeam.BACKUP_SCHEMA_VERSION, firstSummary.schemaVersion)
            assertEquals(nowMs, firstSummary.exportedAtMs)
            assertEquals(1, firstSummary.stackCount)
            assertEquals(2, firstSummary.doseCount)
            assertEquals(1, firstSummary.protocolCount)
            assertEquals(2, firstSummary.observationCount)
            assertEquals(1, firstSummary.evidenceCount)
            assertEquals(1, firstSummary.metabolicCount)
            assertEquals(1, firstSummary.sailingCount)
            assertEquals(1, firstSummary.biomarkerPanelCount)
            assertEquals(1, firstSummary.scheduleCount)
            assertEquals(1, firstSummary.customCompoundCount)
            assertEquals(1, firstSummary.compoundOverrideCount)

            assertEquals(src.listStack(), dst.listStack())
            assertEquals(src.listAllDoses(), dst.listAllDoses())
            assertEquals(src.listSchedules(), dst.listSchedules())
            assertEquals(src.listCustomCompounds(), dst.listCustomCompounds())
            assertEquals(src.listCompoundOverrides(), dst.listCompoundOverrides())
            assertEquals(src.listTrials(), dst.listTrials())
            assertEquals(src.listEvidence(), dst.listEvidence())
            assertEquals(src.listMetabolicLogs(), dst.listMetabolicLogs())
            assertEquals(src.listSailingSessions(), dst.listSailingSessions())
            assertEquals(src.listBiomarkerPanels(), dst.listBiomarkerPanels())

            // Re-importing the exact same snapshot MUST be 100% idempotent (zero duplicates)
            val secondSummary = dst.importBackupJson(exported)
            assertEquals(firstSummary, secondSummary)
            assertEquals(1, dst.listStack().size)
            assertEquals(2, dst.listAllDoses().size)
            assertEquals(1, dst.listSchedules().size)
            assertEquals(1, dst.listCustomCompounds().size)
            assertEquals(1, dst.listCompoundOverrides().size)
            assertEquals(1, dst.listTrials().size)
            assertEquals(1, dst.listEvidence().size)
            assertEquals(1, dst.listMetabolicLogs().size)
            assertEquals(1, dst.listSailingSessions().size)
            assertEquals(1, dst.listBiomarkerPanels().size)
        }

    @Test
    fun `legacy v1 vault JSON imports cleanly into v2 stores with SHA-256 verification`() =
        runAgainstBoth { _, dst ->
            // Construct an authentic canonical v1 vault payload (no schedules/customCompounds/compoundOverrides)
            val canonicalV1Payload =
                """{"biomarkerPanels":[],"doses":[{"compoundId":"caffeine","compoundName":"Caffeine","doseMg":150,"halfLifeHours":5.5,"id":"v1-d1","takenAtEpochSec":1750000000}],"evidenceLedger":[],"metabolicLogs":[{"alcoholUnits":0,"confounders":[],"date":"2026-10-01","electrolytesMg":500}],"observations":[],"protocols":[],"sailingSessions":[],"stack":[{"active":true,"defaultDoseMg":100,"halfLifeHours":5.5,"id":"caffeine","name":"Caffeine","timingLabel":"Before 2 PM"}]}"""
            val sha = MessageDigest.getInstance("SHA-256")
                .digest(canonicalV1Payload.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val v1VaultJson = """
                {
                  "format": "goose-biohack-vault-v1",
                  "schemaVersion": 1,
                  "exportedAtMs": 1750000000000,
                  "sha256": "$sha",
                  "payload": $canonicalV1Payload
                }
            """.trimIndent()

            // Tampered v1 vault must still be rejected
            val tamperedV1 = v1VaultJson.replace("\"doseMg\":150", "\"doseMg\":999")
            try {
                dst.importBackupJson(tamperedV1)
                fail("Expected tampered v1 vault to fail SHA-256 check")
            } catch (e: BiohackBackupException) {
                assertTrue(e.message!!.contains("checksum mismatch", ignoreCase = true))
            }
            assertTrue(dst.listAllDoses().isEmpty())

            // Valid v1 vault imports cleanly into v2 store with default v2 fields
            val summary = dst.importBackupJson(v1VaultJson)
            assertEquals(1, summary.schemaVersion)
            assertEquals(1, summary.stackCount)
            assertEquals(1, summary.doseCount)
            assertEquals(1, summary.metabolicCount)
            assertEquals(0, summary.scheduleCount)
            assertEquals(0, summary.customCompoundCount)
            assertEquals(0, summary.compoundOverrideCount)

            val restoredDose = dst.listAllDoses().single()
            assertEquals("v1-d1", restoredDose.id)
            assertEquals(150.0, restoredDose.doseMg, 1e-6)
            assertEquals(150.0, restoredDose.doseAmount, 1e-6)
            assertEquals(DoseUnit.MG, restoredDose.doseUnit)
            assertEquals(Route.ORAL, restoredDose.route)
            assertEquals(FedState.AUTO, restoredDose.fedState)
            assertEquals(500.0, dst.metabolicLog("2026-10-01")!!.electrolytesMg, 1e-6)
        }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
