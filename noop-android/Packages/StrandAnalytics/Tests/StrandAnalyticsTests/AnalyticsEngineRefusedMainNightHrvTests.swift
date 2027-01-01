import XCTest
@testable import StrandAnalytics
import WhoopProtocol

/// A night's figures are made from the night, all its parts together, and never from a nap.
///
/// Field case: a ring night read 1.31 coverage, the #1118 over-count gate made its HRV nil, and the day's HRV became the
/// mean of two 26-minute naps, which the baseline then folded as a full night. The same holds for a night without beats,
/// and a clean night is not shifted by the nap after it.
final class AnalyticsEngineRefusedMainNightHrvTests: XCTestCase {
    private let profile = UserProfile(weightKg: 75, heightCm: 178, age: 30, sex: "male")
    private let day = "2026-07-27"

    private var dayStart: Int { AnalyticsEngine.dayStartUtcSeconds(day) }
    private var nightStart: Int { dayStart - 4 * 3600 }            // 20:00 the evening before
    private var nightEnd: Int { nightStart + 600 * 60 }             // 06:00 on `day`
    private var napStart: Int { dayStart + 13 * 3600 }              // 13:00 on `day`
    private var napEnd: Int { napStart + 40 * 60 }                  // 13:40

    private func hr(_ start: Int, _ end: Int) -> [HRSample] {
        stride(from: start, to: end, by: 30).map { HRSample(ts: $0, bpm: 52 + ($0 / 300) % 4) }
    }

    /// One beat per second, alternating around 1000 ms by `swing`: coverage ~1.0, RMSSD = 2 * swing.
    /// The night uses 20 (RMSSD 40) and the nap 30 (RMSSD 60), so a nap in the night's figure shows.
    private func cleanRR(_ start: Int, _ end: Int, swing: Int) -> [RRInterval] {
        (start..<end).map { RRInterval(ts: $0, rrMs: ($0 - start) % 2 == 0 ? 1_000 - swing : 1_000 + swing) }
    }

    /// Two beats in every second (880 + 960 ms): ~1.84x the wall clock, refused by the gate, while its
    /// windows DO yield an RMSSD — the shape of a ring night scored from two beat channels at once. The
    /// beats carry a transport: in this fork a wholly provenance-less night is kept as unverified rather
    /// than refused (`SleepStager.sessionHrvOverCounted`), so a refused night needs tagged data.
    private func overCountedRR(_ start: Int, _ end: Int) -> [RRInterval] {
        (start..<end).flatMap { [RRInterval(ts: $0, rrMs: 880, transport: .whoopHistorical),
                                 RRInterval(ts: $0, rrMs: 960, transport: .whoopHistorical)] }
    }

    private func sessions() -> [SleepSession] {
        [SleepSession(start: nightStart, end: nightEnd, efficiency: 0.9,
                      stages: [StageSegment(start: nightStart, end: nightEnd, stage: "light")],
                      restingHR: nil, avgHRV: nil),
         SleepSession(start: napStart, end: napEnd, efficiency: 0.9,
                      stages: [StageSegment(start: napStart, end: napEnd, stage: "light")],
                      restingHR: nil, avgHRV: nil)]
    }

    private func analyze(nightRR: [RRInterval]) -> AnalyticsEngine.DayResult {
        AnalyticsEngine.analyzeDay(day: day, hr: hr(nightStart, nightEnd) + hr(napStart, napEnd),
                                   rr: nightRR + cleanRR(napStart, napEnd, swing: 30), profile: profile,
                                   providedSleep: sessions())
    }

    func testARefusedMainNightIsNotReplacedByTheNap() {
        let night = overCountedRR(nightStart, nightEnd)
        XCTAssertTrue(SleepStager.sessionHrvOverCounted(start: nightStart, end: nightEnd, rr: night),
                      "precondition: the gate refuses this night")
        XCTAssertNotNil(SleepStager.sessionAvgHRV(start: napStart, end: napEnd, rr: cleanRR(napStart, napEnd, swing: 30)),
                        "precondition: the nap on its own measures an HRV")
        XCTAssertNil(analyze(nightRR: night).daily.avgHrv,
                     "the day holds rather than reporting the nap as the night")
    }

