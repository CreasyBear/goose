import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

// MARK: - Checked Domain Value Types (No Public Raw Constructors)

/// Branded identifier for a physical or imported strap/source in `GooseCore`.
public struct StrapId: Hashable, Sendable {
    public let rawIdentifier: String

    private init(validated rawIdentifier: String) {
        self.rawIdentifier = rawIdentifier
    }

    /// Validates that `candidate` is non-empty, carries no leading/trailing whitespace, and embeds no control characters.
    public static func parse(_ candidate: String) -> StrapId? {
        guard !candidate.isEmpty,
              candidate == candidate.trimmingCharacters(in: .whitespacesAndNewlines),
              !candidate.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) else {
            return nil
        }
        return StrapId(validated: candidate)
    }
}

/// Branded identifier for a clinical, reference, or custom compound in `GooseCore`, distinct from `StrapId`.
public struct CompoundId: Hashable, Sendable {
    public let canonicalSlug: String

    private init(validated canonicalSlug: String) {
        self.canonicalSlug = canonicalSlug
    }

    /// Validates that `candidate` is non-empty, free of whitespace/control characters, and resolves to a non-empty canonical slug.
    public static func parse(_ candidate: String) -> CompoundId? {
        guard !candidate.isEmpty,
              !candidate.unicodeScalars.contains(where: {
                  CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0)
              }) else {
            return nil
        }
        let canonical = DoseDueSlots.canonicalCompoundId(candidate)
        guard !canonical.isEmpty else { return nil }
        return CompoundId(validated: canonical)
    }
}

/// Branded instant in epoch milliseconds paired with a validated UTC offset in minutes (`-720...840`).
public struct GooseInstant: Hashable, Sendable, Comparable {
    public let epochMilliseconds: Int64
    public let utcOffsetMinutes: Int

    private init(epochMilliseconds: Int64, utcOffsetMinutes: Int) {
        self.epochMilliseconds = epochMilliseconds
        self.utcOffsetMinutes = utcOffsetMinutes
    }

    public static func fromEpochMilliseconds(_ epochMilliseconds: Int64, utcOffsetMinutes: Int = 0) -> GooseInstant? {
        guard epochMilliseconds >= 0, (-720...840).contains(utcOffsetMinutes) else { return nil }
        let epochSeconds = Int(epochMilliseconds / 1_000)
        guard CaptureInstant(utcSeconds: epochSeconds, tzOffsetMinutes: utcOffsetMinutes) != nil else { return nil }
        return GooseInstant(epochMilliseconds: epochMilliseconds, utcOffsetMinutes: utcOffsetMinutes)
    }

    public static func fromEpochSeconds(_ epochSeconds: Int64, utcOffsetMinutes: Int = 0) -> GooseInstant? {
        guard epochSeconds >= 0 else { return nil }
        let (milliseconds, overflow) = epochSeconds.multipliedReportingOverflow(by: 1_000)
        guard !overflow else { return nil }
        return fromEpochMilliseconds(milliseconds, utcOffsetMinutes: utcOffsetMinutes)
    }

    public var epochSeconds: Int64 { epochMilliseconds / 1_000 }

    public static func < (lhs: GooseInstant, rhs: GooseInstant) -> Bool {
        (lhs.epochMilliseconds, lhs.utcOffsetMinutes) < (rhs.epochMilliseconds, rhs.utcOffsetMinutes)
    }
}

/// Branded formatted vital readout carrying pre-formatted digits, unit label, and spoken accessibility copy.
public struct VitalReadout: Hashable, Sendable {
    public let formattedValue: String
    public let unitLabel: String
    public let spokenLabel: String

    private init(formattedValue: String, unitLabel: String, spokenLabel: String) {
        self.formattedValue = formattedValue
        self.unitLabel = unitLabel
        self.spokenLabel = spokenLabel
    }

    public static func formatted(value: String, unit: String, spoken: String) -> VitalReadout? {
        let trimmedValue = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedSpoken = spoken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedValue.isEmpty, !trimmedSpoken.isEmpty else { return nil }
        return VitalReadout(
            formattedValue: trimmedValue,
            unitLabel: unit.trimmingCharacters(in: .whitespacesAndNewlines),
            spokenLabel: trimmedSpoken
        )
    }
}

/// Immutable per-session compound catalogue merging clinical entries (`PkCompoundCatalog.all`) with `pk-dosewiki-cc0.tsv`.
/// Clinical precedence always wins; `clinicalSpecs` is never widened by reference rows, and missing TSV bytes yield
/// clinical-only coverage without fabricating PK parameters.
public struct BundledCatalog: Sendable, Equatable {
    public let revision: String
    public let clinicalSpecs: [PkCompoundSpec]
    public let referenceSpecs: [PkCompoundSpec]
    public let mergedSpecs: [PkCompoundSpec]

    private init(revision: String, clinicalSpecs: [PkCompoundSpec], referenceSpecs: [PkCompoundSpec], mergedSpecs: [PkCompoundSpec]) {
        self.revision = revision
        self.clinicalSpecs = clinicalSpecs
        self.referenceSpecs = referenceSpecs
        self.mergedSpecs = mergedSpecs
    }

    public static func clinicalOnly(revision: String = "clinical-only") -> BundledCatalog {
        let clinical = PkCompoundCatalog.all
        return BundledCatalog(revision: revision, clinicalSpecs: clinical, referenceSpecs: [], mergedSpecs: clinical)
    }

    public static func load(tsvBytes: Data?, revision: String) -> BundledCatalog {
        let safeRevision = revision.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "bundled" : revision
        let clinical = PkCompoundCatalog.all
        guard let tsvBytes, !tsvBytes.isEmpty, let content = String(data: tsvBytes, encoding: .utf8) else {
            return clinicalOnly(revision: safeRevision)
        }
        let parsedDoseWiki = DoseWikiCatalogParser.parseTsv(content)
        let merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(clinical: clinical, doseWiki: parsedDoseWiki)
        let clinicalIds = Set(clinical.map(\.id))
        let survivingReference = merged.filter { !clinicalIds.contains($0.id) }
        return BundledCatalog(
            revision: safeRevision,
            clinicalSpecs: clinical,
            referenceSpecs: survivingReference,
            mergedSpecs: merged
        )
    }
}

