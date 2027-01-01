import Foundation
import GRDB
import StrandCore
import WhoopProtocol
import WhoopStore

/// JNI uses base64 for Data and bare numbers for epoch seconds and SQLite rowids.
/// A nullable value must encode as {"value":null}, even for a successful empty read.
package struct StoreReply<Value: Encodable & Sendable & Equatable>: Encodable, Sendable, Equatable {
    package let value: Value
}

package enum StorageTable: String, Codable, Sendable, Equatable, CaseIterable {
    case hr, rr, events, battery, spo2, skinTemp, resp, gravity, steps, ppgHr, sleepState
    case ppgWaveform, ecgWaveform, v18Aux, coldHourBlock
}

package struct PromotionReceipt: Codable, Sendable, Equatable {
    package let promoted: Bool
    package let activeDeviceId: String?

    package func encode(to encoder: Encoder) throws {
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(promoted, forKey: .promoted)
        try fields.encode(activeDeviceId, forKey: .activeDeviceId)
    }
}

package struct ChangeReceipt: Codable, Sendable, Equatable {
    package let changed: Bool
}

package struct AdoptionReceipt: Codable, Sendable, Equatable {
    package let adopted: Bool
}

package struct PinBinding: Codable, Sendable, Equatable {
    package let bound: Bool
}

package struct ClaspBeatRow: Codable, Sendable, Equatable {
    package let ts: Int
    package let rrMs: Int
    package let srcChannel: Int
    package let tsSource: String
}

package struct ClaspAnchor: Codable, Sendable, Equatable {
    package let deviceId: String
    package let strapSeconds: Int
    package let strapSubseconds: Int
}

package struct StorageCount: Codable, Sendable, Equatable {
    package let key: StorageTable
    package let count: Int
}

package struct TableFootprint: Codable, Sendable, Equatable {
    package let key: StorageTable
    package let bytes: Int?

    package func encode(to encoder: Encoder) throws {
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(key, forKey: .key)
        try fields.encode(bytes, forKey: .bytes)
    }
}

package struct PairedDeviceRow: Codable, Sendable, Equatable {
    package let id: String
    package let brand: String
    package let model: String
    package let nickname: String?
    package let peripheralId: String?
    package let sourceKind: String
    package let capabilities: String
    package let status: String
    package let addedAt: Int
    package let lastSeenAt: Int
}

package struct InsertHrReply: Encodable, Sendable, Equatable {
    package let value: [Int64]
    package let changed: Bool
}

package typealias InsertRrReply = StoreReply<[Int64]>

package typealias InsertEventsReply = StoreReply<[Int64]>

package typealias InsertBatteryReply = StoreReply<[Int64]>

package typealias InsertSpo2Reply = StoreReply<[Int64]>

package typealias InsertSkinTempReply = StoreReply<[Int64]>

package typealias InsertStepsReply = StoreReply<[Int64]>

package typealias InsertSleepStateReply = StoreReply<[Int64]>

package struct UpsertLiveSessionRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int?
    package let chargeAtStart: Double?
    package let floorBpm: Double
    package let ceilingBpm: Double
    package let inBandSec: Double
    package let belowSec: Double
    package let aboveSec: Double
    package let pushCount: Int
    package let easeCount: Int
    package let hrSource: String
}
package typealias UpsertLiveSessionReply = StoreReply<ChangeReceipt>

package typealias InsertRespReply = StoreReply<[Int64]>

package typealias InsertGravityReply = StoreReply<[Int64]>

package typealias InsertPpgHrReply = StoreReply<[Int64]>

package typealias InsertPpgWaveformReply = StoreReply<[Int64]>

package typealias InsertEcgWaveformReply = StoreReply<[Int64]>

package typealias InsertV18AuxReply = StoreReply<[Int64]>

package struct PrunePpgWaveformRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let keep: Int
}
package typealias PrunePpgWaveformReply = StoreReply<ChangeReceipt>

package struct PruneEcgWaveformRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let keep: Int
}
package typealias PruneEcgWaveformReply = StoreReply<ChangeReceipt>

package struct PruneV18AuxRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let keep: Int
}
package typealias PruneV18AuxReply = StoreReply<ChangeReceipt>

package struct PromoteWhoop5RrSourceRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let rrMs: Int
    package let seq: Int
    package let ord: Int
    package let source: Int
}
package typealias PromoteWhoop5RrSourceReply = StoreReply<ChangeReceipt>

package struct PromoteWhoop4HistoricalRrRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let rrMs: Int
    package let seq: Int
    package let ord: Int
}
package typealias PromoteWhoop4HistoricalRrReply = StoreReply<ChangeReceipt>

package struct FlagWhoop5RrFillRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let fromTs: Int
    package let toTs: Int
}
package typealias FlagWhoop5RrFillReply = StoreReply<ChangeReceipt>

package struct FlagWhoop5RrSentinelRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let fromTs: Int
    package let toTs: Int
}
package typealias FlagWhoop5RrSentinelReply = StoreReply<ChangeReceipt>

package struct PruneHrByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneHrByTsReply = StoreReply<Int>

package struct PruneHrAltByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneHrAltByTsReply = StoreReply<Int>

package struct PrunePpgHrByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PrunePpgHrByTsReply = StoreReply<Int>

package struct PruneRrByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneRrByTsReply = StoreReply<Int>

package struct PruneSkinTempByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneSkinTempByTsReply = StoreReply<Int>

package struct PruneStepByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneStepByTsReply = StoreReply<Int>

package struct PruneRespByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneRespByTsReply = StoreReply<Int>

package struct PruneGravityByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneGravityByTsReply = StoreReply<Int>

package struct PruneSpo2ByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneSpo2ByTsReply = StoreReply<Int>

package struct PruneSleepStateByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneSleepStateByTsReply = StoreReply<Int>

package struct PrunePpgWaveformByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PrunePpgWaveformByTsReply = StoreReply<Int>

package struct PruneEcgWaveformByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneEcgWaveformByTsReply = StoreReply<Int>

package struct PruneV18AuxByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneV18AuxByTsReply = StoreReply<Int>

package struct PruneEventByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneEventByTsReply = StoreReply<Int>

package struct PruneBatteryByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneBatteryByTsReply = StoreReply<Int>

package struct PruneDailyMetricByDayRequest: Decodable, Sendable, Equatable {
    package let today: CivilDate
    package let minDay: CivilDate
}
package typealias PruneDailyMetricByDayReply = StoreReply<Int>

package struct PruneSleepSessionByTsRequest: Decodable, Sendable, Equatable {
    package let minTs: Int
    package let maxTs: Int
}
package typealias PruneSleepSessionByTsReply = StoreReply<Int>

package struct UpsertPairedDeviceRequest: Decodable, Sendable, Equatable {
    package let row: PairedDeviceRow
}
package typealias UpsertPairedDeviceReply = StoreReply<ChangeReceipt>

package struct SetActiveRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let now: Int
}
package typealias SetActiveReply = StoreReply<ChangeReceipt>

package struct TouchLastSeenRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let now: Int
}
package typealias TouchLastSeenReply = StoreReply<ChangeReceipt>

package struct ArchiveDeviceRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias ArchiveDeviceReply = StoreReply<ChangeReceipt>

package struct RenameDeviceRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let nickname: String?
}
package typealias RenameDeviceReply = StoreReply<ChangeReceipt>

package struct SetModelRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let model: String
}
package typealias SetModelReply = StoreReply<ChangeReceipt>

package struct SetPeripheralIdRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let peripheralId: String?
}
package typealias SetPeripheralIdReply = StoreReply<ChangeReceipt>

package struct DeviceForPeripheralIdRequest: Decodable, Sendable, Equatable {
    package let peripheralId: String
}
package typealias DeviceForPeripheralIdReply = StoreReply<PairedDeviceRow?>

package struct ClearRecordingsRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias ClearRecordingsReply = StoreReply<ChangeReceipt>

package struct AdoptSerialRequest: Decodable, Sendable, Equatable {
    package let from: String
    package let to: String
    package let peripheral: String
}
package typealias AdoptSerialReply = StoreReply<AdoptionReceipt>

package struct PairedDeviceRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias PairedDeviceReply = StoreReply<PairedDeviceRow?>

package struct BindActivePinIfEmptyRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let pin: String
}
package typealias BindActivePinIfEmptyReply = StoreReply<PinBinding>

package struct EarlierIdsRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias EarlierIdsReply = StoreReply<[String]>

package struct StorageFootprintRequest: Decodable, Sendable, Equatable {
    package let logicalCounts: [StorageCount]
    package let sampleRows: Int
}
package typealias StorageFootprintReply = StoreReply<[TableFootprint]>

package struct ClaspBeatsRequest: Decodable, Sendable, Equatable {
    package let device: String
    package let from: Int
    package let to: Int
}
package typealias ClaspBeatsReply = StoreReply<[ClaspBeatRow]>

package struct ClaspAnchorRequest: Decodable, Sendable, Equatable {
    package let reading: String
}
package typealias ClaspAnchorReply = StoreReply<ClaspAnchor?>

package struct PromotePinnedDeviceRequest: Decodable, Sendable, Equatable {
    package let id: String
    package let pin: String
    package let now: Int
}
package struct ActiveDeviceIdRequest: Decodable, Sendable, Equatable {}
package typealias ActiveDeviceIdReply = StoreReply<String?>

package struct PairedDevicesRequest: Decodable, Sendable, Equatable {}
package typealias PairedDevicesReply = StoreReply<[PairedDeviceRow]>


private enum StoreWrite: String, Sendable, Equatable {
    case hideDismissedSleepFromManagement = "storePort.hideDismissedSleepFromManagement"
    case clearCoachMessages = "storePort.clearCoachMessages"
    case commitHealthConnectWakeDay = "storePort.commitHealthConnectWakeDay"
    case deleteDailyMetricsInRange = "storePort.deleteDailyMetricsInRange"
    case deleteDismissedSleep = "storePort.deleteDismissedSleep"
    case deleteLabMarkerRaw = "storePort.deleteLabMarkerRaw"
    case deleteMetricSeries = "storePort.deleteMetricSeries"
    case deleteMetricSeriesKeyInRange = "storePort.deleteMetricSeriesKeyInRange"
    case deleteMetricSeriesPoint = "storePort.deleteMetricSeriesPoint"
    case deleteScoreInputProvenanceInRange = "storePort.deleteScoreInputProvenanceInRange"
    case deleteSleep = "storePort.deleteSleep"
    case deleteSleepSession = "storePort.deleteSleepSession"
    case deleteWorkoutByKey = "storePort.deleteWorkoutByKey"
    case insertCoachMessagesRaw = "storePort.insertCoachMessagesRaw"
    case insertLabMarkersRaw = "storePort.insertLabMarkersRaw"
    case insertSleepSession = "storePort.insertSleepSession"
    case reassignAppleDaily = "storePort.reassignAppleDaily"
    case reassignWorkoutsBySource = "storePort.reassignWorkoutsBySource"
    case setDayOwner = "storePort.setDayOwner"
    case undoDeleteSleepSession = "storePort.undoDeleteSleepSession"
    case updateSessionMotion = "storePort.updateSessionMotion"
    case updateSessionSleepState = "storePort.updateSessionSleepState"
    case updateSleepSession = "storePort.updateSleepSession"
    case upsertAppleDaily = "storePort.upsertAppleDaily"
    case upsertDailyMetrics = "storePort.upsertDailyMetrics"
    case upsertDevice = "storePort.upsertDevice"
    case upsertMetricSeries = "storePort.upsertMetricSeries"
    case upsertScoreInputProvenance = "storePort.upsertScoreInputProvenance"
    case upsertSleepSessions = "storePort.upsertSleepSessions"
    case upsertWorkouts = "storePort.upsertWorkouts"
    case dismissDetected = "storePort.dismissDetected"
    case insertHr = "storePort.insertHr"
    case insertRr = "storePort.insertRr"
    case insertEvents = "storePort.insertEvents"
    case insertBattery = "storePort.insertBattery"
    case insertSpo2 = "storePort.insertSpo2"
    case insertSkinTemp = "storePort.insertSkinTemp"
    case insertSteps = "storePort.insertSteps"
    case insertSleepState = "storePort.insertSleepState"
    case upsertLiveSession = "storePort.upsertLiveSession"
    case insertResp = "storePort.insertResp"
    case insertGravity = "storePort.insertGravity"
    case insertPpgHr = "storePort.insertPpgHr"
    case insertPpgWaveform = "storePort.insertPpgWaveform"
    case insertEcgWaveform = "storePort.insertEcgWaveform"
    case insertV18Aux = "storePort.insertV18Aux"
    case prunePpgWaveform = "storePort.prunePpgWaveform"
    case pruneEcgWaveform = "storePort.pruneEcgWaveform"
    case pruneV18Aux = "storePort.pruneV18Aux"
    case promoteWhoop5RrSource = "storePort.promoteWhoop5RrSource"
    case promoteWhoop4HistoricalRr = "storePort.promoteWhoop4HistoricalRr"
    case flagWhoop5RrFill = "storePort.flagWhoop5RrFill"
    case flagWhoop5RrSentinel = "storePort.flagWhoop5RrSentinel"
    case pruneHrByTs = "storePort.pruneHrByTs"
    case pruneHrAltByTs = "storePort.pruneHrAltByTs"
    case prunePpgHrByTs = "storePort.prunePpgHrByTs"
    case pruneRrByTs = "storePort.pruneRrByTs"
    case pruneSkinTempByTs = "storePort.pruneSkinTempByTs"
    case pruneStepByTs = "storePort.pruneStepByTs"
    case pruneRespByTs = "storePort.pruneRespByTs"
    case pruneGravityByTs = "storePort.pruneGravityByTs"
    case pruneSpo2ByTs = "storePort.pruneSpo2ByTs"
    case pruneSleepStateByTs = "storePort.pruneSleepStateByTs"
    case prunePpgWaveformByTs = "storePort.prunePpgWaveformByTs"
    case pruneEcgWaveformByTs = "storePort.pruneEcgWaveformByTs"
    case pruneV18AuxByTs = "storePort.pruneV18AuxByTs"
    case pruneEventByTs = "storePort.pruneEventByTs"
    case pruneBatteryByTs = "storePort.pruneBatteryByTs"
    case pruneDailyMetricByDay = "storePort.pruneDailyMetricByDay"
    case pruneSleepSessionByTs = "storePort.pruneSleepSessionByTs"
    case upsertPairedDevice = "storePort.upsertPairedDevice"
    case setActive = "storePort.setActive"
    case touchLastSeen = "storePort.touchLastSeen"
    case archiveDevice = "storePort.archiveDevice"
    case renameDevice = "storePort.renameDevice"
    case setModel = "storePort.setModel"
    case setPeripheralId = "storePort.setPeripheralId"
    case clearRecordings = "storePort.clearRecordings"
    case adoptSerial = "storePort.adoptSerial"
    case bindActivePinIfEmpty = "storePort.bindActivePinIfEmpty"
    case promotePinnedDevice = "storePort.promotePinnedDevice"
}