    /// The day used to take the nap's 60, with no count beside it that belonged to the same sleep.
    func testANightWithoutBeatsHasNoHrvWhateverTheNapHas() {
        let res = analyze(nightRR: [])
        XCTAssertNil(res.daily.avgHrv)
        XCTAssertNil(res.daily.avgSdnn)
        XCTAssertNil(res.nightReadings.hrvWindows)
        XCTAssertEqual(MeasuredEnough.whyNoHRV(windows: res.nightReadings.hrvWindows), .noReadings)
    }

    /// The day used to read 41.25, weighed with the nap, where the page of the night read 40.
    func testANapDoesNotMoveTheHrvOfTheNight() {
        let res = analyze(nightRR: cleanRR(nightStart, nightEnd, swing: 20))
        XCTAssertEqual(res.daily.avgHrv ?? -1, 40, accuracy: 1e-9)
    }

    /// A night needs five five-minute windows. Under that it has no HRV, says how many there were, and the nap does not stand
    /// in for it. A night in two parts is one night.
    func testANightWithTooFewWindowsHasNoHrv() {
        let four = analyze(nightRR: cleanRR(nightStart, nightStart + 4 * 300, swing: 20))
        XCTAssertNil(four.daily.avgHrv)
        XCTAssertEqual(four.nightReadings.hrvWindows, 4)
        XCTAssertEqual(MeasuredEnough.whyNoHRV(windows: four.nightReadings.hrvWindows), .tooFewCleanBeats)
        XCTAssertNotNil(four.daily.restingHr, "it keeps what does not need the beats")
        XCTAssertNotNil(four.daily.totalSleepMin)

        let five = analyze(nightRR: cleanRR(nightStart, nightStart + 5 * 300, swing: 20))
        XCTAssertNotNil(five.daily.avgHrv)
        XCTAssertEqual(five.nightReadings.hrvWindows, 5)

        let middle = nightStart + 300 * 60
        let parts = [SleepSession(start: nightStart, end: middle, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil),
                     SleepSession(start: middle + 600, end: nightEnd, efficiency: 0.9, stages: [], restingHR: nil, avgHRV: nil)]
        let beats = cleanRR(nightStart, nightStart + 3 * 300, swing: 20) + cleanRR(middle + 600, middle + 600 + 3 * 300, swing: 20)
        let split = AnalyticsEngine.analyzeDay(day: day, hr: hr(nightStart, nightEnd), rr: beats, profile: profile, providedSleep: parts)
        XCTAssertEqual(split.nightReadings.hrvWindows, 6)
        XCTAssertEqual(split.daily.avgHrv ?? -1, 40, accuracy: 0.5)

        // The same for heart rate: three windows in each part are six of one night.
        let heart = AnalyticsEngine.analyzeDay(day: day, hr: hr(nightStart, nightStart + 900) + hr(middle + 600, middle + 1_500), rr: [],
                                               profile: profile, providedSleep: parts)
        XCTAssertEqual(heart.nightReadings.heartRateWindows, 6)
        XCTAssertNotNil(heart.daily.restingHr)
    }

    /// No count is not zero: a figure that the night came with is not judged.
    func testAFigureTheNightCameWithIsNotJudged() {
        let given = [SleepSession(start: nightStart, end: nightEnd, efficiency: 0.9,
                                  stages: [StageSegment(start: nightStart, end: nightEnd, stage: "light")], restingHR: 51, avgHRV: 63)]
        let res = AnalyticsEngine.analyzeDay(day: day, hr: [], rr: [], profile: profile, providedSleep: given)
        XCTAssertEqual(res.daily.avgHrv, 63)
        XCTAssertEqual(res.daily.restingHr, 51)
        XCTAssertEqual(res.nightReadings, .notCounted)
    }

    /// The helper is the gate: whatever it says, `sessionAvgHRV` does, on the same beats.
    func testTheHelperAgreesWithTheValueGate() {
        for rr in [overCountedRR(nightStart, nightEnd), cleanRR(nightStart, nightEnd, swing: 20)] {
            XCTAssertEqual(SleepStager.sessionHrvOverCounted(start: nightStart, end: nightEnd, rr: rr),
                           SleepStager.sessionAvgHRV(start: nightStart, end: nightEnd, rr: rr) == nil)
        }
    }
}
