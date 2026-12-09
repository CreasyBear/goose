import Foundation

/// Reshape a sleep session's stored stage breakdown to a hand-corrected `[newStart, newEnd]` window, so a
/// bed-time (onset) and/or wake-time edit updates the hypnogram and the total-asleep / stage footer, not
/// just the displayed "Woke" / "Bed" label. Pure + deterministic (no store, no raw signals, no I/O), so
/// it's unit-tested directly and works for a Bluetooth-only night, an imported night, online or off: it
/// reclips whatever `stagesJSON` the session already carries.
///
/// START-AWARE on BOTH ends (#0): a pure onset edit (newStart moves, newEnd unchanged) must drop the
/// stages BEFORE the corrected bed time, not leave them in place. Otherwise an imported / pre-sync night
/// keeps sleep that happened before the user got into bed while the displayed window shrank.
///
/// Two formats, mirroring the app's two writers (see SleepView.decodeSegments / decodeStages):
///   • segment array `[{"start":epoch,"end":epoch,"stage":"wake"|"light"|"deep"|"rem"}]` — computed
///     nights. Clip to `[newStart, newEnd]`: drop segments wholly outside it, clip a straddling
///     segment's start up to `newStart` and end down to `newEnd`, and if the window grew at the tail
///     append a trailing `wake` segment (extra time in bed reads as awake).
///   • minute dict `{"awake","light","deep","rem"}` — imported nights. No timeline, so shift by the
///     duration delta `(newEnd - newStart) - (oldEnd - sessionStart)`: trim from the tail-most stages
///     (awake → light → rem → deep) when shortened, add to awake when lengthened.
///
/// Returns the re-encoded JSON in the SAME shape it received, or nil when there's nothing usable to
/// reclip (the caller then keeps the existing JSON).
public enum SleepWindowReclip {

    public static func reclip(stagesJSON: String?, sessionStart: Int, oldEnd: Int,
                              newStart: Int, newEnd: Int) -> String? {
        reclip(stagesJSON: stagesJSON, sessionStart: sessionStart, oldEnd: oldEnd,
               newStart: newStart, newEnd: newEnd, uncoveredStage: "wake", fillLeadingUncovered: false)
    }

    /// W5.3 S08 reclip: preserves existing segments clipped to `[newStart, newEnd]` and marks newly
    /// uncovered extended leading/trailing edges `"unscored"` rather than fabricating `"wake"`.
    public static func reclipPreservingUnscored(stagesJSON: String?, sessionStart: Int, oldEnd: Int,
                                                newStart: Int, newEnd: Int) -> String? {
        guard newEnd > newStart else { return nil }
        if let totals = totalsReclip(stagesJSON, deltaSeconds: (newEnd - newStart) - (oldEnd - sessionStart)) {
            return totals
        }
        return reclip(stagesJSON: stagesJSON, sessionStart: sessionStart, oldEnd: oldEnd,
                      newStart: newStart, newEnd: newEnd, uncoveredStage: "unscored", fillLeadingUncovered: true)
            ?? reclipSegments([], newStart: newStart, newEnd: newEnd, uncoveredStage: "unscored")
    }