package struct CoreStorePort: Sendable, Equatable {
    let store: WhoopStore

    package static func == (lhs: Self, rhs: Self) -> Bool { lhs.store === rhs.store }

    static func dispatch(_ selector: String, json: String) async -> String {
        guard let port = ShadowSession.storePort else {
            return failure("unavailable", "No open store")
        }
        let bytes = Data(json.utf8)
        guard json.first(where: { !$0.isWhitespace }) == "{" else {
            return failure("decode", "Expected a store request object")
        }
        func call<Request: Decodable & Sendable, Reply: Encodable & Sendable>(
            _ operation: (Request) async -> Result<Reply, CoreStoreError>
        ) async -> String {
            let request: Request
            do { request = try JSONDecoder().decode(Request.self, from: bytes) }
            catch { return failure("decode", "Malformed store request") }
            switch await operation(request) {
            case .success(let reply):
                do { return String(decoding: try JSONEncoder().encode(reply), as: UTF8.self) }
                catch { return failure(StoreRead(rawValue: selector) == nil ? "unknownCommit" : "decode", "Reply encoding failed") }
            case .failure(let error):
                switch error {
                case .invalidArgument: return failure("invalid", "Invalid store request")
                case .unavailable: return failure("unavailable", "Store unavailable")
                case .busy: return failure("refused", "Store write refused")
                case .incompatible: return failure("stale", "Store changed")
                case .io, .corrupt, .insufficientSpace, .snapshotFailed, .migrationFailed:
                    return failure("storage", "Store operation failed")
                }
            }
        }
        if let read = StoreRead(rawValue: selector) {
            switch read {
            case .analysisFingerprint: return await call(port.analysisFingerprint)
            case .appleDaily: return await call(port.appleDaily)
            case .appleDailyCount: return await call(port.appleDailyCount)
            case .batteryReadings: return await call(port.batteryReadings)
            case .batterySamples: return await call(port.batterySamples)
            case .countBattery: return await call(port.countBattery)
            case .countEcgWaveform: return await call(port.countEcgWaveform)
            case .countEvents: return await call(port.countEvents)
            case .countGravity: return await call(port.countGravity)
            case .countHr: return await call(port.countHr)
            case .countHrInWindow: return await call(port.countHrInWindow)
            case .countPpgHr: return await call(port.countPpgHr)
            case .countPpgWaveform: return await call(port.countPpgWaveform)
            case .countResp: return await call(port.countResp)
            case .countRr: return await call(port.countRr)
            case .countSkinTemp: return await call(port.countSkinTemp)
            case .countSleepState: return await call(port.countSleepState)
            case .countSpo2: return await call(port.countSpo2)
            case .countSteps: return await call(port.countSteps)
            case .countV18Aux: return await call(port.countV18Aux)
            case .dailyMetricDays: return await call(port.dailyMetricDays)
            case .dailyMetricDeviceIds: return await call(port.dailyMetricDeviceIds)
            case .dailyMetricsRange: return await call(port.dailyMetricsRange)
            case .dailyMetricsRangeFlow: return await call(port.dailyMetricsRangeFlow)
            case .dayOwner: return await call(port.dayOwner)
            case .dayStreamFingerprint: return await call(port.dayStreamFingerprint)
            case .days: return await call(port.days)
            case .daysCount: return await call(port.daysCount)
            case .daysFlow: return await call(port.daysFlow)
            case .device: return await call(port.device)
            case .dismissedSleeps: return await call(port.dismissedSleeps)
            case .dismissedWorkouts: return await call(port.dismissedWorkouts)
            case .distinctQuestions: return await call(port.distinctQuestions)
            case .editedSleepSessions: return await call(port.editedSleepSessions)
            case .editedSleepSessionsFlow: return await call(port.editedSleepSessionsFlow)
            case .events: return await call(port.events)
            case .eventsByKind: return await call(port.eventsByKind)
            case .firstRecordedRrTs: return await call(port.firstRecordedRrTs)
            case .firstScorableWhoop5RrTs: return await call(port.firstScorableWhoop5RrTs)
            case .firstStepTimestamp: return await call(port.firstStepTimestamp)
            case .gravitySamples: return await call(port.gravitySamples)
            case .gravityWitnessInWindow: return await call(port.gravityWitnessInWindow)
            case .hasFoodLogs: return await call(port.hasFoodLogs)
            case .hasHrInWindow: return await call(port.hasHrInWindow)
            case .hasStepActivityClasses: return await call(port.hasStepActivityClasses)
            case .hasWhoop4HistoricalRrSource: return await call(port.hasWhoop4HistoricalRrSource)
            case .hasWhoop5RrSource: return await call(port.hasWhoop5RrSource)
            case .hrBuckets: return await call(port.hrBuckets)
            case .hrDifferingSeconds: return await call(port.hrDifferingSeconds)
            case .hrSamples: return await call(port.hrSamples)
            case .hrTimed: return await call(port.hrTimed)
            case .hrWindowStats: return await call(port.hrWindowStats)
            case .journal: return await call(port.journal)
            case .labMarkerById: return await call(port.labMarkerById)
            case .labMarkersByCategory: return await call(port.labMarkersByCategory)
            case .labMarkersByKey: return await call(port.labMarkersByKey)
            case .lastStepTimestamp: return await call(port.lastStepTimestamp)
            case .latestBattery: return await call(port.latestBattery)
            case .latestHr: return await call(port.latestHr)
            case .latestHrSampleTs: return await call(port.latestHrSampleTs)
            case .latestMetricSeriesRow: return await call(port.latestMetricSeriesRow)
            case .latestNumericForCell: return await call(port.latestNumericForCell)
            case .legacyHydrationInputs: return await call(port.legacyHydrationInputs)
            case .legacyJournalInputs: return await call(port.legacyJournalInputs)
            case .legacyWhoop5RrWithheld: return await call(port.legacyWhoop5RrWithheld)
            case .markerKeysPresent: return await call(port.markerKeysPresent)
            case .maxHrTs: return await call(port.maxHrTs)
            case .maxHrTsInWindow: return await call(port.maxHrTsInWindow)
            case .metricKeys: return await call(port.metricKeys)
            case .metricSeries: return await call(port.metricSeries)
            case .metricSeriesCount: return await call(port.metricSeriesCount)
            case .metricSeriesFlow: return await call(port.metricSeriesFlow)
            case .metricSeriesKeyCount: return await call(port.metricSeriesKeyCount)
            case .motionNightEpochs: return await call(port.motionNightEpochs)
            case .ppgHrSamples: return await call(port.ppgHrSamples)
            case .ppgWaveformSamples: return await call(port.ppgWaveformSamples)
            case .pushDevices: return await call(port.pushDevices)
            case .pushPage: return await call(port.pushPage)
            case .pushRecord: return await call(port.pushRecord)
            case .pushWindow: return await call(port.pushWindow)
            case .rawHrSamples: return await call(port.rawHrSamples)
            case .rawRrIntervals: return await call(port.rawRrIntervals)
            case .rawSampleCountsByDevice: return await call(port.rawSampleCountsByDevice)
            case .recentDaysFlow: return await call(port.recentDaysFlow)
            case .recentLiveSessions: return await call(port.recentLiveSessions)
            case .respSamples: return await call(port.respSamples)
            case .rrIntervals: return await call(port.rrIntervals)
            case .rrTimed: return await call(port.rrTimed)
            case .scoreInputSource: return await call(port.scoreInputSource)
            case .sessionMotionJson: return await call(port.sessionMotionJson)
            case .sessionSleepStateJson: return await call(port.sessionSleepStateJson)
            case .skinTempSamples: return await call(port.skinTempSamples)
            case .sleepSession: return await call(port.sleepSession)
            case .sleepSessions: return await call(port.sleepSessions)
            case .sleepStateSamples: return await call(port.sleepStateSamples)
            case .spo2Samples: return await call(port.spo2Samples)
            case .stepSampleBefore: return await call(port.stepSampleBefore)
            case .stepSamples: return await call(port.stepSamples)
            case .stepSamplesPage: return await call(port.stepSamplesPage)
            case .streamPresence: return await call(port.streamPresence)
            case .sumWorkoutSteps: return await call(port.sumWorkoutSteps)
            case .v18AuxSamples: return await call(port.v18AuxSamples)
            case .whoop4RrIntervals: return await call(port.whoop4RrIntervals)
            case .whoop5RrIntervals: return await call(port.whoop5RrIntervals)
            case .workoutOccupied: return await call(port.workoutOccupied)
            case .workouts: return await call(port.workouts)
            case .workoutsCount: return await call(port.workoutsCount)
            case .workoutsPage: return await call(port.workoutsPage)
            case .activeDeviceId: return await call(port.activeDeviceId)
            case .claspAnchor: return await call(port.claspAnchor)
            case .claspBeats: return await call(port.claspBeats)
            case .deviceForPeripheralId: return await call(port.deviceForPeripheralId)
            case .earlierIds: return await call(port.earlierIds)
            case .pairedDevice: return await call(port.pairedDevice)
            case .pairedDevices: return await call(port.pairedDevices)
            case .storageFootprint: return await call(port.storageFootprint)
            }
        }
        guard let write = StoreWrite(rawValue: selector) else { return failure("invalid", "Unknown store operation") }
        switch write {
        case .hideDismissedSleepFromManagement: return await call(port.hideDismissedSleepFromManagement)
        case .clearCoachMessages: return await call(port.clearCoachMessages)
        case .commitHealthConnectWakeDay: return await call(port.commitHealthConnectWakeDay)
        case .deleteDailyMetricsInRange: return await call(port.deleteDailyMetricsInRange)
        case .deleteDismissedSleep: return await call(port.deleteDismissedSleep)
        case .deleteLabMarkerRaw: return await call(port.deleteLabMarkerRaw)
        case .deleteMetricSeries: return await call(port.deleteMetricSeries)
        case .deleteMetricSeriesKeyInRange: return await call(port.deleteMetricSeriesKeyInRange)
        case .deleteMetricSeriesPoint: return await call(port.deleteMetricSeriesPoint)
        case .deleteScoreInputProvenanceInRange: return await call(port.deleteScoreInputProvenanceInRange)
        case .deleteSleep: return await call(port.deleteSleep)
        case .deleteSleepSession: return await call(port.deleteSleepSession)
        case .deleteWorkoutByKey: return await call(port.deleteWorkoutByKey)
        case .insertCoachMessagesRaw: return await call(port.insertCoachMessagesRaw)
        case .insertLabMarkersRaw: return await call(port.insertLabMarkersRaw)
        case .insertSleepSession: return await call(port.insertSleepSession)
        case .reassignAppleDaily: return await call(port.reassignAppleDaily)
        case .reassignWorkoutsBySource: return await call(port.reassignWorkoutsBySource)
        case .setDayOwner: return await call(port.setDayOwner)
        case .undoDeleteSleepSession: return await call(port.undoDeleteSleepSession)
        case .updateSessionMotion: return await call(port.updateSessionMotion)
        case .updateSessionSleepState: return await call(port.updateSessionSleepState)
        case .updateSleepSession: return await call(port.updateSleepSession)
        case .upsertAppleDaily: return await call(port.upsertAppleDaily)
        case .upsertDailyMetrics: return await call(port.upsertDailyMetrics)
        case .upsertDevice: return await call(port.upsertDevice)
        case .upsertMetricSeries: return await call(port.upsertMetricSeries)
        case .upsertScoreInputProvenance: return await call(port.upsertScoreInputProvenance)
        case .upsertSleepSessions: return await call(port.upsertSleepSessions)
        case .upsertWorkouts: return await call(port.upsertWorkouts)
        case .dismissDetected: return await call(port.dismissDetected)
        case .insertHr: return await call(port.insertHr)
        case .insertRr: return await call(port.insertRr)
        case .insertEvents: return await call(port.insertEvents)
        case .insertBattery: return await call(port.insertBattery)
        case .insertSpo2: return await call(port.insertSpo2)
        case .insertSkinTemp: return await call(port.insertSkinTemp)
        case .insertSteps: return await call(port.insertSteps)
        case .insertSleepState: return await call(port.insertSleepState)
        case .upsertLiveSession: return await call(port.upsertLiveSession)
        case .insertResp: return await call(port.insertResp)
        case .insertGravity: return await call(port.insertGravity)
        case .insertPpgHr: return await call(port.insertPpgHr)
        case .insertPpgWaveform: return await call(port.insertPpgWaveform)
        case .insertEcgWaveform: return await call(port.insertEcgWaveform)
        case .insertV18Aux: return await call(port.insertV18Aux)
        case .prunePpgWaveform: return await call(port.prunePpgWaveform)
        case .pruneEcgWaveform: return await call(port.pruneEcgWaveform)
        case .pruneV18Aux: return await call(port.pruneV18Aux)
        case .promoteWhoop5RrSource: return await call(port.promoteWhoop5RrSource)
        case .promoteWhoop4HistoricalRr: return await call(port.promoteWhoop4HistoricalRr)
        case .flagWhoop5RrFill: return await call(port.flagWhoop5RrFill)
        case .flagWhoop5RrSentinel: return await call(port.flagWhoop5RrSentinel)
        case .pruneHrByTs: return await call(port.pruneHrByTs)
        case .pruneHrAltByTs: return await call(port.pruneHrAltByTs)
        case .prunePpgHrByTs: return await call(port.prunePpgHrByTs)
        case .pruneRrByTs: return await call(port.pruneRrByTs)
        case .pruneSkinTempByTs: return await call(port.pruneSkinTempByTs)
        case .pruneStepByTs: return await call(port.pruneStepByTs)
        case .pruneRespByTs: return await call(port.pruneRespByTs)
        case .pruneGravityByTs: return await call(port.pruneGravityByTs)
        case .pruneSpo2ByTs: return await call(port.pruneSpo2ByTs)
        case .pruneSleepStateByTs: return await call(port.pruneSleepStateByTs)
        case .prunePpgWaveformByTs: return await call(port.prunePpgWaveformByTs)
        case .pruneEcgWaveformByTs: return await call(port.pruneEcgWaveformByTs)
        case .pruneV18AuxByTs: return await call(port.pruneV18AuxByTs)
        case .pruneEventByTs: return await call(port.pruneEventByTs)
        case .pruneBatteryByTs: return await call(port.pruneBatteryByTs)
        case .pruneDailyMetricByDay: return await call(port.pruneDailyMetricByDay)
        case .pruneSleepSessionByTs: return await call(port.pruneSleepSessionByTs)
        case .upsertPairedDevice: return await call(port.upsertPairedDevice)
        case .setActive: return await call(port.setActive)
        case .touchLastSeen: return await call(port.touchLastSeen)
        case .archiveDevice: return await call(port.archiveDevice)
        case .renameDevice: return await call(port.renameDevice)
        case .setModel: return await call(port.setModel)
        case .setPeripheralId: return await call(port.setPeripheralId)
        case .clearRecordings: return await call(port.clearRecordings)
        case .adoptSerial: return await call(port.adoptSerial)
        case .bindActivePinIfEmpty: return await call(port.bindActivePinIfEmpty)
        case .promotePinnedDevice: return await call(port.promotePinnedDevice)
        }
    }

    private static func failure(_ code: String, _ detail: String) -> String {
        CoreRead.json(["error": code, "detail": detail])
    }

    private func perform<T: Sendable>(_ work: () async throws -> T) async -> Result<T, CoreStoreError> {
        guard !Task.isCancelled, !store.isWriterIsolated else { return .failure(.unavailable("Store unavailable")) }
        do { return .success(try await work()) }
        catch is CancellationError { return .failure(.unavailable("Cancelled")) }
        catch is DeviceRegistryStore.SerialAdoptionError { return .failure(.busy("Pairing mismatch")) }
        catch { return .failure(CoreStoreError.classify(error)) }
    }

    private func id(_ value: String) throws -> String {
        try Self.identifier(value)
        return value
    }

    private func insert(_ batch: AdmittedStoreBatch) async -> Result<StoreReply<[Int64]>, CoreStoreError> {
        await perform { StoreReply(value: try await store.commit(batch).rowids) }
    }

    private func change(_ work: () async throws -> Bool) async -> Result<StoreReply<ChangeReceipt>, CoreStoreError> {
        await perform { StoreReply(value: ChangeReceipt(changed: try await work())) }
    }

    private func timed(_ table: WhoopStore.TimedTable, _ from: Int, _ to: Int) async -> Result<StoreReply<Int>, CoreStoreError> {
        await perform { StoreReply(value: try await store.pruneOutside(table, from: from, to: to)) }
    }

    private func prune(_ device: String, _ limits: WaveformPrunes) async -> Result<StoreReply<ChangeReceipt>, CoreStoreError> {
        await change {
            try await store.ingestBatch(Streams(), deviceId: id(device), hrClocks: [], rrClocks: [],
                                        liveSession: nil, prunes: limits, hotRows: nil).changed
        }
    }

    package func insertHr(_ request: InsertHrRequest) async -> Result<InsertHrReply, CoreStoreError> {
        await perform {
            let receipt = try await store.commit(.hr(request))
            return InsertHrReply(value: receipt.rowids, changed: receipt.changed)
        }
    }

    package func insertRr(_ request: InsertRrRequest) async -> Result<InsertRrReply, CoreStoreError> {
        await insert(.rr(request))
    }

    package func insertEvents(_ request: InsertEventsRequest) async -> Result<InsertEventsReply, CoreStoreError> {
        await insert(.events(request))
    }

    package func insertBattery(_ request: InsertBatteryRequest) async -> Result<InsertBatteryReply, CoreStoreError> {
        await insert(.battery(request))
    }

    package func insertSpo2(_ request: InsertSpo2Request) async -> Result<InsertSpo2Reply, CoreStoreError> {
        await insert(.spo2(request))
    }

    package func insertSkinTemp(_ request: InsertSkinTempRequest) async -> Result<InsertSkinTempReply, CoreStoreError> {
        await insert(.skinTemp(request))
    }

    package func insertSteps(_ request: InsertStepsRequest) async -> Result<InsertStepsReply, CoreStoreError> {
        await insert(.steps(request))
    }

    package func insertSleepState(_ request: InsertSleepStateRequest) async -> Result<InsertSleepStateReply, CoreStoreError> {
        await insert(.sleepState(request))
    }

    package func upsertLiveSession(_ request: UpsertLiveSessionRequest) async -> Result<UpsertLiveSessionReply, CoreStoreError> {
        await change {
            guard (1...253_402_300_799).contains(request.startTs),
                  (request.endTs ?? request.startTs) >= request.startTs,
                  request.inBandSec >= 0, request.belowSec >= 0, request.aboveSec >= 0,
                  request.pushCount >= 0, request.easeCount >= 0 else {
                throw CoreStoreError.invalidArgument("Invalid session bounds")
            }
            let row = LiveSessionRow(startTs: request.startTs, endTs: request.endTs, chargeAtStart: request.chargeAtStart,
                                     floorBpm: request.floorBpm, ceilingBpm: request.ceilingBpm, inBandSec: request.inBandSec,
                                     belowSec: request.belowSec, aboveSec: request.aboveSec, pushCount: request.pushCount,
                                     easeCount: request.easeCount, hrSource: request.hrSource)
            return try await store.ingestBatch(Streams(), deviceId: id(request.deviceId), hrClocks: [], rrClocks: [],
                                               liveSession: row, prunes: nil, hotRows: nil).changed
        }
    }

    package func insertResp(_ request: InsertRespRequest) async -> Result<InsertRespReply, CoreStoreError> {
        await insert(.resp(request))
    }

    package func insertGravity(_ request: InsertGravityRequest) async -> Result<InsertGravityReply, CoreStoreError> {
        await insert(.gravity(request))
    }

    package func insertPpgHr(_ request: InsertPpgHrRequest) async -> Result<InsertPpgHrReply, CoreStoreError> {
        await insert(.ppgHr(request))
    }

    package func insertPpgWaveform(_ request: InsertPpgWaveformRequest) async -> Result<InsertPpgWaveformReply, CoreStoreError> {
        await insert(.ppgWaveform(request))
    }

    package func insertEcgWaveform(_ request: InsertEcgWaveformRequest) async -> Result<InsertEcgWaveformReply, CoreStoreError> {
        await insert(.ecgWaveform(request))
    }

    package func insertV18Aux(_ request: InsertV18AuxRequest) async -> Result<InsertV18AuxReply, CoreStoreError> {
        await insert(.v18Aux(request))
    }

    package func prunePpgWaveform(_ request: PrunePpgWaveformRequest) async -> Result<PrunePpgWaveformReply, CoreStoreError> {
        await prune(request.deviceId, WaveformPrunes(ppg: request.keep))
    }

    package func pruneEcgWaveform(_ request: PruneEcgWaveformRequest) async -> Result<PruneEcgWaveformReply, CoreStoreError> {
        await prune(request.deviceId, WaveformPrunes(ecg: request.keep))
    }

    package func pruneV18Aux(_ request: PruneV18AuxRequest) async -> Result<PruneV18AuxReply, CoreStoreError> {
        await prune(request.deviceId, WaveformPrunes(v18Aux: request.keep))
    }

    package func promoteWhoop5RrSource(_ request: PromoteWhoop5RrSourceRequest) async -> Result<PromoteWhoop5RrSourceReply, CoreStoreError> {
        await change {
            guard let source = RRSourceChannel(rawValue: request.source),
                  source == .whoop5Historical || source == .whoop5Standard else {
                throw CoreStoreError.invalidArgument("Invalid WHOOP 5 channel")
            }
            return try await store.correctRr(deviceId: id(request.deviceId),
                correction: .promote(ts: request.ts, ms: request.rrMs, seq: request.seq, ord: request.ord, source: source))
        }
    }

    package func promoteWhoop4HistoricalRr(_ request: PromoteWhoop4HistoricalRrRequest) async -> Result<PromoteWhoop4HistoricalRrReply, CoreStoreError> {
        await change {
            try await store.correctRr(deviceId: id(request.deviceId),
                correction: .promote(ts: request.ts, ms: request.rrMs, seq: request.seq, ord: request.ord, source: .whoop4Historical))
        }
    }

    package func flagWhoop5RrFill(_ request: FlagWhoop5RrFillRequest) async -> Result<FlagWhoop5RrFillReply, CoreStoreError> {
        await change {
            try await store.correctRr(deviceId: id(request.deviceId), correction: .fill(from: request.fromTs, to: request.toTs))
        }
    }

    package func flagWhoop5RrSentinel(_ request: FlagWhoop5RrSentinelRequest) async -> Result<FlagWhoop5RrSentinelReply, CoreStoreError> {
        await change {
            try await store.correctRr(deviceId: id(request.deviceId), correction: .sentinel(from: request.fromTs, to: request.toTs))
        }
    }

    package func pruneHrByTs(_ request: PruneHrByTsRequest) async -> Result<PruneHrByTsReply, CoreStoreError> {
        await timed(.hrSample, request.minTs, request.maxTs)
    }

    package func pruneHrAltByTs(_ request: PruneHrAltByTsRequest) async -> Result<PruneHrAltByTsReply, CoreStoreError> {
        await timed(.hrSampleAlt, request.minTs, request.maxTs)
    }

    package func prunePpgHrByTs(_ request: PrunePpgHrByTsRequest) async -> Result<PrunePpgHrByTsReply, CoreStoreError> {
        await timed(.ppgHrSample, request.minTs, request.maxTs)
    }

    package func pruneRrByTs(_ request: PruneRrByTsRequest) async -> Result<PruneRrByTsReply, CoreStoreError> {
        await timed(.rrInterval, request.minTs, request.maxTs)
    }

    package func pruneSkinTempByTs(_ request: PruneSkinTempByTsRequest) async -> Result<PruneSkinTempByTsReply, CoreStoreError> {
        await timed(.skinTempSample, request.minTs, request.maxTs)
    }

    package func pruneStepByTs(_ request: PruneStepByTsRequest) async -> Result<PruneStepByTsReply, CoreStoreError> {
        await timed(.stepSample, request.minTs, request.maxTs)
    }

    package func pruneRespByTs(_ request: PruneRespByTsRequest) async -> Result<PruneRespByTsReply, CoreStoreError> {
        await timed(.respSample, request.minTs, request.maxTs)
    }

    package func pruneGravityByTs(_ request: PruneGravityByTsRequest) async -> Result<PruneGravityByTsReply, CoreStoreError> {
        await timed(.gravitySample, request.minTs, request.maxTs)
    }

    package func pruneSpo2ByTs(_ request: PruneSpo2ByTsRequest) async -> Result<PruneSpo2ByTsReply, CoreStoreError> {
        await timed(.spo2Sample, request.minTs, request.maxTs)
    }

    package func pruneSleepStateByTs(_ request: PruneSleepStateByTsRequest) async -> Result<PruneSleepStateByTsReply, CoreStoreError> {
        await timed(.sleepStateSample, request.minTs, request.maxTs)
    }

    package func prunePpgWaveformByTs(_ request: PrunePpgWaveformByTsRequest) async -> Result<PrunePpgWaveformByTsReply, CoreStoreError> {
        await timed(.ppgWaveformSample, request.minTs, request.maxTs)
    }

    package func pruneEcgWaveformByTs(_ request: PruneEcgWaveformByTsRequest) async -> Result<PruneEcgWaveformByTsReply, CoreStoreError> {
        await timed(.ecgWaveformSample, request.minTs, request.maxTs)
    }

    package func pruneV18AuxByTs(_ request: PruneV18AuxByTsRequest) async -> Result<PruneV18AuxByTsReply, CoreStoreError> {
        await timed(.v18AuxSample, request.minTs, request.maxTs)
    }

    package func pruneEventByTs(_ request: PruneEventByTsRequest) async -> Result<PruneEventByTsReply, CoreStoreError> {
        await timed(.event, request.minTs, request.maxTs)
    }

    package func pruneBatteryByTs(_ request: PruneBatteryByTsRequest) async -> Result<PruneBatteryByTsReply, CoreStoreError> {
        await timed(.battery, request.minTs, request.maxTs)
    }

    package func pruneDailyMetricByDay(_ request: PruneDailyMetricByDayRequest) async -> Result<PruneDailyMetricByDayReply, CoreStoreError> {
        await perform { StoreReply(value: try await store.pruneMetricDays(minDay: request.minDay.iso, today: request.today.iso)) }
    }

    package func pruneSleepSessionByTs(_ request: PruneSleepSessionByTsRequest) async -> Result<PruneSleepSessionByTsReply, CoreStoreError> {
        await timed(.sleepSession, request.minTs, request.maxTs)
    }

    package func upsertPairedDevice(_ request: UpsertPairedDeviceRequest) async -> Result<UpsertPairedDeviceReply, CoreStoreError> {
        await change {
            _ = try id(request.row.id)
            return try await registryChange(.upsert(request.row))
        }
    }

    package func setActive(_ request: SetActiveRequest) async -> Result<SetActiveReply, CoreStoreError> {
        await change {
            let receipt = try await promote(id(request.id), pin: nil, now: request.now)
            guard receipt.promoted else { throw CoreStoreError.incompatible("Device missing") }
            return true
        }
    }

    package func touchLastSeen(_ request: TouchLastSeenRequest) async -> Result<TouchLastSeenReply, CoreStoreError> {
        await change { try await registryChange(.touch(id(request.id), request.now)) }
    }

    package func archiveDevice(_ request: ArchiveDeviceRequest) async -> Result<ArchiveDeviceReply, CoreStoreError> {
        await change { try await registryChange(.archive(id(request.id))) }
    }

    package func renameDevice(_ request: RenameDeviceRequest) async -> Result<RenameDeviceReply, CoreStoreError> {
        await change { try await registryChange(.rename(id(request.id), request.nickname)) }
    }

    package func setModel(_ request: SetModelRequest) async -> Result<SetModelReply, CoreStoreError> {
        await change { try await registryChange(.model(id(request.id), request.model)) }
    }

    package func setPeripheralId(_ request: SetPeripheralIdRequest) async -> Result<SetPeripheralIdReply, CoreStoreError> {
        await change { try await registryChange(.peripheral(id(request.id), request.peripheralId)) }
    }

    package func deviceForPeripheralId(_ request: DeviceForPeripheralIdRequest) async -> Result<DeviceForPeripheralIdReply, CoreStoreError> {
        await perform { StoreReply(value: try await devices(.peripheral(id(request.peripheralId))).first) }
    }

    package func clearRecordings(_ request: ClearRecordingsRequest) async -> Result<ClearRecordingsReply, CoreStoreError> {
        await change { try await store.deviceRegistry.clearRecordings(id(request.id)) }
    }

    package func adoptSerial(_ request: AdoptSerialRequest) async -> Result<AdoptSerialReply, CoreStoreError> {
        await perform {
            guard !request.to.hasSuffix(DeviceRegistryStore.computedSuffix) else {
                throw CoreStoreError.invalidArgument("Computed serial")
            }
            let adopted = try await store.deviceRegistry
                .adoptVerifiedSerial(from: id(request.from), to: id(request.to), peripheralId: id(request.peripheral))
            return StoreReply(value: AdoptionReceipt(adopted: adopted))
        }
    }

    package func pairedDevice(_ request: PairedDeviceRequest) async -> Result<PairedDeviceReply, CoreStoreError> {
        await perform { StoreReply(value: try await devices(.id(id(request.id))).first) }
    }

    package func bindActivePinIfEmpty(_ request: BindActivePinIfEmptyRequest) async -> Result<BindActivePinIfEmptyReply, CoreStoreError> {
        await perform {
            let bound = try await registryChange(.bind(id(request.id), id(request.pin)))
            return StoreReply(value: PinBinding(bound: bound))
        }
    }

    package func earlierIds(_ request: EarlierIdsRequest) async -> Result<EarlierIdsReply, CoreStoreError> {
        await perform { StoreReply(value: try await previousDevices(id(request.id))) }
    }

    package func storageFootprint(_ request: StorageFootprintRequest) async -> Result<StorageFootprintReply, CoreStoreError> {
        await perform {
            var keys: [StorageTable] = []
            // The estimator scans every missing key. Skip unrequested streams and measure cold blocks separately.
            var rowCounts = Dictionary(uniqueKeysWithValues: StorageTable.allCases.map { ($0.rawValue, 0) })
            rowCounts[StorageTable.coldHourBlock.rawValue] = nil
            for row in request.logicalCounts {
                guard (0...Int(Int32.max)).contains(row.count), !keys.contains(row.key) else {
                    throw CoreStoreError.invalidArgument("Invalid storage counts")
                }
                keys.append(row.key)
                switch row.key {
                case .hr, .rr, .skinTemp, .gravity, .steps, .sleepState, .coldHourBlock:
                    // Positive logical counts include packed samples. Only a zero also proves the hot table empty.
                    rowCounts[row.key.rawValue] = row.count == 0 ? 0 : nil
                case .events, .battery, .spo2, .resp, .ppgHr, .ppgWaveform, .ecgWaveform, .v18Aux:
                    rowCounts[row.key.rawValue] = row.count
                }
            }
            if !keys.contains(.coldHourBlock) { keys.append(.coldHourBlock) }
            let estimates = try await store.storageByteEstimates(sampleRows: max(1, request.sampleRows), rowCounts: rowCounts)
            return StoreReply(value: keys.map { TableFootprint(key: $0, bytes: estimates[$0.rawValue]) })
        }
    }

    package func claspBeats(_ request: ClaspBeatsRequest) async -> Result<ClaspBeatsReply, CoreStoreError> {
        await perform {
            guard request.from <= request.to else { throw CoreStoreError.invalidArgument("Reversed beat window") }
            let beats = try await store.daoClaspRr(deviceId: id(request.device), from: request.from, to: request.to)
            return StoreReply(value: beats.map { ClaspBeatRow(ts: $0.ts, rrMs: $0.rrMs, srcChannel: $0.srcChannel, tsSource: $0.tsSource) })
        }
    }

    package func claspAnchor(_ request: ClaspAnchorRequest) async -> Result<ClaspAnchorReply, CoreStoreError> {
        await perform { StoreReply(value: try await anchor(id(request.reading))) }
    }

    package func promotePinnedDevice(_ request: PromotePinnedDeviceRequest) async -> Result<PromotionReceipt, CoreStoreError> {
        await perform { try await promote(id(request.id), pin: id(request.pin), now: request.now) }
    }

    package func activeDeviceId(_ request: ActiveDeviceIdRequest) async -> Result<ActiveDeviceIdReply, CoreStoreError> {
        await perform { StoreReply(value: try store.deviceRegistry.activeDeviceId()) }
    }

    package func pairedDevices(_ request: PairedDevicesRequest) async -> Result<PairedDevicesReply, CoreStoreError> {
        await perform { StoreReply(value: try await devices(.all)) }
    }
}

