import XCTest
@testable import GooseBiohack

/// The Swift half of the readout contract; `TwinStateReadoutTest.kt` asserts the same strings and the same sweep digest.
final class TwinStateReadoutTests: XCTestCase {
    private typealias Readout = TwinStateReadout
    private typealias Signals = TwinStateReadout.Signals

    private let full = Signals(heartRateBpm: 58, restingHrBpm: 52, sleepMinutes: 462, workoutZone: 5, caffeineActiveMg: 141.6,
                               caffeineAtBedtimeMg: 38.2, lastMealKcal: 640, sailingTacks: 14)

    func testEveryStateHasItsExactLineAndSpokenForm() {
        var sleeping = full
        sleeping.inSleepWindow = true
        var resting = full
        resting.restModeActive = true
        func live(_ state: TwinStateId, _ signals: Signals, _ text: String, _ spoken: String) -> (TwinStateId?, Readout, String, String) {
            (state, Readout.live(state, signals), text, spoken)
        }
        let cases: [(TwinStateId?, Readout, String, String)] = [
            live(.offWrist, full, "Strap off wrist · No live reading", "The strap is off the wrist. No live reading."),
            live(.z4Z5Sprint, full, "Hard effort · HR 58 · Zone 5", "Hard effort. Heart rate 58 beats per minute. Zone 5."),
            live(.breathworkFloat, full, "Breathwork · HR 58", "Breathwork. Heart rate 58 beats per minute."),
            live(.sailingRegatta, full, "Sailing · HR 58 · 14 tacks", "Sailing. Heart rate 58 beats per minute. 14 tacks."),
            live(.batemanWiredEye, full, "Caffeine near bedtime · 38 mg at bed",
             "Caffeine near bedtime. 38 milligrams of caffeine at bedtime."),
            live(.sleepLoaf, sleeping, "Sleep window · HR 58", "In the sleep window. Heart rate 58 beats per minute."),
            live(.sleepLoaf, resting, "Rest mode · HR 58", "Rest mode. Heart rate 58 beats per minute."),
            live(.sleepLoaf, full, "Low recovery · HR 58", "Low recovery. Heart rate 58 beats per minute."),
            live(.postMealPeckGulp, full, "After a meal · 640 kcal · HR 58",
             "After a meal. 640 kilocalories. Heart rate 58 beats per minute."),
            live(.caffeinePeak, full, "Caffeine peak · 142 mg active · HR 58",
             "Caffeine peak. 142 milligrams of caffeine active. Heart rate 58 beats per minute."),
            live(.idlePerch, full, "Calm baseline · HR 58 · Sleep 7h 42m",
             "Calm baseline. Heart rate 58 beats per minute. Sleep 7 hours 42 minutes."),
            (nil, Readout.day0Empty, "No data yet · Connect a source", "No data yet. Connect a source to begin."),
            (nil, Readout.calibrating(night: 2, of: 4), "Calibrating · Night 2 of 4", "Calibrating. Night 2 of 4."),
            (nil, Readout.stale(nightsSinceUpdate: 16), "Baseline stale · No valid night in 16 nights",
             "The baseline is stale. No valid night in the last 16 nights."),
            (nil, Readout.pastDay(full), "Past day · Resting HR 52 · Sleep 7h 42m",
             "Past day. Resting heart rate 52 beats per minute. Sleep 7 hours 42 minutes."),
        ]
        for (_, readout, text, spoken) in cases {
            XCTAssertEqual(readout.text, text)
            XCTAssertEqual(readout.accessibilityLabel, spoken)
            XCTAssertTrue(readout.isValid, text)
        }
        XCTAssertEqual(Set(cases.compactMap(\.0)), Set(TwinStateId.allCases), "every SM-25 state has a golden line")
    }

    func testMissingOrImplausibleReadingsAreLeftOut() {
        XCTAssertEqual(Readout.live(.idlePerch).text, "Calm baseline")
        XCTAssertEqual(Readout.live(.idlePerch).accessibilityLabel, "Calm baseline.")
        let wild = Signals(heartRateBpm: 301, restingHrBpm: 19, sleepMinutes: .nan, workoutZone: 6, caffeineActiveMg: .infinity,
                           caffeineAtBedtimeMg: 0, lastMealKcal: 0, sailingTacks: 0)
        for state in TwinStateId.allCases where state != .offWrist {
            XCTAssertFalse(Readout.live(state, wild).text.contains("·"), "\(state)")
        }
        XCTAssertEqual(Readout.pastDay(wild).text, "Past day")
        XCTAssertEqual(Readout.live(.batemanWiredEye, Signals(caffeineActiveMg: 61, caffeineAtBedtimeMg: 0.2)).text,
                       "Caffeine near bedtime · 61 mg active")
        XCTAssertEqual(Readout.live(.sailingRegatta, Signals(sailingTacks: 1)).text, "Sailing · 1 tack")
        XCTAssertEqual(Readout.live(.idlePerch, Signals(sleepMinutes: 61)).accessibilityLabel,
                       "Calm baseline. Sleep 1 hour 1 minute.")
        XCTAssertEqual(Readout.live(.caffeinePeak, Signals(caffeineActiveMg: 1.2)).accessibilityLabel,
                       "Caffeine peak. 1 milligram of caffeine active.")
    }

