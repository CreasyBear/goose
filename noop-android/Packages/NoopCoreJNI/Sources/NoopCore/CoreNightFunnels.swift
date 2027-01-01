import Foundation
import StrandAnalytics
import WhoopProtocol
import WhoopStore

/// Read-only replays of the diagnostic gates, not a scoring pass.
enum CoreNightFunnels {
    struct Window: Decodable {
        let deviceId: String
        let start: Int
        let end: Int
        let anchorFrom: Int
        let anchorTo: Int
        let whoop5: Bool
    }

    struct Output: Encodable {
        let gravity: Int
        let heartRate: Int
        let rr: Int
        let respiration: Int
        let skin: Int
        let skinTemp: String
        let spo2Candidate: String
    }

    static func read(_ window: Window, store: WhoopStore) async throws -> Output {
        let id = window.deviceId, start = window.start, end = window.end
        let cap = Int(Int32.max) // Match the Android export's raw counts.
        let gravity = try await store.gravitySamples(deviceId: id, from: start, to: end, limit: cap)
        let hr = try await store.hrSamples(deviceId: id, from: start, to: end, limit: cap)
        // Report every banked transport, not only beats admitted to scoring.
        let rr = try await store.rawRrIntervals(deviceId: id, from: start, to: end, limit: cap)
        let resp = try await store.respSamples(deviceId: id, from: start, to: end, limit: cap)
        let skin = try await store.skinTempSamples(deviceId: id, from: start, to: end, limit: cap)
        let family: DeviceFamily = window.whoop5 ? .whoop5 : .whoop4
        let anchor: Double?
        if family == .whoop4 {
            let rows = try await store.skinTempSamples(deviceId: id, from: window.anchorFrom, to: window.anchorTo, limit: cap)
            anchor = Whoop4SkinTemp.deviceAnchorRaw(rows.map(\.raw))
        } else {
            anchor = nil
        }
        let sessions = [SleepSession(start: start, end: end, efficiency: 0, stages: [],
                                                    restingHR: nil, avgHRV: nil)]
        let aux = try? await store.v18AuxSamples(deviceId: id, from: start, to: end, limit: 200_000)
        let spo2Candidate: String
        if let aux {
            if let candidate = AnalyticsEngine.nightlySpo2CandidateMean(sessions, aux: aux) {
                spo2Candidate = "SpO₂ candidate @82 (5/MG): mean \(candidate.mean) over \(candidate.samples) in-band readings "
                    + "— UNVERIFIED, compare against the WHOOP app's figure for this night (#103)."
            } else if family == .whoop5 {
                spo2Candidate = "SpO₂ candidate @82 (5/MG): no in-band readings inside this night's span."
            } else {
                spo2Candidate = "SpO₂ candidate @82: not carried by a WHOOP 4.0 (raw red/IR ADC only)."
            }
        } else {
            spo2Candidate = "SpO₂ candidate @82: could not read the aux stream for this night — a read failure, NOT an absence of readings."
        }
        return Output(gravity: gravity.count, heartRate: hr.count, rr: rr.count, respiration: resp.count, skin: skin.count,
                      skinTemp: AnalyticsEngine.skinTempFunnel(sessions, hr: hr, skinTemp: skin, family: family, anchorRaw: anchor).summary,
                      spo2Candidate: spo2Candidate)
    }
}