/// These are the only typed selectors allowed through the store latch.
enum StoreRead: String, CaseIterable, Sendable, Equatable {
    case analysisFingerprint = "storePort.analysisFingerprint"
    case appleDaily = "storePort.appleDaily"
    case appleDailyCount = "storePort.appleDailyCount"
    case batteryReadings = "storePort.batteryReadings"
    case batterySamples = "storePort.batterySamples"
    case countBattery = "storePort.countBattery"
    case countEcgWaveform = "storePort.countEcgWaveform"
    case countEvents = "storePort.countEvents"
    case countGravity = "storePort.countGravity"
    case countHr = "storePort.countHr"
    case countHrInWindow = "storePort.countHrInWindow"
    case countPpgHr = "storePort.countPpgHr"
    case countPpgWaveform = "storePort.countPpgWaveform"
    case countResp = "storePort.countResp"
    case countRr = "storePort.countRr"
    case countSkinTemp = "storePort.countSkinTemp"
    case countSleepState = "storePort.countSleepState"
    case countSpo2 = "storePort.countSpo2"
    case countSteps = "storePort.countSteps"
    case countV18Aux = "storePort.countV18Aux"
    case dailyMetricDays = "storePort.dailyMetricDays"
    case dailyMetricDeviceIds = "storePort.dailyMetricDeviceIds"
    case dailyMetricsRange = "storePort.dailyMetricsRange"
    case dailyMetricsRangeFlow = "storePort.dailyMetricsRangeFlow"
    case dayOwner = "storePort.dayOwner"
    case dayStreamFingerprint = "storePort.dayStreamFingerprint"
    case days = "storePort.days"
    case daysCount = "storePort.daysCount"
    case daysFlow = "storePort.daysFlow"
    case device = "storePort.device"
    case dismissedSleeps = "storePort.dismissedSleeps"
    case dismissedWorkouts = "storePort.dismissedWorkouts"
    case distinctQuestions = "storePort.distinctQuestions"
    case editedSleepSessions = "storePort.editedSleepSessions"
    case editedSleepSessionsFlow = "storePort.editedSleepSessionsFlow"
    case events = "storePort.events"
    case eventsByKind = "storePort.eventsByKind"
    case firstRecordedRrTs = "storePort.firstRecordedRrTs"
    case firstScorableWhoop5RrTs = "storePort.firstScorableWhoop5RrTs"
    case firstStepTimestamp = "storePort.firstStepTimestamp"
    case gravitySamples = "storePort.gravitySamples"
    case gravityWitnessInWindow = "storePort.gravityWitnessInWindow"
    case hasFoodLogs = "storePort.hasFoodLogs"
    case hasHrInWindow = "storePort.hasHrInWindow"
    case hasStepActivityClasses = "storePort.hasStepActivityClasses"
    case hasWhoop4HistoricalRrSource = "storePort.hasWhoop4HistoricalRrSource"
    case hasWhoop5RrSource = "storePort.hasWhoop5RrSource"
    case hrBuckets = "storePort.hrBuckets"
    case hrDifferingSeconds = "storePort.hrDifferingSeconds"
    case hrSamples = "storePort.hrSamples"
    case hrTimed = "storePort.hrTimed"
    case hrWindowStats = "storePort.hrWindowStats"
    case journal = "storePort.journal"
    case labMarkerById = "storePort.labMarkerById"
    case labMarkersByCategory = "storePort.labMarkersByCategory"
    case labMarkersByKey = "storePort.labMarkersByKey"
    case lastStepTimestamp = "storePort.lastStepTimestamp"
    case latestBattery = "storePort.latestBattery"
    case latestHr = "storePort.latestHr"
    case latestHrSampleTs = "storePort.latestHrSampleTs"
    case latestMetricSeriesRow = "storePort.latestMetricSeriesRow"
    case latestNumericForCell = "storePort.latestNumericForCell"
    case legacyHydrationInputs = "storePort.legacyHydrationInputs"
    case legacyJournalInputs = "storePort.legacyJournalInputs"
    case legacyWhoop5RrWithheld = "storePort.legacyWhoop5RrWithheld"
    case markerKeysPresent = "storePort.markerKeysPresent"
    case maxHrTs = "storePort.maxHrTs"
    case maxHrTsInWindow = "storePort.maxHrTsInWindow"
    case metricKeys = "storePort.metricKeys"
    case metricSeries = "storePort.metricSeries"
    case metricSeriesCount = "storePort.metricSeriesCount"
    case metricSeriesFlow = "storePort.metricSeriesFlow"
    case metricSeriesKeyCount = "storePort.metricSeriesKeyCount"
    case motionNightEpochs = "storePort.motionNightEpochs"
    case ppgHrSamples = "storePort.ppgHrSamples"
    case ppgWaveformSamples = "storePort.ppgWaveformSamples"
    case pushDevices = "storePort.pushDevices"
    case pushPage = "storePort.pushPage"
    case pushRecord = "storePort.pushRecord"
    case pushWindow = "storePort.pushWindow"
    case rawHrSamples = "storePort.rawHrSamples"
    case rawRrIntervals = "storePort.rawRrIntervals"
    case rawSampleCountsByDevice = "storePort.rawSampleCountsByDevice"
    case recentDaysFlow = "storePort.recentDaysFlow"
    case recentLiveSessions = "storePort.recentLiveSessions"
    case respSamples = "storePort.respSamples"
    case rrIntervals = "storePort.rrIntervals"
    case rrTimed = "storePort.rrTimed"
    case scoreInputSource = "storePort.scoreInputSource"
    case sessionMotionJson = "storePort.sessionMotionJson"
    case sessionSleepStateJson = "storePort.sessionSleepStateJson"
    case skinTempSamples = "storePort.skinTempSamples"
    case sleepSession = "storePort.sleepSession"
    case sleepSessions = "storePort.sleepSessions"
    case sleepStateSamples = "storePort.sleepStateSamples"
    case spo2Samples = "storePort.spo2Samples"
    case stepSampleBefore = "storePort.stepSampleBefore"
    case stepSamples = "storePort.stepSamples"
    case stepSamplesPage = "storePort.stepSamplesPage"
    case streamPresence = "storePort.streamPresence"
    case sumWorkoutSteps = "storePort.sumWorkoutSteps"
    case v18AuxSamples = "storePort.v18AuxSamples"
    case whoop4RrIntervals = "storePort.whoop4RrIntervals"
    case whoop5RrIntervals = "storePort.whoop5RrIntervals"
    case workoutOccupied = "storePort.workoutOccupied"
    case workouts = "storePort.workouts"
    case workoutsCount = "storePort.workoutsCount"
    case workoutsPage = "storePort.workoutsPage"
    case activeDeviceId = "storePort.activeDeviceId"
    case claspAnchor = "storePort.claspAnchor"
    case claspBeats = "storePort.claspBeats"
    case deviceForPeripheralId = "storePort.deviceForPeripheralId"
    case earlierIds = "storePort.earlierIds"
    case pairedDevice = "storePort.pairedDevice"
    case pairedDevices = "storePort.pairedDevices"
    case storageFootprint = "storePort.storageFootprint"
}

extension CoreStorePort {
    enum DeviceFilter: Sendable, Equatable {
        case all
        case id(String)
        case peripheral(String)
    }

    func devices(_ filter: DeviceFilter) async throws -> [PairedDeviceRow] {
        try await store.asyncReadResult { db -> [PairedDeviceRow] in
            let rows: [Row]
            switch filter {
            case .all:
                rows = try Row.fetchAll(db, sql: "SELECT * FROM pairedDevice ORDER BY addedAt, id")
            case .id(let id):
                rows = try Row.fetchAll(db, sql: "SELECT * FROM pairedDevice WHERE id = ?", arguments: [id])
            case .peripheral(let pin):
                rows = try Row.fetchAll(db, sql: "SELECT * FROM pairedDevice WHERE peripheralId = ? LIMIT 1", arguments: [pin])
            }
            return rows.map { row in
                PairedDeviceRow(id: row["id"], brand: row["brand"], model: row["model"], nickname: row["nickname"],
                                peripheralId: row["peripheralId"], sourceKind: row["sourceKind"],
                                capabilities: row["capabilities"], status: row["status"],
                                addedAt: row["addedAt"], lastSeenAt: row["lastSeenAt"])
            }
        }.get()
    }

