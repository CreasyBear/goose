import Foundation
import GooseBiohack

/// Frozen Phase 4 declaration-only wire contract shared by tests (`W0-03`), Core (`W1-01`), and platform bridges.
/// No database, clock, locale, or business-logic implementations live here.
///
/// Admitted `biohack.*` and `goose.*` operation names frozen for Phase 4.
/// `biohack.releaseStore` is intentionally excluded — see `CoreInternalLifecycleHook`.
package enum CoreV4OpName {
    package static let biohackEnsureSchema = "biohack.ensureSchema"
    static let biohackOpenReceipts = "biohack.openReceipts"
    static let biohackCommitDose = "biohack.commitDose"
    static let gooseDoseCommitPreview = "goose.doseCommitPreview"
    static let gooseVitalBands = "goose.vitalBands"

    static let pureReadOps: Set<String> = [gooseDoseCommitPreview, gooseVitalBands]
    static let storeReadOps: Set<String> = [biohackOpenReceipts]
    static let writeOps: Set<String> = [biohackEnsureSchema, biohackCommitDose]
    static let admittedOps: Set<String> = pureReadOps.union(storeReadOps).union(writeOps)
}

/// Internal JNI lifecycle hooks that bypass `CoreRuntime.BiohackAdmission` op admission (Law #5 / Turn 6 §1.1 E1).
/// Never expose these in `CoreV4OpName.admittedOps` or `CoreCall.pureReadOps`.
package enum CoreInternalLifecycleHook {
    /// Checkpoints and closes the process-shared Swift `SqliteBiohackStore` before `enterKotlinSide` opens SQLite.
    package static let releaseStore = "biohack.releaseStore"
}

/// Exact frozen JSON wire keys verified against `BiohackJsonCodec.swift:115-121`.
/// Note: step index MUST be spelled `scheduleStepIndex` (never `stepIndex`).
enum CoreDoseWireKey {
    static let injectionSite = "injectionSite"
    static let injectionSiteSource = "injectionSiteSource"
    static let programId = "programId"
    static let lotId = "lotId"
    static let presetId = "presetId"
    static let stackCaptureId = "stackCaptureId"
    static let scheduleStepIndex = "scheduleStepIndex"
    static let trialId = "trialId"
    static let draftHash = "draftHash"

    static let all: [String] = [
        injectionSite, injectionSiteSource, programId, lotId, presetId,
        stackCaptureId, scheduleStepIndex, trialId, draftHash,
    ]
}

// MARK: - Provenance & Decision Types

enum SiteProvenance: String, Codable, Sendable, Equatable, CaseIterable {
    case userPicked, acceptedSuggestion, legacyUnknown
}

enum SiteDecision: Codable, Sendable, Equatable {
    case confirmed(siteCode: String, source: SiteProvenance)
    case notRecorded
}

enum LotDecision: Codable, Sendable, Equatable {
    case confirmed(lotId: String, presetId: String?, source: SiteProvenance)
    case notRecorded
}

enum SiteHistoryState: Codable, Sendable, Equatable {
    case none
    case unsitedRecent(count: Int)
    case known
}

enum DoseAmountDraft: Codable, Sendable, Equatable {
    case known(value: Double, unit: String)
    case unrecorded
}

enum DoseWhenDraft: Codable, Sendable, Equatable {
    case now
    case at(epochSec: Int64)
}

struct DoseSlotRef: Codable, Sendable, Equatable {
    let scheduleId: String
    let slotKey: String
    let programId: String
    let scheduleStepIndex: Int

    init(scheduleId: String, slotKey: String, programId: String, scheduleStepIndex: Int) {
        self.scheduleId = scheduleId
        self.slotKey = slotKey
        self.programId = programId
        self.scheduleStepIndex = scheduleStepIndex
    }
}

struct DoseDraftContract: Codable, Sendable, Equatable {
    let requestId: String
    let compoundId: String
    let compoundName: String
    let amount: DoseAmountDraft
    let route: String
    let formulation: String
    let fedState: String
    let site: SiteDecision
    let lot: LotDecision
    let when: DoseWhenDraft
    let slot: DoseSlotRef?
    let note: String
    let overrideHalfLifeHours: Double?
    let zoneId: String
    /// The user's yes to "Was it taken from this vial?" (`DoseRefusal.asksIfTaken`).
    let takenFromVial: Bool?

    init(
        requestId: String, compoundId: String, compoundName: String, amount: DoseAmountDraft,
        route: String, formulation: String, fedState: String, site: SiteDecision,
        lot: LotDecision, when: DoseWhenDraft, slot: DoseSlotRef?, note: String,
        overrideHalfLifeHours: Double?, zoneId: String, takenFromVial: Bool? = nil
    ) {
        self.requestId = requestId
        self.compoundId = compoundId
        self.compoundName = compoundName
        self.amount = amount
        self.route = route
        self.formulation = formulation
        self.fedState = fedState
        self.site = site
        self.lot = lot
        self.when = when
        self.slot = slot
        self.note = note
        self.overrideHalfLifeHours = overrideHalfLifeHours
        self.zoneId = zoneId
        self.takenFromVial = takenFromVial
    }
}

/// The core's own reasons, so a refusal can never be missing its code here and read as a dose that may be saved.
typealias DoseBlockerCode = DoseRefusal.Reason

