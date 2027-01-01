#if NOOP_BENCH
import Foundation
import NoopCore

/// `NoopCoreCheck bench [iterations]`: the R6-02a `goose.benchSnapshot` latency bench on the host, through the same
/// `Bridge.call` the JNI export uses (semaphore + `Task.detached`), for all five screens × both encodings: one discarded
/// first call, then `iterations` (default 50, at least 50) warm and as many cold ("data bump") calls. Prints p50/p95/p99 of
/// the round trip and of Swift compute+encode, the warm median of each compute phase, and the payload bytes. Run it on a
/// release build (`swift run -c release`), as Android ships. Fails only when Today fits `today_snapshot_max_bytes` in
/// neither encoding (base64 `Float32` is the one §2.4 remedy); the 2.0 ms p95 gate is judged on the Android reference
/// emulator, not on this host.
func runGooseSnapshotBench(_ arguments: [String]) async -> Int32 {
    let iterations = max(50, arguments.first.flatMap(Int.init) ?? 50)
    let budgetsPath = FileManager.default.fileExists(atPath: "tools/perf/budgets.json") ? "tools/perf/budgets.json"
        : URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../../../../tools/perf/budgets.json").path
    let budgets = (try? JSONSerialization.jsonObject(with: Data(contentsOf: URL(fileURLWithPath: budgetsPath)))) as? [String: Any] ?? [:]
    let gateMs = (budgets["goose_snapshot_p95_ms"] as? NSNumber)?.doubleValue ?? 2.0
    let maxTodayBytes = (budgets["today_snapshot_max_bytes"] as? NSNumber)?.intValue ?? 98_304
    func pct(_ sorted: [Double], _ p: Double) -> Double { sorted[max(0, Int((p * Double(sorted.count)).rounded(.up)) - 1)] }
    func ms(_ ns: UInt64) -> Double { Double(ns) / 1e6 }
    func line(_ xs: [Double]) -> String {
        let s = xs.sorted()
        return String(format: "p50=%.3f p95=%.3f p99=%.3f", pct(s, 0.50), pct(s, 0.95), pct(s, 0.99))
    }
    print("goose.benchSnapshot host bench: \(iterations) warm + \(iterations) cold per screen×encoding, gate p95<=\(gateMs) ms")
    var todayFits = false
    for screen in ["today", "substances", "doseDetail", "foodDay", "trends"] {
        for encoding in ["json", "base64_f32"] {
            var first = 0.0, bytes = 0
            var phases: [String: [Double]] = [:], phaseOrder: [String] = []
            var total: [String: [Double]] = ["warm": [], "cold": []], swift: [String: [Double]] = ["warm": [], "cold": []]
            for k in 0...(2 * iterations) {
                let mode = k == 0 || k % 2 == 1 ? "warm" : "cold"
                let args = #"{"screen":"\#(screen)","encoding":"\#(encoding)","cold":\#(mode == "cold"),"bump":\#(k)}"#
                let start = DispatchTime.now().uptimeNanoseconds
                let answer = Bridge.call("goose.benchSnapshot", args)
                let elapsed = ms(DispatchTime.now().uptimeNanoseconds - start)
                guard let o = (try? JSONSerialization.jsonObject(with: Data(answer.utf8))) as? [String: Any],
                      let compute = (o["computeNs"] as? NSNumber)?.uint64Value, let encode = (o["encodeNs"] as? NSNumber)?.uint64Value,
                      let b = (o["bytes"] as? NSNumber)?.intValue else {
                    print("FAIL: \(screen)/\(encoding): \(answer.prefix(200))")
                    return 1
                }
                if k == 0 { first = elapsed; bytes = b; continue }
                total[mode]!.append(elapsed)
                swift[mode]!.append(ms(compute + encode))
                if mode == "warm", let p = o["phasesNs"] as? [String: NSNumber] {
                    for (name, ns) in p {
                        if phases[name] == nil { phaseOrder.append(name) }
                        phases[name, default: []].append(ms(ns.uint64Value))
                    }
                }
            }
            let warmP95 = pct(total["warm"]!.sorted(), 0.95), coldP95 = pct(total["cold"]!.sorted(), 0.95)
            print("\(screen) \(encoding) bytes=\(bytes) first=\(String(format: "%.3f", first)) ms")
            print("  warm round-trip \(line(total["warm"]!)) | swift compute+encode \(line(swift["warm"]!))")
            print("  cold round-trip \(line(total["cold"]!)) | swift compute+encode \(line(swift["cold"]!))")
            print("  warm phase p50: " + phaseOrder.sorted().map { "\($0)=" + String(format: "%.3f", pct(phases[$0]!.sorted(), 0.5)) }
                .joined(separator: " "))
            print("  host-gate \(max(warmP95, coldP95) <= gateMs ? "within" : "OVER") \(gateMs) ms (warm p95=\(String(format: "%.3f", warmP95)), cold p95=\(String(format: "%.3f", coldP95)))")
            if screen == "today" {
                print("  today_snapshot_max_bytes \(maxTodayBytes): \(encoding) \(bytes) B \(bytes <= maxTodayBytes ? "within" : "OVER")")
                todayFits = todayFits || bytes <= maxTodayBytes
            }
        }
    }
    if !todayFits { print("FAIL: Today exceeds today_snapshot_max_bytes \(maxTodayBytes) B in both encodings") }
    return todayFits ? 0 : 1
}
#endif