    func previousDevices(_ id: String) async throws -> [String] {
        try await store.asyncReadResult { db -> [String] in
            guard try db.tableExists("coreHostState") else { return [] }
            return try String.fetchAll(db, sql: """
                WITH RECURSIVE given(earlier, later) AS (
                    SELECT substr(key, length('device.idGiven.v1:') + 1), value
                    FROM coreHostState WHERE key GLOB 'device.idGiven.v1:*'
                ), ids(id) AS (
                    SELECT ? UNION SELECT earlier FROM given JOIN ids ON later = ids.id
                    WHERE earlier NOT IN (SELECT id FROM pairedDevice)
                )
                SELECT id FROM ids WHERE id <> ? ORDER BY id
                """, arguments: [id, id])
        }.get()
    }

    func anchor(_ reading: String) async throws -> ClaspAnchor? {
        try await store.asyncReadResult { db -> ClaspAnchor? in
            try Row.fetchOne(db, sql: """
                SELECT r.deviceId, p.strapSeconds, p.strapSubseconds FROM ecgReading r
                JOIN ecgReadingPacket p ON p.readingId = r.id
                WHERE r.id = ? AND p.position = 0 AND p.isPlaceholder = 0
                  AND p.strapSeconds IS NOT NULL AND p.strapSubseconds BETWEEN 0 AND 32767
                """, arguments: [reading]).map {
                    ClaspAnchor(deviceId: $0["deviceId"], strapSeconds: $0["strapSeconds"], strapSubseconds: $0["strapSubseconds"])
                }
        }.get()
    }

    enum RegistryChange: Sendable, Equatable {
        case upsert(PairedDeviceRow)
        case touch(String, Int)
        case archive(String)
        case rename(String, String?)
        case model(String, String)
        case peripheral(String, String?)
        case bind(String, String)
    }

    func registryChange(_ change: RegistryChange) async throws -> Bool {
        let mutation: WhoopStore.PairedDeviceRegistryMutation
        switch change {
        case .upsert(let row):
            mutation = .upsert(
                WhoopStore.StorePortPairedDeviceRecord(
                    id: row.id,
                    brand: row.brand,
                    model: row.model,
                    nickname: row.nickname,
                    peripheralId: row.peripheralId,
                    sourceKind: row.sourceKind,
                    capabilities: row.capabilities,
                    status: row.status,
                    addedAt: row.addedAt,
                    lastSeenAt: row.lastSeenAt
                )
            )
        case let .touch(id, now):
            mutation = .touch(id: id, now: now)
        case .archive(let id):
            mutation = .archive(id: id)
        case let .rename(id, name):
            mutation = .rename(id: id, nickname: name)
        case let .model(id, model):
            mutation = .model(id: id, model: model)
        case let .peripheral(id, pin):
            mutation = .peripheral(id: id, pin: pin)
        case let .bind(id, pin):
            mutation = .bind(id: id, pin: pin)
        }
        return try await store.applyPairedDeviceRegistryChangeDurably(mutation)
    }

    /// Validate the pairing before demotion. Report the active id from the very same transaction.
    func promote(_ id: String, pin: String?, now: Int?) async throws -> PromotionReceipt {
        let commitSec = now ?? Int(floor(ShadowSession.commitInstant().timeIntervalSince1970))
        let result = try await store.promotePairedDeviceDurably(
            id: id,
            pin: pin,
            commitEpochSeconds: commitSec
        )
        return PromotionReceipt(promoted: result.promoted, activeDeviceId: result.activeDeviceId)
    }
}

// MARK: - Android store records

package enum StoreActivityTrack: String, Decodable, Sendable, Equatable {
    case detected, manual, imported, walk, activity
}

package enum StorePushAppendTable: String, Decodable, Sendable, Equatable, CaseIterable {
    case hrSample, rrInterval, event, battery, spo2Sample, skinTempSample, respSample, gravitySample
}

package enum StorePushMutableTable: String, Decodable, Sendable, Equatable, CaseIterable {
    case dailyMetric, sleepSession, workout, journal
}

package struct DismissalReceipt: Encodable, Sendable, Equatable {
    package let changed: Bool
    package let dismissed: Bool
}

package struct StoreAppleDaily: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let day: String
    package let steps: Int?
    package let activeKcal: Double?
    package let basalKcal: Double?
    package let vo2max: Double?
    package let avgHr: Int?
    package let maxHr: Int?
    package let walkingHr: Int?
    package let weightKg: Double?
}

package struct AndroidBatterySample: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let soc: Double?
    package let mv: Int?
    package let synced: Int
    package let charging: Bool?
    package let source: String
    package let normalizedPct: Double?
}

package struct StoreCoachMessageRow: Codable, Sendable, Equatable {
    package let id: String
    package let role: String
    package let text: String
    package let provider: String
    package let createdAt: Int
    package let orderIndex: Int
}

package struct StoreDailyMetric: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let day: String
    package let totalSleepMin: Double?
    package let efficiency: Double?
    package let deepMin: Double?
    package let remMin: Double?
    package let lightMin: Double?
    package let disturbances: Int?
    package let restingHr: Int?
    package let avgHrv: Double?
    package let recovery: Double?
    package let strain: Double?
    package let exerciseCount: Int?
    package let spo2Pct: Double?
    package let skinTempDevC: Double?
    package let respRateBpm: Double?
    package let steps: Int?
    package let activeKcalEst: Double?
    package let spo2Red: Int?
    package let spo2Ir: Int?
    package let avgSdnn: Double?
    package let skinTempC: Double?
    package let sleepHrOnly: Bool?
}

package struct StoreDayOwnershipRow: Codable, Sendable, Equatable, FetchableRecord {
    package let day: String
    package let deviceId: String
    package let locked: Bool
}

package struct StoreDeviceRow: Codable, Sendable, Equatable, FetchableRecord {
    package let id: String
    package let mac: String?
    package let name: String?
    package let firstSeen: Int?
    package let lastSeen: Int?
}

package struct StoreDeviceSampleCount: Codable, Sendable, Equatable {
    package let deviceId: String
    package let total: Int
}

package struct StoreDismissedSleep: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int
    package let managementVisible: Bool
}

package struct StoreDismissedWorkout: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int
}

package struct AndroidEventRow: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let kind: String
    package let payloadJSON: String
    package let synced: Int
}

package struct AndroidGravitySample: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let x: Double
    package let y: Double
    package let z: Double
    package let synced: Int
    package let dynAccel: Double?
}

package struct StoreGravityWitness: Codable, Sendable, Equatable {
    package let c: Int
    package let m: Int
}

package struct AndroidHrSample: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let bpm: Int
    package let synced: Int
}

package struct StoreRrTimedRow: Codable, Sendable, Equatable {
    package let ts: Int
    package let rrMs: Int
    package let tsSource: String
    package let recvMs: Int64?
}

package struct StoreHrWindowStats: Codable, Sendable, Equatable {
    package let n: Int
    package let avg: Double?
    package let max: Int?
}

package struct StoreJournalEntry: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let day: String
    package let question: String
    package let answeredYes: Bool
    package let notes: String?
    package let numericValue: Double?
}

package struct StoreLabMarkerRow: Codable, Sendable, Equatable, FetchableRecord {
    package let id: String
    package let deviceId: String
    package let markerKey: String
    package let category: String
    package let day: String
    package let takenAt: Int
    package let value: Double?
    package let valueText: String?
    package let unit: String
    package let source: String
    package let note: String?
    package let referenceText: String?
}

package struct StoreLiveSessionRow: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int?
    package let chargeAtStart: Double?
    package let floorBpm: Double
    package let ceilingBpm: Double
    package let inBandSec: Double
    package let belowSec: Double
    package let aboveSec: Double
    package let pushCount: Int
    package let easeCount: Int
    package let hrSource: String
}

package struct StoreMetricSeriesRow: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let day: String
    package let key: String
    package let value: Double
}

package struct AndroidPpgHrSample: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let bpm: Int
    package let conf: Double
    package let synced: Int
}

package struct AndroidPpgWaveformSampleEntity: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let samples: Data
    package let burstIndex: Int?
    package let baseCode: Int?
}

package struct AndroidRespSample: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let raw: Int
    package let synced: Int
}

package struct AndroidRrInterval: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let rrMs: Int
    package let seq: Int
    package let synced: Int
    package let ord: Int?
    package let srcChannel: Int?
    package let tsSuspect: Int?
}

package struct AndroidSkinTempSample: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let raw: Int
    package let synced: Int
    package let aux1Raw: Int?
    package let aux2Raw: Int?
}

package struct StoreSleepSession: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int
    package let efficiency: Double?
    package let restingHr: Int?
    package let avgHrv: Double?
    package let stagesJSON: String?
    package let userEdited: Bool
    package let startTsAdjusted: Int?
    package let motionJSON: String?
    package let sleepStateJSON: String?
    package let stagingSparse: Bool?
}

package struct AndroidSleepStateSampleEntity: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let state: Int
    package let rawByte: Int?
}

package struct AndroidSpo2Sample: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let red: Int
    package let ir: Int
    package let synced: Int
}

package struct AndroidStepSample: Codable, Sendable, Equatable {
    package let deviceId: String
    package let ts: Int
    package let counter: Int
    package let activityClass: Int?
    package let synced: Int
}

package struct StoreStreamPresence: Codable, Sendable, Equatable {
    package let hr: Bool
    package let rr: Bool
    package let gravity: Bool
    package let steps: Bool
}

package struct AndroidV18AuxSampleEntity: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let ts: Int
    package let fields: Data
}

package struct StoreWorkoutRow: Codable, Sendable, Equatable, FetchableRecord {
    package let deviceId: String
    package let startTs: Int
    package let endTs: Int
    package let sport: String
    package let source: String
    package let durationS: Double?
    package let energyKcal: Double?
    package let avgHr: Int?
    package let maxHr: Int?
    package let strain: Double?
    package let distanceM: Double?
    package let zonesJSON: String?
    package let notes: String?
    package let routePolyline: String?
    package let steps: Int?
}

package struct StoreHrTimedRow: Codable, Sendable, Equatable {
    package let ts: Int
    package let bpm: Int
    package let tsSource: String
    package let recvMs: Int64?
    package let alt: Bool
}

package struct StoreHrBucket: Codable, Sendable, Equatable {
    package let bucket: Int
    package let avgBpm: Double
    package let minBpm: Double
    package let maxBpm: Double
}

package struct StoreScoreInputProvenanceRow: Codable, Sendable, Equatable {
    package let deviceId: String
    package let day: String
    package let key: String
    package let sourceId: String
}

package struct StoreSleepEpoch: Codable, Sendable, Equatable {
    package let start: Int
    package let end: Int
}

package struct StorePushCapabilities: Codable, Sendable, Equatable {
    package let append: Bool
    package let mutable: Bool
}

package struct StorePushDeviceSummary: Codable, Sendable, Equatable {
    package let deviceId: String
    package let capabilities: StorePushCapabilities
}

package struct StorePushWindow: Codable, Sendable, Equatable {
    package let fromDay: String?
    package let toDay: String?
    package let startTsInclusive: Int?
    package let endTsExclusive: Int?
}

package struct StoreAppendPayload: Codable, Sendable, Equatable {
    package let rowId: Int64
    package let key: String
    package let data: String
}

package struct StoreMutablePayload: Codable, Sendable, Equatable {
    package let key: String
    package let data: String
}

// MARK: - Store requests and replies

package struct AnalysisFingerprintRequest: Decodable, Sendable, Equatable {}
package typealias AnalysisFingerprintReply = StoreReply<String>

package struct AppleDailyRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias AppleDailyReply = StoreReply<[StoreAppleDaily]>

package struct AppleDailyCountRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias AppleDailyCountReply = StoreReply<Int>

package struct BatteryReadingsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias BatteryReadingsReply = StoreReply<[AndroidBatterySample]>

package struct BatterySamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias BatterySamplesReply = StoreReply<[AndroidBatterySample]>

package struct ClearCoachMessagesRequest: Decodable, Sendable, Equatable {}
package typealias ClearCoachMessagesReply = StoreReply<ChangeReceipt>

package struct CommitHealthConnectWakeDayRequest: Decodable, Sendable, Equatable {
    package let metric: StoreDailyMetric
    package let sessions: [StoreSleepSession]
}
package typealias CommitHealthConnectWakeDayReply = StoreReply<Bool>

package struct CountBatteryRequest: Decodable, Sendable, Equatable {}
package typealias CountBatteryReply = StoreReply<Int>

package struct CountEcgWaveformRequest: Decodable, Sendable, Equatable {}
package typealias CountEcgWaveformReply = StoreReply<Int>

package struct CountEventsRequest: Decodable, Sendable, Equatable {}
package typealias CountEventsReply = StoreReply<Int>

package struct CountGravityRequest: Decodable, Sendable, Equatable {}
package typealias CountGravityReply = StoreReply<Int>

package struct CountHrRequest: Decodable, Sendable, Equatable {}
package typealias CountHrReply = StoreReply<Int>

package struct CountHrInWindowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias CountHrInWindowReply = StoreReply<Int>

package struct CountPpgHrRequest: Decodable, Sendable, Equatable {}
package typealias CountPpgHrReply = StoreReply<Int>

package struct CountPpgWaveformRequest: Decodable, Sendable, Equatable {}
package typealias CountPpgWaveformReply = StoreReply<Int>

package struct CountRespRequest: Decodable, Sendable, Equatable {}
package typealias CountRespReply = StoreReply<Int>

package struct CountRrRequest: Decodable, Sendable, Equatable {}
package typealias CountRrReply = StoreReply<Int>

package struct CountSkinTempRequest: Decodable, Sendable, Equatable {}
package typealias CountSkinTempReply = StoreReply<Int>

package struct CountSleepStateRequest: Decodable, Sendable, Equatable {}
package typealias CountSleepStateReply = StoreReply<Int>

package struct CountSpo2Request: Decodable, Sendable, Equatable {}
package typealias CountSpo2Reply = StoreReply<Int>

package struct CountStepsRequest: Decodable, Sendable, Equatable {}
package typealias CountStepsReply = StoreReply<Int>

package struct CountV18AuxRequest: Decodable, Sendable, Equatable {}
package typealias CountV18AuxReply = StoreReply<Int>

package struct DailyMetricDaysRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let days: [CivilDate]
}
package typealias DailyMetricDaysReply = StoreReply<[String]>

package struct DailyMetricDeviceIdsRequest: Decodable, Sendable, Equatable {}
package typealias DailyMetricDeviceIdsReply = StoreReply<[String]>

package struct DailyMetricsRangeRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias DailyMetricsRangeReply = StoreReply<[StoreDailyMetric]>

package struct DailyMetricsRangeFlowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias DailyMetricsRangeFlowReply = StoreReply<[StoreDailyMetric]>

package struct DayOwnerRequest: Decodable, Sendable, Equatable {
    package let day: CivilDate
}
package typealias DayOwnerReply = StoreReply<StoreDayOwnershipRow?>

package struct DayStreamFingerprintRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias DayStreamFingerprintReply = StoreReply<String>

package struct DaysRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias DaysReply = StoreReply<[StoreDailyMetric]>

package struct DaysCountRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias DaysCountReply = StoreReply<Int>

package struct DaysFlowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias DaysFlowReply = StoreReply<[StoreDailyMetric]>

package struct DeleteDailyMetricsInRangeRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias DeleteDailyMetricsInRangeReply = StoreReply<ChangeReceipt>

package struct DeleteDismissedSleepRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
}
package typealias DeleteDismissedSleepReply = StoreReply<ChangeReceipt>

package struct DeleteLabMarkerRawRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias DeleteLabMarkerRawReply = StoreReply<ChangeReceipt>

package struct DeleteMetricSeriesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let key: String
}
package typealias DeleteMetricSeriesReply = StoreReply<ChangeReceipt>

package struct DeleteMetricSeriesKeyInRangeRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
    package let key: String
}
package typealias DeleteMetricSeriesKeyInRangeReply = StoreReply<ChangeReceipt>

package struct DeleteMetricSeriesPointRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let day: CivilDate
    package let key: String
}
package typealias DeleteMetricSeriesPointReply = StoreReply<ChangeReceipt>

package struct DeleteScoreInputProvenanceInRangeRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias DeleteScoreInputProvenanceInRangeReply = StoreReply<ChangeReceipt>

package struct DeleteSleepRequest: Decodable, Sendable, Equatable {
    package let night: NightRef
}
package typealias DeleteSleepReply = StoreReply<[StoreSleepSession]>

package struct DeleteSleepSessionRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
}
package typealias DeleteSleepSessionReply = StoreReply<ChangeReceipt>

package struct DeleteWorkoutByKeyRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
    package let sport: String
}
package typealias DeleteWorkoutByKeyReply = StoreReply<ChangeReceipt>

package struct DeviceRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias DeviceReply = StoreReply<StoreDeviceRow?>

package struct DismissedSleepsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias DismissedSleepsReply = StoreReply<[StoreDismissedSleep]>

package struct DismissedWorkoutsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias DismissedWorkoutsReply = StoreReply<[StoreDismissedWorkout]>

package struct DistinctQuestionsRequest: Decodable, Sendable, Equatable {
    package let devices: [String]
}
package typealias DistinctQuestionsReply = StoreReply<[String]>

package struct EditedSleepSessionsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias EditedSleepSessionsReply = StoreReply<[StoreSleepSession]>

package struct EditedSleepSessionsFlowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias EditedSleepSessionsFlowReply = StoreReply<[StoreSleepSession]>

package struct EventsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias EventsReply = StoreReply<[AndroidEventRow]>

package struct EventsByKindRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let kind: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias EventsByKindReply = StoreReply<[AndroidEventRow]>

package struct FirstRecordedRrTsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias FirstRecordedRrTsReply = StoreReply<Int?>

package struct FirstScorableWhoop5RrTsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias FirstScorableWhoop5RrTsReply = StoreReply<Int?>

package struct FirstStepTimestampRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let onset: Int
    package let endExclusive: Int
}
package typealias FirstStepTimestampReply = StoreReply<Int?>

package struct GravitySamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias GravitySamplesReply = StoreReply<[AndroidGravitySample]>

package struct GravityWitnessInWindowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias GravityWitnessInWindowReply = StoreReply<StoreGravityWitness>

