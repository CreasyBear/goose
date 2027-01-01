import XCTest
import Foundation
import ZIPFoundation
@testable import StrandImport

/// Pins the offline file-import of a user's OWN Oura / Fitbit / Garmin data export onto NOOP's daily
/// metrics + sleep sessions. Tiny inline fixtures per brand (no real account data). HONEST DATA:
/// only fields the export carries are written; a brand's OWN score is reference-only, never Charge.
final class WearableExportImporterTests: XCTestCase {

    private func bytes(_ s: String) -> Data { s.data(using: .utf8)! }

    // MARK: - Oura

    func testOuraSleepReadinessActivityFold() {
        // Sleep period: 7h asleep (25200s) with stage durations + HRV/RHR; readiness gives temp
        // deviation + a readiness SCORE (reference) — its contributors.resting_heart_rate is a 0-100
        // SCORE, not bpm, and must never become the day's RHR; activity gives steps + calories.
        let json = """
        {
          "sleep": [
            {
              "day": "2026-06-01",
              "bedtime_start": "2026-05-31T23:15:00+00:00",
              "bedtime_end": "2026-06-01T06:30:00+00:00",
              "total_sleep_duration": 25200,
              "deep_sleep_duration": 5400,
              "light_sleep_duration": 13800,
              "rem_sleep_duration": 6000,
              "awake_time": 900,
              "efficiency": 92,
              "average_heart_rate": 54,
              "lowest_heart_rate": 48,
              "average_hrv": 65,
              "average_breath": 14.2
            }
          ],
          "daily_readiness": [
            { "day": "2026-06-01", "score": 81, "temperature_deviation": -0.2,
              "contributors": { "resting_heart_rate": 96 } }
          ],
          "daily_activity": [
            { "day": "2026-06-01", "steps": 8421, "active_calories": 520, "total_calories": 2450 }
          ]
        }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura_2026.json": bytes(json)])

        XCTAssertEqual(r.brand, .oura)
        XCTAssertEqual(r.summary.sourceKind, .ouraImport)
        XCTAssertEqual(r.sleeps.count, 1)
        let s = r.sleeps[0]
        XCTAssertEqual(s.totalSleepMin!, 420, accuracy: 1e-6)   // 25200s → 420 min
        XCTAssertEqual(s.deepMin!, 90, accuracy: 1e-6)
        XCTAssertEqual(s.remMin!, 100, accuracy: 1e-6)
        XCTAssertEqual(s.efficiencyPct!, 0.92, accuracy: 1e-6)
        XCTAssertEqual(s.avgHrvMs!, 65, accuracy: 1e-6)
        XCTAssertEqual(s.lowestHr, 48)
        XCTAssertEqual(s.respRateBpm!, 14.2, accuracy: 1e-6)

        XCTAssertEqual(r.days.count, 1)
        let d = r.days[0]
        XCTAssertEqual(d.day, "2026-06-01")
        XCTAssertEqual(d.restingHr, 48)                          // sleep lowest_heart_rate, never the 96 score
        XCTAssertEqual(d.skinTempDevC!, -0.2, accuracy: 1e-6)
        XCTAssertEqual(d.steps, 8421)
        XCTAssertEqual(d.activeKcal!, 520, accuracy: 1e-6)
        XCTAssertEqual(d.totalSleepMin!, 420, accuracy: 1e-6)    // sleep folded onto the day
        // Oura's OWN readiness score is kept as REFERENCE only — never surfaced as a NOOP score.
        XCTAssertEqual(d.readinessScore, 81)
    }

    func testImportedNightRespReachesDailyRow() {
        // #17: the night's resp rate (Oura `average_breath`) lives on the SESSION; it must also fold onto
        // the day's rollup so the imported day carries respRateBpm (which feeds NOOP's Charge), not nil.
        let json = """
        {
          "sleep": [
            { "day": "2026-06-07", "bedtime_start": "2026-06-06T23:00:00+00:00",
              "bedtime_end": "2026-06-07T06:00:00+00:00", "total_sleep_duration": 25200,
              "average_breath": 15.3 } ]
        }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura.json": bytes(json)])
        let s = r.sleeps.first { $0.respRateBpm != nil }
        XCTAssertEqual(s?.respRateBpm, 15.3)                      // the session still carries it
        let d = r.days.first { $0.day == "2026-06-07" }!
        XCTAssertEqual(try XCTUnwrap(d.respRateBpm), 15.3, accuracy: 1e-6,
                       "the night's resp must fold onto the day rollup, not stay nil")
    }