    /// Totals-only nights (WHOOP CSV / Health Connect imports and the demo: `[{"stage","min"}]` or a minute dict)
    /// carry no timeline, so a window edit cannot place stages. Keep every staged minute; added time is "unscored",
    /// removed time comes off unscored first (undoing an extension restores the night), then awake, light, rem, deep.
    /// Without this the segment clip found no timed segment and the whole night became one unscored block: no sleep
    /// left, the night and its score vanished. Written as the minute dict, the totals shape the day rollup reads.
    /// nil for any other shape (timed segments, an already-abstained dict). Twin of Kotlin `totalsReclip`.
    static func totalsReclip(_ stagesJSON: String?, deltaSeconds: Int) -> String? {
        guard let stagesJSON, let data = stagesJSON.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) else { return nil }
        let order = ["awake", "unscored", "light", "rem", "deep", "asleep"]
        var totals = Dictionary(uniqueKeysWithValues: order.map { ($0, 0.0) })
        func add(_ stage: String, _ min: Double) {
            let key: String
            switch stage {
            case "wake": key = "awake"
            case "unknown", "none": key = "unscored"
            default: key = stage
            }
            if totals[key] != nil, min.isFinite, min > 0 { totals[key]! += min }
        }
        func number(_ value: Any?) -> Double? {
            guard let n = value as? NSNumber, String(cString: n.objCType) != "c" else { return nil }
            return n.doubleValue
        }
        if let arr = obj as? [Any] {
            guard !arr.isEmpty else { return nil }
            for item in arr {
                guard let seg = item as? [String: Any], seg["start"] == nil, let min = number(seg["min"]) else { return nil }
                add(seg["stage"] as? String ?? "", min)
            }
        } else if let dict = obj as? [String: Any] {
            guard dict["priorSummary"] == nil else { return nil }
            for (key, value) in dict { if let min = number(value) { add(key, min) } }
        } else {
            return nil
        }
        var change = Double(deltaSeconds) / 60
        if change >= 0 {
            totals["unscored"]! += change
        } else {
            for key in ["unscored", "awake", "light", "rem", "deep", "asleep"] {
                let cut = min(totals[key]!, -change)
                totals[key]! -= cut
                change += cut
            }
        }
        var out: [String: Any] = [:]
        for key in order where totals[key]! > 0 { out[key] = (totals[key]! * 10).rounded() / 10 }
        guard !out.isEmpty else { return nil }
        return (try? JSONSerialization.data(withJSONObject: out, options: [.sortedKeys]))
            .flatMap { String(data: $0, encoding: .utf8) }
    }

    public static func reclip(stagesJSON: String?, sessionStart: Int, oldEnd: Int,
                              newStart: Int, newEnd: Int,
                              uncoveredStage: String,
                              fillLeadingUncovered: Bool = false) -> String? {
        guard let stagesJSON, let data = stagesJSON.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) else { return nil }
        if let arr = obj as? [[String: Any]] {
            return reclipSegments(arr, newStart: newStart, newEnd: newEnd,
                                  uncoveredStage: uncoveredStage, fillLeadingUncovered: fillLeadingUncovered)
        }
        if let dict = obj as? [String: Any] {
            if uncoveredStage == "unscored" {
                if newStart == sessionStart && newEnd == oldEnd { return stagesJSON }
                let summary: [String: Any] = [
                    "unscored": Double(max(0, newEnd - newStart)) / 60,
                    "priorSummary": dict["priorSummary"] ?? dict,
                ]
                return (try? JSONSerialization.data(withJSONObject: summary, options: [.sortedKeys]))
                    .flatMap { String(data: $0, encoding: .utf8) }
            }
            return reclipMinutes(dict, deltaSeconds: (newEnd - newStart) - (oldEnd - sessionStart))
        }
        return nil
    }

    private static func reclipSegments(_ arr: [[String: Any]], newStart: Int, newEnd: Int,
                                       uncoveredStage: String = "wake",
                                       fillLeadingUncovered: Bool = false) -> String? {
        var out: [[String: Any]] = []
        var maxEnd = newStart
        for seg in arr {
            guard let start = (seg["start"] as? NSNumber)?.intValue,
                  let end = (seg["end"] as? NSNumber)?.intValue,
                  let stage = seg["stage"] as? String,
                  start >= 0, end > start, !stage.isEmpty else { continue }
            if start >= newEnd { continue }                 // wholly after the new wake → drop
            if end <= newStart { continue }                 // wholly before the new bed time → drop
            let clippedStart = max(start, newStart)         // clip the segment spanning the new bed time
            let clippedEnd = min(end, newEnd)               // clip the segment spanning the new wake
            out.append(["start": clippedStart, "end": clippedEnd, "stage": stage])
            maxEnd = max(maxEnd, clippedEnd)
        }
        if fillLeadingUncovered {
            var filled: [[String: Any]] = []
            var cursor = newStart
            for var row in out.sorted(by: { ($0["start"] as! Int) < ($1["start"] as! Int) }) {
                let start = max(cursor, row["start"] as! Int)
                let end = row["end"] as! Int
                guard end > start else { continue }
                if start > cursor { filled.append(["start": cursor, "end": start, "stage": uncoveredStage]) }
                row["start"] = start
                filled.append(row)
                cursor = end
            }
            out = filled
        }
        if newEnd > maxEnd, maxEnd >= newStart {
            out.append(["start": maxEnd, "end": newEnd, "stage": uncoveredStage])
        }
        if out.isEmpty, newEnd > newStart {
            out.append(["start": newStart, "end": newEnd, "stage": uncoveredStage])
        }
        guard !out.isEmpty, let d = try? JSONSerialization.data(withJSONObject: out) else { return nil }
        return String(data: d, encoding: .utf8)
    }

    private static func reclipMinutes(_ dict: [String: Any], deltaSeconds: Int) -> String? {
        func val(_ k: String) -> Double { (dict[k] as? NSNumber)?.doubleValue ?? 0 }
        var awake = val("awake"), light = val("light"), deep = val("deep"), rem = val("rem")
        let deltaMin = Double(deltaSeconds) / 60.0
        if deltaMin >= 0 {
            awake += deltaMin                               // extra time in bed reads as awake
        } else {
            var trim = -deltaMin                            // remove from the tail-most stages first
            func cut(_ v: Double) -> Double { let c = min(v, max(trim, 0)); trim -= c; return v - c }
            awake = cut(awake); light = cut(light); rem = cut(rem); deep = cut(deep)
        }
        let out: [String: Double] = ["awake": awake, "light": light, "deep": deep, "rem": rem]
        guard out.values.reduce(0, +) > 0,
              let d = try? JSONSerialization.data(withJSONObject: out) else { return nil }
        return String(data: d, encoding: .utf8)
    }
}