// MARK: - Session Read Context & Day Projection

/// Scoped immutable input for `CoreSession.day(_:)`. No `launchNow` or store handle is exposed.
public struct ReadContext: Hashable, Sendable {
    public let day: LogicalDay
    public let strap: StrapId
    public let capturedAt: GooseInstant
    public let zoneIdentifier: String
    public let sessionRevision: UInt64

    private init(
        day: LogicalDay,
        strap: StrapId,
        capturedAt: GooseInstant,
        zoneIdentifier: String,
        sessionRevision: UInt64
    ) {
        self.day = day
        self.strap = strap
        self.capturedAt = capturedAt
        self.zoneIdentifier = zoneIdentifier
        self.sessionRevision = sessionRevision
    }

    public static func make(
        day: LogicalDay,
        strap: StrapId,
        capturedAt: GooseInstant,
        zoneIdentifier: String = "UTC",
        sessionRevision: UInt64 = 0
    ) -> ReadContext? {
        let trimmedZone = zoneIdentifier.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedZone.isEmpty,
              !trimmedZone.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) else {
            return nil
        }
        return ReadContext(
            day: day,
            strap: strap,
            capturedAt: capturedAt,
            zoneIdentifier: trimmedZone,
            sessionRevision: sessionRevision
        )
    }
}

/// Immutable domain projection returned by `CoreSession.day(_:)`.
public struct DayProjection: Equatable, Sendable {
    public let day: LogicalDay
    public let strap: StrapId
    public let capturedAt: GooseInstant
    public let sessionRevision: UInt64
    public let meals: [FoodLogEntry]
    public let undoable: [UndoableOperation]

    fileprivate init(
        day: LogicalDay,
        strap: StrapId,
        capturedAt: GooseInstant,
        sessionRevision: UInt64,
        meals: [FoodLogEntry],
        undoable: [UndoableOperation]
    ) {
        self.day = day
        self.strap = strap
        self.capturedAt = capturedAt
        self.sessionRevision = sessionRevision
        self.meals = meals
        self.undoable = undoable
    }
}

// MARK: - CoreUndo Public Contracts, Tokens & Post-Commit Receipts

@frozen
public enum UndoStoreScope: String, Sendable, Equatable, Hashable {
    case strap
    case journal
}

public enum CoreUndoError: Error, Sendable, Equatable {
    case emptyActionId
    case storeUnavailable(UndoStoreScope)
    case staleRevision(expected: UInt64, actual: UInt64)
    case conflictingActionId(actionId: String)
    case writeRejected(reason: String)
    case targetNotFound(id: String)
    case expired(operationId: String, endsAtMs: Int64, nowMs: Int64)
    case conflictChangedSince(operationId: String, blockingKind: String, blockingName: String, changedAtMs: Int64)
    case invalidatedByRestore(operationId: String)
    case forgedOrUnrecognizedToken(operationId: String)
    case notFoundOrAlreadyUndone(operationId: String)
}

/// Unforgeable Undo capability minted strictly after a durable store commit (or verified from durable Undo tables).
/// Carries no `Decodable` conformance and no public initializer.
public struct UndoToken: Sendable, Equatable, Hashable {
    public let operationId: String
    public let storeScope: UndoStoreScope
    public let issuedRevision: UInt64
    public let madeAtMs: Int64
    public let endsAtMs: Int64
    public let zoneIdentifier: String

    fileprivate let seal: UUID
    fileprivate let sessionId: UUID
    fileprivate let restoreEpoch: UInt64
    fileprivate let session: CoreSession
    fileprivate let backingKind: BackingKind

    fileprivate enum BackingKind: Sendable, Equatable, Hashable {
        case strapUndoTap(operationId: String)
        case journalOperation(operationId: String)
        case mealRemoval(removalId: String)
        case standaloneMealSave(mealIds: [String], baselineUpdatedAtByMealId: [String: Int])
        case standaloneMealDelete(restorableEntries: [FoodLogEntry])
    }

    private init() {
        preconditionFailure("UndoToken cannot be constructed outside GooseCore commits")
    }

    fileprivate init(
        seal: UUID,
        sessionId: UUID,
        restoreEpoch: UInt64,
        session: CoreSession,
        operationId: String,
        storeScope: UndoStoreScope,
        issuedRevision: UInt64,
        madeAtMs: Int64,
        endsAtMs: Int64,
        zoneIdentifier: String,
        backingKind: BackingKind
    ) {
        self.seal = seal
        self.sessionId = sessionId
        self.restoreEpoch = restoreEpoch
        self.session = session
        self.operationId = operationId
        self.storeScope = storeScope
        self.issuedRevision = issuedRevision
        self.madeAtMs = madeAtMs
        self.endsAtMs = endsAtMs
        self.zoneIdentifier = zoneIdentifier
        self.backingKind = backingKind
    }

    public static func == (lhs: UndoToken, rhs: UndoToken) -> Bool {
        lhs.seal == rhs.seal
            && lhs.sessionId == rhs.sessionId
            && lhs.restoreEpoch == rhs.restoreEpoch
            && lhs.operationId == rhs.operationId
            && lhs.storeScope == rhs.storeScope
            && lhs.issuedRevision == rhs.issuedRevision
            && lhs.madeAtMs == rhs.madeAtMs
            && lhs.endsAtMs == rhs.endsAtMs
            && lhs.zoneIdentifier == rhs.zoneIdentifier
            && lhs.backingKind == rhs.backingKind
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(seal)
        hasher.combine(sessionId)
        hasher.combine(restoreEpoch)
        hasher.combine(operationId)
        hasher.combine(storeScope)
        hasher.combine(issuedRevision)
        hasher.combine(madeAtMs)
        hasher.combine(endsAtMs)
        hasher.combine(zoneIdentifier)
        hasher.combine(backingKind)
    }
}

/// Verified write receipt minted strictly after a durable store commit.
/// Provides an inaccessible `private init()` for isolated host compiler rejection (`DC-OWN-3663`),
/// with no public memberwise or `Decodable` construction.
public struct WriteReceipt: Sendable, Equatable, Hashable {
    @frozen
    public enum Outcome: String, Sendable, Equatable, Hashable {
        case applied
        case duplicateReplay
        case unchanged
        case undone
    }