    func testGarminImportedNightRespReachesDailyRow() {
        // #17 parity: Garmin's `averageRespirationValue` on the night must reach the day's resp rollup.
        let sleepStartMs = 1_780_272_000_000.0
        let sleepEndMs = sleepStartMs + 7 * 3600 * 1000
        let sleepData = """
        [ { "calendarDate": "2026-06-01", "sleepStartTimestampGMT": \(Int(sleepStartMs)),
            "sleepEndTimestampGMT": \(Int(sleepEndMs)),
            "deepSleepSeconds": 4800, "lightSleepSeconds": 14400, "remSleepSeconds": 5400,
            "averageRespirationValue": 13.7 } ]
        """
        let files = ["di_connect/di_connect_wellness/2026_sleepdata.json": bytes(sleepData)]
        let r = WearableExportImporter.parse(brand: .garmin, files: files)
        let d = r.days.first { $0.day == "2026-06-01" }!
        XCTAssertEqual(try XCTUnwrap(d.respRateBpm), 13.7, accuracy: 1e-6,
                       "the Garmin night's resp must fold onto the day rollup")
    }

    func testOuraAcceptsDataWrapperAndDetectsBrandByContent() {
        let json = """
        { "sleep": { "data": [
            { "day": "2026-06-02", "bedtime_start": "2026-06-01T22:00:00+00:00",
              "bedtime_end": "2026-06-02T05:00:00+00:00", "total_sleep_duration": 21600 } ] } }
        """
        let files = ["export.json": bytes(json)]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .oura)
        let r = WearableExportImporter.parse(brand: .oura, files: files)
        XCTAssertEqual(r.sleeps.count, 1)
        XCTAssertEqual(r.sleeps[0].totalSleepMin!, 360, accuracy: 1e-6)
    }

    // MARK: - Oura CSV (the "Export Data" daily-summary CSV, and the raw heart-rate CSV) #857

    func testOuraDailySummaryCSVFoldsDaysAndSleep() {
        // A representative Oura daily-summary CSV: header + two days. Durations are SECONDS (Oura's CSV,
        // like the JSON). Columns mix spaces / case so HeaderNorm has to normalize them.
        let csv = """
        date,Total Sleep Duration,Deep Sleep Duration,REM Sleep Duration,Light Sleep Duration,Awake Time,Sleep Efficiency,Average Resting Heart Rate,Average HRV,Respiratory Rate,Temperature Deviation,Readiness Score,Sleep Score,Steps,Activity Burn
        2026-06-01,25200,5400,6000,13800,900,92,49,65,14.2,-0.2,81,84,8421,520
        2026-06-02,21600,4800,5400,11400,600,90,51,58,14.6,0.1,76,79,9300,610
        """
        let files = ["oura_daily.csv": bytes(csv)]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .oura)

        let r = WearableExportImporter.parse(brand: .oura, files: files)
        XCTAssertEqual(r.days.count, 2)
        let byDay = Dictionary(uniqueKeysWithValues: r.days.map { ($0.day, $0) })

        let d1 = byDay["2026-06-01"]!
        XCTAssertEqual(d1.totalSleepMin!, 420, accuracy: 1e-6)   // 25200s → 420 min
        XCTAssertEqual(d1.deepMin!, 90, accuracy: 1e-6)
        XCTAssertEqual(d1.remMin!, 100, accuracy: 1e-6)
        XCTAssertEqual(d1.efficiencyPct!, 0.92, accuracy: 1e-6)
        XCTAssertEqual(d1.restingHr, 49)
        XCTAssertEqual(d1.avgHrvMs!, 65, accuracy: 1e-6)
        XCTAssertEqual(d1.skinTempDevC!, -0.2, accuracy: 1e-6)
        XCTAssertEqual(d1.steps, 8421)
        XCTAssertEqual(d1.activeKcal!, 520, accuracy: 1e-6)
        // Oura's OWN scores stay REFERENCE only.
        XCTAssertEqual(d1.readinessScore, 81)
        XCTAssertEqual(d1.sleepScore, 84)

        let d2 = byDay["2026-06-02"]!
        XCTAssertEqual(d2.totalSleepMin!, 360, accuracy: 1e-6)   // 21600s → 360 min
        XCTAssertEqual(d2.restingHr, 51)
    }

    func testOuraJSONStillWinsOverCSVForSameDay() {
        // A mixed export (JSON + CSV) for the same day: the richer JSON value must win, CSV fills gaps.
        // The JSON's RHR comes from the sleep period's lowest_heart_rate; the readiness
        // contributors.resting_heart_rate is a 0-100 SCORE and never competes at all.
        let json = """
        { "sleep": [
            { "day": "2026-06-01", "bedtime_start": "2026-05-31T23:15:00+00:00",
              "bedtime_end": "2026-06-01T06:30:00+00:00", "total_sleep_duration": 25200,
              "lowest_heart_rate": 49 } ],
          "daily_readiness": [ { "day": "2026-06-01", "score": 81,
            "contributors": { "resting_heart_rate": 96 } } ] }
        """
        let csv = """
        date,Average Resting Heart Rate,Steps
        2026-06-01,77,8421
        """
        let files: [String: Data] = ["oura.json": bytes(json), "oura_daily.csv": bytes(csv)]
        let r = WearableExportImporter.parse(brand: .oura, files: files)
        let d = r.days.first { $0.day == "2026-06-01" }!
        XCTAssertEqual(d.restingHr, 49)   // JSON sleep lowest HR wins over the CSV's 77
        XCTAssertEqual(d.steps, 8421)     // CSV fills the step gap JSON lacked
    }

    func testLoneHeartRateCSVRoutesToOuraButImportsNoDailyData() {
        // The exact #857 input: a single raw `heartrate.csv` (timestamped samples, no daily summary). It
        // must route to Oura (so we can speak to it) yet fold to NOTHING, no fabricated day.
        let csv = """
        timestamp,heart_rate
        2026-06-01T09:00:00+00:00,62
        2026-06-01T09:01:00+00:00,64
        """
        let files = ["heartrate.csv": bytes(csv)]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .oura)
        XCTAssertTrue(WearableExportImporter.onlyHeartRateCSV(files))
        let r = WearableExportImporter.parse(brand: .oura, files: files)
        XCTAssertTrue(r.days.isEmpty)
        XCTAssertTrue(r.sleeps.isEmpty)
    }

    func testOuraRealSchemaSemicolonPerCategoryCSVs() {
        // The REAL Oura account export (issue #862): SEPARATE per-category CSVs, each `;`-delimited, each
        // carrying ONLY its own category's columns (no combined daily-summary). Field names are taken
        // verbatim from the real schema: sleepmodel (total_sleep_duration/.../average_breath/type),
        // dailyreadiness (score + temperature_deviation + contributors), dailyactivity (steps/active_
        // calories/equivalent_walking_distance), dailyspo2 (spo2_percentage), vo2max (vo2_max). A `deleted`
        // sleep row, a women's-health file, and an unknown ring-config column must all be ignored.
        let sleepCsv = """
        id;average_breath;average_heart_rate;average_hrv;awake_time;bedtime_end;bedtime_start;day;deep_sleep_duration;efficiency;light_sleep_duration;lowest_heart_rate;rem_sleep_duration;total_sleep_duration;type
        a1;14.2;54;65;900;2026-06-01T06:30:00+00:00;2026-05-31T23:15:00+00:00;2026-06-01;5400;92;13800;48;6000;25200;long_sleep
        a2;0;0;0;0;2026-06-02T01:00:00+00:00;2026-06-02T00:30:00+00:00;2026-06-02;0;0;0;0;0;0;deleted
        """
        let readinessCsv = """
        id;contributors;day;score;temperature_deviation;timestamp
        b1;{};2026-06-01;81;-0.2;2026-06-01T07:00:00+00:00
        """
        let activityCsv = """
        id;active_calories;day;equivalent_walking_distance;score;steps;total_calories
        c1;520;2026-06-01;6200;88;8421;2450
        """
        let spo2Csv = """
        id;breathing_disturbance_index;day;spo2_percentage
        d1;3;2026-06-01;97.4
        """
        let vo2Csv = """
        id;day;timestamp;vo2_max
        e1;2026-06-01;2026-06-01T07:00:00+00:00;44.6
        """
        // A health type NOOP does not model + a device file: must be ignored gracefully, never an error.
        let glucoseCsv = """
        timestamp;value
        2026-06-01T12:00:00+00:00;5.4
        """
        let ringCsv = """
        id;color;design;firmware_version;hardware_type;set_up_at;size
        f1;titanium;horizon;3.4.3;gen3;2026-01-01T00:00:00+00:00;10
        """
        let files: [String: Data] = [
            "sleep.csv": bytes(sleepCsv),
            "dailyreadiness.csv": bytes(readinessCsv),
            "dailyactivity.csv": bytes(activityCsv),
            "dailyspo2.csv": bytes(spo2Csv),
            "vo2max.csv": bytes(vo2Csv),
            "bloodglucose.csv": bytes(glucoseCsv),
            "ringconfiguration.csv": bytes(ringCsv),
        ]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .oura)

        let r = WearableExportImporter.parse(brand: .oura, files: files)
        // The deleted sleep period is dropped; only the real night survives.
        XCTAssertEqual(r.sleeps.count, 1)
        let s = r.sleeps[0]
        XCTAssertEqual(s.totalSleepMin!, 420, accuracy: 1e-6)   // 25200s → 420 min
        XCTAssertEqual(s.deepMin!, 90, accuracy: 1e-6)
        XCTAssertEqual(s.remMin!, 100, accuracy: 1e-6)
        XCTAssertEqual(s.efficiencyPct!, 0.92, accuracy: 1e-6)
        XCTAssertEqual(s.avgHrvMs!, 65, accuracy: 1e-6)
        XCTAssertEqual(s.lowestHr, 48)
        XCTAssertEqual(s.respRateBpm!, 14.2, accuracy: 1e-6)    // average_breath

        let d = r.days.first { $0.day == "2026-06-01" }!
        XCTAssertEqual(d.restingHr, 48)                          // sleep lowest HR ≈ resting (no RHR col)
        XCTAssertEqual(d.skinTempDevC!, -0.2, accuracy: 1e-6)    // readiness temperature_deviation
        XCTAssertEqual(d.readinessScore, 81)                     // bare `score` in the readiness CSV
        XCTAssertNil(d.sleepScore)                               // no dailysleep CSV here → stays nil
        XCTAssertEqual(d.steps, 8421)                            // activity CSV
        XCTAssertEqual(d.activeKcal!, 520, accuracy: 1e-6)
        XCTAssertEqual(d.totalKcal!, 2450, accuracy: 1e-6)
        XCTAssertEqual(d.distanceM!, 6200, accuracy: 1e-6)       // equivalent_walking_distance (m)
        XCTAssertEqual(d.spo2Pct!, 97.4, accuracy: 1e-6)         // dailyspo2 spo2_percentage
        XCTAssertEqual(d.vo2max!, 44.6, accuracy: 1e-6)          // vo2max vo2_max → Fitness Age
        // The deleted sleep row left NO fabricated sleep metrics on the day (durations came from the night).
        XCTAssertEqual(d.totalSleepMin!, 420, accuracy: 1e-6)
    }

    func testOuraRealSchemaCSVFragmentBeforeMainSessionMainWins() {
        // The REAL per-category `sleep.csv` (#862) can carry MULTIPLE rows for one day too (a nap/fragment
        // alongside the real night), each with its own `type`. The fragment is listed FIRST here; the
        // long_sleep main session must still win the day's rollup, supplying every field as a unit (no
        // mixing the fragment's totalSleepMin with the main session's restingHr).
        let sleepCsv = """
        id;bedtime_end;bedtime_start;day;lowest_heart_rate;total_sleep_duration;type
        a1;2026-06-01T13:20:00+00:00;2026-06-01T13:00:00+00:00;2026-06-01;90;900;short_sleep
        a2;2026-06-01T06:30:00+00:00;2026-05-31T23:15:00+00:00;2026-06-01;48;25200;long_sleep
        """
        let files = ["sleep.csv": bytes(sleepCsv)]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .oura)

        let r = WearableExportImporter.parse(brand: .oura, files: files)
        XCTAssertEqual(r.sleeps.count, 2, "both sessions still appear in the sleep list")
        let d = r.days.first { $0.day == "2026-06-01" }!
        XCTAssertEqual(d.totalSleepMin!, 420, accuracy: 1e-6, "the main 420-min night, not the 15-min fragment")
        XCTAssertEqual(d.restingHr, 48, "the main night's resting HR, not the fragment's 90")
    }

    func testOuraNestedSpo2AndVo2FromJSON() {
        // The JSON variant carries SpO2 as a NESTED object spo2_percentage:{average} (not a flat number)
        // and vo2max under `vo2_max`. Both must be picked up, plus a `deleted` sleep skipped (#862).
        let json = """
        {
          "sleep": [
            { "day": "2026-06-05", "type": "deleted", "bedtime_start": "2026-06-04T23:00:00+00:00",
              "bedtime_end": "2026-06-05T06:00:00+00:00", "total_sleep_duration": 21600 } ],
          "daily_spo2": [ { "day": "2026-06-05", "spo2_percentage": { "average": 96.8 } } ],
          "vo2max":     [ { "day": "2026-06-05", "vo2_max": 41.2 } ],
          "daily_activity": [ { "day": "2026-06-05", "steps": 5000,
                                "equivalent_walking_distance": 3800 } ]
        }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura.json": bytes(json)])
        XCTAssertEqual(r.sleeps.count, 0)                        // the only sleep was `deleted`
        let d = r.days.first { $0.day == "2026-06-05" }!
        XCTAssertEqual(d.spo2Pct!, 96.8, accuracy: 1e-6)         // nested spo2_percentage.average
        XCTAssertEqual(d.vo2max!, 41.2, accuracy: 1e-6)
        XCTAssertEqual(d.distanceM!, 3800, accuracy: 1e-6)       // equivalent_walking_distance
        XCTAssertEqual(d.steps, 5000)
    }

    func testSemicolonDelimiterDetection() {
        // The CSV reader sniffs the delimiter per file: a `;`-delimited header splits into real columns,
        // a `,`-delimited one stays comma (so the WHOOP path is unchanged).
        XCTAssertEqual(CSVTable.detectDelimiter("a;b;c\n1;2;3"), ";")
        XCTAssertEqual(CSVTable.detectDelimiter("a,b,c\n1,2,3"), ",")
        // A quoted value containing the other separator must not flip the detection.
        XCTAssertEqual(CSVTable.detectDelimiter("\"x,y\";b;c\n1;2;3"), ";")
        let t = CSVTable(text: "day;score\n2026-06-01;81")
        XCTAssertEqual(t.normalizedHeaders, ["day", "score"])
        XCTAssertEqual(t.rows.first?["score"], "81")
    }

    func testImportErrorIsHonestNotOpaqueErreur4() {
        // The honest-message fix (#857): ImportError now conforms to LocalizedError, so the surfaced
        // localizedDescription is a real sentence, not the positional NSError "…ImportError erreur 4".
        let err = ImportError.emptyExport("That file is Oura's raw heart-rate log")
        XCTAssertEqual(err.errorDescription, err.description)
        XCTAssertTrue(err.localizedDescription.contains("heart-rate log"))
        XCTAssertFalse(err.localizedDescription.lowercased().contains("erreur"))
    }

    // MARK: - Fitbit

    func testFitbitMissingRestingRateSentinelAndMalformedMeasurements() {
        for (value, skipped) in [("0", 0), ("{\"value\":0}", 0), ("{\"value\":\"NaN\"}", 1), ("{}", 1), ("-1", 1)] {
            let count = ImportCount()
            let rows = FitbitExportParser.parse([
                "resting_heart_rate.json": bytes("""
                    [{"dateTime":"2026-06-01T00:00:00.000","value":\(value)}]
                    """)
            ], count)
            XCTAssertTrue(rows.days.isEmpty)
            XCTAssertEqual(count.records, skipped, value)
        }
    }

    func testFitbitSleepRestingHrSteps() {
        let sleep = """
        [ { "dateOfSleep": "2026-06-01", "startTime": "2026-05-31T23:00:00.000",
            "endTime": "2026-06-01T06:00:00.000", "minutesAsleep": 400, "minutesAwake": 20,
            "efficiency": 94,
            "levels": { "summary": {
              "deep": { "minutes": 80 }, "light": { "minutes": 220 },
              "rem": { "minutes": 100 }, "wake": { "minutes": 20 } } } } ]
        """
        let rhr = """
        [ { "dateTime": "2026-06-01T00:00:00.000", "value": { "date": "2026-06-01", "value": 51.5, "error": 5.0 } } ]
        """
        let steps = """
        [ { "dateTime": "2026-06-01 08:00:00", "value": "1200" },
          { "dateTime": "2026-06-01 09:00:00", "value": "800" } ]
        """
        let files = [
            "sleep-2026-06-01.json": bytes(sleep),
            "resting_heart_rate-2026-06-01.json": bytes(rhr),
            "steps-2026-06-01.json": bytes(steps),
        ]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .fitbit)
        let r = WearableExportImporter.parse(brand: .fitbit, files: files)

        XCTAssertEqual(r.summary.sourceKind, .fitbitImport)
        XCTAssertEqual(r.sleeps.count, 1)
        let s = r.sleeps[0]
        XCTAssertEqual(s.totalSleepMin!, 400, accuracy: 1e-6)
        XCTAssertEqual(s.deepMin!, 80, accuracy: 1e-6)
        XCTAssertEqual(s.remMin!, 100, accuracy: 1e-6)
        XCTAssertEqual(s.efficiencyPct!, 0.94, accuracy: 1e-6)

        XCTAssertEqual(r.days.count, 1)
        let d = r.days[0]
        XCTAssertEqual(d.day, "2026-06-01")
        XCTAssertEqual(d.restingHr, 51)                          // nested value.value, rounded
        XCTAssertEqual(d.steps, 2000)                            // intraday steps summed
        XCTAssertEqual(d.totalSleepMin!, 400, accuracy: 1e-6)
    }

    // MARK: - Garmin

    func testGarminWellnessSleepAndDaily() {
        // sleepData: epoch-MILLIS GMT timestamps + *SleepSeconds + an overall score (reference).
        // 2026-06-01 00:00:00Z = 1780272000000 ms; +7h end.
        let sleepStartMs = 1_780_272_000_000.0
        let sleepEndMs = sleepStartMs + 7 * 3600 * 1000
        let sleepData = """
        [ { "calendarDate": "2026-06-01", "sleepStartTimestampGMT": \(Int(sleepStartMs)),
            "sleepEndTimestampGMT": \(Int(sleepEndMs)),
            "deepSleepSeconds": 4800, "lightSleepSeconds": 14400, "remSleepSeconds": 5400,
            "awakeSleepSeconds": 600, "unmeasurableSeconds": 0, "overallSleepScore": 78 } ]
        """
        let daily = """
        [ { "calendarDate": "2026-06-01", "restingHeartRate": 47, "totalSteps": 9100,
            "totalDistanceMeters": 7300.5, "averageStressLevel": 31 } ]
        """
        let files = [
            "di_connect/di_connect_wellness/2026_sleepdata.json": bytes(sleepData),
            "di_connect/di_connect_wellness/2026_dailysummary.json": bytes(daily),
        ]
        XCTAssertEqual(WearableExportImporter.detectBrand(files), .garmin)
        let r = WearableExportImporter.parse(brand: .garmin, files: files)

        XCTAssertEqual(r.summary.sourceKind, .garminImport)
        XCTAssertEqual(r.sleeps.count, 1)
        let s = r.sleeps[0]
        XCTAssertEqual(s.deepMin!, 80, accuracy: 1e-6)           // 4800s
        XCTAssertEqual(s.lightMin!, 240, accuracy: 1e-6)         // 14400s
        XCTAssertEqual(s.remMin!, 90, accuracy: 1e-6)            // 5400s
        XCTAssertEqual(s.totalSleepMin!, 410, accuracy: 1e-6)    // 80+240+90
        XCTAssertEqual(s.sleepScore, 78)                          // reference, never Charge

        XCTAssertEqual(r.days.count, 1)
        let d = r.days[0]
        XCTAssertEqual(d.day, "2026-06-01")
        XCTAssertEqual(d.restingHr, 47)
        XCTAssertEqual(d.steps, 9100)
        XCTAssertEqual(d.distanceM!, 7300.5, accuracy: 1e-6)
        XCTAssertEqual(d.avgStress, 31)
    }

    // MARK: - Safety / honesty

    func testJunkAndZeroValuesAreRejectedSafely() {
        // Not a wearable export at all → no brand.
        XCTAssertNil(WearableExportImporter.detectBrand(["random.json": bytes("{\"foo\":1}")]))

        // Zero / missing HR and a malformed sleep period must not produce fabricated rows or crash.
        let json = """
        { "sleep": [
            { "day": "2026-06-03", "bedtime_start": "bad", "bedtime_end": "also-bad",
              "total_sleep_duration": 0, "average_heart_rate": 0 } ],
          "daily_readiness": [
            { "day": "2026-06-03", "score": 0, "contributors": { "resting_heart_rate": 0 } } ] }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura.json": bytes(json)])
        XCTAssertEqual(r.sleeps.count, 0)                        // unparseable times → dropped
        // The readiness day still exists but carries no fabricated values (0 RHR/score → nil).
        if let d = r.days.first(where: { $0.day == "2026-06-03" }) {
            XCTAssertNil(d.restingHr)
            XCTAssertNil(d.readinessScore)
        }
    }

    // MARK: - What an import leaves out

    func testFitbitCountsWhatItCannotKeepAndKeepsASleepOverTheHourThatComesTwice() {
        let r = WearableExportImporter.parse(brand: .fitbit, files: [
            "sleep-2024-11-03.json": bytes("""
                [{"dateOfSleep": "2024-11-03", "startTime": "2024-11-03T14:00:00.000", "endTime": "2024-11-03T14:30:00.000", "timeInBed": 30,
                  "minutesAsleep": 25},
                 {"dateOfSleep": "2024-11-03", "startTime": "2024-11-03T01:50:00.000", "endTime": "2024-11-03T01:10:00.000", "timeInBed": 20,
                  "minutesAsleep": 18, "isMainSleep": true},
                 {"dateOfSleep": "2024-11-04", "startTime": "not a time"}]
                """),
            "steps-2024-11-03.json": bytes(#"[{"dateTime": "11/03/24 08:0"#),
            "sleep_score.csv": bytes("overall_score\n80\n"),
        ])
        XCTAssertEqual(r.sleeps.count, 2)
        XCTAssertTrue(r.sleeps.contains { $0.end.timeIntervalSince($0.start) == 1_200 })
        XCTAssertEqual(r.days.map(\.totalSleepMin), [18], "the night of the day, and not the nap that comes first in the file")
        XCTAssertEqual(r.summary.leftOut, "1 file and 1 record could not be read, so they are not in it")
    }

    func testGarminReadsEveryListOfAFileAndATimeWithAFraction() {
        func night(_ day: Int) -> String {
            """
            {"calendarDate": "2023-01-0\(day)", "sleepStartTimestampGMT": "2023-01-0\(day - 1)T22:10:00.0",
             "sleepEndTimestampGMT": "2023-01-0\(day)T06:10:00.0", "deepSleepSeconds": 3600}
            """
        }
        let r = WearableExportImporter.parse(brand: .garmin, files: ["2023_sleepdata.json": bytes("""
            {"first": [\(night(5))], "second": [\(night(6)), {"calendarDate": "2023-01-07"},
             {"calendarDate": "2023-01-08", "deepSleepSeconds": 3600}, null], "devices": [1, 2],
             "summaries": [{"calendarDate": "2023-01-06", "totalSteps": 9000}]}
            """)])
        XCTAssertEqual(r.days.map(\.day), ["2023-01-05", "2023-01-06"])
        XCTAssertEqual(r.days.last?.steps, 9_000, "a list of days beside the nights is read too")
        XCTAssertEqual(r.summary.leftOutRecords, 2, "a day without a sleep is nothing that was lost, and a null takes no night with it")
    }

    func testOuraCountsANightWithoutItsEndAndKeepsOneWithoutItsDay() {
        let r = WearableExportImporter.parse(brand: .oura, files: [
            "oura.json": bytes("""
                {"sleep": [{"day": "2026-06-01", "bedtime_start": "2026-05-31T23:00:00+00:00", "total_sleep_duration": 25200},
                           {"day": "2026-06-01", "type": "deleted"}],
                 "daily_activity": {"data": [{"steps": 9000}, null, {"day": "2026-06-01", "steps": 8000}]}}
                """),
            "sleep.csv": bytes("""
                day;bedtime_start;bedtime_end;total_sleep_duration
                ;2026-06-01T23:00:00+00:00;2026-06-02T07:00:00+00:00;25200
                """),
        ])
        XCTAssertEqual(r.days.map(\.day), ["2026-06-01", "2026-06-02"])
        XCTAssertEqual(r.sleeps.count, 1)
        XCTAssertEqual(r.summary.leftOut, "3 records could not be read, so they are not in it")
    }

    func testAnEmptyOrDamagedFileOfAnExportIsCounted() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("noop-import-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let night = bytes(#"[{"dateOfSleep": "2024-11-05", "startTime": "2024-11-04T23:00:00.000", "endTime": "2024-11-05T06:00:00.000"}]"#)
        try night.write(to: folder.appendingPathComponent("sleep-2024-11-05.json"))
        try Data().write(to: folder.appendingPathComponent("sleep-2024-11-06.json"))
        try Data().write(to: folder.appendingPathComponent("friends.json"))
        let count = ImportCount()
        XCTAssertEqual(try WearableExportImporter().collectFiles(from: folder, count).count, 1)
        XCTAssertEqual(count.files, 1, "a file of another kind is nothing that was lost")

        // One byte of a stored file is changed, so its checksum is another one.
        let zip = folder.appendingPathComponent("export.zip")
        try {
            let archive = try Archive(url: zip, accessMode: .create)
            for name in ["sleep-2024-11-05.json", "sleep-2024-11-07.json"] {
                try archive.addEntry(with: name, type: .file, uncompressedSize: Int64(night.count), compressionMethod: .none) { at, size in
                    night.subdata(in: Int(at)..<Int(at) + size)
                }
            }
        }()
        var stored = try Data(contentsOf: zip)
        let last = try XCTUnwrap(stored.range(of: night, options: .backwards))
        stored[last.lowerBound + 20] ^= 1
        try stored.write(to: zip)
        let unpacked = ImportCount()
        XCTAssertEqual(try WearableExportImporter().collectFiles(from: zip, unpacked).keys.sorted(), ["sleep-2024-11-05.json"])
        XCTAssertEqual(unpacked.files, 1)
    }

    func testHugeOutOfRangeNumberDoesNotTrap() {
        // A finite-but-out-of-Int-range number (1e19 > 9e18) must be dropped by the safeInt guard, never
        // trap the Int(Double) conversion. The valid sibling field still imports.
        let json = """
        { "daily_activity": [ { "day": "2026-06-04", "steps": 1e19, "active_calories": 500 } ] }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura.json": bytes(json)])
        let d = r.days.first { $0.day == "2026-06-04" }
        XCTAssertNotNil(d)
        XCTAssertNil(d?.steps)                                   // 1e19 out of Int range → dropped
        XCTAssertEqual(d?.activeKcal, 500)                       // the valid field still imports
    }

    func testEfficiencyNormalizesFractionalPercentAndClampsToOne() {
        let json = """
        {
          "sleep": [
            { "day": "2026-06-10", "bedtime_start": "2026-06-09T23:00:00+00:00",
              "bedtime_end": "2026-06-10T07:00:00+00:00", "total_sleep_duration": 25200, "efficiency": 0.88 },
            { "day": "2026-06-11", "bedtime_start": "2026-06-10T23:00:00+00:00",
              "bedtime_end": "2026-06-11T07:00:00+00:00", "total_sleep_duration": 25200, "efficiency": 110 }
          ]
        }
        """
        let r = WearableExportImporter.parse(brand: .oura, files: ["oura.json": bytes(json)])
        XCTAssertEqual(r.sleeps[0].efficiencyPct!, 0.88, accuracy: 1e-6)
        XCTAssertEqual(r.sleeps[1].efficiencyPct!, 1.0, accuracy: 1e-6)
    }
}
