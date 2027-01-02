import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Saved WHOOP MG ECG readings on Android (parity plan 2.3), after Apple's `EcgReadingListView` and
/// `EcgReadingDetailView`: the list, one reading's sample strip with the strap's result, and the measurements
/// `EcgAnalysis` takes from the strip on display (nothing is stored). Recording itself needs the strap's Bluetooth
/// path and stays with the device.
public enum CoreEcg {
    /// One sample every 10 ms (`EcgPaper.sampleRate`).
    public static let sampleRate = 100

    public struct Row: Encodable, Sendable {
        public var id: String, startTs: Int, category: String, title: String, tone: String
        public var averageHr: Int?, variability: Int?, seconds: Int
        public var wrist: String, resultCode: Int, quality: Int?, missingSegments: Int, interruptions: Int, status: String
        public var unreadable: [String]
    }
    public struct Detail: Encodable, Sendable {
        public var reading: Row
        /// The strip with lost seconds as gaps (null).
        public var samples: [Int?]
        public var analysis: Analysis?
    }
    public struct Analysis: Encodable, Sendable {
        public var meanHeartRate: Double, minHeartRate: Double, maxHeartRate: Double, irregularBeats: Int
        public var rmssdMs: Double?, sdnnMs: Double?, pnn50: Double?
        public var template: [Double], templateRIndex: Int, beatsAveraged: Int, beatsDetected: Int
        public var pOnsetMs: Double?, qrsOnsetMs: Double?, jPointMs: Double?, tEndMs: Double?
        public var prMs: Double?, qrsMs: Double?, qtMs: Double?, qtcFridericiaMs: Double?
    }

    /// `undoId` is for `undo.run`. There is none when the reading was not there.
    private struct Deleted: Encodable { let readings: [Row], undoId: String? }