    public let actionId: String
    public let storeScope: UndoStoreScope
    public let outcome: Outcome
    public let committedRevision: UInt64
    public let committedAtMs: Int64
    public let affectedDayIso: String?
    /// Historical identity survives replay even if the operation no longer has an Undo capability.
    public let operationId: String?
    public let undoToken: UndoToken?

    private init() {
        self.actionId = ""
        self.storeScope = .strap
        self.outcome = .unchanged
        self.committedRevision = 0
        self.committedAtMs = 0
        self.affectedDayIso = nil
        self.operationId = nil
        self.undoToken = nil
    }

    fileprivate init(
        actionId: String,
        storeScope: UndoStoreScope,
        outcome: Outcome,
        committedRevision: UInt64,
        committedAtMs: Int64,
        affectedDayIso: String?,
        undoToken: UndoToken?,
        operationId: String? = nil
    ) {
        self.actionId = actionId
        self.storeScope = storeScope
        self.outcome = outcome
        self.committedRevision = committedRevision
        self.committedAtMs = committedAtMs
        self.affectedDayIso = affectedDayIso
        self.operationId = operationId ?? undoToken?.operationId
        self.undoToken = undoToken
    }

    fileprivate func asDuplicateReplay(undoAvailable: Bool = true) -> WriteReceipt {
        WriteReceipt(
            actionId: actionId,
            storeScope: storeScope,
            outcome: outcome == .unchanged ? .unchanged : .duplicateReplay,
            committedRevision: committedRevision,
            committedAtMs: committedAtMs,
            affectedDayIso: affectedDayIso,
            undoToken: undoAvailable ? undoToken : nil,
            operationId: operationId
        )
    }
}

/// Typed mutation command bound to an owning `CoreSession`. Store handles remain encapsulated inside `CoreSession`.
public struct UndoableWrite: Sendable {
    public let actionId: String
    public let storeScope: UndoStoreScope
    public let expectedRevision: UInt64?
    public let zoneIdentifier: String

    fileprivate let session: CoreSession
    fileprivate let fingerprint: String
    fileprivate let operation: Operation

    fileprivate enum Operation: Sendable {
        case doseCommit(event: DoseEvent, payloadHash: String?, takenFromVial: Set<String>, journalNowMs: Int64?)
        case doseDelete(doseId: String, journalOnly: Bool, journalNowMs: Int64?)
        case mealSave(entries: [FoodLogEntry], strapNowMs: Int64?)
        case mealDelete(mealIds: [String], strapNowMs: Int64?)
        case customFoodSave(food: CustomFood, strapNowMs: Int64?)
        case customFoodDelete(foodId: String, strapNowMs: Int64?)
        case workoutDelete(workoutKey: WorkoutKey, strapNowMs: Int64?)
        case nightDelete(night: NightRef, strapNowMs: Int64?)
    }

    private init() {
        preconditionFailure("UndoableWrite must be prepared through CoreSession")
    }

    fileprivate init(
        session: CoreSession,
        actionId: String,
        storeScope: UndoStoreScope,
        expectedRevision: UInt64?,
        zoneIdentifier: String,
        fingerprint: String,
        operation: Operation
    ) {
        self.session = session
        self.actionId = actionId
        self.storeScope = storeScope
        self.expectedRevision = expectedRevision
        self.zoneIdentifier = zoneIdentifier
        self.fingerprint = fingerprint
        self.operation = operation
    }
}

/// Single public Undo & idempotent write seam in `GooseCore`.
public enum CoreUndo {
    /// Applies `command` idempotently under its store's own admission and clock (`journalNowMs` vs `strapNowMs`),
    /// minting `WriteReceipt` only after durable SQLite commit.
    public static func apply(_ command: UndoableWrite) async throws -> WriteReceipt {
        try await command.session.applyWrite(command)
    }

    /// Reverses a committed operation identified by `token`, enforcing restore invalidation, seal authenticity,
    /// 15-minute expiry under the owning store's clock, and `changedSince` conflict checks before minting `WriteReceipt`.
    public static func undo(_ token: UndoToken) async throws -> WriteReceipt {
        try await token.session.performUndo(token)
    }
}

// MARK: - CoreSession Aggregate Facade