package struct HasFoodLogsRequest: Decodable, Sendable, Equatable {}
package typealias HasFoodLogsReply = StoreReply<Bool>

package struct HasHrInWindowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias HasHrInWindowReply = StoreReply<Bool>

package struct HasStepActivityClassesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let onset: Int
    package let endExclusive: Int
}
package typealias HasStepActivityClassesReply = StoreReply<Bool>

package struct HasWhoop4HistoricalRrSourceRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias HasWhoop4HistoricalRrSourceReply = StoreReply<Bool>

package struct HasWhoop5RrSourceRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias HasWhoop5RrSourceReply = StoreReply<Bool>

package struct HideDismissedSleepFromManagementRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
}
package typealias HideDismissedSleepFromManagementReply = StoreReply<Int>

package struct HrBucketsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let bucketSeconds: Int
}
package typealias HrBucketsReply = StoreReply<[StoreHrBucket]>

package struct HrDifferingSecondsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias HrDifferingSecondsReply = StoreReply<Int>

package struct HrSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias HrSamplesReply = StoreReply<[AndroidHrSample]>

package struct HrTimedRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias HrTimedReply = StoreReply<[StoreHrTimedRow]>

package struct HrWindowStatsRequest: Decodable, Sendable, Equatable {
    package let primaryId: String
    package let secondaryId: String
    package let from: Int
    package let to: Int
}
package typealias HrWindowStatsReply = StoreReply<StoreHrWindowStats>

package struct InsertCoachMessagesRawRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreCoachMessageRow]
}
package typealias InsertCoachMessagesRawReply = StoreReply<ChangeReceipt>

package struct InsertLabMarkersRawRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreLabMarkerRow]
}
package typealias InsertLabMarkersRawReply = StoreReply<ChangeReceipt>

package struct InsertSleepSessionRequest: Decodable, Sendable, Equatable {
    package let row: StoreSleepSession
}
package typealias InsertSleepSessionReply = StoreReply<Int>

package struct JournalRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias JournalReply = StoreReply<[StoreJournalEntry]>

package struct LabMarkerByIdRequest: Decodable, Sendable, Equatable {
    package let id: String
}
package typealias LabMarkerByIdReply = StoreReply<StoreLabMarkerRow?>

package struct LabMarkersByCategoryRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let category: String
}
package typealias LabMarkersByCategoryReply = StoreReply<[StoreLabMarkerRow]>

package struct LabMarkersByKeyRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let markerKey: String
}
package typealias LabMarkersByKeyReply = StoreReply<[StoreLabMarkerRow]>

package struct LastStepTimestampRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let onset: Int
    package let endExclusive: Int
}
package typealias LastStepTimestampReply = StoreReply<Int?>

package struct LatestBatteryRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias LatestBatteryReply = StoreReply<AndroidBatterySample?>

package struct LatestHrRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias LatestHrReply = StoreReply<AndroidHrSample?>

package struct LatestHrSampleTsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias LatestHrSampleTsReply = StoreReply<Int?>

package struct LatestMetricSeriesRowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let key: String
}
package typealias LatestMetricSeriesRowReply = StoreReply<StoreMetricSeriesRow?>

package struct LatestNumericForCellRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let markerKey: String
    package let day: CivilDate
}
package typealias LatestNumericForCellReply = StoreReply<Double?>

package struct LegacyHydrationInputsRequest: Decodable, Sendable, Equatable {}
package typealias LegacyHydrationInputsReply = StoreReply<[StoreMetricSeriesRow]>

package struct LegacyJournalInputsRequest: Decodable, Sendable, Equatable {}
package typealias LegacyJournalInputsReply = StoreReply<[StoreJournalEntry]>

package struct LegacyWhoop5RrWithheldRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias LegacyWhoop5RrWithheldReply = StoreReply<Bool>

package struct MarkerKeysPresentRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias MarkerKeysPresentReply = StoreReply<[String]>

package struct MaxHrTsRequest: Decodable, Sendable, Equatable {}
package typealias MaxHrTsReply = StoreReply<Int>

package struct MaxHrTsInWindowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias MaxHrTsInWindowReply = StoreReply<Int>

package struct MetricKeysRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias MetricKeysReply = StoreReply<[String]>

package struct MetricSeriesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let key: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias MetricSeriesReply = StoreReply<[StoreMetricSeriesRow]>

package struct MetricSeriesCountRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
}
package typealias MetricSeriesCountReply = StoreReply<Int>

package struct MetricSeriesFlowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let key: String
    package let from: CivilDate
    package let to: CivilDate
}
package typealias MetricSeriesFlowReply = StoreReply<[StoreMetricSeriesRow]>

package struct MetricSeriesKeyCountRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let key: String
}
package typealias MetricSeriesKeyCountReply = StoreReply<Int>

package struct MotionNightEpochsRequest: Decodable, Sendable, Equatable {
    package let owner: String
    package let day: CivilDate
    package let zone: String
}
package typealias MotionNightEpochsReply = StoreReply<[StoreSleepEpoch]>

package struct PpgHrSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias PpgHrSamplesReply = StoreReply<[AndroidPpgHrSample]>

package struct PpgWaveformSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias PpgWaveformSamplesReply = StoreReply<[AndroidPpgWaveformSampleEntity]>

package struct PushDevicesRequest: Decodable, Sendable, Equatable {
    package let capabilities: StorePushCapabilities
}
package typealias PushDevicesReply = StoreReply<[StorePushDeviceSummary]>

package struct PushPageRequest: Decodable, Sendable, Equatable {
    package let table: StorePushAppendTable
    package let device: String
    package let after: Int64
    package let limit: Int
}
package typealias PushPageReply = StoreReply<[StoreAppendPayload]>

package struct PushRecordRequest: Decodable, Sendable, Equatable {
    package let table: StorePushAppendTable
    package let device: String
    package let rowId: Int64
}
package typealias PushRecordReply = StoreReply<StoreAppendPayload?>

package struct PushWindowRequest: Decodable, Sendable, Equatable {
    package let table: StorePushMutableTable
    package let device: String
    package let window: StorePushWindow
    package let limit: Int
}
package typealias PushWindowReply = StoreReply<[StoreMutablePayload]>

package struct RawHrSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias RawHrSamplesReply = StoreReply<[AndroidHrSample]>

package struct RawRrIntervalsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias RawRrIntervalsReply = StoreReply<[AndroidRrInterval]>

package struct RawSampleCountsByDeviceRequest: Decodable, Sendable, Equatable {
    package let from: Int
    package let to: Int
}
package typealias RawSampleCountsByDeviceReply = StoreReply<[StoreDeviceSampleCount]>

package struct ReassignAppleDailyRequest: Decodable, Sendable, Equatable {
    package let from: String
    package let to: String
}
package typealias ReassignAppleDailyReply = StoreReply<ChangeReceipt>

package struct ReassignWorkoutsBySourceRequest: Decodable, Sendable, Equatable {
    package let from: String
    package let to: String
    package let source: String
}
package typealias ReassignWorkoutsBySourceReply = StoreReply<ChangeReceipt>

package struct RecentDaysFlowRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let limit: Int
}
package typealias RecentDaysFlowReply = StoreReply<[StoreDailyMetric]>

package struct RecentLiveSessionsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let limit: Int
}
package typealias RecentLiveSessionsReply = StoreReply<[StoreLiveSessionRow]>

package struct RespSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias RespSamplesReply = StoreReply<[AndroidRespSample]>

package struct RrIntervalsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias RrIntervalsReply = StoreReply<[AndroidRrInterval]>

package struct RrTimedRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias RrTimedReply = StoreReply<[StoreRrTimedRow]>

package struct ScoreInputSourceRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let day: CivilDate
    package let key: String
}
package typealias ScoreInputSourceReply = StoreReply<String?>

package struct SessionMotionJsonRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let sessionStart: Int
}
package typealias SessionMotionJsonReply = StoreReply<String?>

package struct SessionSleepStateJsonRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let sessionStart: Int
}
package typealias SessionSleepStateJsonReply = StoreReply<String?>

package struct SetDayOwnerRequest: Decodable, Sendable, Equatable {
    package let row: StoreDayOwnershipRow
}
package typealias SetDayOwnerReply = StoreReply<ChangeReceipt>

package struct SkinTempSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias SkinTempSamplesReply = StoreReply<[AndroidSkinTempSample]>

package struct SleepSessionRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
}
package typealias SleepSessionReply = StoreReply<StoreSleepSession?>

package struct SleepSessionsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias SleepSessionsReply = StoreReply<[StoreSleepSession]>

package struct SleepStateSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias SleepStateSamplesReply = StoreReply<[AndroidSleepStateSampleEntity]>

package struct Spo2SamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias Spo2SamplesReply = StoreReply<[AndroidSpo2Sample]>

package struct StepSampleBeforeRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let onset: Int
}
package typealias StepSampleBeforeReply = StoreReply<AndroidStepSample?>

package struct StepSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias StepSamplesReply = StoreReply<[AndroidStepSample]>

package struct StepSamplesPageRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let afterExclusive: Int
    package let endExclusive: Int
    package let limit: Int
}
package typealias StepSamplesPageReply = StoreReply<[AndroidStepSample]>

package struct StreamPresenceRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias StreamPresenceReply = StoreReply<StoreStreamPresence>

package struct SumWorkoutStepsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias SumWorkoutStepsReply = StoreReply<Int>

package struct UndoDeleteSleepSessionRequest: Decodable, Sendable, Equatable {
    package let session: StoreSleepSession
}
package typealias UndoDeleteSleepSessionReply = StoreReply<ChangeReceipt>

package struct UpdateSessionMotionRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let sessionStart: Int
    package let json: String?
}
package typealias UpdateSessionMotionReply = StoreReply<Int>

package struct UpdateSessionSleepStateRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let sessionStart: Int
    package let json: String?
}
package typealias UpdateSessionSleepStateReply = StoreReply<Int>

package struct UpdateSleepSessionRequest: Decodable, Sendable, Equatable {
    package let row: StoreSleepSession
}
package typealias UpdateSleepSessionReply = StoreReply<Int>

package struct UpsertAppleDailyRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreAppleDaily]
}
package typealias UpsertAppleDailyReply = StoreReply<ChangeReceipt>

package struct UpsertDailyMetricsRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreDailyMetric]
}
package typealias UpsertDailyMetricsReply = StoreReply<ChangeReceipt>

package struct UpsertDeviceRequest: Decodable, Sendable, Equatable {
    package let device: StoreDeviceRow
}
package typealias UpsertDeviceReply = StoreReply<ChangeReceipt>

package struct UpsertMetricSeriesRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreMetricSeriesRow]
}
package typealias UpsertMetricSeriesReply = StoreReply<ChangeReceipt>

package struct UpsertScoreInputProvenanceRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreScoreInputProvenanceRow]
}
package typealias UpsertScoreInputProvenanceReply = StoreReply<ChangeReceipt>

package struct UpsertSleepSessionsRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreSleepSession]
}
package typealias UpsertSleepSessionsReply = StoreReply<ChangeReceipt>

package struct UpsertWorkoutsRequest: Decodable, Sendable, Equatable {
    package let rows: [StoreWorkoutRow]
    package let replacingHealthConnectTitles: [WhoopStore.StorePortWorkoutWrite]?
}
package typealias UpsertWorkoutsReply = StoreReply<ChangeReceipt>

package struct V18AuxSamplesRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias V18AuxSamplesReply = StoreReply<[AndroidV18AuxSampleEntity]>

package struct Whoop4RrIntervalsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias Whoop4RrIntervalsReply = StoreReply<[AndroidRrInterval]>

package struct Whoop5RrIntervalsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias Whoop5RrIntervalsReply = StoreReply<[AndroidRrInterval]>

package struct WorkoutOccupiedRequest: Decodable, Sendable, Equatable {
    package let owner: String
    package let start: Int
    package let sport: String
    package let track: StoreActivityTrack
    package let detectedStart: Int
    package let generation: Int64
}
package typealias WorkoutOccupiedReply = StoreReply<Bool>

package struct WorkoutsRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
    package let limit: Int
}
package typealias WorkoutsReply = StoreReply<[StoreWorkoutRow]>

package struct WorkoutsCountRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let from: Int
    package let to: Int
}
package typealias WorkoutsCountReply = StoreReply<Int>

package struct WorkoutsPageRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let afterTs: Int
    package let afterSport: String
    package let to: Int
    package let limit: Int
}
package typealias WorkoutsPageReply = StoreReply<[StoreWorkoutRow]>

package struct DismissDetectedRequest: Decodable, Sendable, Equatable {
    package let deviceId: String
    package let startTs: Int
    package let sport: String
    package let dismissedAt: Int
}

// MARK: - Admitted reads and writes

extension CoreStorePort {
    private func read<Value: Sendable & Equatable & Encodable>(
        _ body: @escaping @Sendable (Database) throws -> Value
    ) async -> Result<StoreReply<Value>, CoreStoreError> {
        await perform { StoreReply(value: try await store.asyncReadResult(body).get()) }
    }

    private func hydrated<Value: Sendable & Equatable & Encodable>(
        _ body: () async throws -> Value
    ) async -> Result<StoreReply<Value>, CoreStoreError> {
        await perform {
            let value = try await body()
            try Task.checkCancellation()
            return StoreReply(value: value)
        }
    }

    private func storeWrite<Value: Sendable & Equatable & Encodable>(
        _ body: () async throws -> Value
    ) async -> Result<StoreReply<Value>, CoreStoreError> {
        await perform {
            try Task.checkCancellation()
            let value = try await body()
            try Task.checkCancellation()
            return StoreReply(value: value)
        }
    }

    private static func day(_ value: String) throws -> CivilDate {
        guard let day = CivilDate(iso: value) else { throw CoreStoreError.invalidArgument("Invalid day") }
        return day
    }

    private static func identifier(_ value: String) throws {
        guard !value.isEmpty, !value.utf8.contains(0),
              value == value.trimmingCharacters(in: .whitespacesAndNewlines)
        else { throw CoreStoreError.invalidArgument("Invalid identifier") }
    }

    package func analysisFingerprint(_ request: AnalysisFingerprintRequest) async -> Result<AnalysisFingerprintReply, CoreStoreError> {
        await hydrated {
            return try await store.analysisFingerprint()
        }
    }

