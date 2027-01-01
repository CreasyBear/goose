import WhoopProtocol
import WhoopStore

/// A stretch in which the strap was off the wrist, from what it said itself. The one answer for sleep, the night's vital
/// signs, regularity and energy; `AnalyticsEngine.offWristIntervals` gives it to whoever has the heart rates at hand.
///
/// Two things say it. The strap writes WRIST_OFF and WRIST_ON into its own history, so a pair of them holds for all the
/// time between. The standard heart-rate service says with each reading whether it feels skin, but only while the phone
/// listens. When that stops, nobody knows when the strap went on again, so heart rates that come later may end the stretch.
package struct OffWristSpan: Equatable, Sendable {
    package var start: Int
    package var end: Int
    /// From here on five minutes of heart rate prove that the strap was worn again (`WristWearRecovery`). Nil when the
    /// strap wrote down both ends itself.
    package let endsWithHeartAfter: Int?

    /// Every stretch that `events` tell of, up to `windowEnd`. The events need no order.
    package static func all(_ events: [WhoopEvent], windowEnd: Int) -> [OffWristSpan] {
        let sorted = events.filter { $0.ts <= windowEnd }.sorted { $0.ts < $1.ts }
        return byWristEvents(sorted, windowEnd: windowEnd) + byContact(sorted, windowEnd: windowEnd)
    }

    /// Each WRIST_OFF opens a stretch that the next WRIST_ON closes. A second OFF inside it says again that the strap is
    /// off, so what came before that proves nothing.
    private static func byWristEvents(_ sorted: [WhoopEvent], windowEnd: Int) -> [OffWristSpan] {
        var spans: [OffWristSpan] = [], start: Int?, lastOff = 0
        for event in sorted {
            if event.kind.hasPrefix("WRIST_OFF") {
                if start == nil { start = event.ts }
                lastOff = event.ts
            } else if event.kind.hasPrefix("WRIST_ON") {
                if let start, event.ts > start { spans.append(.init(start: start, end: event.ts, endsWithHeartAfter: nil)) }
                start = nil
            }
        }
        if let start, windowEnd > start {
            spans.append(.init(start: start, end: windowEnd, endsWithHeartAfter: lastOff))
        }
        return spans
    }

    /// From the word that there is no skin to the next word of any kind, or to WRIST_ON.
    private static func byContact(_ sorted: [WhoopEvent], windowEnd: Int) -> [OffWristSpan] {
        var spans: [OffWristSpan] = [], start: Int?
        func close(at end: Int) {
            if let start, end > start { spans.append(.init(start: start, end: end, endsWithHeartAfter: start)) }
            start = nil
        }
        for event in sorted {
            if let said = StandardHRMapping.contact(of: event) {
                close(at: event.ts)
                if !SkinContact(said).hasHeart { start = event.ts }
            } else if event.kind.hasPrefix("WRIST_ON") {
                close(at: event.ts)
            }
        }
        close(at: windowEnd)
        return spans
    }

    /// The same stretches as `[start, end)`, by time, those that overlap made one.
    package static func merged(_ spans: [OffWristSpan]) -> [(start: Int, end: Int)] {
        var out: [(start: Int, end: Int)] = []
        for span in spans.sorted(by: { ($0.start, $0.end) < ($1.start, $1.end) }) where span.end > span.start {
            if let last = out.last, span.start < last.end {
                out[out.count - 1].end = max(last.end, span.end)
            } else {
                out.append((start: span.start, end: span.end))
            }
        }
        return out
    }
}
