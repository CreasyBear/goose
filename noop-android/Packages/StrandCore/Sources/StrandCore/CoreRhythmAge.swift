import Foundation
import StrandAnalytics
import WhoopStore

package enum CoreRhythmAge {
    package struct Output: Encodable, Sendable {
        package var state: String
        package var collectedHours: Double?
        package var day: String?
        package var advance: Double?
        package var sdYears: Double?
        package var hourly: [Double?]
        package var typical: [Double]
        package var movementLevel: Int?
        package var contrastLevel: Int?
        package var busiestStart: Int?
        package var daySentence: String?
        package var lever: String?
        package var history: [Point]
    }
    package struct Point: Encodable, Sendable { package var day: String; package var advance: Double }

    package static func snapshot(reader: StoreReader, now: Date = Date()) async -> Output {
        let (snapshot, history) = await RhythmAgeSnapshot.load(repo: CoreAgeLess.Reader(reader: reader, now: now))
        var out = Output(state: "empty", hourly: [], typical: RhythmAge.typicalDay,
                         history: history.map { Point(day: $0.day, advance: $0.advance) })
        switch snapshot {
        case .empty: break
        case .collecting(let hours):
            out.state = "collecting"; out.collectedHours = hours
        case .reading(let r):
            out.state = "reading"; out.day = r.day; out.advance = r.advance; out.sdYears = r.sdYears; out.hourly = r.hourly
            out.movementLevel = index(RhythmAge.movementLevel(mesorMg: r.mesor))
            out.contrastLevel = index(RhythmAge.contrastLevel(amplitudeMg: r.amplitude))
            out.busiestStart = RhythmAge.busiestWindowStart(r.hourly)
            out.daySentence = RhythmAgeText.daySentence(r.hourly)
            out.lever = RhythmAgeText.lever(r)
        }
        return out
    }

    /// Less, like most people, more: the three steps the screen draws.
    private static func index(_ level: RhythmAge.Level) -> Int {
        switch level { case .below: return 0; case .typical: return 1; case .above: return 2 }
    }
}