struct SyringeDrawContract: Codable, Sendable, Equatable {
    let units: Double
    let milliliters: Double
    /// Left out for a vial in IU.
    let concentrationMgPerMl: Double?
    /// The strength with its unit, for a vial that has no mg/mL. Left out for one in mg: Android refuses a key it does not know.
    let strength: VialStrength?
    let lotId: String
    let lotLabel: String

    init(units: Double, milliliters: Double, concentrationMgPerMl: Double?, strength: VialStrength? = nil, lotId: String, lotLabel: String) {
        self.units = units
        self.milliliters = milliliters
        self.concentrationMgPerMl = concentrationMgPerMl
        self.strength = strength
        self.lotId = lotId
        self.lotLabel = lotLabel
    }

    init(_ draw: PendingSyringeDraw) {
        self.init(units: draw.units, milliliters: draw.milliliters, concentrationMgPerMl: draw.concentrationMgPerMl,
                  strength: draw.concentrationMgPerMl == nil ? draw.strength : nil, lotId: draw.lotId, lotLabel: draw.lotLabel)
    }
}

struct DoseCommitPreviewResponse: Codable, Sendable, Equatable {
    let draftHash: String
    let sentence: String
    let spoken: String
    let draw: SyringeDrawContract?
    let blockers: [DoseBlockerCode]
    /// True when `blockers` are only the question "Was it taken from this vial?". After a yes, ask again with the draft's `takenFromVial`,
    /// and there are none. Absent otherwise.
    let asksIfTaken: Bool?
    /// True for a compound that the core does not know: nothing could check that its unit measures it (`PendingDoseCommit.isUnitChecked`).
    /// Absent otherwise.
    let unitNotChecked: Bool?

    init(draftHash: String, sentence: String, spoken: String, draw: SyringeDrawContract?, blockers: [DoseBlockerCode],
         asksIfTaken: Bool? = nil, unitNotChecked: Bool? = nil) {
        self.draftHash = draftHash
        self.sentence = sentence
        self.spoken = spoken
        self.draw = draw
        self.blockers = blockers
        self.asksIfTaken = asksIfTaken
        self.unitNotChecked = unitNotChecked
    }
}

struct CommitDoseRequest: Codable, Sendable, Equatable {
    let draft: DoseDraftContract
    let draftHash: String
    let tapEpochMs: Int64

    init(draft: DoseDraftContract, draftHash: String, tapEpochMs: Int64) {
        self.draft = draft
        self.draftHash = draftHash
        self.tapEpochMs = tapEpochMs
    }
}

struct OpenReceiptContract: Codable, Sendable, Equatable {
    let stackCaptureId: String
    let doseIds: [String]
    let takenAtEpochSec: Int64
    let commitUtcMs: Int64
    let undoDeadlineUtcMs: Int64
    let sentence: String
    let status: String

    init(
        stackCaptureId: String, doseIds: [String], takenAtEpochSec: Int64,
        commitUtcMs: Int64, undoDeadlineUtcMs: Int64, sentence: String, status: String
    ) {
        self.stackCaptureId = stackCaptureId
        self.doseIds = doseIds
        self.takenAtEpochSec = takenAtEpochSec
        self.commitUtcMs = commitUtcMs
        self.undoDeadlineUtcMs = undoDeadlineUtcMs
        self.sentence = sentence
        self.status = status
    }
}

struct EnsureSchemaResponse: Codable, Sendable, Equatable {
    let foundVersion: Int
    let currentVersion: Int
    let unindexedDoses: Int
    /// Programs whose first day this open could not write. Their days are read as the older build read them until a later
    /// open writes them; nothing of the update itself is missing.
    let programsWithoutFirstDay: Int
    /// Vials of an older file that this open gave a last day, by the clock of the nearest dose. A restored archive says how many.
    let vialsWithWorkedOutLastDay: Int

    init(foundVersion: Int, currentVersion: Int, unindexedDoses: Int, programsWithoutFirstDay: Int = 0, vialsWithWorkedOutLastDay: Int = 0) {
        self.foundVersion = foundVersion
        self.currentVersion = currentVersion
        self.unindexedDoses = unindexedDoses
        self.programsWithoutFirstDay = programsWithoutFirstDay
        self.vialsWithWorkedOutLastDay = vialsWithWorkedOutLastDay
    }
}

enum VitalBandHistoryState: Codable, Sendable, Equatable {
    case none
    case warmingUp(measuredNights: Int, requiredNights: Int)
    case calibrated(measuredNights: Int)
}

struct VitalBandContract: Codable, Sendable, Equatable {
    let metricKey: String
    let value: Double?
    let unit: String
    let low: Double?
    let high: Double?
    let axisMin: Double?
    let axisMax: Double?
    let historyState: VitalBandHistoryState
    let inUsualRange: Bool?

    init(
        metricKey: String, value: Double?, unit: String, low: Double?, high: Double?,
        axisMin: Double?, axisMax: Double?, historyState: VitalBandHistoryState, inUsualRange: Bool?
    ) {
        self.metricKey = metricKey
        self.value = value
        self.unit = unit
        self.low = low
        self.high = high
        self.axisMin = axisMin
        self.axisMax = axisMax
        self.historyState = historyState
        self.inUsualRange = inUsualRange
    }
}

enum CoreContractErrorCode: Error, Codable, Sendable, Equatable {
    case schemaUpgradeRequired
    case schemaUpgradeDiskFull(needBytes: Int64)
    case archiveTooNew(found: Int, supported: Int)
    case expiredLot(lotId: String)
    case draftHashMismatch
    case siteNotRecorded
}
