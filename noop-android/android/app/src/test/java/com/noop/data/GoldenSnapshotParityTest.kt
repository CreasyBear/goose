package com.noop.data

import java.io.File
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The cross-platform half of the golden contract: the seven fixtures the Swift Core wrote (the files under
 * `spec/golden-snapshots/`, pinned by `GoldenSnapshotFixtureTests`) decode here through [GoldenSnapshotContract],
 * strictly, with every unknown key refused at every depth and every explicit `null` kept as `null`.
 *
 * The strictness itself is proved by mutation, not by assertion: [everyObjectAndArrayElementRefusesAnUnknownKey]
 * walks each fixture and injects a junk key into **every** object in the tree — root, nested object and array element
 * alike — and requires a decode failure each time. The previous reader passed its own control while accepting 14 of
 * 14 corrupted payloads, because the control only ever mutated `calibration`.
 */
class GoldenSnapshotParityTest {
    private fun repoRoot(): File {
        // .../noop-android/android/app -> noop-android
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun json(id: String): String {
        val file = File(repoRoot(), "spec/golden-snapshots/$id.json")
        assertTrue("missing golden snapshot ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun decode(id: String) = GoldenSnapshotContract.decode(json(id))

    private fun raw(id: String) = JSONObject(json(id))

    /** The JSON value at a dotted path, where a numeric part indexes an array. */
    private fun at(root: JSONObject, path: String): Any {
        var current: Any = root
        for (part in path.split(".")) {
            val index = part.toIntOrNull()
            current = if (index != null) (current as JSONArray).get(index) else (current as JSONObject).get(part)
        }
        return current
    }

    private fun refused(text: String, what: String) {
        val failure = runCatching { GoldenSnapshotContract.decode(text) }.exceptionOrNull()
        assertNotNull("$what must be refused", failure)
        assertTrue("$what threw ${failure!!::class.java.simpleName}",
            failure is GoldenSnapshotContract.SchemaMismatch)
    }

    // ---------------------------------------------------------------- decoding

    @Test
    fun everyFixtureDecodesStrictlyAtTheSharedSchemaVersion() {
        assertEquals(7, GoldenFixtureLoader.fixtureIds.size)
        for (id in GoldenFixtureLoader.fixtureIds) {
            val snapshot = decode(id)
            assertEquals(id, GoldenSnapshotContract.SCHEMA_VERSION, snapshot.schemaVersion)
            assertEquals(id, id, snapshot.fixtureId)
            // The instant is an explicit UTC ISO-8601 with milliseconds, and the day is the 04:00 biological one.
            assertTrue("$id capturedAtUtcIso ${snapshot.capturedAtUtcIso}",
                Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""").matches(snapshot.capturedAtUtcIso))
            assertTrue("$id biologicalDay", Regex("""\d{4}-\d{2}-\d{2}""").matches(snapshot.biologicalDay))
            assertTrue("$id timeZoneId", snapshot.timeZoneId.isNotBlank())
            // The dial's window is the biological day, and its width is the true elapsed time.
            assertEquals("$id dayIso", snapshot.biologicalDay, snapshot.today.dayIso)
            val span = snapshot.today.streamWindowEndEpochSec - snapshot.today.streamWindowStartEpochSec
            assertTrue("$id window $span s", span == 82_800L || span == 86_400L || span == 90_000L)
            assertTrue("$id nowEpochSec inside the window",
                snapshot.today.nowEpochSec >= snapshot.today.streamWindowStartEpochSec &&
                    snapshot.today.nowEpochSec <= snapshot.today.streamWindowEndEpochSec)
        }
    }

    @Test
    fun everyFixtureRoundTripsThroughTheMirrorWithoutLosingAField() {
        for (id in GoldenFixtureLoader.fixtureIds) {
            val once = decode(id)
            val again = GoldenSnapshotContract.decode(GoldenSnapshotContract.encode(once))
            assertEquals(id, once, again)
        }
    }

    // ---------------------------------------------------------------- strictness, proved by mutation

    /**
     * The two objects in the contract whose keys are *data*, not schema: a compound-id -> site map and a
     * metric-key -> provenance map. Dropping or adding a key there is a different wearer, not a drifted schema.
     */
    private val mapValuedPaths = setOf("substances.siteRecommendations", "today.metrics.provenance")

    /** Every object in the tree, as a dotted path (array elements included). */
    private fun objectPaths(node: Any, path: String, into: MutableList<String>) {
        when (node) {
            is JSONObject -> {
                into.add(path)
                for (key in node.keys()) into.addPath(node.get(key), if (path.isEmpty()) key else "$path.$key")
            }
            is JSONArray -> for (i in 0 until node.length()) {
                into.addPath(node.get(i), if (path.isEmpty()) "$i" else "$path.$i")
            }
        }
    }

    private fun MutableList<String>.addPath(node: Any, path: String) = objectPaths(node, path, this)

    @Test
    fun everyObjectAndArrayElementRefusesAnUnknownKey() {
        for (id in GoldenFixtureLoader.fixtureIds) {
            val paths = mutableListOf<String>()
            objectPaths(raw(id), "", paths)
            assertTrue("$id has objects to mutate", paths.size > 20)
            for (path in paths) {
                if (path in mapValuedPaths) continue
                val mutated = raw(id)
                val target = if (path.isEmpty()) mutated else at(mutated, path) as JSONObject
                target.put("somethingNobodyKnows", 1)
                refused(mutated.toString(), "$id: unknown key at '${path.ifEmpty { "<root>" }}'")
            }
            // ...and the untouched fixture still decodes, so the failures above are about the edits.
            assertEquals(GoldenSnapshotContract.SCHEMA_VERSION, decode(id).schemaVersion)
        }
    }

    /** Swift omits the two root body keys when a fixture named no body. Pick a required key instead. */
    private val rootKeysOmittedWhenAbsent = setOf("bodyWeightKg", "bodySex")

    @Test
    fun everyObjectAndArrayElementRefusesADroppedKey() {
        for (id in GoldenFixtureLoader.fixtureIds) {
            val paths = mutableListOf<String>()
            objectPaths(raw(id), "", paths)
            for (path in paths) {
                if (path in mapValuedPaths) continue
                val mutated = raw(id)
                val target = if (path.isEmpty()) mutated else at(mutated, path) as JSONObject
                // Include keys that also have a default for older standalone replies.
                val key = target.keys().asSequence()
                    .firstOrNull { !(path.isEmpty() && it in rootKeysOmittedWhenAbsent) } ?: continue
                target.remove(key)
                refused(mutated.toString(), "$id: dropped '${path.ifEmpty { "<root>" }}.$key'")
            }
        }
    }

    @Test
    fun alignedNightsRequireEachDenominatorEvenWhenItsMeanIsNull() {
        val id = "02_sparse_90d_gaps_missing_spo2"
        for (fixture in listOf(id, "v4/$id")) {
            val root = raw(fixture)
            fun read() = if (fixture == id) {
                GoldenSnapshotContract.decode(root.toString()).alignedNights.first()
            } else {
                GoldenSnapshotContract.decodeV4(root.toString()).alignedNights.first()
            }

            val aligned = at(root, "alignedNights.0") as JSONObject
            val first = at(root, "alignedNights.0.nights.0") as JSONObject
            assertEquals(32, read().nights.first().restingHrNights)
            assertEquals(0, read().leftOut)
            val counts = listOf("hrvNights", "restingHrNights", "sleepNights", "recoveryNights")
            // Four independent denominators. A measured sleep night need not have resting HR.
            first.put("hrvNights", 31).put("restingHrNights", 0).put("restingHrBpm", JSONObject.NULL)
                .put("recoveryNights", 30)
            val night = read().nights.first()
            assertEquals(32, night.scoredEvents)
            assertEquals(listOf(31, 0, 32, 30), listOf(night.hrvNights, night.restingHrNights, night.sleepNights, night.recoveryNights))
            assertNull(night.restingHrBpm)
            assertEquals(if (fixture == id) 415.15625 else 416.09375, night.sleepMinutes!!, 0.0)
            for (key in counts) {
                val where = "$fixture: nights[0].$key"
                val value = first.remove(key)
                val missing = assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { read() }
                assertTrue(where, missing.message.orEmpty().contains("alignedNights[0].nights[0].$key"))
                first.put(key, JSONObject.NULL)
                assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { read() }
                first.put(key, value.toString())
                assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { read() }
                first.put(key, value)
            }
            aligned.put("leftOut", JSONObject.NULL)
            assertNull(read().leftOut)
            aligned.remove("leftOut")
            assertThrows(fixture, GoldenSnapshotContract.SchemaMismatch::class.java) { read() }
        }
    }

    @Test
    fun olderStandaloneDoseNightsStillAcceptAbsentCounts() {
        val aligned = at(raw("02_sparse_90d_gaps_missing_spo2"), "alignedNights.0") as JSONObject
        val first = aligned.getJSONArray("nights").getJSONObject(0)
        for (key in listOf("hrvNights", "restingHrNights", "sleepNights", "recoveryNights")) first.remove(key)
        aligned.remove("leftOut")
        val old = GoldenSnapshotContract.json.decodeFromString(AlignedNightsDto.serializer(), aligned.toString())
        assertEquals(0, old.leftOut)
        val night = old.nights.first()
        assertEquals(listOf(0, 0, 0, 0), listOf(night.hrvNights, night.restingHrNights, night.sleepNights, night.recoveryNights))
        assertEquals(32, night.scoredEvents)
        assertEquals(55.53125, night.restingHrBpm!!, 0.0)
    }

    @Test
    fun bothGoldenVersionsRequireExplicitFieldsSharedWithStandaloneReplies() {
        fun checkKey(fixture: String, path: String, key: String) {
            val root = raw(fixture)
            val record = at(root, path) as JSONObject
            val where = "$fixture: $path.$key"
            assertTrue(where, record.has(key))
            record.remove(key)
            val error = assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) {
                if (fixture.startsWith("v4/")) GoldenSnapshotContract.decodeV4(root.toString())
                else GoldenSnapshotContract.decode(root.toString())
            }
            assertTrue(where, error.message.orEmpty().contains(key))
        }
        for (prefix in listOf("", "v4/")) {
            val multi = prefix + "01_twelve_simultaneous_multi_route"
            checkKey(multi, "today.channels.0", "dosesLeftOut")
            checkKey(multi, "substances.onBoard.0", "dosesLeftOut")
            checkKey(multi, "substances.programs.0", "adherence")
            checkKey(multi, "trends.summaries.0", "prior7Count")
            checkKey(multi, "trends.spo2Summary", "prior7Count")
            checkKey(multi, "trends", "daysLeftOut")
            checkKey(multi, "doseDetails.0.impact.0", "leftOut")
            checkKey(multi, "pkOverlay", "weightAssumed")
            val sparse = prefix + "02_sparse_90d_gaps_missing_spo2"
            checkKey(sparse, "trends.biomarkerDeltas.0", "meanDailyDoseUnit")
            checkKey(sparse, "trends.biomarkerDeltas.0", "dosesLeftOut")
        }
        checkKey("v4/07_dense_mixed_models", "substances.siteRings.0", "isCooldownSatisfied")
        checkKey("v4/07_dense_mixed_models", "vialBench.siteRings.0", "isCooldownSatisfied")
    }

    @Test
    fun v4PeakAndTroughMeansRequireAllSixCounts() {
        // The checked-in rollups have no comparison yet. Supply one through the nullable field.
        val root = raw("v4/07_dense_mixed_models")
        val comparison = JSONObject(
            """{"compoundId":"semaglutide_sc","peakDayCount":6,"troughDayCount":7,
               "peakRhrMean":55,"troughRhrMean":null,"peakHrvMean":60,"troughHrvMean":62,
               "peakRecoveryMean":70,"troughRecoveryMean":73,
               "peakRhrNights":3,"troughRhrNights":0,"peakHrvNights":4,"troughHrvNights":5,
               "peakRecoveryNights":6,"troughRecoveryNights":7}""",
        )
        root.getJSONArray("programRollups").getJSONObject(0).put("peakDaysVsTroughDays", comparison)
        val decoded = GoldenSnapshotContract.decodeV4(root.toString()).programRollups.first().peakDaysVsTroughDays!!
        assertNull(decoded.troughRhrMean)
        assertEquals(0, decoded.troughRhrNights)
        for (key in listOf("peakRhrNights", "troughRhrNights", "peakHrvNights", "troughHrvNights",
            "peakRecoveryNights", "troughRecoveryNights")) {
            val count = comparison.remove(key)
            val error = assertThrows(key, GoldenSnapshotContract.SchemaMismatch::class.java) {
                GoldenSnapshotContract.decodeV4(root.toString())
            }
            assertTrue(key, error.message.orEmpty().contains(key))
            comparison.put(key, count)
        }
    }

    @Test
    fun bothGoldenVersionsRequireTheLotDayKeyEvenWhenTheDayIsUnknown() {
        val id = "01_twelve_simultaneous_multi_route"
        for (fixture in listOf(id, "v4/$id")) {
            fun roundTrip(text: String): String = if (fixture == id) {
                GoldenSnapshotContract.encode(GoldenSnapshotContract.decode(text))
            } else {
                GoldenSnapshotContract.encodeV4(GoldenSnapshotContract.decodeV4(text))
            }
            for (path in listOf("substances.inventoryLots.0", "substances.inventoryLots.3", "doseDetails.0.activeLot")) {
                val root = raw(fixture)
                val lot = at(root, path) as JSONObject
                val where = "$fixture: $path"
                assertEquals(where, "2026-03-28", lot.getString("lastDayIso"))
                lot.put("lastDayIso", JSONObject.NULL)
                val encoded = at(JSONObject(roundTrip(root.toString())), path) as JSONObject
                assertTrue(where, encoded.has("lastDayIso") && encoded.isNull("lastDayIso"))
                assertEquals(where, lot.getLong("expiresAtEpochSec"), encoded.getLong("expiresAtEpochSec"))

                lot.remove("lastDayIso")
                val missing = assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { roundTrip(root.toString()) }
                assertTrue(where, missing.message.orEmpty().contains("lastDayIso"))
                lot.put("lastDayIso", 20260328)
                assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { roundTrip(root.toString()) }
                lot.put("lastDayIso", JSONObject.NULL)
                lot.remove("expiresAtEpochSec")
                assertThrows(where, GoldenSnapshotContract.SchemaMismatch::class.java) { roundTrip(root.toString()) }
            }
        }
    }

    @Test
    fun aStandaloneLotFromBeforeLastDayIsoStillDecodesWithoutGuessingTheDay() {
        val id = "01_twelve_simultaneous_multi_route"
        val lot = at(raw(id), "substances.inventoryLots.0") as JSONObject
        val current = decode(id).substances.inventoryLots.first()
        assertEquals("2026-03-28", current.lastDayIso)
        assertNotNull(current.expiresAtEpochSec)
        lot.remove("lastDayIso")
        val legacy = GoldenSnapshotContract.json.decodeFromString(InventoryLotDto.serializer(), lot.toString())
        assertEquals(current.copy(lastDayIso = null), legacy)
    }

    @Test
    fun aWrongTypeOrABadEnumIsRefusedWhereverItAppears() {
        val id = "01_twelve_simultaneous_multi_route"
        // An object where a scalar belongs, and a scalar where an object belongs.
        for (path in listOf("today.twin", "today.momentum", "today.metrics", "calibration", "pkOverlay",
                            "adherenceSummary", "substances", "trends", "doseDetails.0", "doseDetails.0.kde")) {
            val mutated = raw(id)
            val parts = path.split(".")
            val holder: Any = if (parts.size == 1) mutated else at(mutated, parts.dropLast(1).joinToString("."))
            val leaf = parts.last()
            when (holder) {
                is JSONObject -> holder.put(leaf, "garbage")
                is JSONArray -> holder.put(leaf.toInt(), "garbage")
                else -> throw AssertionError("$path has no holder")
            }
            refused(mutated.toString(), "$id: '$path' replaced by a string")
        }
        // An array turned into a scalar.
        for (path in listOf("today.channels", "today.milestones", "pkOverlay.lanes", "programRollups",
                            "metricAvailability", "baselineComparisons", "alignedNights", "doseDetails",
                            "doseDetails.0.tabs", "substances.inventoryLots", "trends.series")) {
            val mutated = raw(id)
            val parts = path.split(".")
            val holder =
                if (parts.size == 1) mutated else at(mutated, parts.dropLast(1).joinToString(".")) as JSONObject
            holder.put(parts.last(), "garbage")
            refused(mutated.toString(), "$id: array '$path' replaced by a string")
        }
        // Every enum refuses a name it does not know, including ones nested inside array elements.
        val enumPaths = mapOf(
            "calibration.stage" to "NOT_A_STAGE",
            "today.metrics.source" to "NOT_A_SOURCE",
            "today.metrics.provenance.HRV.source" to "NOT_A_FEED",
            "today.metrics.provenance.HRV.unit" to "NOT_A_UNIT",
            "today.metrics.provenance.HRV.method" to "NOT_A_METHOD",
            "today.milestones.0.kind" to "NOT_A_KIND",
            "today.twin.landmarks.0.id" to "NOT_A_LANDMARK",
            "today.twin.landmarks.0.slot" to "NOT_A_SLOT",
            "today.dueGroups.0.items.0.route" to "NOT_A_ROUTE",
            "today.dueGroups.0.items.0.formulation" to "NOT_A_FORM",
            "today.dueGroups.0.items.0.unit" to "NOT_A_UNIT",
            "substances.inventoryLots.0.mode" to "NOT_A_MODE",
            "substances.programs.0.kind" to "NOT_A_KIND",
            "trends.series.0.metric" to "NOT_A_METRIC",
            "metricAvailability.0.availability" to "NOT_AN_AVAILABILITY",
            "adherenceSummary.days.0.stateCode" to "NOT_A_STATE",
            "doseDetails.0.tabs.0.tone" to "NOT_A_TONE",
            "doseDetails.0.tabs.0.polarity" to "NOT_A_POLARITY",
            "doseDetails.0.siteHistory.0" to "NOT_A_SITE",
        )
        for ((path, value) in enumPaths) {
            val mutated = raw(id)
            val parts = path.split(".")
            val leaf = parts.last()
            val holderPath = parts.dropLast(1).joinToString(".")
            when (val holder = at(mutated, holderPath)) {
                is JSONObject -> holder.put(leaf, value)
                is JSONArray -> holder.put(leaf.toInt(), value)
                else -> throw AssertionError("$path has no holder")
            }
            refused(mutated.toString(), "$id: bad enum at '$path'")
        }
        // A number in quotes is a string. kotlinx would read it as a number, so the contract checks for it.
        for ((path, value) in mapOf("calibration.currentNights" to "90", "today.metrics.hrvMs" to "49",
                                    "today.channels.0.slot" to "3", "calibration.isCalibrated" to "true")) {
            val mutated = raw(id)
            (at(mutated, path.substringBeforeLast(".")) as JSONObject).put(path.substringAfterLast("."), value)
            refused(mutated.toString(), "$id: quoted scalar at '$path'")
        }
        // ...and a bare number where a string belongs is refused too.
        val bare = raw(id)
        bare.put("fixtureId", 1)
        refused(bare.toString(), "$id: a bare number for fixtureId")
    }

    @Test
    fun anExplicitNullIsNeverCoercedToZeroOrDropped() {
        // Fixture 04 is the uncalibrated wearer: every headline is an explicit JSON null, key present.
        val root = raw("04_uncalibrated_night2_baseline")
        val metrics = root.getJSONObject("today").getJSONObject("metrics")
        for (key in listOf("recoveryPct", "hrvMs", "restingHrBpm", "spo2Pct", "sleepNeedMinutes", "respRateBpm",
                           "skinTempDevC", "provenance")) {
            assertTrue("today.metrics.$key key is present", metrics.has(key))
            assertTrue("today.metrics.$key is JSON null", metrics.isNull(key))
        }
        val s = decode("04_uncalibrated_night2_baseline")
        assertNull(s.today.metrics.recoveryPct)
        assertNull(s.today.metrics.hrvMs)
        assertNull(s.today.metrics.restingHrBpm)
        assertNull(s.today.metrics.spo2Pct)
        assertNull(s.today.metrics.provenance)
        // ...and a `0` in that place is a different document the reader can tell apart.
        metrics.put("recoveryPct", 0)
        assertEquals(0.0, GoldenSnapshotContract.decode(root.toString()).today.metrics.recoveryPct!!, 0.0)

        // The same for the SpO2 lanes in fixture 02: key present, value null, never an empty array.
        val sparse = raw("02_sparse_90d_gaps_missing_spo2").getJSONObject("trends")
        assertTrue(sparse.has("spo2Lanes") && sparse.isNull("spo2Lanes"))
        assertTrue(sparse.has("spo2Summary") && sparse.isNull("spo2Summary"))
        assertNull(decode("02_sparse_90d_gaps_missing_spo2").trends.spo2Lanes)
    }

    @Test
    fun aBumpedSchemaVersionIsRefused() {
        val bumped = raw("00_zero_compounds")
        bumped.put("schemaVersion", GoldenSnapshotContract.SCHEMA_VERSION + 1)
        refused(bumped.toString(), "a future schema version")
        val older = raw("00_zero_compounds")
        older.put("schemaVersion", GoldenSnapshotContract.SCHEMA_VERSION - 1)
        refused(older.toString(), "an older schema version")
    }

    // ---------------------------------------------------------------- per-fixture invariants

    @Test
    fun fixture00HasNoCompoundsAndNoFabricatedDoses() {
        val s = decode("00_zero_compounds")
        assertTrue(s.today.channels.isEmpty())
        assertTrue(s.today.dueCheckIns.isEmpty())
        assertTrue(s.today.dueGroups.isEmpty())
        assertTrue(s.substances.rivers.isEmpty())
        assertTrue(s.substances.onBoard.isEmpty())
        assertTrue(s.pkOverlay.lanes.isEmpty())
        assertEquals(0.0, s.substances.onBoardMassTotalMg, 0.0)
        assertTrue(s.programRollups.isEmpty())
        assertTrue(s.alignedNights.isEmpty())
        assertEquals(0, s.adherenceSummary.totalDueItems)
        assertNull(s.adherenceSummary.adherence7dPct)
        // The wearable numbers are all present: an empty stack is not an empty day.
        assertEquals(71.0, s.today.metrics.recoveryPct!!, 1e-9)
        assertEquals(58.0, s.today.metrics.hrvMs!!, 1e-9)
        assertEquals(433.0, s.today.metrics.sleepMinutes!!, 1e-9)
        assertTrue(s.calibration.isCalibrated)
    }

    @Test
    fun fixture01CarriesTwelveCompoundsSevenRoutesAndTheRealU100Draw() {
        val s = decode("01_twelve_simultaneous_multi_route")
        // Nothing truncated: the eleven compounds with a kinetic model each have a lane, a river and a channel, and
        // the twelfth (magnesium's homeostatic intake) has no curve to draw rather than a fabricated flat one.
        assertEquals(11, s.pkOverlay.lanes.size)
        assertEquals(11, s.today.channels.size)
        assertEquals(11, s.substances.rivers.size)
        assertEquals(s.pkOverlay.lanes.map { it.compoundId }.toSet().size, s.pkOverlay.lanes.size)
        for (lane in s.pkOverlay.lanes) {
            assertTrue(lane.slot >= 0)
            assertTrue(lane.peakCanonical.isFinite() && lane.peakCanonical >= 0)
            assertTrue(lane.percentOfPeak.all { it.isFinite() && it >= 0.0 && it <= 100.0 })
        }
        for (river in s.substances.rivers) {
            assertTrue(GoldenSnapshotContract.samples(river.centralSamples).all { it.isFinite() && it >= 0f })
        }
        for (channel in s.today.channels) {
            assertTrue(GoldenSnapshotContract.samples(channel.samples).all { it.isFinite() && it >= 0f })
        }
        // One lot per injectable, with the engine's own draw: 5 mg of a 5 mg/mL reconstitution is 1.0 mL = 100 units.
        assertEquals(
            setOf("tirzepatide_sc", "semaglutide_sc", "bpc157_sc", "testosterone_cyp_im"),
            s.substances.inventoryLots.map { it.compoundId }.toSet())
        val tirz = s.substances.inventoryLots.single { it.compoundId == "tirzepatide_sc" }
        assertEquals(100.0, tirz.u100UnitsPerDose!!, 1e-9)
        assertEquals(5.0, tirz.concentrationMgPerMl!!, 1e-9)
        assertEquals(1, tirz.remainingDoses)
        assertNotNull(tirz.depletionDayIso)
        for (lot in s.substances.inventoryLots) {
            assertTrue("${lot.compoundId} draw", lot.u100UnitsPerDose!! > 0.0)
        }
        // Only the lots the evaluator flagged raise an alert, and the flags agree with the lot they came from.
        for (alert in s.today.activeLotAlerts) {
            val lot = s.substances.inventoryLots.single { it.id == alert.lotId }
            assertTrue(alert.isExpired || alert.isLow || alert.isEmpty)
            assertEquals(lot.isLow, alert.isLow)
            assertEquals(lot.remainingDoses, alert.remainingDoses)
        }
        assertEquals(s.substances.inventoryLots.count { it.isExpired || it.isLow || it.isEmpty },
            s.today.activeLotAlerts.size)
        assertNotNull(s.substances.siteRecommendations["tirzepatide_sc"])
        assertNotNull(s.substances.siteRecommendations["semaglutide_sc"])
        assertNull(s.substances.siteRecommendations["caffeine"])
        // Today's caffeine headline is the same number as the on-board figure: both read the 7.5 h override.
        val onBoard = s.substances.onBoard.single { it.compoundId == "caffeine" }
        assertEquals(onBoard.activeNowCanonical, s.today.caffeine.activeNowMg, 1e-6)
        // A multi-item due stack, with its slot keys.
        val group = s.today.dueGroups.single()
        assertTrue(group.items.size >= 2)
        assertTrue(group.items.all { it.slotKey.isNotBlank() })
        // The program rollup's body-weight delta is a real measured change.
        val rollup = s.programRollups.single()
        assertTrue(rollup.bodyWeightDeltaKg!! < 0.0)
        assertFalse(rollup.bodyWeightDelta.isAbstained)
        // The dose page is populated, so this mirror's deepest type is exercised rather than skipped.
        val detail = s.doseDetails.single()
        assertEquals("magnesium_glycinate", detail.compoundId)
        assertEquals(3, detail.tabs.size)
        assertNotNull(detail.kde)
        assertEquals(100.0, detail.activeLot!!.u100UnitsPerDose!!, 1e-9)
        assertEquals(3, detail.siteHistory.size)
        assertTrue(detail.impact.isNotEmpty())
    }

    @Test
    fun fixture02KeepsEveryGapNullAndNeverScoresSpo2() {
        val s = decode("02_sparse_90d_gaps_missing_spo2")
        val hrv90 = s.trends.series.single { it.metric == TrendMetric.HRV && it.days == 90 }
        val values = GoldenSnapshotContract.samples(hrv90.values)
        val missing = values.count { it.isNaN() }
        assertTrue("about a quarter of the nights plus a 14-day gap", missing in 20..60)
        // A missing night is NaN in the sample array and never 0.
        assertFalse(values.any { it == 0f })
        var longest = 0
        var run = 0
        for (v in values) {
            run = if (v.isNaN()) run + 1 else 0
            if (run > longest) longest = run
        }
        assertTrue("longest gap $longest", longest >= 14)
        // The baseline divides by the nights that existed.
        val lane = s.metricAvailability.single { it.key == "HRV" && it.days == 90 }
        assertEquals(90 - missing, lane.scoredDays)
        assertEquals(values.filter { it.isFinite() }.map { it.toDouble() }.average(), lane.mean!!, 1e-6)
        // SpO2 was never measured: missing, zero scored days, and every number null rather than 0.
        val spo2 = s.metricAvailability.single { it.key == "SPO2" && it.days == 90 }
        assertEquals(MetricAvailability.MISSING, spo2.availability)
        assertEquals(0, spo2.scoredDays)
        assertNull(spo2.mean)
        assertNull(spo2.last7Mean)
        assertNull(spo2.prior7Mean)
        assertNull(spo2.delta)
        assertNull(s.trends.spo2Lanes)
        assertNull(s.trends.spo2Summary)
        // The biomarker interval came from the bridge: -0.3 absolute on a 5.7 -> 5.4 HbA1c.
        val marker = s.programRollups.single().biomarkerDeltas.single { it.markerKey == "hba1c" }
        assertEquals(5.7, marker.previousValue!!, 1e-9)
        assertEquals(5.4, marker.latestValue, 1e-9)
        assertEquals(-0.3, marker.absoluteDelta!!, 1e-9)
        assertEquals(-0.3 / 5.7 * 100.0, marker.percentDelta!!, 1e-9)
        assertTrue(marker.provenanceNote.isNotBlank())
    }

    /** Gate 1 N-2: a dose stamped after the capture has not been taken, in any fixture and under any count. */
    @Test
    fun noFixtureCountsADoseThatHasNotHappened() {
        for (id in GoldenFixtureLoader.fixtureIds) {
            val s = decode(id)
            assertTrue(id, s.today.doseMarks.all { it.takenAtEpochSec <= s.today.nowEpochSec })
            val open = s.today.dueCheckIns.map { it.scheduledEpochSec }.filter { it > s.today.nowEpochSec }
            val today = s.adherenceSummary.days.firstOrNull { it.dayIso == s.biologicalDay } ?: continue
            assertTrue(id, today.takenCount <= today.dueCount - open.size)
        }
        for (id in listOf("02_sparse_90d_gaps_missing_spo2", "04_uncalibrated_night2_baseline")) {
            val s = decode(id)
            val today = s.adherenceSummary.days.single { it.dayIso == s.biologicalDay }
            assertEquals(id, AdherenceState.FUTURE_PLANNED, today.stateCode)
            assertEquals(id, 0, today.takenCount)
            assertEquals(id, 1, today.dueCount)
            assertEquals(id, s.adherenceSummary.completeDays, s.adherenceSummary.totalTakenItems)
        }
    }

    @Test
    fun fixture03KeepsTheWallClockAcrossTheTransitionAndTheMove() {
        val s = decode("03_dst_transition_week")
        assertEquals("America/New_York", s.timeZoneId)
        assertEquals("2026-03-08", s.biologicalDay)
        // The spring-forward hour falls at 02:00, inside the biological day that opened at 04:00 on the 7th, so it is
        // *that* day which is 23 h long. The day the dial shows opens after the change and is a full 24 h — which is
        // the point of anchoring the window at 04:00 rather than at midnight.
        assertEquals(24 * 3_600L, s.today.streamWindowEndEpochSec - s.today.streamWindowStartEpochSec)
        // The civil day is still the short one: 00:00 on the 8th to 00:00 on the 9th is 23 h, and the dose that
        // straddles the change proves the engine used the true UTC delta.
        assertEquals(1_772_956_800L, s.today.streamWindowStartEpochSec)   // 2026-03-08T04:00 EDT = 08:00Z
        // The night that straddles the change is its true elapsed length, not 8 wall-clock hours.
        val arc = s.today.sleepArc!!
        assertEquals(7 * 3_600L, arc.endEpochSec - arc.startEpochSec)
        assertEquals(420.0, s.today.metrics.sleepMinutes!!, 1e-9)
        // The wearer flies to Chicago mid-week and the payload says so (Gate 1 P1-4). Each planned dose is read through
        // the zone in force at its own instant, with this platform's IANA rules: 08:00 and 22:00 on both sides.
        assertEquals(listOf("America/New_York", "America/Chicago"), s.zoneTimeline.map { it.timeZoneId })
        assertEquals(listOf(null, "2026-03-10T12:00:00.000Z"), s.zoneTimeline.map { it.startsAtUtcIso })
        val move = Instant.parse(s.zoneTimeline[1].startsAtUtcIso)
        for ((compound, hour) in mapOf("caffeine" to 8, "melatonin_er" to 22)) {
            val planned = s.substances.forecasts.single { it.compoundId == compound }.plannedDoseEpochsSec
                .map(Instant::ofEpochSecond)
            assertTrue(planned.any { it < move } && planned.any { it >= move })
            val localDays = planned.map { at ->
                val segment = s.zoneTimeline.last { seg -> seg.startsAtUtcIso?.let { Instant.parse(it) <= at } ?: true }
                val local = at.atZone(ZoneId.of(segment.timeZoneId))
                assertEquals(LocalTime.of(hour, 0), local.toLocalTime())
                // The negative control: the capture's zone alone puts the far side an hour late.
                val late = if (at >= move) 1 else 0
                assertEquals(LocalTime.of(hour + late, 0), at.atZone(ZoneId.of(s.timeZoneId)).toLocalTime())
                local.toLocalDate()
            }
            assertEquals("a planned dose never lands on one day twice", localDays.size, localDays.toSet().size)
        }
    }

    @Test
    fun fixture04EmitsNullForEveryBaselineDependentNumber() {
        val s = decode("04_uncalibrated_night2_baseline")
        // The oracle's amendment of 2026-12-18: required 4, trusted 14, from `Baselines.minNightsSeed`.
        assertEquals(4, s.calibration.requiredNights)
        assertEquals(14, s.calibration.trustedNights)
        assertEquals(CalibrationStage.SEEDING, s.calibration.stage)
        assertFalse(s.calibration.isCalibrated)
        assertNull(s.today.metrics.recoveryPct)
        // Recovery over the window scores no day at all.
        val recovery = s.metricAvailability.single { it.key == "RECOVERY" && it.days == 21 }
        assertEquals(MetricAvailability.MISSING, recovery.availability)
        assertEquals(0, recovery.scoredDays)
        assertNull(recovery.mean)
        // HRV versus baseline abstains, with no band to draw.
        val hrv = s.baselineComparisons.single { it.key == "HRV" }
        assertFalse(hrv.isCalibrated)
        assertNull(hrv.latest)
        assertNull(hrv.deltaFromBaseline)
        assertNull(hrv.zScore)
        assertNull(hrv.bandLow)
        assertNull(hrv.bandHigh)
        assertNull(hrv.baseline.sd)
        // Aligned Nights abstains below the threshold rather than drawing a ribbon through one night.
        val aligned = s.alignedNights.single { it.compoundId == "magnesium_glycinate" }
        assertTrue(aligned.isAbstained)
        assertTrue(aligned.nights.isEmpty())
        assertTrue(aligned.eventCount < aligned.requiredEvents)
        assertNull(aligned.hrvDeltaMs)
        assertNull(aligned.rhrDeltaBpm)
        assertNull(aligned.sleepDeltaMinutes)
        // The program rollup exists and every measured delta it could carry is null.
        val rollup = s.programRollups.single()
        assertTrue(rollup.dosesPlanned > 0)
        assertNull(rollup.recoveryDelta.deltaMean)
        assertTrue(rollup.recoveryDelta.isAbstained)
        assertNull(rollup.hrvDelta.deltaMean)
        assertNull(rollup.bodyWeightDeltaKg)
    }

    @Test
    fun fixture05PutsTheLateEntryOnTheDialAndOnTheSameAdherenceCell() {
        val s = decode("05_late_night_0215_log")
        assertEquals("Australia/Perth", s.timeZoneId)
        // One derived today: the root day, the dial's day and the adherence cell all say the 7th.
        assertEquals("2026-03-07", s.biologicalDay)
        assertEquals("2026-03-07", s.today.dayIso)
        // The dial is the biological day, and the 02:15 entry is inside it rather than off the edge.
        assertEquals(86_400L, s.today.streamWindowEndEpochSec - s.today.streamWindowStartEpochSec)
        val at0215 = 1_772_907_300L
        assertTrue(at0215 > s.today.streamWindowStartEpochSec && at0215 < s.today.streamWindowEndEpochSec)
        assertTrue(s.today.channels.any { it.compoundId == "melatonin_ir" })
        assertTrue(s.pkOverlay.lanes.any { it.compoundId == "melatonin_ir" })
        assertTrue(s.today.milestones.any { it.kind == MilestoneKind.NOW })
        assertEquals(at0215, s.today.sleepArc!!.startEpochSec)
        assertEquals(listOf(DoseMarkDto("caffeine", 1_772_827_500L), DoseMarkDto("melatonin_ir", at0215)), s.today.doseMarks)
        // Both entries are credited to the 7th; the 8th has nothing yet.
        val seventh = s.adherenceSummary.days.single { it.dayIso == "2026-03-07" }
        val eighth = s.adherenceSummary.days.single { it.dayIso == "2026-03-08" }
        assertEquals(2, seventh.unscheduledCount)
        assertEquals(0, eighth.unscheduledCount)
        assertEquals(0, seventh.dueCount)
    }

    @Test
    fun fixture06CarriesTheModelledBodyAndThisWearersAlcoholNumbers() {
        val s = decode("06_alcohol_with_body")
        // The body the file was modelled on, recorded beside the numbers rather than guessed from them.
        assertEquals(92.0, s.bodyWeightKg!!, 0.0)
        assertEquals("male", s.bodySex)
        // Two 14 g drinks at 19:00 and 20:30 UTC, `now` 21:30, bed 23:00. For a 92 kg man Widmark's r is 0.68, so
        // Vd = 62.56 L, one drink is 0.0223785166 g/dL and Vmax_C = 0.0178571429 g/dL/h: the level an hour after the
        // second drink is 0.016293526803 and the conservative max(zero-order, Michaelis-Menten) clearance lands at
        // 1773009820, which is 16 min 20 s before this wearer's bedtime. The Swift suite derives both from the
        // published model; this side asserts the file carries exactly what both phones then draw.
        val ethanol = s.substances.onBoard.single { it.compoundId == "ethanol" }
        assertEquals(0.016293526803117582, ethanol.activeNowCanonical, 1e-9)
        assertEquals(1_773_009_820L, ethanol.clearBelowEpochSec!!)
        assertTrue("ethanol clears before bed", ethanol.clearBelowEpochSec!! < s.today.bedtimeEpochSec)
        // Ethanol has no half-life and no one-hour fraction: both are explicit nulls, never a stand-in constant.
        assertNull(ethanol.halfLifeHours)
        assertNull(ethanol.fractionRemainingInOneHour)
        assertEquals("g/dL", ethanol.displayUnitLabel)
        val raw = raw("06_alcohol_with_body").getJSONObject("substances").getJSONArray("onBoard")
        val ethanolRaw = (0 until raw.length()).map { raw.getJSONObject(it) }.single { it.getString("compoundId") == "ethanol" }
        assertTrue(ethanolRaw.has("halfLifeHours") && ethanolRaw.isNull("halfLifeHours"))
        assertTrue(ethanolRaw.has("fractionRemainingInOneHour") && ethanolRaw.isNull("fractionRemainingInOneHour"))
        // A BAC is not a mass on board: the morning's caffeine is the whole milligram total.
        assertTrue(s.substances.onBoardMassTotalMg > 0.0 && s.substances.onBoardMassTotalMg < 100.0)
        // The day is a real day: coffee at 08:00 and the two drinks, in time order, all on the 8th's dial.
        assertEquals("2026-03-08", s.biologicalDay)
        assertEquals("2026-03-08", s.today.dayIso)
        assertEquals(
            listOf(
                DoseMarkDto("caffeine", 1_772_956_800L),
                DoseMarkDto("ethanol", 1_772_996_400L),
                DoseMarkDto("ethanol", 1_773_001_800L),
            ),
            s.today.doseMarks,
        )
        // The round trip keeps the body, and the strict reader still refuses an unknown key beside it.
        val again = GoldenSnapshotContract.decode(GoldenSnapshotContract.encode(s))
        assertEquals(s, again)
        val mutated = raw("06_alcohol_with_body")
        mutated.put("bodyHeightCm", 184)
        refused(mutated.toString(), "an unknown body key at the root")
    }

    @Test
    fun onlyTheAlcoholFixtureCarriesABodyAndTheOthersOmitItRatherThanNullIt() {
        // The reason fixtures 00 to 05 did not move a byte when the two fields were added: Swift omits the pair where
        // no body was named, so their files are exactly what they were. An explicit null would have rewritten all six.
        for (id in GoldenFixtureLoader.fixtureIds) {
            val root = raw(id)
            val expected = id == "06_alcohol_with_body"
            if (expected) {
                assertTrue("$id names its body", root.has("bodyWeightKg") && root.has("bodySex"))
            } else {
                assertFalse("$id names a body", root.has("bodyWeightKg") || root.has("bodySex"))
            }
            val s = decode(id)
            if (expected) {
                assertNotNull(s.bodyWeightKg)
                assertNotNull(s.bodySex)
            } else {
                assertNull(s.bodyWeightKg)
                assertNull(s.bodySex)
                // ...and re-encoding one of them does not invent the keys either, so the mirror stays exact.
                val mirror = JSONObject(GoldenSnapshotContract.encode(s))
                assertFalse("$id re-encoded bodyWeightKg", mirror.has("bodyWeightKg"))
                assertFalse("$id re-encoded bodySex", mirror.has("bodySex"))
            }
        }
    }
}

/**
 * The debug fixture loader, and the build wiring that makes the fixtures reachable from a debug APK.
 */
class GoldenFixtureLoaderTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    @Test
    fun everyPackagedFixtureLoadsFromDiskAndDecodes() {
        assertTrue("unit tests run against a debug build", GoldenFixtureLoader.isEnabled)
        assertEquals(7, GoldenFixtureLoader.fixtureIds.size)
        for (id in GoldenFixtureLoader.fixtureIds) {
            val path = File(repoRoot(), "spec/golden-snapshots/$id.json").absolutePath
            val snapshot = GoldenFixtureLoader.decodeFile(path)
            assertEquals(id, snapshot.fixtureId)
            assertEquals(GoldenSnapshotContract.SCHEMA_VERSION, snapshot.schemaVersion)
            // The asset path a debug APK serves it from.
            assertEquals("golden-snapshots/$id.json", GoldenFixtureLoader.assetPath(id))
            assertTrue(GoldenFixtureLoader.isPath(path))
            assertFalse(GoldenFixtureLoader.isPath(id))
        }
    }

    @Test
    fun anUnknownFixtureAndAMissingFileAreBothRefused() {
        // The negative control: the loader opens what it was asked for, or nothing.
        assertTrue(runCatching { GoldenFixtureLoader.assetPath("99_not_a_fixture") }.isFailure)
        assertTrue(runCatching { GoldenFixtureLoader.readFile("/tmp/no-such-golden-snapshot.json") }.isFailure)
        assertNull(GoldenFixtureLoader.requestedFixture(null))
    }

    @Test
    fun theDebugAssetSourceSetShipsTheFixtures() {
        // The build wires `spec/` into the debug assets; without it the ids above would resolve to nothing on device.
        val gradle = File(repoRoot(), "android/app/build.gradle.kts").readText()
        assertTrue(gradle.contains("""getByName("debug").assets.srcDir(rootProject.file("../spec"))"""))
    }
}

/**
 * The enum half of the contract. `spec/golden-snapshots/enum-contract.json` is written by the Swift suite from its own
 * `allCases`, so this test fails the moment either side adds, removes or reorders a case.
 */
class GoldenSnapshotEnumParityTest {
    private fun contract(): JSONObject {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return JSONObject(File(dir, "spec/golden-snapshots/enum-contract.json").readText())
    }

    private fun names(array: JSONArray) = (0 until array.length()).map { array.getString(it) }

    @Test
    fun everyEnumMatchesTheSwiftCasesInOrder() {
        val json = contract()
        val mirror = mapOf(
            "GooseMetricAvailability" to MetricAvailability.entries.map { it.name },
            "GooseCalibrationStage" to CalibrationStage.entries.map { it.name },
            "GooseDataSourceKind" to DataSourceKind.entries.map { it.name },
            "GooseMetricSourceKind" to MetricSourceKind.entries.map { it.name },
            "GooseMetricUnit" to MetricUnitCode.entries.map { it.name },
            "HrvMethod" to HrvMethodCode.entries.map { it.name },
            "TodayMilestoneKind" to MilestoneKind.entries.map { it.name },
            "GooseTrendMetric" to TrendMetric.entries.map { it.name },
            "GooseTrendLane" to TrendLane.entries.map { it.name },
            "GooseOverlapKind" to OverlapKind.entries.map { it.name },
            "InjectionSite" to InjectionSiteCode.entries.map { it.name },
            "DoseUnit" to DoseUnitCode.entries.map { it.name },
            "Route" to RouteCode.entries.map { it.name },
            "Formulation" to FormulationCode.entries.map { it.name },
            "PkPresetMode" to PresetMode.entries.map { it.name },
            "EffectSignalTone" to EffectTone.entries.map { it.name },
            "MetricPolarity" to MetricPolarityCode.entries.map { it.name },
            "ProgramKind" to ProgramKindCode.entries.map { it.name },
            "PondLandmarkId" to PondLandmark.entries.map { it.name },
            "PondSlotId" to PondSlot.entries.map { it.name },
            "TwinPropId" to TwinProp.entries.map { it.name },
            "AdherenceDayState" to AdherenceState.entries.map { it.name },
        )
        assertEquals("every pinned enum has a Kotlin mirror", json.keys().asSequence().toSet(), mirror.keys)
        for ((name, kotlin) in mirror) {
            assertEquals("$name drifted", names(json.getJSONArray(name)), kotlin)
        }
    }
}

/**
 * Dual-lane `schemaVersion = 4` parity tests (`spec/golden-snapshots/v4/00..08.json` and `v4/enum-contract.json`).
 * Frozen legacy `schemaVersion = 3` tests above stay completely untouched.
 */
class GoldenSnapshotV4ParityTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots/v4").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun jsonV4(id: String): String {
        val file = File(repoRoot(), "spec/golden-snapshots/v4/$id.json")
        assertTrue("missing v4 golden snapshot ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun decodeV4(id: String) = GoldenSnapshotContract.decodeV4(jsonV4(id))

    @Test
    fun everyV4FixtureDecodesStrictlyAndRoundTripsWithExplicitNulls() {
        assertEquals(9, GoldenFixtureLoader.fixtureIdsV4.size)
        for (id in GoldenFixtureLoader.fixtureIdsV4) {
            val once = decodeV4(id)
            assertEquals(id, GOLDEN_SCHEMA_VERSION_V4, once.schemaVersion)
            assertEquals(id, id, once.fixtureId)
            val reencoded = GoldenSnapshotContract.encodeV4(once)
            val again = GoldenSnapshotContract.decodeV4(reencoded)
            assertEquals(id, once, again)
            assertTrue("$id sampledChannelIds <= 12", once.today.membership.sampledChannelIds.size <= 12)
            assertTrue("$id ringedIds <= 2", once.today.membership.ringedIds.size <= 2)
        }
    }

    @Test
    fun bodyMetricsPresentOn06And07And08() {
        for (id in listOf("06_alcohol_with_body", "07_dense_mixed_models", "08_channel_overflow_18c")) {
            val snap = decodeV4(id)
            assertNotNull("$id bodyWeightKg", snap.bodyWeightKg)
            assertNotNull("$id bodySex", snap.bodySex)
        }
    }

    @Test
    fun overflow18cPreservesPreTruncationMembershipAndHeadline() {
        val snap = decodeV4("08_channel_overflow_18c")
        val m = snap.today.membership
        assertEquals(15, m.onBoardIds.size)
        assertEquals(12, m.sampledChannelIds.size)
        assertEquals(2, m.ringedIds.size)
        assertEquals(listOf("semaglutide_sc", "l_theanine", "ashwagandha"), m.omittedChannelIds)
        assertEquals("15 on board · 2 ringed · 3 omitted", m.headlineSummary)
        assertEquals(listOf("bpc_157", "semaglutide_oral"), m.ringedIds)
    }

    @Test
    fun denseMixedModelsPinsSuppressionSiteRotationAndQualitativeBiomarker() {
        val snap = decodeV4("07_dense_mixed_models")
        val melatoninEr = snap.doseDetails.first { it.compoundId == "melatonin_er" }
        assertNull("melatonin_er KDE suppressed under n<14", melatoninEr.kde)
        assertNull("melatonin_er byAdjustedP suppressed", melatoninEr.byAdjustedP)
        val firstTab = melatoninEr.tabs.first()
        assertFalse(firstTab.isCalibrated)
        assertNull(firstTab.meanDiff)
        assertNull(firstTab.adjustedCiLow)
        assertNull(firstTab.adjustedCiHigh)

        val hla = snap.trends.biomarkerDraws.first { it.markerKey == "hla_b27" }
        assertEquals(BiomarkerBandV4.QUALITATIVE, hla.band)
        assertNull(hla.value)
        assertNotNull(hla.valueText)

        val bench = requireNotNull(snap.vialBench)
        assertTrue(bench.siteRings.any { it.recommendedSite == InjectionSiteCode.LEFT_QUAD })
    }

    @Test
    fun v4ExtendedEnumsMatchSwiftContractInOrder() {
        val json = JSONObject(File(repoRoot(), "spec/golden-snapshots/v4/enum-contract.json").readText())
        fun names(key: String) = json.getJSONArray(key).let { arr -> (0 until arr.length()).map { arr.getString(it) } }
        assertEquals(names("BiomarkerBandV4"), BiomarkerBandV4.entries.map { it.name })
        assertEquals(names("InjectionSitePolicy"), InjectionSitePolicyCode.entries.map { it.name })
        assertEquals(names("ScheduleStepKind"), ScheduleStepKindCode.entries.map { it.name })
        assertEquals(names("StepAdvanceMode"), StepAdvanceModeCode.entries.map { it.name })
        assertEquals(names("StackUndoStatus"), StackUndoStatusCode.entries.map { it.name })
    }
}