/// Session-scoped facade owning private store handles, catalogue resolution, day reads, and verified Undo admission.
/// Never exposes `registryWriter`, GRDB connections, or raw SQLite handles.
public actor CoreSession {
    private struct CommittedActionRecord: Sendable {
        let fingerprint: String
        let receipt: WriteReceipt
    }

    private let sessionId = UUID()
    private let strapStore: WhoopStore?
    private let journalStore: SqliteBiohackStore?
    private let ownsStrapStore: Bool
    private let ownsJournalStore: Bool
    private let journalClockNowMs: @Sendable () -> Int64
    private let bundledCatalog: BundledCatalog

    private var strapMutationRevision: UInt64 = 0
    private var restoreEpoch: UInt64 = 0
    private var committedActions: [String: CommittedActionRecord] = [:]
    private var issuedTokenSeals: Set<UUID> = []

    public init(
        strapStorePath: String? = nil,
        journalStorePath: String? = nil,
        zoneIdentifier: String = "UTC",
        strapClockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs },
        journalClockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs },
        catalogTsvBytes: Data? = nil,
        catalogRevision: String = "bundled"
    ) async throws {
        if let strapStorePath {
            self.strapStore = try await WhoopStore(path: strapStorePath, clockNowMs: strapClockNowMs)
            self.ownsStrapStore = true
        } else {
            self.strapStore = nil
            self.ownsStrapStore = false
        }
        if let journalStorePath {
            let zone = Self.resolvePkZone(zoneIdentifier)
            self.journalStore = try SqliteBiohackStore(
                path: journalStorePath,
                zone: zone,
                clock: { journalClockNowMs() / 1_000 },
                observesSuspensionNotifications: false
            )
            self.ownsJournalStore = true
        } else {
            self.journalStore = nil
            self.ownsJournalStore = false
        }
        self.journalClockNowMs = journalClockNowMs
        self.bundledCatalog = BundledCatalog.load(tsvBytes: catalogTsvBytes, revision: catalogRevision)
    }

    package init(
        strapStore: WhoopStore?,
        journalStore: SqliteBiohackStore?,
        journalClockNowMs: @escaping @Sendable () -> Int64 = { UndoTap.nowMs },
        bundledCatalog: BundledCatalog = .clinicalOnly()
    ) {
        self.strapStore = strapStore
        self.journalStore = journalStore
        self.ownsStrapStore = false
        self.ownsJournalStore = false
        self.journalClockNowMs = journalClockNowMs
        self.bundledCatalog = bundledCatalog
    }

    public func catalog() -> BundledCatalog {
        bundledCatalog
    }

    /// Reads an immutable day projection for `context`, keeping `journalNowMs` and `strapNowMs` distinct.
    public func day(_ context: ReadContext) async throws -> DayProjection {
        let dayIso = context.day.civilDate.iso
        let meals: [FoodLogEntry]
        if let strapStore {
            meals = try await strapStore.foodLogEntries(from: dayIso, to: dayIso)
        } else {
            meals = []
        }
        let zone = Self.resolvePkZone(context.zoneIdentifier)
        let undoable = try await CanBeUndone.list(
            strap: strapStore,
            journal: journalStore,
            zone: zone,
            nowMs: context.capturedAt.epochMilliseconds
        )
        return DayProjection(
            day: context.day,
            strap: context.strap,
            capturedAt: context.capturedAt,
            sessionRevision: context.sessionRevision,
            meals: meals,
            undoable: undoable
        )
    }

    public func currentRevision(for scope: UndoStoreScope) async throws -> UInt64 {
        switch scope {
        case .journal:
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            return try await journalStore.journalRevision()
        case .strap:
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            strapMutationRevision = try max(strapMutationRevision, CoreWrite.workoutDeleteRevision(store: strapStore))
            return strapMutationRevision
        }
    }

    /// Lists active undoable operations across attached stores, preserving separate `journalNowMs` and `strapNowMs` clocks.
    public func undoableOperations(
        zoneIdentifier: String = "UTC",
        journalNowMs: Int64? = nil,
        strapNowMs: Int64? = nil
    ) async throws -> [UndoableOperation] {
        let zone = Self.resolvePkZone(zoneIdentifier)
        var all: [UndoableOperation] = []
        if let journalStore {
            let resolvedJournalMs = journalNowMs ?? journalClockNowMs()
            all += try await journalStore.undoable(nowMs: resolvedJournalMs)
        }
        if let strapStore {
            let resolvedStrapMs = strapNowMs ?? strapStore.clockNowMs()
            let strapOps = try await CanBeUndone.list(strap: strapStore, journal: nil, zone: zone, nowMs: resolvedStrapMs)
            all += strapOps
        }
        return CanBeUndone.newestFirst(all)
    }

    /// Resolves an unforgeable `UndoToken` from a persisted Undo entry in the open SQLite store (e.g. after app restart).
    public func resolvePersistedUndoToken(
        operationId: String,
        zoneIdentifier: String = "UTC",
        nowMs: Int64? = nil
    ) async throws -> UndoToken {
        let trimmed = operationId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw CoreUndoError.forgedOrUnrecognizedToken(operationId: operationId) }
        let zone = Self.resolvePkZone(zoneIdentifier)

        if CanBeUndone.isOfTheStrap(trimmed) {
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = nowMs ?? strapStore.clockNowMs()
            let strapOps = try await CanBeUndone.list(strap: strapStore, journal: nil, zone: zone, nowMs: resolvedStrapMs)
            guard let found = strapOps.first(where: { $0.id == trimmed }) else {
                throw CoreUndoError.notFoundOrAlreadyUndone(operationId: trimmed)
            }
            return mintToken(
                operationId: found.id,
                storeScope: .strap,
                issuedRevision: strapMutationRevision,
                madeAtMs: found.madeAtMs,
                endsAtMs: found.endsAtMs,
                zoneIdentifier: zoneIdentifier,
                backingKind: .strapUndoTap(operationId: found.id)
            )
        } else {
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            let resolvedJournalMs = nowMs ?? journalClockNowMs()
            let journalOps = try await journalStore.undoable(nowMs: resolvedJournalMs)
            guard let found = journalOps.first(where: { $0.id == trimmed }) else {
                throw CoreUndoError.notFoundOrAlreadyUndone(operationId: trimmed)
            }
            let rev = try await journalStore.journalRevision()
            let backing: UndoToken.BackingKind = found.id.hasPrefix(MealRemoval.prefix)
                ? .mealRemoval(removalId: found.id)
                : .journalOperation(operationId: found.id)
            return mintToken(
                operationId: found.id,
                storeScope: .journal,
                issuedRevision: rev,
                madeAtMs: found.madeAtMs,
                endsAtMs: found.endsAtMs,
                zoneIdentifier: zoneIdentifier,
                backingKind: backing
            )
        }
    }

    /// Invalidates all prior Undo tokens and clears persisted journal Undo copies on backup restore.
    public func noteRestoreCompleted() async throws {
        restoreEpoch &+= 1
        issuedTokenSeals.removeAll()
        committedActions.removeAll()
        if let journalStore {
            try await journalStore.forgetUndo()
        }
    }

    /// Deterministically closes any database writers opened and owned by this session.
    public func close() async throws {
        var firstError: (any Error)?
        if ownsStrapStore, let strapStore {
            do { try strapStore.close() } catch { firstError = error }
        }
        if ownsJournalStore, let journalStore {
            do { try await journalStore.close() } catch { if firstError == nil { firstError = error } }
        }
        if let firstError { throw firstError }
    }

    // MARK: - Typed Command Builders

    public func prepareDoseWrite(
        actionId: String,
        event: DoseEvent,
        expectedRevision: UInt64? = nil,
        payloadHash: String? = nil,
        takenFromVial: Set<String> = [],
        journalNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        let fp = "dose.commit|\(event.id)|\(event.compoundId)|\(event.doseAmount)|\(event.doseUnit.rawValue)|\(event.takenAtEpochSec)|\(payloadHash ?? "")"
        return UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .journal,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: fp,
            operation: .doseCommit(event: event, payloadHash: payloadHash, takenFromVial: takenFromVial, journalNowMs: journalNowMs)
        )
    }

    public func prepareDoseDelete(
        actionId: String,
        doseId: String,
        expectedRevision: UInt64? = nil,
        journalOnly: Bool = false,
        journalNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        let fp = "dose.delete|\(doseId)|\(journalOnly)"
        return UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .journal,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: fp,
            operation: .doseDelete(doseId: doseId, journalOnly: journalOnly, journalNowMs: journalNowMs)
        )
    }

    public func prepareMealSave(
        actionId: String,
        entries: [FoodLogEntry],
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        let summary = entries.map { "\($0.id):\($0.day):\($0.loggedAt):\($0.updatedAt):\($0.name)" }.joined(separator: ";")
        return UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "meal.save|\(summary)",
            operation: .mealSave(entries: entries, strapNowMs: strapNowMs)
        )
    }

    public func prepareMealDelete(
        actionId: String,
        mealIds: [String],
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        let normalized = Array(Set(mealIds)).sorted()
        return UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "meal.delete|\(normalized.joined(separator: ","))",
            operation: .mealDelete(mealIds: normalized, strapNowMs: strapNowMs)
        )
    }

    public func prepareCustomFoodSave(
        actionId: String,
        food: CustomFood,
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "customFood.save|\(food.id)|\(food.name)|\(food.updatedAt)",
            operation: .customFoodSave(food: food, strapNowMs: strapNowMs)
        )
    }

    public func prepareCustomFoodDelete(
        actionId: String,
        foodId: String,
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "customFood.delete|\(foodId)",
            operation: .customFoodDelete(foodId: foodId, strapNowMs: strapNowMs)
        )
    }

    public func prepareWorkoutDelete(
        actionId: String,
        workoutKey: WorkoutKey,
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "workout.delete|\(Data(workoutKey.deviceId.utf8).base64EncodedString())|\(workoutKey.startTs)|\(Data(workoutKey.sport.utf8).base64EncodedString())|\(String(describing: expectedRevision))",
            operation: .workoutDelete(workoutKey: workoutKey, strapNowMs: strapNowMs)
        )
    }

    public func prepareNightDelete(
        actionId: String,
        night: NightRef,
        expectedRevision: UInt64? = nil,
        strapNowMs: Int64? = nil,
        zoneIdentifier: String = "UTC"
    ) -> UndoableWrite {
        UndoableWrite(
            session: self,
            actionId: actionId,
            storeScope: .strap,
            expectedRevision: expectedRevision,
            zoneIdentifier: zoneIdentifier,
            fingerprint: "night.delete|\(night.ownerId)|\(night.startTs)|\(night.endTs)|\(night.logicalDay)",
            operation: .nightDelete(night: night, strapNowMs: strapNowMs)
        )
    }

    // MARK: - Internal Verified Apply & Undo Execution

    fileprivate func applyWrite(_ command: UndoableWrite) async throws -> WriteReceipt {
        try Task.checkCancellation()
        let trimmedActionId = command.actionId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedActionId.isEmpty else { throw CoreUndoError.emptyActionId }

        let replayKey = "\(command.storeScope.rawValue):\(trimmedActionId)"
        if let prior = committedActions[replayKey] {
            guard prior.fingerprint == command.fingerprint else {
                throw CoreUndoError.conflictingActionId(actionId: trimmedActionId)
            }
            if case .workoutDelete = command.operation, let token = prior.receipt.undoToken {
                guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
                let open = try await CoreWrite.openWorkoutDeletion(token.operationId, store: strapStore)
                return prior.receipt.asDuplicateReplay(
                    undoAvailable: open?.madeAtMs == token.madeAtMs && issuedTokenSeals.contains(token.seal)
                )
            }
            return prior.receipt.asDuplicateReplay()
        }

        // Workout deletion reconciles a lost response before checking the revision inside the writer.
        if case .workoutDelete = command.operation {
            guard strapStore != nil else { throw CoreUndoError.storeUnavailable(.strap) }
        } else {
            if command.storeScope == .strap, let strapStore,
               try CoreWrite.hasWorkoutDeletion(trimmedActionId, store: strapStore) {
                throw CoreUndoError.conflictingActionId(actionId: trimmedActionId)
            }
            let currentRev = try await currentRevision(for: command.storeScope)
            if let expected = command.expectedRevision, expected != currentRev {
                throw CoreUndoError.staleRevision(expected: expected, actual: currentRev)
            }
        }

        let zone = Self.resolvePkZone(command.zoneIdentifier)
        let receipt: WriteReceipt

        switch command.operation {
        case let .doseCommit(event, payloadHash, takenFromVial, explicitJournalMs):
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            let resolvedJournalMs = explicitJournalMs ?? journalClockNowMs()
            let stackReceipt = try await journalStore.commitDoseWithReceipt(
                event,
                stackCaptureId: "commit:\(trimmedActionId)",
                commitUtcMs: resolvedJournalMs,
                requestId: trimmedActionId,
                payloadHash: payloadHash,
                takenFromVial: takenFromVial
            )
            let newRev = try await journalStore.journalRevision()
            let token = mintToken(
                operationId: stackReceipt.operationId,
                storeScope: .journal,
                issuedRevision: newRev,
                madeAtMs: stackReceipt.commitUtcMs,
                endsAtMs: stackReceipt.undoDeadlineUtcMs,
                zoneIdentifier: command.zoneIdentifier,
                backingKind: .journalOperation(operationId: stackReceipt.operationId)
            )
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .journal,
                outcome: .applied,
                committedRevision: newRev,
                committedAtMs: stackReceipt.commitUtcMs,
                affectedDayIso: nil,
                undoToken: token
            )

        case let .doseDelete(doseId, journalOnly, explicitJournalMs):
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            let resolvedJournalMs = explicitJournalMs ?? journalClockNowMs()
            journalStore.updateOpContext(zone: zone, clock: { resolvedJournalMs / 1_000 })
            let deleted = try await journalStore.deleteDoseForUndo(
                doseId,
                operationId: trimmedActionId,
                journalOnly: journalOnly
            )
            guard deleted else { throw CoreUndoError.targetNotFound(id: doseId) }
            let newRev = try await journalStore.journalRevision()
            let endsAtMs = resolvedJournalMs + UndoTap.windowMs
            let token = mintToken(
                operationId: trimmedActionId,
                storeScope: .journal,
                issuedRevision: newRev,
                madeAtMs: resolvedJournalMs,
                endsAtMs: endsAtMs,
                zoneIdentifier: command.zoneIdentifier,
                backingKind: .journalOperation(operationId: trimmedActionId)
            )
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .journal,
                outcome: .applied,
                committedRevision: newRev,
                committedAtMs: resolvedJournalMs,
                affectedDayIso: nil,
                undoToken: token
            )

        case let .mealSave(entries, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            if entries.isEmpty {
                receipt = WriteReceipt(
                    actionId: trimmedActionId,
                    storeScope: .strap,
                    outcome: .unchanged,
                    committedRevision: strapMutationRevision,
                    committedAtMs: resolvedStrapMs,
                    affectedDayIso: nil,
                    undoToken: nil
                )
            } else {
                let days = Set(entries.map(\.day)).sorted()
                let saved: Bool
                if let journalStore {
                    let changed = try await MealDoses.change(
                        days,
                        ids: entries.map(\.id),
                        meals: strapStore,
                        journal: journalStore,
                        zone: zone
                    ) {
                        try await strapStore.saveFoodLogEntries(entries)
                    }
                    saved = changed.value
                } else {
                    saved = try await strapStore.saveFoodLogEntries(entries)
                }
                guard saved else {
                    throw CoreUndoError.writeRejected(reason: "Invalid meal entry refused by FoodLogStore")
                }
                strapMutationRevision &+= 1
                let baselineUpdated = Dictionary(uniqueKeysWithValues: entries.map { ($0.id, $0.updatedAt) })
                let token = mintToken(
                    operationId: "meal-save:\(trimmedActionId)",
                    storeScope: .strap,
                    issuedRevision: strapMutationRevision,
                    madeAtMs: resolvedStrapMs,
                    endsAtMs: resolvedStrapMs + UndoTap.windowMs,
                    zoneIdentifier: command.zoneIdentifier,
                    backingKind: .standaloneMealSave(
                        mealIds: entries.map(\.id),
                        baselineUpdatedAtByMealId: baselineUpdated
                    )
                )
                receipt = WriteReceipt(
                    actionId: trimmedActionId,
                    storeScope: .strap,
                    outcome: .applied,
                    committedRevision: strapMutationRevision,
                    committedAtMs: resolvedStrapMs,
                    affectedDayIso: days.first,
                    undoToken: token
                )
            }

        case let .mealDelete(mealIds, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            if mealIds.isEmpty {
                receipt = WriteReceipt(
                    actionId: trimmedActionId,
                    storeScope: .strap,
                    outcome: .unchanged,
                    committedRevision: strapMutationRevision,
                    committedAtMs: resolvedStrapMs,
                    affectedDayIso: nil,
                    undoToken: nil
                )
            } else if let journalStore {
                let changeResult = try await MealDoses.change(
                    [],
                    ids: mealIds,
                    meals: strapStore,
                    journal: journalStore,
                    zone: zone
                ) {
                    try await strapStore.deleteFoodLogEntries(ids: mealIds)
                }
                if changeResult.value.isEmpty {
                    receipt = WriteReceipt(
                        actionId: trimmedActionId,
                        storeScope: .strap,
                        outcome: .unchanged,
                        committedRevision: strapMutationRevision,
                        committedAtMs: resolvedStrapMs,
                        affectedDayIso: nil,
                        undoToken: nil
                    )
                } else {
                    strapMutationRevision &+= 1
                    let affectedDay = changeResult.value.first?.day
                    let token: UndoToken?
                    if let removal = changeResult.removal {
                        token = mintToken(
                            operationId: removal.id,
                            storeScope: .strap,
                            issuedRevision: strapMutationRevision,
                            madeAtMs: removal.madeAtMs,
                            endsAtMs: removal.endsAtMs,
                            zoneIdentifier: command.zoneIdentifier,
                            backingKind: .mealRemoval(removalId: removal.id)
                        )
                    } else {
                        token = mintToken(
                            operationId: "meal-del:\(trimmedActionId)",
                            storeScope: .strap,
                            issuedRevision: strapMutationRevision,
                            madeAtMs: resolvedStrapMs,
                            endsAtMs: resolvedStrapMs + UndoTap.windowMs,
                            zoneIdentifier: command.zoneIdentifier,
                            backingKind: .standaloneMealDelete(restorableEntries: changeResult.value)
                        )
                    }
                    receipt = WriteReceipt(
                        actionId: trimmedActionId,
                        storeScope: .strap,
                        outcome: .applied,
                        committedRevision: strapMutationRevision,
                        committedAtMs: resolvedStrapMs,
                        affectedDayIso: affectedDay,
                        undoToken: token
                    )
                }
            } else {
                let removed = try await strapStore.deleteFoodLogEntries(ids: mealIds)
                if removed.isEmpty {
                    receipt = WriteReceipt(
                        actionId: trimmedActionId,
                        storeScope: .strap,
                        outcome: .unchanged,
                        committedRevision: strapMutationRevision,
                        committedAtMs: resolvedStrapMs,
                        affectedDayIso: nil,
                        undoToken: nil
                    )
                } else {
                    strapMutationRevision &+= 1
                    let token = mintToken(
                        operationId: "meal-del:\(trimmedActionId)",
                        storeScope: .strap,
                        issuedRevision: strapMutationRevision,
                        madeAtMs: resolvedStrapMs,
                        endsAtMs: resolvedStrapMs + UndoTap.windowMs,
                        zoneIdentifier: command.zoneIdentifier,
                        backingKind: .standaloneMealDelete(restorableEntries: removed)
                    )
                    receipt = WriteReceipt(
                        actionId: trimmedActionId,
                        storeScope: .strap,
                        outcome: .applied,
                        committedRevision: strapMutationRevision,
                        committedAtMs: resolvedStrapMs,
                        affectedDayIso: removed.first?.day,
                        undoToken: token
                    )
                }
            }

        case let .customFoodSave(food, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            let saved = try await strapStore.saveCustomFood(food)
            guard saved else { throw CoreUndoError.writeRejected(reason: "Invalid CustomFood refused by FoodLogStore") }
            strapMutationRevision &+= 1
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .strap,
                outcome: .applied,
                committedRevision: strapMutationRevision,
                committedAtMs: resolvedStrapMs,
                affectedDayIso: nil,
                undoToken: nil
            )

        case let .customFoodDelete(foodId, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            guard let tap = try await strapStore.deleteCustomFood(id: foodId, nowMs: resolvedStrapMs) else {
                throw CoreUndoError.targetNotFound(id: foodId)
            }
            strapMutationRevision &+= 1
            let token = mintToken(
                operationId: tap.id,
                storeScope: .strap,
                issuedRevision: strapMutationRevision,
                madeAtMs: tap.madeAtMs,
                endsAtMs: tap.endsAtMs,
                zoneIdentifier: command.zoneIdentifier,
                backingKind: .strapUndoTap(operationId: tap.id)
            )
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .strap,
                outcome: .applied,
                committedRevision: strapMutationRevision,
                committedAtMs: tap.madeAtMs,
                affectedDayIso: tap.day,
                undoToken: token
            )

        case let .workoutDelete(workoutKey, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            let deletion: CoreWrite.WorkoutDeletion
            do {
                deletion = try await CoreWrite.deleteWorkout(
                    workoutKey, store: strapStore, nowMs: resolvedStrapMs, actionId: trimmedActionId,
                    source: .live, expectedRevision: command.expectedRevision, sessionRevision: strapMutationRevision
                )
            } catch CoreWrite.WorkoutDeleteError.conflictingActionId {
                throw CoreUndoError.conflictingActionId(actionId: trimmedActionId)
            } catch let CoreWrite.WorkoutDeleteError.staleRevision(expected, actual) {
                throw CoreUndoError.staleRevision(expected: expected, actual: actual)
            } catch WorkoutWriteRefusal.workoutGone {
                throw CoreUndoError.targetNotFound(id: workoutKey.deviceId)
            }
            let tap = deletion.tap
            strapMutationRevision = max(strapMutationRevision, deletion.revision)
            let token = deletion.undoAvailable ? mintToken(
                operationId: tap.id,
                storeScope: .strap,
                issuedRevision: deletion.revision,
                madeAtMs: tap.madeAtMs,
                endsAtMs: tap.endsAtMs,
                zoneIdentifier: command.zoneIdentifier,
                backingKind: .strapUndoTap(operationId: tap.id)
            ) : nil
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .strap,
                outcome: deletion.replayed ? .duplicateReplay : .applied,
                committedRevision: deletion.revision,
                committedAtMs: tap.madeAtMs,
                affectedDayIso: tap.day,
                undoToken: token,
                operationId: tap.id
            )

        case let .nightDelete(night, explicitStrapMs):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = explicitStrapMs ?? strapStore.clockNowMs()
            let tap = try await CoreSleepActions.deleteNight(night, store: strapStore, nowMs: resolvedStrapMs)
            strapMutationRevision &+= 1
            let token = mintToken(
                operationId: tap.id,
                storeScope: .strap,
                issuedRevision: strapMutationRevision,
                madeAtMs: tap.madeAtMs,
                endsAtMs: tap.endsAtMs,
                zoneIdentifier: command.zoneIdentifier,
                backingKind: .strapUndoTap(operationId: tap.id)
            )
            receipt = WriteReceipt(
                actionId: trimmedActionId,
                storeScope: .strap,
                outcome: .applied,
                committedRevision: strapMutationRevision,
                committedAtMs: tap.madeAtMs,
                affectedDayIso: tap.day,
                undoToken: token
            )
        }

        committedActions[replayKey] = CommittedActionRecord(fingerprint: command.fingerprint, receipt: receipt)
        return receipt
    }

    fileprivate func performUndo(_ token: UndoToken) async throws -> WriteReceipt {
        guard token.sessionId == sessionId else {
            throw CoreUndoError.forgedOrUnrecognizedToken(operationId: token.operationId)
        }
        guard token.restoreEpoch == restoreEpoch else {
            throw CoreUndoError.invalidatedByRestore(operationId: token.operationId)
        }
        guard issuedTokenSeals.contains(token.seal) else {
            throw CoreUndoError.forgedOrUnrecognizedToken(operationId: token.operationId)
        }

        let zone = Self.resolvePkZone(token.zoneIdentifier)

        switch token.backingKind {
        case let .strapUndoTap(operationId):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = strapStore.clockNowMs()
            let result = try await CanBeUndone.undo(operationId, strap: strapStore, zone: zone, nowMs: resolvedStrapMs)
            try Self.verifyUndoAnswer(result.answer, operationId: operationId, endsAtMs: token.endsAtMs, nowMs: resolvedStrapMs)
            issuedTokenSeals.remove(token.seal)
            strapMutationRevision &+= 1
            return WriteReceipt(
                actionId: "undo:\(operationId)",
                storeScope: .strap,
                outcome: .undone,
                committedRevision: strapMutationRevision,
                committedAtMs: resolvedStrapMs,
                affectedDayIso: result.day,
                undoToken: nil
            )

        case let .journalOperation(operationId):
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            let resolvedJournalMs = journalClockNowMs()
            let answer = try await CanBeUndone.undoJournal(operationId, journal: journalStore, journalNowMs: resolvedJournalMs)
            try Self.verifyUndoAnswer(answer, operationId: operationId, endsAtMs: token.endsAtMs, nowMs: resolvedJournalMs)
            issuedTokenSeals.remove(token.seal)
            let newRev = try await journalStore.journalRevision()
            return WriteReceipt(
                actionId: "undo:\(operationId)",
                storeScope: .journal,
                outcome: .undone,
                committedRevision: newRev,
                committedAtMs: resolvedJournalMs,
                affectedDayIso: nil,
                undoToken: nil
            )

        case let .mealRemoval(removalId):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            guard let journalStore else { throw CoreUndoError.storeUnavailable(.journal) }
            let resolvedJournalMs = journalClockNowMs()
            let answer = try await MealDoses.putBack(
                removalId,
                meals: strapStore,
                journal: journalStore,
                zone: zone,
                nowMs: resolvedJournalMs
            )
            try Self.verifyUndoAnswer(answer, operationId: removalId, endsAtMs: token.endsAtMs, nowMs: resolvedJournalMs)
            issuedTokenSeals.remove(token.seal)
            strapMutationRevision &+= 1
            return WriteReceipt(
                actionId: "undo:\(removalId)",
                storeScope: .strap,
                outcome: .undone,
                committedRevision: strapMutationRevision,
                committedAtMs: resolvedJournalMs,
                affectedDayIso: nil,
                undoToken: nil
            )

        case let .standaloneMealSave(mealIds, baselineUpdatedAt):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = strapStore.clockNowMs()
            guard token.madeAtMs <= resolvedStrapMs, resolvedStrapMs < token.endsAtMs else {
                throw CoreUndoError.expired(operationId: token.operationId, endsAtMs: token.endsAtMs, nowMs: resolvedStrapMs)
            }
            if let journalStore {
                let takenBack = try await MealDoses.takeBack(mealIds, typed: [], meals: strapStore, journal: journalStore, zone: zone)
                try Self.verifyUndoAnswer(takenBack.answer, operationId: token.operationId, endsAtMs: token.endsAtMs, nowMs: resolvedStrapMs)
                issuedTokenSeals.remove(token.seal)
                strapMutationRevision &+= 1
                return WriteReceipt(
                    actionId: "undo:\(token.operationId)",
                    storeScope: .strap,
                    outcome: .undone,
                    committedRevision: strapMutationRevision,
                    committedAtMs: resolvedStrapMs,
                    affectedDayIso: takenBack.entries.first?.day,
                    undoToken: nil
                )
            } else {
                let liveEntries = try await strapStore.foodLogEntries(ids: mealIds)
                guard !liveEntries.isEmpty else {
                    throw CoreUndoError.notFoundOrAlreadyUndone(operationId: token.operationId)
                }
                if let modified = liveEntries.first(where: { entry in
                    guard let baseline = baselineUpdatedAt[entry.id] else { return true }
                    return entry.updatedAt > baseline
                }) {
                    throw CoreUndoError.conflictChangedSince(
                        operationId: token.operationId,
                        blockingKind: "meal.changed",
                        blockingName: modified.name,
                        changedAtMs: Int64(modified.updatedAt) * 1_000
                    )
                }
                let removed = try await strapStore.deleteFoodLogEntries(ids: mealIds)
                guard !removed.isEmpty else {
                    throw CoreUndoError.notFoundOrAlreadyUndone(operationId: token.operationId)
                }
                issuedTokenSeals.remove(token.seal)
                strapMutationRevision &+= 1
                return WriteReceipt(
                    actionId: "undo:\(token.operationId)",
                    storeScope: .strap,
                    outcome: .undone,
                    committedRevision: strapMutationRevision,
                    committedAtMs: resolvedStrapMs,
                    affectedDayIso: removed.first?.day,
                    undoToken: nil
                )
            }

        case let .standaloneMealDelete(restorableEntries):
            guard let strapStore else { throw CoreUndoError.storeUnavailable(.strap) }
            let resolvedStrapMs = strapStore.clockNowMs()
            guard token.madeAtMs <= resolvedStrapMs, resolvedStrapMs < token.endsAtMs else {
                throw CoreUndoError.expired(operationId: token.operationId, endsAtMs: token.endsAtMs, nowMs: resolvedStrapMs)
            }
            let existing = try await strapStore.foodLogEntries(ids: restorableEntries.map(\.id))
            if let conflict = existing.first(where: { !restorableEntries.contains($0) }) {
                throw CoreUndoError.conflictChangedSince(
                    operationId: token.operationId,
                    blockingKind: "meal.changed",
                    blockingName: conflict.name,
                    changedAtMs: Int64(conflict.updatedAt) * 1_000
                )
            }
            guard let restoredCount = try await strapStore.restoreFoodLogEntries(restorableEntries) else {
                throw CoreUndoError.writeRejected(reason: "Meal restoration conflicted with concurrent store state")
            }
            guard restoredCount > 0 else {
                throw CoreUndoError.notFoundOrAlreadyUndone(operationId: token.operationId)
            }
            issuedTokenSeals.remove(token.seal)
            strapMutationRevision &+= 1
            return WriteReceipt(
                actionId: "undo:\(token.operationId)",
                storeScope: .strap,
                outcome: .undone,
                committedRevision: strapMutationRevision,
                committedAtMs: resolvedStrapMs,
                affectedDayIso: restorableEntries.first?.day,
                undoToken: nil
            )
        }
    }

    private func mintToken(
        operationId: String,
        storeScope: UndoStoreScope,
        issuedRevision: UInt64,
        madeAtMs: Int64,
        endsAtMs: Int64,
        zoneIdentifier: String,
        backingKind: UndoToken.BackingKind
    ) -> UndoToken {
        let seal = UUID()
        issuedTokenSeals.insert(seal)
        return UndoToken(
            seal: seal,
            sessionId: sessionId,
            restoreEpoch: restoreEpoch,
            session: self,
            operationId: operationId,
            storeScope: storeScope,
            issuedRevision: issuedRevision,
            madeAtMs: madeAtMs,
            endsAtMs: endsAtMs,
            zoneIdentifier: zoneIdentifier,
            backingKind: backingKind
        )
    }

    private static func verifyUndoAnswer(
        _ answer: UndoAnswer,
        operationId: String,
        endsAtMs: Int64,
        nowMs: Int64
    ) throws {
        switch answer {
        case .done:
            return
        case .tooLate:
            throw CoreUndoError.expired(operationId: operationId, endsAtMs: endsAtMs, nowMs: nowMs)
        case .notFound:
            throw CoreUndoError.notFoundOrAlreadyUndone(operationId: operationId)
        case let .changedSince(kind, name, atMs):
            throw CoreUndoError.conflictChangedSince(
                operationId: operationId,
                blockingKind: kind,
                blockingName: name,
                changedAtMs: atMs
            )
        }
    }

    private static func resolvePkZone(_ zoneIdentifier: String) -> PkZone {
        PkZone.identifier(zoneIdentifier) ?? .utc
    }
}