    public static func run(_ op: String, args: [String: Any], store: WhoopStore) async -> String {
        let id = args["id"] as? String ?? ""
        switch op {
        case "ecg.save":
            return await CoreClaspCapture.save(args, store: store)
        case "ecg.readings":
            // No strips is an answer. That they could not be read is another.
            guard let readings = try? await store.ecgReadings() else { return #"{"error":"storeFailed"}"# }
            return CoreRead.json(["readings": readings.map(row)])
        case "ecg.reading":
            do {
                guard let reading = try await store.ecgReadings().first(where: { $0.id == id }) else { return "null" }
                return CoreRead.json(detail(reading, packets: try await store.ecgReadingPackets(id: id)))
            } catch {
                // The reading endpoint has a nullable-detail wire contract.
                return "null"
            }
        case "ecg.delete":
            do {
                let tap = try await store.deleteEcgReading(id: id)
                return CoreRead.json(Deleted(readings: try await store.ecgReadings().map(row), undoId: tap?.id))
            } catch {
                return #"{"error":"captureDeleteFailed"}"#
            }
        case "ecg.finishDelete":
            // For a phone with files of its own beside a reading, once it finds its mark that this one is deleted (`WhoopStore.EcgFiles`).
            do { return CoreRead.json(["files": try await store.finishEcgDelete(id: id).rawValue]) }
            catch { return #"{"error":"captureDeleteFailed"}"# }
        default:
            return #"{"error":"unknownOp"}"#
        }
    }

    public static func detail(_ reading: EcgReadingRow, packets: [EcgReadingPacketRow]) -> Detail {
        let samples = flatten(packets)
        return Detail(reading: row(reading), samples: samples.map { $0.map(Int.init) }, analysis: analysis(samples))
    }

    /// `EcgSamples.flatten`: a lost packet becomes one second of gap.
    public static func flatten(_ packets: [EcgReadingPacketRow]) -> [Int16?] {
        var samples: [Int16?] = []
        var previousStart = -sampleRate
        var originTicks: Int?
        for packet in packets {
            var start = max(samples.count, previousStart + sampleRate)
            if !packet.isPlaceholder, let sec = packet.strapSeconds, let sub = packet.strapSubseconds,
               (0...Int(UInt32.max)).contains(sec), (0..<32768).contains(sub) {
                let ticks = sec * 32768 + sub
                if originTicks == nil { originTicks = ticks - start * 32768 / sampleRate }
                let offset = ((ticks - originTicks!) * sampleRate + 16384) / 32768
                // Old imported packets can lack a usable clock. Their packet slots retain nominal cadence.
                if offset >= samples.count && offset <= start + 120 * sampleRate { start = offset }
            }
            samples += Array(repeating: nil, count: start - samples.count)
            if !packet.isPlaceholder { samples += packet.samples.map(Optional.some) }
            previousStart = start
        }
        samples += Array(repeating: nil, count: max(0, previousStart + sampleRate - samples.count))
        return samples
    }

    /// `EcgMeasurementsSection`: the strap's high-pass undone, then rhythm, HRV and the average beat's intervals.
    public static func analysis(_ samples: [Int16?]) -> Analysis? {
        guard !samples.isEmpty,
              let a = EcgAnalysis.analyze(samples, compensatingHighPassHz: EcgAnalysis.strapHighPassHz) else { return nil }
        return Analysis(meanHeartRate: a.meanHeartRate, minHeartRate: a.minHeartRate, maxHeartRate: a.maxHeartRate,
                        irregularBeats: a.irregularBeats, rmssdMs: a.rmssdMs, sdnnMs: a.sdnnMs, pnn50: a.pnn50,
                        template: a.template, templateRIndex: a.templateRIndex, beatsAveraged: a.beatsAveraged,
                        beatsDetected: a.beatsDetected, pOnsetMs: a.fiducials?.pOnsetMs, qrsOnsetMs: a.fiducials?.qrsOnsetMs,
                        jPointMs: a.fiducials?.jPointMs, tEndMs: a.fiducials?.tEndMs, prMs: a.prMs, qrsMs: a.qrsMs,
                        qtMs: a.qtMs, qtcFridericiaMs: a.qtcFridericiaMs)
    }

    public static func row(_ r: EcgReadingRow) -> Row {
        Row(id: r.id, startTs: r.startTs, category: r.category, title: title(r.category), tone: tone(r.category),
            averageHr: r.averageHr, variability: r.variabilityRaw, seconds: r.sampleCount / sampleRate, wrist: r.wrist,
            resultCode: r.resultCode, quality: r.quality, missingSegments: r.missingSegments,
            interruptions: r.interruptions, status: r.status, unreadable: unreadable(UInt8(clamping: r.unreadableMask)))
    }

    /// `EcgCategoryText.title`.
    public static func title(_ raw: String) -> String {
        switch EcgCategory(rawValue: raw) {
        case .sinusRhythm: return String(localized: "Sinus rhythm")
        case .lowHeartRate: return String(localized: "Low heart rate")
        case .possibleAfib: return String(localized: "Signs of atrial fibrillation")
        case .afibHighHeartRate: return String(localized: "Signs of atrial fibrillation, high heart rate")
        case .highHeartRate: return String(localized: "High heart rate")
        case .highHeartRateNoAfib: return String(localized: "High heart rate, no signs of atrial fibrillation")
        case .inconclusive: return String(localized: "Inconclusive")
        case .unreadable, .none: return String(localized: "Unreadable")
        }
    }

    /// `EcgCategoryText.tint` as a tone the Android palette resolves.
    public static func tone(_ raw: String) -> String {
        switch EcgCategory(rawValue: raw) {
        case .sinusRhythm: return "positive"
        case .possibleAfib, .afibHighHeartRate: return "critical"
        case .lowHeartRate, .highHeartRate, .highHeartRateNoAfib: return "warning"
        default: return "neutral"
        }
    }

    /// `EcgCategoryText.unreadableReasons`.
    public static func unreadable(_ mask: UInt8) -> [String] {
        let m = EcgUnreadableMask(raw: mask)
        var out: [String] = []
        if m.lowAmplitude { out.append(String(localized: "The signal was too weak.")) }
        if m.significantNoise { out.append(String(localized: "There was too much noise.")) }
        if m.unstableSignal { out.append(String(localized: "The signal was unstable.")) }
        if m.notEnoughData { out.append(String(localized: "There was not enough data.")) }
        return out
    }
}
