import Foundation
import WhoopStore

// Uses the existing reading/packet transaction. Journal replay reuses the capture UUID.
package enum CoreClaspCapture {
    private struct Capture: Decodable {
        let id, deviceId: String
        let startTs, endTs, resultCode, unreadableMask, interruptions: Int
        let strapTerminalTs, averageHr, variabilityRaw, quality: Int?
        let packets: [Packet]
    }

    private struct Packet: Decodable {
        let sequence: Int
        let strapSeconds, strapSubseconds: Int?
        let isPlaceholder: Bool
        let samples: [Int16]
    }

    package static func save(_ args: [String: Any], store: WhoopStore) async -> String {
        do {
            let capture = try JSONDecoder().decode(Capture.self, from: JSONSerialization.data(withJSONObject: args))
            guard !capture.id.isEmpty, !capture.deviceId.isEmpty, !capture.packets.isEmpty,
                  capture.packets.allSatisfy({ $0.isPlaceholder ? $0.samples.isEmpty : (1...CoreEcg.sampleRate).contains($0.samples.count) }) else {
                return #"{"error":"emptyCapture"}"#
            }
            let packets = capture.packets.map {
                EcgReadingPacketRow(sequence: $0.sequence, strapSeconds: $0.strapSeconds, strapSubseconds: $0.strapSubseconds,
                                    isPlaceholder: $0.isPlaceholder, samples: $0.samples)
            }
            let row = EcgReadingRow(id: capture.id, deviceId: capture.deviceId, wrist: "unknown",
                                    startTs: capture.startTs, endTs: capture.endTs, strapTerminalTs: capture.strapTerminalTs,
                                    resultCode: capture.resultCode, category: "unclassified", averageHr: capture.averageHr,
                                    variabilityRaw: capture.variabilityRaw, quality: capture.quality,
                                    unreadableMask: capture.unreadableMask, interruptions: capture.interruptions,
                                    sampleCount: packets.reduce(0) { $0 + $1.samples.count },
                                    missingSegments: packets.filter(\.isPlaceholder).count,
                                    status: capture.strapTerminalTs == nil ? "inconclusive" : "completed")
            try await store.saveEcgReading(row, packets: packets)
            return #"{"saved":true}"#
        } catch {
            return #"{"error":"captureSaveFailed"}"#
        }
    }
}