    func testCountsAreClampedToWhatCanBeTrue() {
        XCTAssertEqual(Readout.calibrating(night: 9, of: 4).text, "Calibrating · Night 4 of 4")
        XCTAssertEqual(Readout.calibrating(night: -3, of: 0).text, "Calibrating · Night 0 of 1")
        XCTAssertEqual(Readout.stale(nightsSinceUpdate: 40_000).text, "Baseline stale · No valid night in 999 nights")
        XCTAssertEqual(Readout.stale(nightsSinceUpdate: -1).text, "Baseline stale · No valid night in 0 nights")
    }

    func testAPastDayNeverQuotesALiveReading() {
        let readout = Readout.pastDay(full)
        XCTAssertFalse(readout.text.contains("HR 58"))
        XCTAssertFalse(readout.accessibilityLabel.contains("Heart rate 58"))
    }

    func testSignalsAreReadFromTheMachineSnapshot() throws {
        let snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 0, civilDateIso: "2026-12-15", localMinuteOfDay: 600,
                                               inSleepWindow: true, restingHrBpm: 52, sleepMinutes: 462, liveBpm: 58,
                                               activeWorkoutZone: 2, caffeineActiveNowMg: 141.6, caffeineAtBedtimeMg: 38.2,
                                               lastMealKcal: 640, restModeActive: true, sailingTackCountToday: 14)
        var expected = full
        expected.workoutZone = 2
        expected.inSleepWindow = true
        expected.restModeActive = true
        XCTAssertEqual(Signals(snap), expected)
    }

    /// 4,000 pseudo-random states and signals, boundary values included: every line fits, both strings pass the
    /// validator, and the digest of all of them equals the constant `TwinStateReadoutTest.kt` asserts on Android.
    func testSweepFitsValidatesAndMatchesTheAndroidDigest() {
        var rng = ReadoutLcg(seed: 0x5EED_2026)
        var digest = Fnv1a64()
        var longest = 0
        var seenLive: Set<TwinStateId> = []
        for _ in 0..<4_000 {
            let signals = Signals(
                heartRateBpm: rng.pick([nil, 19, 20, 58, 171, 300, 301]), restingHrBpm: rng.pick([nil, 19, 52, 300]),
                sleepMinutes: rng.pick([nil, 0.4, 0.5, 61, 462, 2880, 2881]), workoutZone: rng.pick([nil, 0, 1, 4, 5, 6]),
                caffeineActiveMg: rng.pick([nil, 0.4, 1, 141.6, 9999, 10_000]), caffeineAtBedtimeMg: rng.pick([nil, 0, 38.2, 9999]),
                lastMealKcal: rng.pick([nil, 0, 1, 640, 99_999, 100_000]), sailingTacks: rng.pick([nil, 0, 1, 14, 9999, 10_000]),
                inSleepWindow: rng.next(2) == 1, restModeActive: rng.next(2) == 1)
            let make: () -> Readout
            switch rng.next(13) {
            case 9: make = { Readout.day0Empty }
            case 10:
                let night = rng.next(8) - 1, of = [4, 0, 14, 1200][rng.next(4)]
                make = { Readout.calibrating(night: night, of: of) }
            case 11:
                let nights = rng.next(1200) - 5
                make = { Readout.stale(nightsSinceUpdate: nights) }
            case 12: make = { Readout.pastDay(signals) }
            case let index:
                let state = TwinStateId.allCases[index]
                seenLive.insert(state)
                make = { Readout.live(state, signals) }
            }
            let readout = make()
            XCTAssertLessThanOrEqual(readout.text.count, Readout.maxLength, readout.text)
            XCTAssertEqual(Readout.violations(in: readout.text), [], readout.text)
            XCTAssertEqual(Readout.violations(in: readout.accessibilityLabel, maxLength: nil), [], readout.accessibilityLabel)
            XCTAssertFalse(readout.accessibilityLabel.contains("·"), readout.accessibilityLabel)
            XCTAssertEqual(readout, make(), "deterministic")
            longest = max(longest, readout.text.count)
            digest.add(readout.text)
            digest.add(readout.accessibilityLabel)
        }
        XCTAssertEqual(seenLive, Set(TwinStateId.allCases))
        XCTAssertEqual(longest, 45, "the longest line the sweep reaches")
        XCTAssertEqual(digest.hex, Self.sweepDigest)
    }

    static let sweepDigest = "5f46861850e68a6f"

    // MARK: Negative controls: the validator and the length guard fail on bad input

    func testValidatorRejectsOversizedSnakeCaseAndBannedInput() {
        let oversized = "Calm baseline · HR 58 · Sleep 7h 42m · Resting HR 52 · Zone 2"
        XCTAssertGreaterThan(oversized.count, Readout.maxLength)
        XCTAssertEqual(Readout.violations(in: oversized), [.tooLong])
        XCTAssertEqual(Readout.violations(in: String(repeating: "a", count: 56)), [])
        XCTAssertEqual(Readout.violations(in: String(repeating: "a", count: 57)), [.tooLong])
        XCTAssertEqual(Readout.violations(in: oversized, maxLength: nil), [], "a spoken label has no length limit")

        XCTAssertEqual(Readout.violations(in: "IDLE_PERCH · HR 58"), [.snakeCase, .enumToken])
        XCTAssertEqual(Readout.violations(in: "bateman_wired_eye"), [.snakeCase, .enumToken])
        XCTAssertEqual(Readout.violations(in: "off_wrist"), [.snakeCase])
        for state in TwinStateId.allCases {
            XCTAssertTrue(Readout.violations(in: state.rawValue).contains(.snakeCase), state.rawValue)
            XCTAssertTrue(Readout.violations(in: "\(state)").contains(.enumToken), "\(state)")
        }
        XCTAssertEqual(Readout.violations(in: "bateman wired eye"), [.enumToken])
        XCTAssertEqual(Readout.violations(in: "Sleep loaf · HR 52"), [.enumToken])

        XCTAssertEqual(Readout.violations(in: "MG strap connected"), [.bannedTerm])
        XCTAssertEqual(Readout.violations(in: "38 mg at bed"), [], "lower-case mg is milligrams")
        XCTAssertEqual(Readout.violations(in: "38 Mg at bed"), [])
        XCTAssertEqual(Readout.violations(in: "Chrono · 07:10"), [.bannedTerm])
        XCTAssertEqual(Readout.violations(in: "Last Caf 14:00"), [.bannedTerm])
        XCTAssertEqual(Readout.violations(in: "Last Caffeine 14:00"), [])
        XCTAssertEqual(Readout.violations(in: "DUE RIGHT NOW"), [.bannedTerm])
        XCTAssertEqual(Readout.violations(in: "Spacetime Seam"), [.bannedTerm])
        XCTAssertEqual(Readout.violations(in: "Micro Oscilloscope"), [.bannedTerm])

        XCTAssertEqual(Readout.violations(in: "Great night! Keep it up"), [.cheerleading])
        XCTAssertEqual(Readout.violations(in: "Nice work · HR 58"), [.cheerleading])
        XCTAssertEqual(Readout.violations(in: "Tip: swipe here"), [.cheerleading])
        XCTAssertEqual(Readout.violations(in: "Calm baseline 🪿"), [.illegalCharacter])
        XCTAssertEqual(Readout.violations(in: "Calm — baseline"), [.illegalCharacter])
        XCTAssertEqual(Readout.violations(in: "   "), [.empty])
        XCTAssertEqual(Readout.violations(in: ""), [.empty])

        XCTAssertFalse(TwinStateReadout(text: "IDLE_PERCH", accessibilityLabel: "Calm baseline.").isValid)
        XCTAssertFalse(TwinStateReadout(text: "Calm baseline", accessibilityLabel: "idle_perch").isValid)
    }

    func testAFactThatDoesNotFitIsDroppedWithItsSpokenForm() {
        let head = Readout.Phrase("Calm baseline")
        let fits = Readout.Phrase(String(repeating: "x", count: 40), "forty")
        XCTAssertEqual(Readout.compose(head, [fits]).text.count, 56)
        let long = Readout.Phrase(String(repeating: "x", count: 41), "forty one")
        let short = Readout.Phrase("HR 58", "Heart rate 58 beats per minute")
        let cut = Readout.compose(head, [long, short])
        XCTAssertEqual(cut.text, "Calm baseline")
        XCTAssertEqual(cut.accessibilityLabel, "Calm baseline.")
        let kept = Readout.compose(head, [short, nil, long])
        XCTAssertEqual(kept.text, "Calm baseline · HR 58")
        XCTAssertEqual(kept.accessibilityLabel, "Calm baseline. Heart rate 58 beats per minute.")
    }
}

/// A 64-bit LCG (Knuth's MMIX constants) the Kotlin test reproduces with wrapping `Long` arithmetic.
struct ReadoutLcg {
    private var state: UInt64
    init(seed: UInt64) { state = seed }

    mutating func next(_ bound: Int) -> Int {
        state = state &* 6_364_136_223_846_793_005 &+ 1_442_695_040_888_963_407
        return Int(state >> 33) % bound
    }

    mutating func pick<T>(_ values: [T]) -> T { values[next(values.count)] }
}

/// FNV-1a over UTF-8, one `0x0A` after each string.
struct Fnv1a64 {
    private var hash: UInt64 = 0xcbf2_9ce4_8422_2325

    mutating func add(_ text: String) {
        for byte in text.utf8 { step(byte) }
        step(0x0A)
    }

    private mutating func step(_ byte: UInt8) { hash = (hash ^ UInt64(byte)) &* 0x0000_0100_0000_01b3 }

    var hex: String { String(hash, radix: 16) }
}
