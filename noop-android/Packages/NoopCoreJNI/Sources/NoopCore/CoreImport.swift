import Foundation
import StrandCore
import StrandImport
import WhoopStore

/// Fork (DX23876), Android without Room (`docs/fork/android/CORE-ONLY-PLAN.md`, decision 8): a file the wearer
/// picked, parsed by `StrandImport` and written into the core's store by the importers the Apple apps use
/// (`WhoopImporter`, `AppleHealthImport`, `WearableImporter`), so Android reads a file exactly as
/// iOS does. The Android app copies the picked document to `path` first.
enum CoreImport {
    struct Wire: Encodable {
        let source: String
        let recordCount: Int
        let earliest: String?
        let latest: String?
        let counts: [String: Int]
        let skippedSpans: Int
        /// What the page adds when not all of the file is in (`ImportSummary.leftOut`).
        let leftOut: String?
        /// True when imported rows committed cleanly while WAL truncation was deferred by a reader or failed post-commit (`DC-DUR-028`).
        let maintenancePending: Bool
        let checkpointStatus: String
        let checkpointError: String?
        let checkpointDetail: String?
    }

    static func run(kind: String, path: String, deviceId: String, store: WhoopStore) async -> String {
        let url = URL(fileURLWithPath: path)
        let summary: ImportSummary
        do {
            switch kind {
            case "whoop": summary = try await WhoopImporter.importExport(url: url, into: store, deviceId: deviceId)
            case "appleHealth": summary = try await AppleHealthImport.importExport(url: url, into: store, deviceId: deviceId)
            case "wearable": summary = try await WearableImporter.importExport(url: url, into: store).summary
            default: return #"{"error":"unknownKind"}"#
            }
        } catch {
            return CoreRead.json(["error": "importFailed", "detail": String(describing: error)])
        }

        // Rows are committed at this point; surface deferred WAL checkpoint debt or post-commit checkpoint
        // failure without returning top-level `"error": "importFailed"` so callers do not reinsert committed rows (`DC-DUR-028`).
        let maintenancePending: Bool
        let checkpointStatus: String
        let checkpointError: String?
        let checkpointDetail: String?
        do {
            switch try await store.checkpointWALStatus(scheduleRetryOnBusy: true) {
            case .checkpointed:
                maintenancePending = false
                checkpointStatus = "checkpointed"
                checkpointError = nil
                checkpointDetail = nil
            case .noWAL:
                maintenancePending = false
                checkpointStatus = "noWAL"
                checkpointError = nil
                checkpointDetail = nil
            case .deferredBusy(let busy, let logFrames, let checkpointedFrames):
                maintenancePending = true
                checkpointStatus = "deferred"
                checkpointError = nil
                checkpointDetail = "busy=\(busy),log=\(logFrames),checkpointed=\(checkpointedFrames)"
            }
        } catch {
            let classified = CoreStoreError.classify(error)
            maintenancePending = true
            checkpointStatus = "failed"
            checkpointError = classified.wireCode
            checkpointDetail = classified.cause
        }

        return CoreRead.json(
            Wire(
                source: summary.sourceKind.rawValue,
                recordCount: summary.recordCount,
                earliest: summary.earliest.map(day),
                latest: summary.latest.map(day),
                counts: summary.countsByCategory,
                skippedSpans: summary.skippedSpans,
                leftOut: summary.leftOut,
                maintenancePending: maintenancePending,
                checkpointStatus: checkpointStatus,
                checkpointError: checkpointError,
                checkpointDetail: checkpointDetail
            )
        )
    }

    private static func day(_ date: Date) -> String { StoreReader.localDayKey(date) }
}