    package func countGravity(_ request: CountGravityRequest) async -> Result<CountGravityReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().gravity
        }
    }

    package func countHr(_ request: CountHrRequest) async -> Result<CountHrReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().hr
        }
    }

    package func countHrInWindow(_ request: CountHrInWindowRequest) async -> Result<CountHrInWindowReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hrFingerprint(deviceId: request.deviceId, from: request.from, to: request.to).count
        }
    }

    package func countRr(_ request: CountRrRequest) async -> Result<CountRrReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().rr
        }
    }

    package func countSkinTemp(_ request: CountSkinTempRequest) async -> Result<CountSkinTempReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().skinTemp
        }
    }

    package func countSleepState(_ request: CountSleepStateRequest) async -> Result<CountSleepStateReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().sleepState
        }
    }

    package func countSteps(_ request: CountStepsRequest) async -> Result<CountStepsReply, CoreStoreError> {
        await hydrated {
            return try await store.daoStorageCounts().steps
        }
    }

    package func dayStreamFingerprint(_ request: DayStreamFingerprintRequest) async -> Result<DayStreamFingerprintReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.dayStreamFingerprint(deviceId: request.deviceId, from: request.from, to: request.to)
        }
    }

    package func firstRecordedRrTs(_ request: FirstRecordedRrTsRequest) async -> Result<FirstRecordedRrTsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.firstRecordedRRTimestamp(deviceId: request.deviceId)
        }
    }

    package func firstScorableWhoop5RrTs(_ request: FirstScorableWhoop5RrTsRequest) async -> Result<FirstScorableWhoop5RrTsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.firstLabelledWhoop5RRTimestamp(deviceId: request.deviceId)
        }
    }

    package func firstStepTimestamp(_ request: FirstStepTimestampRequest) async -> Result<FirstStepTimestampReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.stepTimestampCoverage(deviceId: request.deviceId, from: request.onset, to: request.endExclusive).first
        }
    }

    package func gravitySamples(_ request: GravitySamplesRequest) async -> Result<GravitySamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoGravitySamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                AndroidGravitySample(deviceId: request.deviceId, ts: $0.ts, x: $0.x, y: $0.y, z: $0.z,
                                   synced: $0.synced, dynAccel: $0.dynAccel)
            }
        }
    }

    package func gravityWitnessInWindow(_ request: GravityWitnessInWindowRequest) async -> Result<GravityWitnessInWindowReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            let fp = try await store.gravityFingerprint(deviceId: request.deviceId, from: request.from, to: request.to)
            return StoreGravityWitness(c: fp.count, m: fp.maxTs)
        }
    }

    package func hasHrInWindow(_ request: HasHrInWindowRequest) async -> Result<HasHrInWindowReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hasHrInWindow(deviceId: request.deviceId, from: request.from, to: request.to)
        }
    }

    package func hasStepActivityClasses(_ request: HasStepActivityClassesRequest) async -> Result<HasStepActivityClassesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hasStepActivityClasses(deviceId: request.deviceId, from: request.onset, to: request.endExclusive)
        }
    }

    package func hasWhoop4HistoricalRrSource(_ request: HasWhoop4HistoricalRrSourceRequest) async -> Result<HasWhoop4HistoricalRrSourceReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.daoHasWhoop4HistoricalRrSource(deviceId: request.deviceId)
        }
    }

    package func hasWhoop5RrSource(_ request: HasWhoop5RrSourceRequest) async -> Result<HasWhoop5RrSourceReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.daoHasWhoop5RrSource(deviceId: request.deviceId)
        }
    }

    package func hrBuckets(_ request: HrBucketsRequest) async -> Result<HrBucketsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hrBuckets(deviceId: request.deviceId, from: request.from, to: request.to, bucketSeconds: max(1, request.bucketSeconds)).map {
                StoreHrBucket(bucket: $0.ts, avgBpm: $0.bpm, minBpm: $0.minBpm, maxBpm: $0.maxBpm)
            }
        }
    }

    package func hrDifferingSeconds(_ request: HrDifferingSecondsRequest) async -> Result<HrDifferingSecondsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hrDifferingSeconds(deviceId: request.deviceId, from: request.from, to: request.to)
        }
    }

    package func hrSamples(_ request: HrSamplesRequest) async -> Result<HrSamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoHrSamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, includePpg: true).map {
                AndroidHrSample(deviceId: request.deviceId, ts: $0.ts, bpm: $0.bpm, synced: $0.synced)
            }
        }
    }

    package func hrTimed(_ request: HrTimedRequest) async -> Result<HrTimedReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoHrTimed(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                StoreHrTimedRow(ts: $0.ts, bpm: $0.bpm, tsSource: $0.tsSource, recvMs: $0.recvMs, alt: $0.alt == 1)
            }
        }
    }

    package func hrWindowStats(_ request: HrWindowStatsRequest) async -> Result<HrWindowStatsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.primaryId)
            try Self.identifier(request.secondaryId)
            let stats = try await store.hrWindowStats(primaryId: request.primaryId, secondaryId: request.secondaryId,
                                                      from: request.from, to: request.to)
            return StoreHrWindowStats(n: stats.n, avg: stats.avg, max: stats.max)
        }
    }

    package func lastStepTimestamp(_ request: LastStepTimestampRequest) async -> Result<LastStepTimestampReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.stepTimestampCoverage(deviceId: request.deviceId, from: request.onset, to: request.endExclusive).last
        }
    }

    package func latestHr(_ request: LatestHrRequest) async -> Result<LatestHrReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.daoLatestHr(deviceId: request.deviceId).map {
                AndroidHrSample(deviceId: request.deviceId, ts: $0.ts, bpm: $0.bpm, synced: $0.synced)
            }
        }
    }

    package func latestHrSampleTs(_ request: LatestHrSampleTsRequest) async -> Result<LatestHrSampleTsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.latestHRSampleTs(deviceId: request.deviceId)
        }
    }

    package func legacyWhoop5RrWithheld(_ request: LegacyWhoop5RrWithheldRequest) async -> Result<LegacyWhoop5RrWithheldReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.daoLegacyWhoop5RrWithheld(deviceId: request.deviceId, from: request.from, to: request.to)
        }
    }

    package func maxHrTs(_ request: MaxHrTsRequest) async -> Result<MaxHrTsReply, CoreStoreError> {
        await hydrated {
            return try await store.hrFingerprint().maxTs
        }
    }

    package func maxHrTsInWindow(_ request: MaxHrTsInWindowRequest) async -> Result<MaxHrTsInWindowReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.hrFingerprint(deviceId: request.deviceId, from: request.from, to: request.to).maxTs
        }
    }

    package func rawHrSamples(_ request: RawHrSamplesRequest) async -> Result<RawHrSamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoHrSamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, includePpg: false).map {
                AndroidHrSample(deviceId: request.deviceId, ts: $0.ts, bpm: $0.bpm, synced: $0.synced)
            }
        }
    }

    package func rawRrIntervals(_ request: RawRrIntervalsRequest) async -> Result<RawRrIntervalsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoRrIntervals(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, mode: "raw").map {
                AndroidRrInterval(deviceId: request.deviceId, ts: $0.ts, rrMs: $0.rrMs, seq: $0.seq, synced: $0.synced,
                                ord: $0.ord, srcChannel: $0.srcChannel, tsSuspect: $0.tsSuspect)
            }
        }
    }

    package func rawSampleCountsByDevice(_ request: RawSampleCountsByDeviceRequest) async -> Result<RawSampleCountsByDeviceReply, CoreStoreError> {
        await hydrated {
            return try await store.rawSampleCountsByDevice(from: request.from, to: request.to).map {
                StoreDeviceSampleCount(deviceId: $0.0, total: $0.1)
            }
        }
    }

    package func rrIntervals(_ request: RrIntervalsRequest) async -> Result<RrIntervalsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoRrIntervals(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, mode: "scored").map {
                AndroidRrInterval(deviceId: request.deviceId, ts: $0.ts, rrMs: $0.rrMs, seq: $0.seq, synced: $0.synced,
                                ord: $0.ord, srcChannel: $0.srcChannel, tsSuspect: $0.tsSuspect)
            }
        }
    }

    package func rrTimed(_ request: RrTimedRequest) async -> Result<RrTimedReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoRrTimed(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                StoreRrTimedRow(ts: $0.ts, rrMs: $0.rrMs, tsSource: $0.tsSource, recvMs: $0.recvMs)
            }
        }
    }

    package func skinTempSamples(_ request: SkinTempSamplesRequest) async -> Result<SkinTempSamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoSkinTempSamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                AndroidSkinTempSample(deviceId: request.deviceId, ts: $0.ts, raw: $0.raw, synced: $0.synced,
                                    aux1Raw: $0.aux1Raw, aux2Raw: $0.aux2Raw)
            }
        }
    }

    package func sleepStateSamples(_ request: SleepStateSamplesRequest) async -> Result<SleepStateSamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.sleepStateSamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                AndroidSleepStateSampleEntity(deviceId: request.deviceId, ts: $0.ts, state: $0.state, rawByte: $0.rawByte)
            }
        }
    }

    package func stepSampleBefore(_ request: StepSampleBeforeRequest) async -> Result<StepSampleBeforeReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            return try await store.stepSampleBefore(deviceId: request.deviceId, before: request.onset).map {
                AndroidStepSample(deviceId: request.deviceId, ts: $0.ts, counter: $0.counter, activityClass: $0.activityClass, synced: 0)
            }
        }
    }

    package func stepSamples(_ request: StepSamplesRequest) async -> Result<StepSamplesReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.stepSamples(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit).map {
                AndroidStepSample(deviceId: request.deviceId, ts: $0.ts, counter: $0.counter, activityClass: $0.activityClass, synced: 0)
            }
        }
    }

    package func stepSamplesPage(_ request: StepSamplesPageRequest) async -> Result<StepSamplesPageReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.stepSamplesPage(deviceId: request.deviceId, afterExclusive: request.afterExclusive,
                                         endExclusive: request.endExclusive, limit: request.limit).map {
                AndroidStepSample(deviceId: request.deviceId, ts: $0.ts, counter: $0.counter, activityClass: $0.activityClass, synced: 0)
            }
        }
    }

    package func streamPresence(_ request: StreamPresenceRequest) async -> Result<StreamPresenceReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            let presence = try await store.streamPresence(deviceId: request.deviceId, from: request.from, to: request.to)
            return StoreStreamPresence(hr: presence.hr, rr: presence.rr, gravity: presence.gravity, steps: presence.steps)
        }
    }

    package func whoop4RrIntervals(_ request: Whoop4RrIntervalsRequest) async -> Result<Whoop4RrIntervalsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoRrIntervals(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, mode: "whoop4").map {
                AndroidRrInterval(deviceId: request.deviceId, ts: $0.ts, rrMs: $0.rrMs, seq: $0.seq, synced: $0.synced,
                                ord: $0.ord, srcChannel: $0.srcChannel, tsSuspect: $0.tsSuspect)
            }
        }
    }

    package func whoop5RrIntervals(_ request: Whoop5RrIntervalsRequest) async -> Result<Whoop5RrIntervalsReply, CoreStoreError> {
        await hydrated {
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try await store.daoRrIntervals(deviceId: request.deviceId, from: request.from, to: request.to, limit: request.limit, mode: "whoop5").map {
                AndroidRrInterval(deviceId: request.deviceId, ts: $0.ts, rrMs: $0.rrMs, seq: $0.seq, synced: $0.synced,
                                ord: $0.ord, srcChannel: $0.srcChannel, tsSuspect: $0.tsSuspect)
            }
        }
    }

    // Fixed projections read inside one store snapshot.

    package func appleDaily(_ request: AppleDailyRequest) async -> Result<AppleDailyReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreAppleDaily.fetchAll(db, sql: "SELECT * FROM appleDaily WHERE deviceId = ? AND day >= ? AND day <= ? ORDER BY day ASC",
                arguments: [request.deviceId, request.from.iso, request.to.iso])
        }
    }

    package func appleDailyCount(_ request: AppleDailyCountRequest) async -> Result<AppleDailyCountReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM appleDaily WHERE deviceId = ? AND day >= ? AND day <= ?",
                arguments: [request.deviceId, request.from.iso, request.to.iso]) ?? 0
        }
    }

    package func batteryReadings(_ request: BatteryReadingsRequest) async -> Result<BatteryReadingsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidBatterySample.fetchAll(db, sql: """
                SELECT * FROM (SELECT * FROM battery WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts DESC, source DESC LIMIT ?)
                ORDER BY ts ASC, source ASC
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func batterySamples(_ request: BatterySamplesRequest) async -> Result<BatterySamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidBatterySample.fetchAll(db, sql: """
                SELECT * FROM (SELECT * FROM battery WHERE deviceId = ? AND ts >= ? AND ts <= ? AND source <> 'std_2a19'
                ORDER BY ts DESC, CASE source WHEN 'battery_level_event' THEN 0 WHEN 'command_response' THEN 1 ELSE 2 END DESC LIMIT ?)
                ORDER BY ts ASC, CASE source WHEN 'battery_level_event' THEN 0 WHEN 'command_response' THEN 1 ELSE 2 END ASC
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func countBattery(_ request: CountBatteryRequest) async -> Result<CountBatteryReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM battery") ?? 0
        }
    }

    package func countEcgWaveform(_ request: CountEcgWaveformRequest) async -> Result<CountEcgWaveformReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ecgWaveformSample") ?? 0
        }
    }

    package func countEvents(_ request: CountEventsRequest) async -> Result<CountEventsReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM event") ?? 0
        }
    }

    package func countPpgHr(_ request: CountPpgHrRequest) async -> Result<CountPpgHrReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ppgHrSample") ?? 0
        }
    }

    package func countPpgWaveform(_ request: CountPpgWaveformRequest) async -> Result<CountPpgWaveformReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM ppgWaveformSample") ?? 0
        }
    }

    package func countResp(_ request: CountRespRequest) async -> Result<CountRespReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM respSample") ?? 0
        }
    }

    package func countSpo2(_ request: CountSpo2Request) async -> Result<CountSpo2Reply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM spo2Sample") ?? 0
        }
    }

    package func countV18Aux(_ request: CountV18AuxRequest) async -> Result<CountV18AuxReply, CoreStoreError> {
        await read { db in
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM v18AuxSample") ?? 0
        }
    }

    package func dailyMetricDeviceIds(_ request: DailyMetricDeviceIdsRequest) async -> Result<DailyMetricDeviceIdsReply, CoreStoreError> {
        await read { db in
            return try String.fetchAll(db, sql: "SELECT DISTINCT deviceId FROM dailyMetric")
        }
    }

    package func dailyMetricsRange(_ request: DailyMetricsRangeRequest) async -> Result<DailyMetricsRangeReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDailyMetric.fetchAll(db, sql: "SELECT * FROM dailyMetric WHERE deviceId = ? AND day >= ? AND day <= ? ORDER BY day ASC",
                arguments: [request.deviceId, request.from.iso, request.to.iso])
        }
    }

    package func dailyMetricsRangeFlow(_ request: DailyMetricsRangeFlowRequest) async -> Result<DailyMetricsRangeFlowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDailyMetric.fetchAll(db, sql: "SELECT * FROM dailyMetric WHERE deviceId = ? AND day >= ? AND day <= ? ORDER BY day ASC",
                arguments: [request.deviceId, request.from.iso, request.to.iso])
        }
    }

    package func dayOwner(_ request: DayOwnerRequest) async -> Result<DayOwnerReply, CoreStoreError> {
        await read { db in
            return try StoreDayOwnershipRow.fetchOne(db, sql: "SELECT * FROM dayOwnership WHERE day = ?",
                arguments: [request.day.iso])
        }
    }

    package func days(_ request: DaysRequest) async -> Result<DaysReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDailyMetric.fetchAll(db, sql: "SELECT * FROM dailyMetric WHERE deviceId = ? ORDER BY day ASC",
                arguments: [request.deviceId])
        }
    }

    package func daysCount(_ request: DaysCountRequest) async -> Result<DaysCountReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM dailyMetric WHERE deviceId = ?",
                arguments: [request.deviceId]) ?? 0
        }
    }

    package func daysFlow(_ request: DaysFlowRequest) async -> Result<DaysFlowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDailyMetric.fetchAll(db, sql: "SELECT * FROM dailyMetric WHERE deviceId = ? ORDER BY day ASC",
                arguments: [request.deviceId])
        }
    }

    package func device(_ request: DeviceRequest) async -> Result<DeviceReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.id)
            return try StoreDeviceRow.fetchOne(db, sql: "SELECT * FROM device WHERE id = ?",
                arguments: [request.id])
        }
    }

    package func dismissedSleeps(_ request: DismissedSleepsRequest) async -> Result<DismissedSleepsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDismissedSleep.fetchAll(db, sql: "SELECT * FROM dismissedSleep WHERE deviceId = ?",
                arguments: [request.deviceId])
        }
    }

    package func dismissedWorkouts(_ request: DismissedWorkoutsRequest) async -> Result<DismissedWorkoutsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreDismissedWorkout.fetchAll(db, sql: "SELECT * FROM dismissedWorkout WHERE deviceId = ?",
                arguments: [request.deviceId])
        }
    }

    package func editedSleepSessions(_ request: EditedSleepSessionsRequest) async -> Result<EditedSleepSessionsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreSleepSession.fetchAll(db, sql: "SELECT * FROM sleepSession WHERE deviceId = ? AND userEdited = 1 ORDER BY startTs ASC",
                arguments: [request.deviceId])
        }
    }

    package func editedSleepSessionsFlow(_ request: EditedSleepSessionsFlowRequest) async -> Result<EditedSleepSessionsFlowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreSleepSession.fetchAll(db, sql: "SELECT * FROM sleepSession WHERE deviceId = ? AND userEdited = 1 ORDER BY startTs ASC",
                arguments: [request.deviceId])
        }
    }

    package func events(_ request: EventsRequest) async -> Result<EventsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidEventRow.fetchAll(db, sql: """
                SELECT * FROM event WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC, kind ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func eventsByKind(_ request: EventsByKindRequest) async -> Result<EventsByKindReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidEventRow.fetchAll(db, sql: """
                SELECT * FROM event WHERE deviceId = ? AND kind = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.kind, request.from, request.to, request.limit])
        }
    }

    package func journal(_ request: JournalRequest) async -> Result<JournalReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreJournalEntry.fetchAll(db, sql: """
                SELECT * FROM journal WHERE deviceId = ? AND day >= ? AND day <= ?
                ORDER BY day ASC, question ASC
                """,
                arguments: [request.deviceId, request.from.iso, request.to.iso])
        }
    }

    package func labMarkerById(_ request: LabMarkerByIdRequest) async -> Result<LabMarkerByIdReply, CoreStoreError> {
        await read { db in
            return try StoreLabMarkerRow.fetchOne(db, sql: "SELECT * FROM labMarker WHERE id = ?",
                arguments: [request.id])
        }
    }

    package func labMarkersByCategory(_ request: LabMarkersByCategoryRequest) async -> Result<LabMarkersByCategoryReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreLabMarkerRow.fetchAll(db, sql: "SELECT * FROM labMarker WHERE deviceId = ? AND category = ? ORDER BY takenAt ASC",
                arguments: [request.deviceId, request.category])
        }
    }

    package func labMarkersByKey(_ request: LabMarkersByKeyRequest) async -> Result<LabMarkersByKeyReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreLabMarkerRow.fetchAll(db, sql: "SELECT * FROM labMarker WHERE deviceId = ? AND markerKey = ? ORDER BY takenAt ASC",
                arguments: [request.deviceId, request.markerKey])
        }
    }

    package func latestBattery(_ request: LatestBatteryRequest) async -> Result<LatestBatteryReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try AndroidBatterySample.fetchOne(db, sql: """
                SELECT * FROM battery WHERE deviceId = ? AND source <> 'std_2a19'
                ORDER BY ts DESC, CASE source WHEN 'battery_level_event' THEN 0 WHEN 'command_response' THEN 1 ELSE 2 END ASC LIMIT 1
                """,
                arguments: [request.deviceId])
        }
    }

    package func latestMetricSeriesRow(_ request: LatestMetricSeriesRowRequest) async -> Result<LatestMetricSeriesRowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            return try StoreMetricSeriesRow.fetchOne(db, sql: "SELECT * FROM metricSeries WHERE deviceId = ? AND key = ? ORDER BY day DESC LIMIT 1",
                arguments: [request.deviceId, request.key])
        }
    }

    package func latestNumericForCell(_ request: LatestNumericForCellRequest) async -> Result<LatestNumericForCellReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Double.fetchOne(db, sql: """
                SELECT value FROM labMarker WHERE deviceId = ? AND markerKey = ? AND day = ? AND value IS NOT NULL
                ORDER BY takenAt DESC LIMIT 1
                """,
                arguments: [request.deviceId, request.markerKey, request.day.iso])
        }
    }

    package func legacyHydrationInputs(_ request: LegacyHydrationInputsRequest) async -> Result<LegacyHydrationInputsReply, CoreStoreError> {
        await read { db in
            return try StoreMetricSeriesRow.fetchAll(db, sql: """
                SELECT * FROM metricSeries WHERE deviceId = 'hydration' AND `key` IN ('hydration', 'hydrationImported')
                ORDER BY day, `key`
                """)
        }
    }

    package func legacyJournalInputs(_ request: LegacyJournalInputsRequest) async -> Result<LegacyJournalInputsReply, CoreStoreError> {
        await read { db in
            return try StoreJournalEntry.fetchAll(db, sql: "SELECT * FROM journal ORDER BY deviceId, day, question")
        }
    }

    package func markerKeysPresent(_ request: MarkerKeysPresentRequest) async -> Result<MarkerKeysPresentReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try String.fetchAll(db, sql: "SELECT DISTINCT markerKey FROM labMarker WHERE deviceId = ? ORDER BY markerKey ASC",
                arguments: [request.deviceId])
        }
    }

    package func metricKeys(_ request: MetricKeysRequest) async -> Result<MetricKeysReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try String.fetchAll(db, sql: "SELECT DISTINCT key FROM metricSeries WHERE deviceId = ? ORDER BY key ASC",
                arguments: [request.deviceId])
        }
    }

    package func metricSeries(_ request: MetricSeriesRequest) async -> Result<MetricSeriesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            return try StoreMetricSeriesRow.fetchAll(db, sql: """
                SELECT * FROM metricSeries WHERE deviceId = ? AND key = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """,
                arguments: [request.deviceId, request.key, request.from.iso, request.to.iso])
        }
    }

    package func metricSeriesCount(_ request: MetricSeriesCountRequest) async -> Result<MetricSeriesCountReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM metricSeries WHERE deviceId = ?",
                arguments: [request.deviceId]) ?? 0
        }
    }

    package func metricSeriesFlow(_ request: MetricSeriesFlowRequest) async -> Result<MetricSeriesFlowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            return try StoreMetricSeriesRow.fetchAll(db, sql: """
                SELECT * FROM metricSeries WHERE deviceId = ? AND key = ? AND day >= ? AND day <= ?
                ORDER BY day ASC
                """,
                arguments: [request.deviceId, request.key, request.from.iso, request.to.iso])
        }
    }

    package func metricSeriesKeyCount(_ request: MetricSeriesKeyCountRequest) async -> Result<MetricSeriesKeyCountReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM metricSeries WHERE deviceId = ? AND key = ?",
                arguments: [request.deviceId, request.key]) ?? 0
        }
    }

    package func ppgHrSamples(_ request: PpgHrSamplesRequest) async -> Result<PpgHrSamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidPpgHrSample.fetchAll(db, sql: """
                SELECT deviceId, ts, CAST(bpm AS INTEGER) AS bpm, conf, 0 AS synced FROM ppgHrSample WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func ppgWaveformSamples(_ request: PpgWaveformSamplesRequest) async -> Result<PpgWaveformSamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidPpgWaveformSampleEntity.fetchAll(db, sql: """
                SELECT * FROM ppgWaveformSample WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func recentDaysFlow(_ request: RecentDaysFlowRequest) async -> Result<RecentDaysFlowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try StoreDailyMetric.fetchAll(db, sql: "SELECT * FROM dailyMetric WHERE deviceId = ? ORDER BY day DESC LIMIT ?",
                arguments: [request.deviceId, request.limit])
        }
    }

    package func recentLiveSessions(_ request: RecentLiveSessionsRequest) async -> Result<RecentLiveSessionsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try StoreLiveSessionRow.fetchAll(db, sql: "SELECT * FROM liveSession WHERE deviceId = ? ORDER BY startTs DESC LIMIT ?",
                arguments: [request.deviceId, request.limit])
        }
    }

    package func respSamples(_ request: RespSamplesRequest) async -> Result<RespSamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidRespSample.fetchAll(db, sql: """
                SELECT * FROM respSample WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func scoreInputSource(_ request: ScoreInputSourceRequest) async -> Result<ScoreInputSourceReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            return try String.fetchOne(db, sql: "SELECT sourceId FROM scoreInputProvenance WHERE deviceId = ? AND day = ? AND key = ?",
                arguments: [request.deviceId, request.day.iso, request.key])
        }
    }

    package func sessionMotionJson(_ request: SessionMotionJsonRequest) async -> Result<SessionMotionJsonReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try String.fetchOne(db, sql: "SELECT motionJSON FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [request.deviceId, request.sessionStart])
        }
    }

    package func sessionSleepStateJson(_ request: SessionSleepStateJsonRequest) async -> Result<SessionSleepStateJsonReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try String.fetchOne(db, sql: "SELECT sleepStateJSON FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [request.deviceId, request.sessionStart])
        }
    }

    package func sleepSession(_ request: SleepSessionRequest) async -> Result<SleepSessionReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try StoreSleepSession.fetchOne(db, sql: "SELECT * FROM sleepSession WHERE deviceId = ? AND startTs = ?",
                arguments: [request.deviceId, request.startTs])
        }
    }

    package func sleepSessions(_ request: SleepSessionsRequest) async -> Result<SleepSessionsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try StoreSleepSession.fetchAll(db, sql: """
                SELECT * FROM sleepSession WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                ORDER BY startTs ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func spo2Samples(_ request: Spo2SamplesRequest) async -> Result<Spo2SamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidSpo2Sample.fetchAll(db, sql: """
                SELECT * FROM spo2Sample WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func sumWorkoutSteps(_ request: SumWorkoutStepsRequest) async -> Result<SumWorkoutStepsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Int.fetchOne(db, sql: """
                SELECT COALESCE(SUM(steps), 0) FROM workout WHERE deviceId = ? AND steps IS NOT NULL AND startTs >= ? AND startTs < ?
                """,
                arguments: [request.deviceId, request.from, request.to]) ?? 0
        }
    }

    package func v18AuxSamples(_ request: V18AuxSamplesRequest) async -> Result<V18AuxSamplesReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try AndroidV18AuxSampleEntity.fetchAll(db, sql: """
                SELECT * FROM v18AuxSample WHERE deviceId = ? AND ts >= ? AND ts <= ?
                ORDER BY ts ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func workouts(_ request: WorkoutsRequest) async -> Result<WorkoutsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try StoreWorkoutRow.fetchAll(db, sql: """
                SELECT * FROM workout WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                ORDER BY startTs ASC, sport ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.from, request.to, request.limit])
        }
    }

    package func workoutsCount(_ request: WorkoutsCountRequest) async -> Result<WorkoutsCountReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            return try Int.fetchOne(db, sql: "SELECT COUNT(*) FROM workout WHERE deviceId = ? AND startTs >= ? AND startTs <= ?",
                arguments: [request.deviceId, request.from, request.to]) ?? 0
        }
    }

    package func workoutsPage(_ request: WorkoutsPageRequest) async -> Result<WorkoutsPageReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard request.limit >= 0 else { throw CoreStoreError.invalidArgument("Invalid limit") }
            return try StoreWorkoutRow.fetchAll(db, sql: """
                SELECT * FROM workout WHERE deviceId = ? AND startTs >= ? AND startTs <= ?
                AND (startTs > ? OR (startTs = ? AND sport > ?))
                ORDER BY startTs ASC, sport ASC LIMIT ?
                """,
                arguments: [request.deviceId, request.afterTs, request.to, request.afterTs, request.afterTs, request.afterSport, request.limit])
        }
    }

    package func dailyMetricDays(_ request: DailyMetricDaysRequest) async -> Result<DailyMetricDaysReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.deviceId)
            guard !request.days.isEmpty else { return [] }
            let places = Array(repeating: "?", count: request.days.count).joined(separator: ",")
            return try String.fetchAll(db, sql: "SELECT day FROM dailyMetric WHERE deviceId = ? AND day IN (\(places))",
                                       arguments: StatementArguments([request.deviceId] + request.days.map(\.iso)))
        }
    }

    package func distinctQuestions(_ request: DistinctQuestionsRequest) async -> Result<DistinctQuestionsReply, CoreStoreError> {
        await read { db in
            let devices = Set(request.devices.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty })
            guard !devices.isEmpty else { return [] }
            let places = Array(repeating: "?", count: devices.count).joined(separator: ",")
            return try String.fetchAll(db, sql: "SELECT DISTINCT question FROM journal WHERE deviceId IN (\(places)) ORDER BY question",
                                       arguments: StatementArguments(Array(devices)))
        }
    }

    package func hasFoodLogs(_ request: HasFoodLogsRequest) async -> Result<HasFoodLogsReply, CoreStoreError> {
        await read { db in
            return try Bool.fetchOne(db, sql: "SELECT EXISTS(SELECT 1 FROM foodLogEntry)") == true
        }
    }

    package func workoutOccupied(_ request: WorkoutOccupiedRequest) async -> Result<WorkoutOccupiedReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.owner)
            try Self.identifier(request.sport)
            guard request.generation >= 0 else { throw CoreStoreError.incompatible("Stale reader") }
            return try Bool.fetchOne(db, sql: """
                SELECT EXISTS (
                    SELECT 1 FROM workout w
                    WHERE w.deviceId = CAST(? AS TEXT) AND w.startTs = ? AND w.sport = CAST(? AS TEXT)
                      AND (w.source != 'detected-confirmed' OR NOT EXISTS (
                        SELECT 1 FROM activitySuggestionAnswer a
                        WHERE a.track = ? AND a.candidateStartTs = ? AND a.workoutDeviceId = w.deviceId
                          AND a.workoutStartTs = w.startTs AND a.workoutSport = w.sport
                      )))
                """, arguments: [Data(request.owner.utf8), request.start, Data(request.sport.utf8),
                                 request.track.rawValue, request.detectedStart]) == true
        }
    }

    package func motionNightEpochs(_ request: MotionNightEpochsRequest) async -> Result<MotionNightEpochsReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.owner)
            guard let zone = TimeZone(identifier: request.zone) else { throw CoreStoreError.invalidArgument("Invalid zone") }
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone
            let parts = request.day.iso.split(separator: "-").compactMap { Int($0) }
            guard parts.count == 3,
                  let start = calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2])),
                  let bounds = calendar.dateInterval(of: .day, for: start)
            else { throw CoreStoreError.invalidArgument("Invalid day") }
            let stages = try String.fetchAll(db, sql: """
                SELECT stagesJSON FROM sleepSession
                WHERE deviceId IN (?, ?) AND endTs >= ? AND endTs < ? AND stagesJSON IS NOT NULL
                ORDER BY endTs, startTs, deviceId
                """, arguments: [DeviceOrigin.physicalId(from: request.owner), DeviceOrigin.computedId(for: request.owner),
                                 Int(bounds.start.timeIntervalSince1970), Int(bounds.end.timeIntervalSince1970)])
            var epochs: [StoreSleepEpoch] = []
            for json in stages where json.first(where: { !$0.isWhitespace }) == "[" {
                let entries = try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [Any] ?? []
                for case let entry as [String: Any] in entries {
                    guard let start = entry["start"] as? Int, let end = entry["end"] as? Int,
                          start > 0, end > start else { continue }
                    let stage = (entry["stage"] as? String)?.lowercased()
                    if stage != "wake", stage != "awake" { epochs.append(StoreSleepEpoch(start: start, end: end)) }
                }
            }
            return epochs
        }
    }
}

// MARK: - Push snapshots

private struct PushProjection {
    let table: String
    let key: [String]
    let data: [String]
    var booleans: Set<String> = []

    static func append(_ table: StorePushAppendTable) -> Self {
        switch table {
        case .hrSample: return Self(table: table.rawValue, key: ["ts"], data: ["bpm"])
        case .rrInterval: return Self(table: table.rawValue, key: ["ts", "rrMs", "seq"], data: ["ord", "srcChannel", "tsSuspect"])
        case .event: return Self(table: table.rawValue, key: ["ts", "kind"], data: ["payloadJSON"])
        case .battery: return Self(table: table.rawValue, key: ["ts"], data: ["soc", "mv", "charging"], booleans: ["charging"])
        case .spo2Sample: return Self(table: table.rawValue, key: ["ts"], data: ["red", "ir"])
        case .skinTempSample: return Self(table: table.rawValue, key: ["ts"], data: ["raw", "aux1Raw", "aux2Raw"])
        case .respSample: return Self(table: table.rawValue, key: ["ts"], data: ["raw"])
        case .gravitySample: return Self(table: table.rawValue, key: ["ts"], data: ["x", "y", "z", "dynAccel"])
        }
    }

    static func mutable(_ table: StorePushMutableTable) -> Self {
        switch table {
        case .dailyMetric:
            return Self(table: table.rawValue, key: ["day"], data: [
                "totalSleepMin", "efficiency", "deepMin", "remMin", "lightMin", "disturbances", "restingHr",
                "avgHrv", "recovery", "strain", "exerciseCount", "spo2Pct", "skinTempDevC", "respRateBpm",
                "steps", "activeKcalEst", "spo2Red", "spo2Ir",
            ])
        case .sleepSession:
            return Self(table: table.rawValue, key: ["startTs"], data: [
                "endTs", "efficiency", "restingHr", "avgHrv", "stagesJSON", "userEdited", "startTsAdjusted",
                "motionJSON", "sleepStateJSON", "stagingSparse",
            ], booleans: ["userEdited", "stagingSparse"])
        case .workout:
            return Self(table: table.rawValue, key: ["startTs", "sport"], data: [
                "endTs", "source", "durationS", "energyKcal", "avgHr", "maxHr", "strain", "distanceM",
                "zonesJSON", "notes", "routePolyline", "steps",
            ])
        case .journal:
            return Self(table: table.rawValue, key: ["day", "question"],
                        data: ["answeredYes", "notes", "numericValue"], booleans: ["answeredYes"])
        }
    }

    // Bound expanded JSON and per-row overhead before fetching arbitrary text in this same snapshot.
    func rows(_ db: Database, predicate: String, order: String, arguments: StatementArguments) throws -> [Row] {
        let columns = key + data
        let estimate = columns.map {
            "CASE WHEN \($0) IS NULL THEN 4 WHEN typeof(\($0)) = 'text' THEN length(CAST(\($0) AS BLOB)) * 6 + 2 " +
            "WHEN typeof(\($0)) = 'blob' THEN 50331649 ELSE 32 END"
        }.joined(separator: " + ")
        let query = """
            SELECT rowid AS pushRowId, \(columns.joined(separator: ", ")) FROM \(table)
            WHERE deviceId = ? AND \(predicate) ORDER BY \(order) LIMIT ?
            """
        let bytes = try Int.fetchOne(db, sql: "SELECT COALESCE(SUM(4096 + \(estimate)), 0) FROM (\(query))",
                                     arguments: arguments)
        guard let bytes, bytes <= 48 * 1024 * 1024 else { throw CoreStoreError.busy("Snapshot too large") }
        return try Row.fetchAll(db, sql: query, arguments: arguments)
    }

    func encode(_ columns: [String], _ row: Row) throws -> String {
        var values: [String: Any] = [:]
        for name in columns {
            let value: DatabaseValue = row[name]
            switch value.storage {
            case .null: values[name] = NSNull()
            case .string(let text): values[name] = text
            case .int64(let integer):
                if booleans.contains(name) { values[name] = integer != 0 }
                else { values[name] = integer }
            case .double(let number): values[name] = number
            case .blob: throw CoreStoreError.corrupt("Invalid push value")
            }
        }
        return String(decoding: try JSONSerialization.data(withJSONObject: values, options: [.sortedKeys]), as: UTF8.self)
    }

    func appended(_ db: Database, device: String, cursor: Int64, exact: Bool, limit: Int) throws -> [StoreAppendPayload] {
        guard cursor >= 0, (1...5001).contains(limit), !exact || cursor > 0 else {
            throw CoreStoreError.invalidArgument("Invalid append cursor")
        }
        return try rows(db, predicate: exact ? "rowid = ?" : "rowid > ?", order: "rowid",
                        arguments: [device, cursor, limit]).map {
            try StoreAppendPayload(rowId: $0["pushRowId"], key: encode(key, $0), data: encode(data, $0))
        }
    }
}

extension CoreStorePort {
    package func pushDevices(_ request: PushDevicesRequest) async -> Result<PushDevicesReply, CoreStoreError> {
        await read { db in
            let capabilities = request.capabilities
            var tables: [String] = []
            if capabilities.append { tables += StorePushAppendTable.allCases.map(\.rawValue) }
            if capabilities.mutable { tables += StorePushMutableTable.allCases.map(\.rawValue) }
            let sources = ["SELECT id AS deviceId FROM device"] + tables.map { "SELECT deviceId FROM \($0)" }
            let sql = "SELECT deviceId FROM (\(sources.joined(separator: " UNION "))) WHERE trim(deviceId) <> '' ORDER BY deviceId"
            let bytes = try Int.fetchOne(db, sql: """
                SELECT COALESCE(SUM(256 + 6 * length(CAST(deviceId AS BLOB))), 0) FROM (\(sql))
                """)
            guard let bytes, bytes <= 48 * 1024 * 1024 else { throw CoreStoreError.busy("Discovery too large") }
            return try String.fetchAll(db, sql: sql).compactMap { id in
                guard !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
                return StorePushDeviceSummary(deviceId: id, capabilities: capabilities)
            }
        }
    }

    package func pushRecord(_ request: PushRecordRequest) async -> Result<PushRecordReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.device)
            return try PushProjection.append(request.table).appended(db, device: request.device, cursor: request.rowId,
                                                                     exact: true, limit: 1).first
        }
    }

    package func pushPage(_ request: PushPageRequest) async -> Result<PushPageReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.device)
            return try PushProjection.append(request.table).appended(db, device: request.device, cursor: request.after,
                                                                     exact: false, limit: request.limit)
        }
    }

    package func pushWindow(_ request: PushWindowRequest) async -> Result<PushWindowReply, CoreStoreError> {
        await read { db in
            try Self.identifier(request.device)
            guard (1...1001).contains(request.limit) else { throw CoreStoreError.invalidArgument("Invalid snapshot limit") }
            let projection = PushProjection.mutable(request.table)
            let predicate: String
            let arguments: StatementArguments
            switch request.table {
            case .journal, .dailyMetric:
                guard let from = request.window.fromDay, let to = request.window.toDay,
                      try Self.day(from) <= Self.day(to) else { throw CoreStoreError.invalidArgument("Invalid day range") }
                predicate = "day >= ? AND day <= ?"
                arguments = [request.device, from, to, request.limit]
            case .sleepSession, .workout:
                guard let from = request.window.startTsInclusive, let to = request.window.endTsExclusive, from < to
                else { throw CoreStoreError.invalidArgument("Invalid time range") }
                predicate = "startTs >= ? AND startTs < ?"
                arguments = [request.device, from, to, request.limit]
            }
            return try projection.rows(db, predicate: predicate, order: projection.key.joined(separator: ", "),
                                       arguments: arguments).map {
                try StoreMutablePayload(key: projection.encode(projection.key, $0), data: projection.encode(projection.data, $0))
            }
        }
    }
}

extension CoreStorePort {
    private static func sleepSessionWrite(_ row: StoreSleepSession) -> WhoopStore.StorePortSleepSessionWrite {
        WhoopStore.StorePortSleepSessionWrite(
            deviceId: row.deviceId,
            startTs: row.startTs,
            endTs: row.endTs,
            efficiency: row.efficiency,
            restingHr: row.restingHr,
            avgHrv: row.avgHrv,
            stagesJSON: row.stagesJSON,
            userEdited: row.userEdited,
            startTsAdjusted: row.startTsAdjusted,
            motionJSON: row.motionJSON,
            sleepStateJSON: row.sleepStateJSON,
            stagingSparse: row.stagingSparse
        )
    }

    package func clearCoachMessages(_ request: ClearCoachMessagesRequest) async -> Result<ClearCoachMessagesReply, CoreStoreError> {
        await storeWrite {
            ChangeReceipt(changed: try await store.clearCoachMessagesTransaction())
        }
    }

    package func deleteDailyMetricsInRange(_ request: DeleteDailyMetricsInRangeRequest) async -> Result<DeleteDailyMetricsInRangeReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            let changed = try await store.deleteDailyMetricsInRangeTransaction(
                deviceId: request.deviceId,
                fromDayIso: request.from.iso,
                toDayIso: request.to.iso
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteDismissedSleep(_ request: DeleteDismissedSleepRequest) async -> Result<DeleteDismissedSleepReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            let changed = try await store.deleteDismissedSleepTransaction(
                deviceId: request.deviceId,
                startTs: request.startTs
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteLabMarkerRaw(_ request: DeleteLabMarkerRawRequest) async -> Result<DeleteLabMarkerRawReply, CoreStoreError> {
        await storeWrite {
            ChangeReceipt(changed: try await store.deleteLabMarkerRawTransaction(id: request.id))
        }
    }

    package func deleteMetricSeries(_ request: DeleteMetricSeriesRequest) async -> Result<DeleteMetricSeriesReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            let changed = try await store.deleteMetricSeriesTransaction(
                deviceId: request.deviceId,
                key: request.key
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteMetricSeriesKeyInRange(_ request: DeleteMetricSeriesKeyInRangeRequest) async -> Result<DeleteMetricSeriesKeyInRangeReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            let changed = try await store.deleteMetricSeriesKeyInRangeTransaction(
                deviceId: request.deviceId,
                fromDayIso: request.from.iso,
                toDayIso: request.to.iso,
                key: request.key
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteMetricSeriesPoint(_ request: DeleteMetricSeriesPointRequest) async -> Result<DeleteMetricSeriesPointReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            try Self.identifier(request.key)
            let changed = try await store.deleteMetricSeriesPointTransaction(
                deviceId: request.deviceId,
                dayIso: request.day.iso,
                key: request.key
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteScoreInputProvenanceInRange(_ request: DeleteScoreInputProvenanceInRangeRequest) async -> Result<DeleteScoreInputProvenanceInRangeReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            let changed = try await store.deleteScoreInputProvenanceInRangeTransaction(
                deviceId: request.deviceId,
                fromDayIso: request.from.iso,
                toDayIso: request.to.iso
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteSleepSession(_ request: DeleteSleepSessionRequest) async -> Result<DeleteSleepSessionReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            let changed = try await store.deleteSleepSessionRawTransaction(
                deviceId: request.deviceId,
                startTs: request.startTs
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func deleteWorkoutByKey(_ request: DeleteWorkoutByKeyRequest) async -> Result<DeleteWorkoutByKeyReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            let changed = try await store.deleteWorkoutByKeyRawTransaction(
                deviceId: request.deviceId,
                startTs: request.startTs,
                sport: request.sport
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func hideDismissedSleepFromManagement(_ request: HideDismissedSleepFromManagementRequest) async -> Result<HideDismissedSleepFromManagementReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.deviceId)
            return try await store.hideDismissedSleepFromManagementTransaction(
                deviceId: request.deviceId,
                startTs: request.startTs
            )
        }
    }

    package func reassignAppleDaily(_ request: ReassignAppleDailyRequest) async -> Result<ReassignAppleDailyReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.from)
            try Self.identifier(request.to)
            let changed = try await store.reassignAppleDailyTransaction(from: request.from, to: request.to)
            return ChangeReceipt(changed: changed)
        }
    }

    package func reassignWorkoutsBySource(_ request: ReassignWorkoutsBySourceRequest) async -> Result<ReassignWorkoutsBySourceReply, CoreStoreError> {
        await storeWrite {
            try Self.identifier(request.from)
            try Self.identifier(request.to)
            let changed = try await store.reassignWorkoutsBySourceTransaction(
                from: request.from,
                to: request.to,
                source: request.source
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func upsertDevice(_ request: UpsertDeviceRequest) async -> Result<UpsertDeviceReply, CoreStoreError> {
        await storeWrite {
            let row = request.device
            try Self.identifier(row.id)
            let changed = try await store.upsertStorePortDeviceTransaction(
                id: row.id,
                mac: row.mac,
                name: row.name,
                firstSeen: row.firstSeen,
                lastSeen: row.lastSeen
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func upsertDailyMetrics(_ request: UpsertDailyMetricsRequest) async -> Result<UpsertDailyMetricsReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortDailyMetricWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                let day = try Self.day(row.day)
                rows.append(
                    WhoopStore.StorePortDailyMetricWrite(
                        deviceId: row.deviceId,
                        dayIso: row.day,
                        utcMidnightEpochSeconds: day.utcMidnightEpochSeconds,
                        totalSleepMin: row.totalSleepMin,
                        efficiency: row.efficiency,
                        deepMin: row.deepMin,
                        remMin: row.remMin,
                        lightMin: row.lightMin,
                        disturbances: row.disturbances,
                        restingHr: row.restingHr,
                        avgHrv: row.avgHrv,
                        recovery: row.recovery,
                        strain: row.strain,
                        exerciseCount: row.exerciseCount,
                        spo2Pct: row.spo2Pct,
                        skinTempDevC: row.skinTempDevC,
                        respRateBpm: row.respRateBpm,
                        steps: row.steps,
                        activeKcalEst: row.activeKcalEst,
                        spo2Red: row.spo2Red,
                        spo2Ir: row.spo2Ir,
                        avgSdnn: row.avgSdnn,
                        skinTempC: row.skinTempC,
                        sleepHrOnly: row.sleepHrOnly
                    )
                )
            }
            return ChangeReceipt(changed: try await store.upsertStorePortDailyMetricsTransaction(rows))
        }
    }

    package func upsertAppleDaily(_ request: UpsertAppleDailyRequest) async -> Result<UpsertAppleDailyReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortAppleDailyWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                let day = try Self.day(row.day)
                rows.append(
                    WhoopStore.StorePortAppleDailyWrite(
                        deviceId: row.deviceId,
                        dayIso: row.day,
                        utcMidnightEpochSeconds: day.utcMidnightEpochSeconds,
                        steps: row.steps,
                        activeKcal: row.activeKcal,
                        basalKcal: row.basalKcal,
                        vo2max: row.vo2max,
                        avgHr: row.avgHr,
                        maxHr: row.maxHr,
                        walkingHr: row.walkingHr,
                        weightKg: row.weightKg
                    )
                )
            }
            return ChangeReceipt(changed: try await store.upsertStorePortAppleDailyTransaction(rows))
        }
    }

    package func upsertWorkouts(_ request: UpsertWorkoutsRequest) async -> Result<UpsertWorkoutsReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortWorkoutWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                    throw CoreStoreError.invalidArgument("Invalid interval")
                }
                try Self.identifier(row.sport)
                try Self.identifier(row.source)
                rows.append(
                    WhoopStore.StorePortWorkoutWrite(
                        deviceId: row.deviceId,
                        startTs: row.startTs,
                        endTs: row.endTs,
                        sport: row.sport,
                        source: row.source,
                        durationS: row.durationS,
                        energyKcal: row.energyKcal,
                        avgHr: row.avgHr,
                        maxHr: row.maxHr,
                        strain: row.strain,
                        distanceM: row.distanceM,
                        zonesJSON: row.zonesJSON,
                        notes: row.notes,
                        routePolyline: row.routePolyline,
                        steps: row.steps
                    )
                )
            }
            return ChangeReceipt(changed: try await store.upsertStorePortWorkoutsTransaction(
                rows, replacingHealthConnectTitles: request.replacingHealthConnectTitles ?? []
            ))
        }
    }

    package func upsertScoreInputProvenance(_ request: UpsertScoreInputProvenanceRequest) async -> Result<UpsertScoreInputProvenanceReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortScoreProvenanceWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                try Self.identifier(row.key)
                _ = try Self.day(row.day)
                rows.append(
                    WhoopStore.StorePortScoreProvenanceWrite(
                        deviceId: row.deviceId,
                        dayIso: row.day,
                        key: row.key,
                        sourceId: row.sourceId
                    )
                )
            }
            return ChangeReceipt(changed: try await store.upsertStorePortScoreInputProvenanceTransaction(rows))
        }
    }

    package func upsertMetricSeries(_ request: UpsertMetricSeriesRequest) async -> Result<UpsertMetricSeriesReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortMetricSeriesWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                try Self.identifier(row.key)
                _ = try Self.day(row.day)
                rows.append(
                    WhoopStore.StorePortMetricSeriesWrite(
                        deviceId: row.deviceId,
                        dayIso: row.day,
                        key: row.key,
                        value: row.value
                    )
                )
            }
            return ChangeReceipt(changed: try await store.upsertStorePortMetricSeriesTransaction(rows))
        }
    }

    package func insertCoachMessagesRaw(_ request: InsertCoachMessagesRawRequest) async -> Result<InsertCoachMessagesRawReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortCoachMessageWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.id)
                rows.append(
                    WhoopStore.StorePortCoachMessageWrite(
                        id: row.id,
                        role: row.role,
                        text: row.text,
                        provider: row.provider,
                        createdAt: row.createdAt,
                        orderIndex: row.orderIndex
                    )
                )
            }
            return ChangeReceipt(changed: try await store.insertCoachMessagesRawTransaction(rows))
        }
    }

    package func insertLabMarkersRaw(_ request: InsertLabMarkersRawRequest) async -> Result<InsertLabMarkersRawReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortLabMarkerWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                try Self.identifier(row.id)
                _ = try Self.day(row.day)
                rows.append(
                    WhoopStore.StorePortLabMarkerWrite(
                        id: row.id,
                        deviceId: row.deviceId,
                        markerKey: row.markerKey,
                        category: row.category,
                        dayIso: row.day,
                        takenAt: row.takenAt,
                        value: row.value,
                        valueText: row.valueText,
                        unit: row.unit,
                        source: row.source,
                        note: row.note,
                        referenceText: row.referenceText
                    )
                )
            }
            return ChangeReceipt(changed: try await store.insertLabMarkersRawTransaction(rows))
        }
    }

    package func setDayOwner(_ request: SetDayOwnerRequest) async -> Result<SetDayOwnerReply, CoreStoreError> {
        await storeWrite {
            let row = request.row
            try Self.identifier(row.deviceId)
            _ = try Self.day(row.day)
            let changed = try await store.setStorePortDayOwnerTransaction(
                dayIso: row.day,
                deviceId: row.deviceId,
                locked: row.locked
            )
            return ChangeReceipt(changed: changed)
        }
    }

    package func updateSleepSession(_ request: UpdateSleepSessionRequest) async -> Result<UpdateSleepSessionReply, CoreStoreError> {
        await storeWrite {
            let row = request.row
            try Self.identifier(row.deviceId)
            guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                throw CoreStoreError.invalidArgument("Invalid interval")
            }
            return try await store.updateStorePortSleepSessionTransaction(Self.sleepSessionWrite(row))
        }
    }

    package func upsertSleepSessions(_ request: UpsertSleepSessionsRequest) async -> Result<UpsertSleepSessionsReply, CoreStoreError> {
        await storeWrite {
            var rows: [WhoopStore.StorePortSleepSessionWrite] = []
            rows.reserveCapacity(request.rows.count)
            for row in request.rows {
                try Task.checkCancellation()
                try Self.identifier(row.deviceId)
                guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                    throw CoreStoreError.invalidArgument("Invalid interval")
                }
                guard !row.userEdited else { throw CoreStoreError.busy("Use the sleep editor") }
                rows.append(Self.sleepSessionWrite(row))
            }
            return ChangeReceipt(changed: try await store.upsertStorePortSleepSessionsTransaction(rows))
        }
    }

    package func insertSleepSession(_ request: InsertSleepSessionRequest) async -> Result<InsertSleepSessionReply, CoreStoreError> {
        await storeWrite {
            let row = request.row
            try Self.identifier(row.deviceId)
            guard row.startTs >= 0, row.endTs > row.startTs, row.endTs < 253_402_300_799 else {
                throw CoreStoreError.invalidArgument("Invalid interval")
            }
            guard !row.userEdited else { throw CoreStoreError.busy("Use the sleep editor") }
            return try await store.insertStorePortSleepSessionTransaction(Self.sleepSessionWrite(row))
        }
    }

    // Deletion, suppression, child rows, Undo copies and invalidation share the same commit.
    package func dismissDetected(_ request: DismissDetectedRequest) async -> Result<DismissalReceipt, CoreStoreError> {
        await perform {
            try Self.identifier(request.deviceId)
            try Self.identifier(request.sport)
            guard (0...253_402_300_799).contains(request.startTs),
                  (0...253_402_300_799).contains(request.dismissedAt)
            else { throw CoreStoreError.invalidArgument("Invalid dismissal time") }
            let key = WorkoutKey(deviceId: request.deviceId, startTs: request.startTs, sport: request.sport)
            let outcome = try await store.dismissDetectedWorkoutDurably(
                key: key,
                dismissedAt: request.dismissedAt,
                dayKey: HostTimeZone.dayKey(forEpoch: key.startTs)
            )
            return DismissalReceipt(changed: outcome.changed, dismissed: outcome.dismissed)
        }
    }

    // CoreWrite and CoreSleepActions own the group, overlap, edit-base and import rules.
    private struct SleepWriteReply: Decodable {
        let error: String?
        let changes, count: Int?
        let dailyInserted, changed: Bool?
        let deleted: [StoreSleepSession]?
    }

    private func decodedWrite(_ raw: String) throws -> SleepWriteReply {
        try Task.checkCancellation()
        let result = try JSONDecoder().decode(SleepWriteReply.self, from: Data(raw.utf8))
        switch result.error {
        case nil: return result
        case "invalidArguments", "invalidRequest": throw CoreStoreError.invalidArgument("Invalid sleep request")
        case "writeFailed", "sleepWriteFailed": throw CoreStoreError.io("Sleep write failed")
        default: throw CoreStoreError.busy("Sleep write refused")
        }
    }

    package func deleteSleep(_ request: DeleteSleepRequest) async -> Result<DeleteSleepReply, CoreStoreError> {
        struct Delete: Encodable {
            let action = "deleteByRef"
            let nightRef: NightRef
        }
        return await perform {
            let ref = request.night
            try Self.identifier(ref.ownerId)
            _ = try Self.day(ref.logicalDay)
            guard ref.groupStartTs >= 0, ref.groupStartTs <= ref.startTs, ref.startTs < ref.endTs,
                  ref.endTs <= ref.groupEndTs, ref.groupEndTs < 253_402_300_799,
                  OriginKind(rawValue: ref.originKind) != nil
            else { throw CoreStoreError.invalidArgument("Invalid night") }
            let raw = await CoreWrite.run("write.sleepMutation", json: CoreRead.json(Delete(nightRef: ref)), store: store)
            let response = try decodedWrite(raw)
            let rows = response.deleted ?? []
            guard response.count == rows.count, rows.allSatisfy({
                $0.deviceId == ref.ownerId && ($0.startTsAdjusted ?? $0.startTs) >= ref.groupStartTs &&
                    ($0.startTsAdjusted ?? $0.startTs) < $0.endTs && $0.endTs <= ref.groupEndTs
            }) else { throw CoreStoreError.corrupt("Unexpected deleted sleep group") }
            return StoreReply(value: rows)
        }
    }

    package func undoDeleteSleepSession(_ request: UndoDeleteSleepSessionRequest) async -> Result<UndoDeleteSleepSessionReply, CoreStoreError> {
        await change {
            let row = request.session
            try Self.identifier(row.deviceId)
            guard row.startTs >= 0, row.startTs < row.endTs, row.endTs < 253_402_300_799
            else { throw CoreStoreError.invalidArgument("Invalid sleep interval") }
            let raw = await CoreSleepActions.mutate("sleep.undoDelete", json: CoreRead.json(row), store: store)
            guard let count = try decodedWrite(raw).changes else { throw CoreStoreError.corrupt("Missing restore result") }
            return count > 0
        }
    }

    private enum SessionTrack: String { case motion, sleepState }

    private func updateTrack(_ track: SessionTrack, _ device: String, _ start: Int, _ json: String?) async -> Result<StoreReply<Int>, CoreStoreError> {
        await perform {
            try Self.identifier(device)
            var payload: [String: Any] = ["action": track.rawValue, "deviceId": device, "startTs": start]
            let field = track == .motion ? "motion" : "states"
            payload[field] = NSNull()
            if let json {
                guard let samples = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [Any] else {
                    throw CoreStoreError.invalidArgument("Invalid sleep samples")
                }
                payload[field] = samples
            }
            let wire = String(decoding: try JSONSerialization.data(withJSONObject: payload), as: UTF8.self)
            let raw = await CoreWrite.run("write.sleepMutation", json: wire, store: store)
            guard let count = try decodedWrite(raw).count else { throw CoreStoreError.corrupt("Missing session count") }
            return StoreReply(value: count)
        }
    }

    package func updateSessionMotion(_ request: UpdateSessionMotionRequest) async -> Result<UpdateSessionMotionReply, CoreStoreError> {
        await updateTrack(.motion, request.deviceId, request.sessionStart, request.json)
    }

    package func updateSessionSleepState(_ request: UpdateSessionSleepStateRequest) async -> Result<UpdateSessionSleepStateReply, CoreStoreError> {
        await updateTrack(.sleepState, request.deviceId, request.sessionStart, request.json)
    }

    package func commitHealthConnectWakeDay(_ request: CommitHealthConnectWakeDayRequest) async -> Result<CommitHealthConnectWakeDayReply, CoreStoreError> {
        struct HealthDay: Encodable {
            struct Sleep: Encodable {
                struct Stage: Codable { let stage: String; let min: Double }
                let startTs, endTs: Int
                let stageMinutes: [Stage]?
            }
            let deviceId, day: String
            let calibratedSpo2SourceId = "health-connect"
            let dailyMetric: StoreDailyMetric
            let sleepSessions: [Sleep]
        }
        return await perform {
            let metric = request.metric
            let sessions = try request.sessions.map { session -> HealthDay.Sleep in
                guard session.deviceId == metric.deviceId else { throw CoreStoreError.invalidArgument("Wrong sleep owner") }
                let minutes = try session.stagesJSON.map { json in
                    guard let stages = try? JSONDecoder().decode([HealthDay.Sleep.Stage].self, from: Data(json.utf8))
                    else { throw CoreStoreError.invalidArgument("Invalid stage minutes") }
                    return stages
                }
                return HealthDay.Sleep(startTs: session.startTs, endTs: session.endTs, stageMinutes: minutes)
            }
            let day = HealthDay(deviceId: metric.deviceId, day: metric.day, dailyMetric: metric, sleepSessions: sessions)
            let raw = await CoreWrite.run("write.importHealthDay", json: CoreRead.json(day), store: store)
            let result = try decodedWrite(raw)
            guard let changed = result.changed else { throw CoreStoreError.corrupt("Missing import result") }
            return StoreReply(value: changed || result.dailyInserted == true)
        }
    }
}
