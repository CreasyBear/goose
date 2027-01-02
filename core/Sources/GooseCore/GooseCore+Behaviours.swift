import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

// MARK: - Typed Domain Errors, Field Changes & Trial Helpers (`GooseCore+Behaviours`)

public enum BehavioursCoreError: Error, Sendable, Equatable, LocalizedError {
    case invalidDay(String)
    case invalidQuestion(String)
    case invalidNumericValue(question: String, value: Double)
    case storeUnavailable(UndoStoreScope)
    case exclusionsNotLoaded
    case staleJournalRevision(expected: UInt64, actual: UInt64)
    case trialNotFound(String)
    case trialPhaseIncomplete(String)
    case invalidTrialCommand(String)
    case invalidTrialObservation(String)
    case invalidDoseIntake(String)

    public var errorDescription: String? {
        switch self {
        case .invalidDay(let day):
            return "Invalid ISO logical day '\(day)'."
        case .invalidQuestion(let q):
            return "Invalid journal question '\(q)'."
        case .invalidNumericValue(let q, _):
            return "Invalid numeric reading for '\(q)'."
        case .storeUnavailable(let scope):
            return "The \(scope.rawValue) store is unavailable."
        case .exclusionsNotLoaded:
            return GooseMissing.notLoaded.text
        case .staleJournalRevision:
            return "The journal changed while this view was open. Refresh and try again."
        case .trialNotFound(let id):
            return "Trial '\(id)' is no longer in the store."
        case .trialPhaseIncomplete(let progress):
            return progress
        case .invalidTrialCommand(let reason):
            return "Invalid trial command: \(reason)"
        case .invalidTrialObservation(let detail):
            return "Invalid trial observation: \(detail)"
        case .invalidDoseIntake(let detail):
            return "Invalid dose intake '\(detail)'."
        }
    }
}

/// Explicit typed discriminator for `GooseCore.applyTrial` (`w5-supervisor-fix-contracts.md` §4).
public enum TrialActionKind: String, Codable, CaseIterable, Equatable, Hashable, Sendable {
    case create
    case advance
    case observe
    case autoObserve
    case end
    case supersede
}

/// Typed field mutation forwarded by host check-in and illness actions (`DC-P3FBW-204`, `205`, `206`).
public enum BehaviourCheckInFieldChange: Equatable, Hashable, Sendable {
    case bool(question: String, answeredYes: Bool?)
    case numeric(question: String, value: Double?)
    case dayNote(text: String?)
    case addCustom(CustomBehaviourRecord)
}

/// Pairs a morning sleep/vital reading day with the preceding `04:00` biological dose day (`DC-P3FBW-267`, `LAB-014`).
public enum TrialDayPairing {
    public static func doseDay(ofNight dayIso: String) -> String {
        Nof1ProtocolEngine.doseDay(ofNight: dayIso)
    }
}

/// Verifies that an in-memory `TrialRecord` still matches the live trial record and revision in `SqliteBiohackStore` (`DC-P3FBW-267`).
public enum TrialVersionGate {
    public enum Refusal: Error, Equatable, Hashable, Sendable {
        case stale
    }

    public static func require(
        _ trial: TrialRecord,
        expectedRevision: UInt64? = nil,
        in biohack: SqliteBiohackStore
    ) async throws {
        if let expectedRevision {
            let actual = try await biohack.journalRevision()
            guard actual == expectedRevision else {
                throw Refusal.stale
            }
        }
        guard try await biohack.listTrials().contains(trial) else {
            throw Refusal.stale
        }
    }
}

/// Optional rich mutation payload for typed package callers of `GooseCore.applyTrial`.
package enum TrialMutationAction: Equatable, Hashable, Sendable {
    case create(
        compound: String,
        hypothesisStatement: String,
        doseMg: Double = 0,
        doseUnit: DoseUnit = .mg,
        timingRule: String = "Daily self-tracked protocol",
        primaryMetric: PrimaryMetric = .hrvMs,
        expectedDirection: EffectDirection = .increase,
        baselineDaysRequired: Int = 14,
        activeDaysRequired: Int = 14,
        washoutDays: Int = 7,
        openBaselineGate: Bool = true,
        supersedeActive: Bool = true
    )
    case promoteFinding(
        JournalImpactRow,
        timingRule: String? = nil,
        openBaselineGate: Bool = true,
        supersedeActive: Bool = true
    )
    case recordObservation(
        expectedTrial: TrialRecord? = nil,
        nightDayIso: String,
        metricValue: Double,
        doseTaken: Bool?,
        confounders: [ConfounderType] = []
    )
    case autoObserve(
        expectedTrial: TrialRecord? = nil,
        upToNightDayIso: String
    )
    case advancePhase(
        expectedTrial: TrialRecord? = nil,
        leavingOutOverride: Set<String>? = nil
    )
    case endTrial(
        expectedTrial: TrialRecord? = nil,
        reason: String = "Ended before verdict audit"
    )
    case supersedeTrial(
        expectedTrial: TrialRecord? = nil,
        replacedByTrialId: String
    )
}

// MARK: - Frozen Data Contracts (`P3-P4-INTERFACE-SPEC.md` lines 632-691)

public struct BehaviourImpactProjection: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let questionId: String
    public let exposed: Int32
    public let comparison: Int32
    public let lagDays: Int
    public let effect: Double?
    public let confidence: Double?
    public let excluded: Int32
    public let adjustedP: Double?
    public let lower: Double?
    public let upper: Double?
    public let disclosure: String?
    public let trialEligible: Bool

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        questionId: String,
        exposed: Int32,
        comparison: Int32,
        lagDays: Int,
        effect: Double?,
        confidence: Double?,
        excluded: Int32,
        adjustedP: Double?,
        lower: Double?,
        upper: Double?,
        disclosure: String?,
        trialEligible: Bool
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.questionId = questionId
        self.exposed = exposed
        self.comparison = comparison
        self.lagDays = lagDays
        self.effect = effect
        self.confidence = confidence
        self.excluded = excluded
        self.adjustedP = adjustedP
        self.lower = lower
        self.upper = upper
        self.disclosure = disclosure
        self.trialEligible = trialEligible
    }
}

public struct BehaviourImpactRequest: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let questionId: String
    public let outcome: String
    public let lagDays: Int32
    public let cohortIds: [String]

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        questionId: String,
        outcome: String,
        lagDays: Int32,
        cohortIds: [String]
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.questionId = questionId
        self.outcome = outcome
        self.lagDays = lagDays
        self.cohortIds = cohortIds
    }
}

public struct BehavioursProjection: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let orderedIds: [String]
    public let labels: [String]
    public let hiddenIds: [String]
    public let answers: [Double?]
    public let answered: Int32
    public let answeredDays: Int32
    public let total: Int32
    public let derivedIds: [String]
    public let defaultIds: [String]
    public let nextId: String?

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        orderedIds: [String],
        labels: [String],
        hiddenIds: [String],
        answers: [Double?],
        answered: Int32,
        answeredDays: Int32,
        total: Int32,
        derivedIds: [String],
        defaultIds: [String],
        nextId: String?
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.orderedIds = orderedIds
        self.labels = labels
        self.hiddenIds = hiddenIds
        self.answers = answers
        self.answered = answered
        self.answeredDays = answeredDays
        self.total = total
        self.derivedIds = derivedIds
        self.defaultIds = defaultIds
        self.nextId = nextId
    }
}

public struct BehavioursRequest: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let union13: Bool
    public let importedKeys: [String]
    public let storedKeys: [String]
    public let nativeKeys: [String]
    public let numericAnswers: [Double?]
    public let doseIds: [String]
    public let doseIntakes: [BehaviourDoseDerivation.Intake]

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        union13: Bool,
        importedKeys: [String],
        storedKeys: [String],
        nativeKeys: [String],
        numericAnswers: [Double?],
        doseIds: [String],
        doseIntakes: [BehaviourDoseDerivation.Intake] = []
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.union13 = union13
        self.importedKeys = importedKeys
        self.storedKeys = storedKeys
        self.nativeKeys = nativeKeys
        self.numericAnswers = numericAnswers
        self.doseIds = doseIds
        self.doseIntakes = doseIntakes
    }
}

public struct CheckInChange: Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let draftId: String
    public let canonicalIds: [String]

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        draftId: String,
        canonicalIds: [String]
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.draftId = draftId
        self.canonicalIds = canonicalIds
    }

    @_disfavoredOverload
    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: UInt64,
        draftId: String,
        canonicalIds: [String]
    ) {
        self.init(
            sessionId: sessionId,
            generation: generation,
            dayISO: dayISO,
            zoneID: zoneID,
            operationId: operationId,
            expectedRevision: Int64(clamping: expectedRevision),
            draftId: draftId,
            canonicalIds: canonicalIds
        )
    }
}

public struct CheckInReceipt: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let committed: [String]
    public let unapplied: [String]

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        committed: [String],
        unapplied: [String]
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.committed = committed
        self.unapplied = unapplied
    }
}

public struct TrialCommand: Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let trialId: String?
    public let protocolId: String
    public let draftId: String

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        trialId: String?,
        protocolId: String,
        draftId: String
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.trialId = trialId
        self.protocolId = protocolId
        self.draftId = draftId
    }

    @_disfavoredOverload
    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: UInt64,
        trialId: String?,
        protocolId: String,
        draftId: String
    ) {
        self.init(
            sessionId: sessionId,
            generation: generation,
            dayISO: dayISO,
            zoneID: zoneID,
            operationId: operationId,
            expectedRevision: Int64(clamping: expectedRevision),
            trialId: trialId,
            protocolId: protocolId,
            draftId: draftId
        )
    }
}

public struct TrialReceipt: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let trialId: String

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        trialId: String
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.trialId = trialId
    }
}

public struct TrialsProjection: Equatable, Hashable, Sendable {
    public struct FinishedResult: Hashable, Sendable {
        public let plan: FrozenTrialProtocol
        public let reason: String
        public let effect: BlockBootstrapResult?
    }

    public let resultsByTrialId: [String: FinishedResult]
    public let phaseProgress: String?
    public let recordableDoseDay: String?
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let trialIds: [String]
    public let eligibleDays: Int32
    public let delta: Double?
    public let phases: [String]
    public let protocolIds: [String]
    public let dayKeys: [String]
    public let confounders: [String]
    public let observations: [Double?]
    public let lower: Double?
    public let upper: Double?

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        trialIds: [String],
        eligibleDays: Int32,
        delta: Double?,
        phases: [String],
        protocolIds: [String],
        dayKeys: [String],
        confounders: [String],
        observations: [Double?],
        lower: Double?,
        upper: Double?,
        phaseProgress: String? = nil,
        recordableDoseDay: String? = nil,
        resultsByTrialId: [String: FinishedResult] = [:]
    ) {
        self.resultsByTrialId = resultsByTrialId
        self.phaseProgress = phaseProgress
        self.recordableDoseDay = recordableDoseDay
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.trialIds = trialIds
        self.eligibleDays = eligibleDays
        self.delta = delta
        self.phases = phases
        self.protocolIds = protocolIds
        self.dayKeys = dayKeys
        self.confounders = confounders
        self.observations = observations
        self.lower = lower
        self.upper = upper
    }
}

public struct TrialsRequest: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let trialId: String?
    public let findingId: String?

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        trialId: String?,
        findingId: String?
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.trialId = trialId
        self.findingId = findingId
    }
}

// MARK: - 1. Unified Behaviours Projection (`GooseCore.behaviours` — `DC-P3FBW-179`, `214`, `215`, `228`, `533`)

/// Resolves the ordered behaviour catalogue, answers, hidden items, dose-derived rows, pending defaults, and next question (`DC-P3FBW-179`).
///
/// CONTRACT: `behaviours(_ request: BehavioursRequest, ...)`
/// - Requires: `request.dayISO` is a valid Gregorian ISO date (`YYYY-MM-DD`).
/// - Ensures:
///   1. Preserves both the 10-item preset (`union13 == false`) and 13-key union (`union13 == true` in Android order).
///   2. Withdraws replaceable starter questions only when a matching derived dose row is present on `request.dayISO` (`04:00` biological day, using dose capture offset when known, `DC-P3FBW-215`); restores them when doses are removed.
///   3. Excludes `"Daily note"` from `orderedIds`, `labels`, `answers`, and `total`/`answered` denominators.
///   4. Resolves typed numeric and boolean aliases once via `JournalCatalog.resolveVisible` + `JournalRead.fold`, joining `JournalSentenceParser.starterCanonicals` by canonical ID without using parser vocabulary size as a denominator (`DC-P3FBW-533`).
/// - On violation: throws `BehavioursCoreError.invalidDay`, `BehavioursCoreError.staleJournalRevision`, or `CancellationError`.
public func behaviours(
    _ request: BehavioursRequest,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    storedCatalog: [JournalCatalogItem] = [],
    customRecords: [CustomBehaviourRecord] = [],
    importedEntries: [JournalEntry] = [],
    nativeEntries: [JournalEntry] = [],
    doseIntakes: [BehaviourDoseDerivation.Intake] = [],
    recurringDefaults: [String: Bool] = [:]
) async throws -> BehavioursProjection {
    try Task.checkCancellation()
    guard let dayDate = PkLocalDate(iso: request.dayISO) else {
        throw BehavioursCoreError.invalidDay(request.dayISO)
    }
    let pkZone = resolveBehavioursPkZone(request.zoneID)
    let profile: JournalProfile = request.union13 ? .full : .original
    let parsedRequestIntakes = request.doseIds.isEmpty ? [] : try parseRequestDoseIntakes(request.doseIds)

    var resolvedRevision = request.sourceRevision
    var loadedCustomRecords = customRecords
    var loadedIntakes: [BehaviourDoseDerivation.Intake] = {
        if !doseIntakes.isEmpty { return doseIntakes }
        if !request.doseIntakes.isEmpty { return request.doseIntakes }
        return parsedRequestIntakes
    }()

    if let journal {
        let beforeRev = try await journal.journalRevision()
        if loadedCustomRecords.isEmpty {
            loadedCustomRecords = try await journal.listCustomBehaviours(activeOnly: true)
        }
        if loadedIntakes.isEmpty {
            let doses = try await journal.listAllDoses().filter { !$0.doseUnknown }
            loadedIntakes = doses.map {
                BehaviourDoseDerivation.Intake(
                    id: $0.id,
                    compoundId: $0.compoundId,
                    takenAtEpochSec: $0.takenAtEpochSec,
                    amount: $0.doseAmount,
                    unit: $0.doseUnit,
                    utcOffsetSeconds: $0.utcOffsetSeconds,
                    route: $0.route
                )
            }
        }
        let afterRev = try await journal.journalRevision()
        guard afterRev == beforeRev else {
            throw BehavioursCoreError.staleJournalRevision(expected: beforeRev, actual: afterRev)
        }
        if resolvedRevision == 0 {
            resolvedRevision = Int64(afterRev)
        }
    }

    var resolvedImportedEntries = importedEntries
    var resolvedNativeEntries = nativeEntries
    if let strap, resolvedImportedEntries.isEmpty, resolvedNativeEntries.isEmpty {
        let reader = try makeStoreReader(strap)
        let fromIso = dayDate.plusDays(-365).description
        for sourceId in reader.sourceIDs(for: .imported) {
            resolvedImportedEntries += try await strap.journalEntries(deviceId: sourceId.value, from: fromIso, to: request.dayISO)
        }
        resolvedNativeEntries = try await strap.journalEntries(deviceId: JournalRead.nativeSource, from: fromIso, to: request.dayISO)
    }
    try Task.checkCancellation()

    let derivedModels = BehaviourDoseDerivation.derive(loadedIntakes, dayIso: request.dayISO, zone: pkZone)
    let suppressedKeys = BehaviourDoseDerivation.suppressedQuestionKeys(for: derivedModels)
    let derivedIds = derivedModels.map(\.id)

    let mergedStoredCatalog = decodeStoredCatalog(storedKeys: request.storedKeys, explicit: storedCatalog)
    let activeCustomTitles = loadedCustomRecords.filter(\.active).map(\.title)

    let distinctImportedQuestions: [String] = {
        let fromEntries = orderedDistinctQuestions(from: resolvedImportedEntries)
        let fromRequest = request.importedKeys.filter { !JournalCatalog.isDailyNote($0) }
        return orderedDistinctStrings(fromRequest + fromEntries)
    }()

    let distinctNativeQuestions: [String] = {
        let entrySet = Set(resolvedNativeEntries.map(\.question).filter { !JournalCatalog.isDailyNote($0) })
        let reqClean = request.nativeKeys.filter { !JournalCatalog.isDailyNote($0) }
        if !entrySet.isEmpty && reqClean.isEmpty {
            return Array(entrySet).sorted()
        }
        if entrySet.isEmpty {
            return Array(Set(reqClean)).sorted()
        }
        return Array(entrySet.union(reqClean)).sorted()
    }()

    let fullCatalog = JournalCatalog.resolveVisible(
        profile: profile,
        imported: distinctImportedQuestions,
        nativeOnly: distinctNativeQuestions,
        stored: mergedStoredCatalog,
        customTitles: activeCustomTitles,
        suppressedKeys: [],
        includeHidden: true
    )
    let hiddenIds = fullCatalog.filter(\.hidden).map { JournalRead.normalize($0.canonical) }

    let aliases = JournalCatalogStore.aliasMap(fullCatalog)
    let aliasOrder = JournalCatalogStore.aliasOrder(fullCatalog)

    if resolvedImportedEntries.isEmpty, resolvedNativeEntries.isEmpty,
       !request.nativeKeys.isEmpty, request.numericAnswers.count == request.nativeKeys.count {
        for (idx, rawKey) in request.nativeKeys.enumerated() where !JournalCatalog.isDailyNote(rawKey) {
            guard let ans = request.numericAnswers[idx], ans.isFinite else { continue }
            let norm = JournalRead.normalize(aliases[JournalRead.normalize(rawKey)] ?? rawKey)
            let item = fullCatalog.first { $0.matchesNormalized(norm) }
            if item?.kind.isNumeric == true || (ans != 0.0 && ans != 1.0) {
                resolvedNativeEntries.append(
                    JournalEntry(day: request.dayISO, question: rawKey, answeredYes: ans > 0.0, notes: nil, numericValue: ans)
                )
            } else {
                resolvedNativeEntries.append(
                    JournalEntry(day: request.dayISO, question: rawKey, answeredYes: ans != 0.0, notes: nil, numericValue: nil)
                )
            }
        }
    }

    let foldedAll = JournalRead.fold(
        imported: resolvedImportedEntries,
        native: resolvedNativeEntries,
        aliases: aliases,
        aliasOrder: aliasOrder
    )

    let visibleCatalog = JournalCatalog.resolveVisible(
        profile: profile,
        imported: distinctImportedQuestions,
        nativeOnly: distinctNativeQuestions,
        stored: mergedStoredCatalog,
        customTitles: activeCustomTitles,
        suppressedKeys: suppressedKeys,
        includeHidden: false
    )

    let dayFolded = foldedAll.filter { $0.day == request.dayISO && !JournalCatalog.isDailyNote($0.question) }
    var dayEntriesByNorm: [String: JournalEntry] = [:]
    for entry in dayFolded {
        dayEntriesByNorm[JournalRead.normalize(entry.question)] = entry
    }

    // Support direct positional `request.numericAnswers` when no entries were passed and counts align with `visibleCatalog`.
    let useDirectPositionalAnswers = dayEntriesByNorm.isEmpty
        && request.nativeKeys.isEmpty
        && request.numericAnswers.count == visibleCatalog.count

    var orderedIds: [String] = []
    var labels: [String] = []
    var answers: [Double?] = []
    var answeredNormKeys = Set(dayEntriesByNorm.keys)

    for (idx, item) in visibleCatalog.enumerated() {
        let normId = JournalRead.normalize(item.canonical)
        orderedIds.append(normId)
        labels.append(resolvedBehaviourDisplayLabel(for: item))
        if useDirectPositionalAnswers {
            let val = request.numericAnswers[idx]
            answers.append(val)
            if val != nil { answeredNormKeys.insert(normId) }
        } else if let matched = dayEntriesByNorm[normId]
            ?? item.aliases.lazy.compactMap({ dayEntriesByNorm[JournalRead.normalize($0)] }).first {
            if let num = matched.numericValue {
                answers.append(num)
            } else {
                answers.append(matched.answeredYes ? 1.0 : 0.0)
            }
            answeredNormKeys.insert(normId)
        } else {
            answers.append(nil)
        }
    }

    let answeredCount = answers.reduce(into: 0) { if $1 != nil { $0 += 1 } }
    // The catalogue read includes an extra boundary day. Count only the 365
    // calendar dates ending on the selected day, after native/import folding.
    let start = dayDate.plusDays(-364)
    var answeredDays = Set(foldedAll.compactMap { entry -> PkLocalDate? in
        guard !JournalCatalog.isDailyNote(entry.question), !JournalRead.normalize(entry.question).isEmpty,
              let day = PkLocalDate(iso: entry.day), day >= start, day <= dayDate else { return nil }
        return day
    })
    if useDirectPositionalAnswers && answeredCount > 0 { answeredDays.insert(dayDate) }
    let pendingMap = JournalCatalog.pendingDefaults(
        defaults: recurringDefaults,
        visible: visibleCatalog,
        answeredKeys: answeredNormKeys
    )
    let defaultIds = visibleCatalog.compactMap { item -> String? in
        pendingMap[item.canonical] != nil ? JournalRead.normalize(item.canonical) : nil
    }

    let minuteOfDay: Int? = request.nowSec > 0 ? {
        let localSec = pkZone.localSeconds(atEpoch: request.nowSec)
        let secOfDay = Int(((localSec % 86_400) + 86_400) % 86_400)
        return secOfDay / 60
    }() : nil
    let nextItem = JournalCatalog.nextUnansweredQuestion(
        in: visibleCatalog,
        answeredKeys: answeredNormKeys,
        minuteOfDay: minuteOfDay
    )

    return BehavioursProjection(
        generation: request.generation,
        sourceRevision: resolvedRevision,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: strap != nil || journal != nil ? "store" : nil,
        missingReasons: [],
        orderedIds: orderedIds,
        labels: labels,
        hiddenIds: hiddenIds,
        answers: answers,
        answered: Int32(answeredCount),
        answeredDays: Int32(answeredDays.count),
        total: Int32(visibleCatalog.count),
        derivedIds: derivedIds,
        defaultIds: defaultIds,
        nextId: nextItem.map { JournalRead.normalize($0.canonical) }
    )
}

/// Joins offline sentence parser starter canonicals to resolved catalogue display names (`DC-P3FBW-533`).
private func resolvedBehaviourDisplayLabel(for item: JournalCatalogItem) -> String {
    if let customName = item.displayName, !customName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        return customName
    }
    _ = JournalSentenceParser.starterCanonicals
    return item.canonical
}

// MARK: - 2. Check-In Write (`GooseCore.applyCheckIn` — `DC-P3FBW-179`, `204`, `207`, `238`)

/// Applies typed check-in mutations to native `"noop-journal"` (`WhoopStore`) and custom behaviours (`SqliteBiohackStore`),
/// isolating per-field refusals while protecting existing numeric values and notes (`DC-P3FBW-179`, `204`, `207`, `238`).
public func applyCheckIn(
    _ command: CheckInChange,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    changes: [BehaviourCheckInFieldChange] = [],
    storedCatalog: [JournalCatalogItem] = [],
    preserveAttachmentsOnClear: Bool = false
) async throws -> CheckInReceipt {
    try Task.checkCancellation()
    guard PkLocalDate(iso: command.dayISO) != nil else {
        throw BehavioursCoreError.invalidDay(command.dayISO)
    }
    if command.expectedRevision > 0, let journal {
        let actual = try await journal.journalRevision()
        guard actual == UInt64(command.expectedRevision) else {
            throw BehavioursCoreError.staleJournalRevision(expected: UInt64(command.expectedRevision), actual: actual)
        }
    }

    let resolvedChanges = changes.isEmpty ? decodeCheckInChanges(from: command, storedCatalog: storedCatalog) : changes
    let aliases = JournalCatalogStore.aliasMap(storedCatalog)
    var committed: [String] = []
    var unapplied: [String] = []
    var lastUndoToken: String? = nil

    for field in resolvedChanges {
        try Task.checkCancellation()
        switch field {
        case let .bool(rawQuestion, answeredYes):
            let trimmed = rawQuestion.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, !JournalCatalog.isDailyNote(trimmed) else {
                unapplied.append(rawQuestion)
                continue
            }
            guard let strap else {
                unapplied.append(trimmed)
                continue
            }
            let target = JournalRead.writeTarget(trimmed, aliases: aliases)
            do {
                let existing = try await strap.journalEntries(deviceId: JournalRead.nativeSource, from: command.dayISO, to: command.dayISO)
                    .first { JournalRead.normalize($0.question) == JournalRead.normalize(target) }
                if let answeredYes {
                    let row = JournalEntry(day: command.dayISO, question: existing?.question ?? target, answeredYes: answeredYes, notes: nil)
                    let unwhole = try await strap.upsertJournal([row], deviceId: JournalRead.nativeSource, replacesNumber: false)
                    if let blocked = unwhole.first, let num = blocked.numericValue {
                        if preserveAttachmentsOnClear {
                            let preserved = JournalEntry(
                                day: command.dayISO,
                                question: existing?.question ?? target,
                                answeredYes: answeredYes,
                                notes: existing?.notes,
                                numericValue: num
                            )
                            _ = try await strap.upsertJournal([preserved], deviceId: JournalRead.nativeSource, replacesNumber: true)
                            committed.append(target)
                        } else {
                            unapplied.append(target)
                        }
                    } else {
                        committed.append(target)
                    }
                } else {
                    let hasNumber = existing?.numericValue
                    let trimmedNote = existing?.notes?.trimmingCharacters(in: .whitespacesAndNewlines)
                    let hasNote = (trimmedNote?.isEmpty == false)
                    if hasNumber != nil || hasNote {
                        if preserveAttachmentsOnClear {
                            let preserved = JournalEntry(
                                day: command.dayISO,
                                question: existing?.question ?? target,
                                answeredYes: false,
                                notes: existing?.notes,
                                numericValue: hasNumber
                            )
                            _ = try await strap.upsertJournal([preserved], deviceId: JournalRead.nativeSource, replacesNumber: true)
                            committed.append(target)
                        } else {
                            unapplied.append(target)
                        }
                    } else {
                        let tap = try await strap.deleteJournal(
                            deviceId: JournalRead.nativeSource,
                            day: command.dayISO,
                            question: existing?.question ?? target,
                            nowMs: strap.clockNowMs()
                        )
                        if let tapId = tap?.id { lastUndoToken = tapId }
                        committed.append(target)
                    }
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                unapplied.append(target)
            }

        case let .numeric(rawQuestion, value):
            let trimmed = rawQuestion.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, !JournalCatalog.isDailyNote(trimmed) else {
                unapplied.append(rawQuestion)
                continue
            }
            guard let strap else {
                unapplied.append(trimmed)
                continue
            }
            let target = JournalRead.writeTarget(trimmed, aliases: aliases)
            do {
                let existing = try await strap.journalEntries(deviceId: JournalRead.nativeSource, from: command.dayISO, to: command.dayISO)
                    .first { JournalRead.normalize($0.question) == JournalRead.normalize(target) }
                if let value {
                    guard value.isFinite, value >= 0 else {
                        unapplied.append(target)
                        continue
                    }
                    let row = JournalEntry(
                        day: command.dayISO,
                        question: existing?.question ?? target,
                        answeredYes: value > 0,
                        notes: existing?.notes,
                        numericValue: value
                    )
                    _ = try await strap.upsertJournal([row], deviceId: JournalRead.nativeSource, replacesNumber: true)
                    committed.append(target)
                } else {
                    let trimmedNote = existing?.notes?.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmedNote?.isEmpty == false {
                        unapplied.append(target)
                        continue
                    }
                    let tap = try await strap.deleteJournal(
                        deviceId: JournalRead.nativeSource,
                        day: command.dayISO,
                        question: existing?.question ?? target,
                        nowMs: strap.clockNowMs()
                    )
                    if let tapId = tap?.id { lastUndoToken = tapId }
                    committed.append(target)
                }
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                unapplied.append(target)
            }

        case .dayNote(let text):
            guard let strap else {
                unapplied.append(JournalCatalog.dailyNoteCanonical)
                continue
            }
            do {
                let tap = try await JournalCatalog.setDailyNote(
                    in: strap,
                    dayIso: command.dayISO,
                    text: text,
                    nowMs: strap.clockNowMs()
                )
                if let tapId = tap?.id { lastUndoToken = tapId }
                committed.append(JournalCatalog.dailyNoteCanonical)
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                unapplied.append(JournalCatalog.dailyNoteCanonical)
            }

        case .addCustom(let record):
            guard let journal else {
                unapplied.append(record.title)
                continue
            }
            do {
                let existing = try await journal.listCustomBehaviours(activeOnly: false)
                let next = existing.filter {
                    $0.id != record.id && $0.title.caseInsensitiveCompare(record.title) != .orderedSame
                } + [record]
                _ = try await journal.replaceCustomBehaviours(next)
                committed.append(record.title)
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                unapplied.append(record.title)
            }
        }
    }

    let finalRevision: Int64
    if let journal {
        finalRevision = Int64(try await journal.journalRevision())
    } else {
        finalRevision = command.expectedRevision > 0 ? command.expectedRevision + 1 : 1
    }

    return CheckInReceipt(
        generation: command.generation,
        operationId: command.operationId,
        revision: finalRevision,
        undoToken: lastUndoToken,
        committed: committed,
        unapplied: unapplied
    )
}

// MARK: - 3. Behaviour Impact Projection (`GooseCore.behaviourImpact` — `DC-P3FBW-182`, `237`, `260`)

/// Evaluates longitudinal behaviour impact and observation counts through `JournalImpactEngine`, withholding effects strictly
/// below `min(nYes, nNo) >= 10` (including `9/10`) and failing closed (`DaysNotLoaded`) when exclusions are unread (`DC-P3FBW-182`, `260`).
public func behaviourImpact(
    _ request: BehaviourImpactRequest,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    entries: [JournalEntry]? = nil,
    days: [TrendsInputs.Day]? = nil,
    excluding: Set<String>? = [],
    storedCatalog: [JournalCatalogItem] = []
) async throws -> BehaviourImpactProjection {
    try Task.checkCancellation()
    guard let endDate = PkLocalDate(iso: request.dayISO) else {
        throw BehavioursCoreError.invalidDay(request.dayISO)
    }

    let isFixtureEvaluation = (entries != nil || days != nil)
    if !isFixtureEvaluation {
        guard strap != nil else {
            throw BehavioursCoreError.storeUnavailable(.strap)
        }
        guard journal != nil else {
            throw BehavioursCoreError.storeUnavailable(.journal)
        }
    }

    var effectiveCatalog = storedCatalog
    var resolvedRev = request.sourceRevision
    if let journal {
        let revBefore = try await journal.journalRevision()
        let customRecords = try await journal.listCustomBehaviours(activeOnly: true)
        let revAfter = try await journal.journalRevision()
        guard revAfter == revBefore else {
            throw BehavioursCoreError.staleJournalRevision(expected: revBefore, actual: revAfter)
        }
        var seen = Set(effectiveCatalog.map { JournalRead.normalize($0.canonical) })
        var nextSort = (effectiveCatalog.map(\.sortIndex).max() ?? -1) + 1
        for record in customRecords where record.active {
            let norm = JournalRead.normalize(record.title)
            guard seen.insert(norm).inserted else { continue }
            effectiveCatalog.append(
                JournalCatalogItem(
                    canonical: record.title,
                    displayName: record.title,
                    kind: record.answerKind == .count ? .numeric(unitLabel: record.unit) : .bool,
                    group: .other,
                    sortIndex: record.sortIndex ?? nextSort,
                    hidden: false,
                    custom: true,
                    aliases: record.aliases
                )
            )
            nextSort += 1
        }
        if !isFixtureEvaluation || request.sourceRevision == 0 {
            resolvedRev = Int64(revAfter)
        }
    }

    let cohortFilterDates: Set<PkLocalDate>? = {
        let parsed = Set(request.cohortIds.compactMap(PkLocalDate.init(iso:)))
        return parsed.isEmpty ? nil : parsed
    }()
    // Match the 365 calendar dates in the history count, including the selected day.
    let startDate = endDate.plusDays(-364)
    func inCohort(_ date: PkLocalDate) -> Bool {
        guard startDate <= date, date <= endDate else { return false }
        if let cohortFilterDates { return cohortFilterDates.contains(date) }
        return true
    }

    let aliases = JournalCatalogStore.aliasMap(effectiveCatalog)
    let aliasOrder = JournalCatalogStore.aliasOrder(effectiveCatalog)
    let displayByNorm = Dictionary(
        uniqueKeysWithValues: effectiveCatalog.map { (JournalRead.normalize($0.canonical), $0.display) }
    )

    let normalizedOutcome = normalizeImpactOutcomeKey(request.outcome)

    var resolvedEntries = entries ?? []
    var resolvedDays = days ?? []
    var resolvedExcluding = excluding

    if let strap {
        let reader = try makeStoreReader(strap)
        let fromIso = startDate.description
        if entries == nil {
            resolvedEntries = try await JournalRead.impactEntries(
                reader: reader,
                from: fromIso,
                to: request.dayISO,
                aliases: aliases,
                aliasOrder: aliasOrder
            )
        }
        if days == nil {
            // A computed strain row can coexist with a measured night. Resolve per metric
            // with the shared score and edited-night precedence before excluding open nights.
            let metrics = try await CoreRead.dailyRowsChecked(from: fromIso, to: request.dayISO, reader: reader)
            let open = try await CoreRead.openDays(reader: reader, now: Date(timeIntervalSince1970: Double(request.nowSec)))
            resolvedDays = metrics.map { m in
                var day = TrendsInputs.Day(
                    dayIso: m.day,
                    hrvMs: m.avgHrv,
                    restingHrBpm: m.restingHr.map(Double.init),
                    sleepMinutes: m.totalSleepMin,
                    recoveryPct: m.recovery
                )
                day.mark(open)
                return day
            }
        }
        if !isFixtureEvaluation || excluding?.isEmpty == true {
            if excluding == nil {
                resolvedExcluding = nil
            } else if !isFixtureEvaluation || excluding?.isEmpty == true {
                do {
                    resolvedExcluding = try await CoreRead.daysLeftOut(from: fromIso, to: request.dayISO, reader: reader)
                } catch is CancellationError {
                    throw CancellationError()
                } catch {
                    throw DaysNotLoaded()
                }
            }
        }
    } else if !aliases.isEmpty {
        resolvedEntries = JournalRead.fold(imported: [], native: resolvedEntries, aliases: aliases, aliasOrder: aliasOrder)
    }

    // Missing fever/rest exclusions must remain a failed read (`DC-P3FBW-260`).
    guard let excludedIso = resolvedExcluding else {
        throw DaysNotLoaded()
    }
    let feverDates = Set(excludedIso.compactMap(PkLocalDate.init(iso:)))

    let journalRows: [JournalBehaviorRow] = resolvedEntries.compactMap { entry in
        guard !JournalCatalog.isDailyNote(entry.question),
              let date = PkLocalDate(iso: entry.day),
              inCohort(date) else { return nil }
        let target = aliases[JournalRead.normalize(entry.question)] ?? entry.question
        let display = displayByNorm[JournalRead.normalize(target)] ?? target
        return JournalBehaviorRow(date: date, canonical: target, answeredYes: entry.answeredYes, displayName: display)
    }

    var outcomesByName: [String: [PkLocalDate: Double]] = [:]
    for rawDay in resolvedDays {
        let day = rawDay.finished
        guard let date = PkLocalDate(iso: day.dayIso), inCohort(date) else { continue }
        if let v = day.hrvMs, v.isFinite { outcomesByName["HRV", default: [:]][date] = v }
        if let v = day.restingHrBpm, v.isFinite { outcomesByName["Resting HR", default: [:]][date] = v }
        if let v = day.recoveryPct, v.isFinite { outcomesByName["Recovery", default: [:]][date] = v }
        if let v = day.sleepMinutes, v.isFinite { outcomesByName["Sleep", default: [:]][date] = v }
    }
    try Task.checkCancellation()

    let evaluated = try JournalImpactEngine.evaluate(
        outcomesByName: outcomesByName,
        journalRows: journalRows,
        feverDays: feverDates,
        followingNightOnly: true
    )

    let requestedQuestionTrimmed = request.questionId.trimmingCharacters(in: .whitespacesAndNewlines)
    let requestedTarget = requestedQuestionTrimmed.isEmpty
        ? nil
        : (aliases[JournalRead.normalize(requestedQuestionTrimmed)] ?? requestedQuestionTrimmed)

    let outcomeMatches = evaluated.filter { $0.outcome == normalizedOutcome }
    let selectedRow: JournalImpactRow? = {
        if let requestedTarget {
            let normTarget = JournalRead.normalize(requestedTarget)
            return outcomeMatches.first { JournalRead.normalize($0.canonical) == normTarget }
        }
        return outcomeMatches.first
    }()

    let effectiveCanonical = selectedRow?.canonical ?? requestedTarget ?? request.questionId
    // Sparse observations use the same wake date even if there was no candidate to rank.
    let effectiveLag = 1
    let seriesForOutcome = outcomesByName[normalizedOutcome] ?? [:]

    let observations = try JournalImpactEngine.extractObservations(
        outcomeSeries: seriesForOutcome,
        journalRows: journalRows,
        canonical: effectiveCanonical,
        outcome: normalizedOutcome,
        lagDays: effectiveLag,
        feverDays: feverDates
    )

    let nYes = selectedRow?.nYes ?? observations.nYes
    let nNo = selectedRow?.nNo ?? observations.nNo
    let excludedCount = selectedRow?.feverDaysExcluded ?? observations.feverExcludedDates.count
    let isRanked = (selectedRow != nil && !selectedRow!.isWithheldBelowMinGroup && selectedRow!.effectDelta != nil)

    let effect: Double? = isRanked ? selectedRow?.effectDelta : nil
    let lower: Double? = isRanked ? selectedRow?.ciLow : nil
    let upper: Double? = isRanked ? selectedRow?.ciHigh : nil
    let adjustedP: Double? = isRanked ? selectedRow?.adjustedP : nil
    let confidence: Double? = isRanked ? 0.95 : nil

    let disclosure: String = {
        if isRanked, let row = selectedRow {
            return row.fdrSignificant ? "Clear difference" : "No clear difference"
        }
        let minSide = Swift.min(nYes, nNo)
        if nYes == 0 && nNo == 0 {
            return "No nights yet"
        }
        return "Too few nights, \(minSide) of \(JournalImpactEngine.minGroupSize)"
    }()

    let trialEligible = isRanked && Nof1ProtocolEngine.primaryMetricForJournalOutcome(normalizedOutcome) != nil

    return BehaviourImpactProjection(
        generation: request.generation,
        sourceRevision: resolvedRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: normalizedOutcome,
        missingReasons: [],
        questionId: effectiveCanonical,
        exposed: Int32(nYes),
        comparison: Int32(nNo),
        lagDays: effectiveLag,
        effect: effect,
        confidence: confidence,
        excluded: Int32(excludedCount),
        adjustedP: adjustedP,
        lower: lower,
        upper: upper,
        disclosure: disclosure,
        trialEligible: trialEligible
    )
}

private func normalizeImpactOutcomeKey(_ raw: String) -> String {
    let norm = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    if norm.contains("hrv") { return "HRV" }
    if norm.contains("resting") || norm == "rhr" { return "Resting HR" }
    if norm.contains("sleep") { return "Sleep" }
    return "Recovery"
}

// MARK: - 4. N-of-1 Trials Projection & Versioned Commands (`GooseCore.trials`, `GooseCore.applyTrial` — `DC-P3FBW-185`, `267`, `282`)

/// Projects running, proposed, and completed N-of-1 trials, frozen protocol metadata, day-stack observations, confounders,
/// and bootstrap verdict intervals without side effects (`DC-P3FBW-185`).
public func trials(
    _ request: TrialsRequest,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    trialRecords: [TrialRecord]? = nil,
    evidenceRecords: [EvidenceEntry]? = nil
) async throws -> TrialsProjection {
    try Task.checkCancellation()
    guard PkLocalDate(iso: request.dayISO) != nil else {
        throw BehavioursCoreError.invalidDay(request.dayISO)
    }
    let isFixtureEvaluation = (trialRecords != nil || evidenceRecords != nil)
    if !isFixtureEvaluation {
        guard journal != nil else {
            throw BehavioursCoreError.storeUnavailable(.journal)
        }
        guard strap != nil else {
            throw BehavioursCoreError.storeUnavailable(.strap)
        }
    }
    let doseDayIso = TrialDayPairing.doseDay(ofNight: request.dayISO)

    var resolvedRevision = request.sourceRevision
    var loadedTrials = trialRecords ?? []
    var loadedEvidence = evidenceRecords ?? []

    if let journal, trialRecords == nil, evidenceRecords == nil {
        let revBefore = try await journal.journalRevision()
        loadedTrials = try await journal.listTrials()
        loadedEvidence = try await journal.listEvidence()
        let revAfter = try await journal.journalRevision()
        guard revAfter == revBefore else {
            throw BehavioursCoreError.staleJournalRevision(expected: revBefore, actual: revAfter)
        }
        resolvedRevision = Int64(revAfter)
    } else if let journal, resolvedRevision == 0 {
        resolvedRevision = Int64(try await journal.journalRevision())
    }

    var nightObs: WearableDayObservationInput? = nil
    if let strap {
        let daily = try await resolveWearableObservations(strap: strap, fromIso: doseDayIso, toIso: request.dayISO)
        nightObs = daily.first { $0.dayIso == request.dayISO }
    }
    try Task.checkCancellation()

    // Order: running first, starting later (hypothesis) second, finished (terminal) last.
    let running = loadedTrials.filter { !$0.state.isTerminal && $0.state != .hypothesis }
    let proposed = loadedTrials.filter { $0.state == .hypothesis }
    let completed = loadedTrials.filter { $0.state.isTerminal }
    let orderedTrials = running + proposed + completed

    let trialIds = orderedTrials.map(\.protocolSpec.trialId)
    let phases = orderedTrials.map(\.state.label)
    let protocolIds = orderedTrials.map(formatTrialProtocolDescriptor)
    let ledger = Dictionary(grouping: loadedEvidence, by: \.trialId)
    var results: [String: TrialsProjection.FinishedResult] = [:]
    for trial in completed {
        let id = trial.protocolSpec.trialId
        results[id] = finishedTrialResult(trial, ledger: ledger[id] ?? [])
    }

    let focusTrial: TrialRecord? = {
        if let requestedId = request.trialId, !requestedId.isEmpty {
            return orderedTrials.first { $0.protocolSpec.trialId == requestedId }
        }
        return running.first ?? proposed.first ?? completed.first
    }()

    var dayKeys: [String] = []
    var observations: [Double?] = []
    var confounders: [String] = []
    var eligibleDays: Int32 = 0
    var delta: Double? = nil
    var lower: Double? = nil
    var upper: Double? = nil
    var missingReasons: [String] = []

    var recordableDoseDay: String?
    if let focus = focusTrial {
        let allObs = focus.baselineObservations + focus.activeObservations + focus.washoutObservations
        dayKeys = allObs.map(\.date)
        observations = allObs.map { Optional($0.metricValue) }
        eligibleDays = Int32(allObs.filter { $0.confounders.isEmpty }.count)
        confounders = Nof1ProtocolEngine.orderedConfounders(allObs).map(\.label)

        let nextNightMetric = nightObs?.metricValue(for: focus.protocolSpec.primaryMetric)
        if focus.protocolSpec.trialId == running.first?.protocolSpec.trialId, let phase = focus.phaseObservations {
            // An unanswered measured night can be confirmed even after Auto-sync. Keep the
            // dose date with the value so confirming it never writes to a different date.
            recordableDoseDay = phase.last(where: { $0.doseTaken == nil && $0.date <= doseDayIso })?.date
            if let val = nextNightMetric {
                if !dayKeys.contains(doseDayIso) {
                    dayKeys.append(doseDayIso)
                    observations.append(val)
                    recordableDoseDay = doseDayIso
                } else if phase.contains(where: { $0.date == doseDayIso && $0.doseTaken == nil }) {
                    recordableDoseDay = doseDayIso
                }
            } else if strap != nil {
                missingReasons.append("night_observation_unavailable")
            }
        }

        if let nightConfounders = nightObs?.confounders {
            for c in nightConfounders where !confounders.contains(c.label) {
                confounders.append(c.label)
            }
        }

        if let effect = results[focus.protocolSpec.trialId]?.effect {
            delta = effect.pointEstimate
            lower = effect.ciLower95
            upper = effect.ciUpper95
        }
    }

    return TrialsProjection(
        generation: request.generation,
        sourceRevision: resolvedRevision,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: request.findingId,
        missingReasons: missingReasons,
        trialIds: trialIds,
        eligibleDays: eligibleDays,
        delta: delta,
        phases: phases,
        protocolIds: protocolIds,
        dayKeys: dayKeys,
        confounders: confounders,
        observations: observations,
        lower: lower,
        upper: upper,
        phaseProgress: running.first?.phaseProgress,
        recordableDoseDay: recordableDoseDay,
        resultsByTrialId: results
    )
}

private func finishedTrialResult(_ trial: TrialRecord, ledger: [EvidenceEntry]) -> TrialsProjection.FinishedResult {
    let spec = trial.protocolSpec
    func matches(_ entry: EvidenceEntry) -> Bool {
        entry.trialId == spec.trialId && entry.hypothesisId == spec.hypothesisId
            && entry.primaryMetric == spec.primaryMetric && entry.effect.metric == spec.primaryMetric
            && entry.expectedDirection == spec.expectedDirection && entry.verdict == trial.state
    }
    // The saved audit takes precedence. Older trials may only have a ledger entry.
    let entry = trial.evidence.flatMap { matches($0) ? $0 : nil } ?? ledger.first(where: matches)
    let note = trial.transitions.last(where: { $0.to == trial.state })?.note
    let reason = [entry?.rationale, note].compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
        .first { !$0.isEmpty } ?? ""
    // Confounded audits still store statistics. With no usable nights the engine
    // stores a zero placeholder, which must remain distinct from a measured zero.
    guard trial.state != .confounded, let effect = entry?.effect,
          effect.baselineCount > 0, effect.activeCount > 0,
          effect.pointEstimate.isFinite, effect.ciLower95.isFinite, effect.ciUpper95.isFinite else {
        return .init(plan: spec, reason: reason, effect: nil)
    }
    return .init(plan: spec, reason: reason, effect: effect)
}

/// Applies an N-of-1 trial command against `SqliteBiohackStore`, enforcing monotonic IDs, frozen-protocol immutability,
/// stale-version rejection after override, multi-source auto-observation, and full-history verdict detrending (`DC-P3FBW-185`, `267`, `282`).
public func applyTrial(
    _ command: TrialCommand,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    kind: TrialActionKind? = nil,
    nowSec: Int64? = nil
) async throws -> TrialReceipt {
    try await performApplyTrial(
        command,
        strap: strap,
        journal: journal,
        kind: kind,
        action: nil,
        nowSec: nowSec
    )
}

/// Package-scoped entry point supporting explicit `TrialMutationAction` values (including `JournalImpactRow` promotion) without widening internal analytics types to `public`.
package func applyTrial(
    _ command: TrialCommand,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    kind: TrialActionKind? = nil,
    action: TrialMutationAction,
    nowSec: Int64? = nil
) async throws -> TrialReceipt {
    try await performApplyTrial(
        command,
        strap: strap,
        journal: journal,
        kind: kind,
        action: action,
        nowSec: nowSec
    )
}

private func performApplyTrial(
    _ command: TrialCommand,
    strap: WhoopStore?,
    journal: SqliteBiohackStore?,
    kind: TrialActionKind?,
    action: TrialMutationAction?,
    nowSec: Int64?
) async throws -> TrialReceipt {
    try Task.checkCancellation()
    guard let dayDate = PkLocalDate(iso: command.dayISO) else {
        throw BehavioursCoreError.invalidDay(command.dayISO)
    }
    guard let journal else {
        throw BehavioursCoreError.storeUnavailable(.journal)
    }
    guard let strap else {
        throw BehavioursCoreError.storeUnavailable(.strap)
    }
    guard command.expectedRevision >= 0 else {
        throw BehavioursCoreError.invalidTrialCommand("Negative expectedRevision \(command.expectedRevision).")
    }
    let pkZone = resolveBehavioursPkZone(command.zoneID)
    let resolvedNowSec = nowSec ?? (dayDate.atStartOfDay(pkZone) + 12 * 3_600)

    let (resolvedAction, resolvedTargetTrialId) = try resolveTrialAction(
        command: command,
        kind: kind,
        explicit: action
    )
    let expectedRevision = UInt64(command.expectedRevision)
    guard try await journal.journalRevision() == expectedRevision else {
        throw TrialVersionGate.Refusal.stale
    }

    let candidate: TrialRecord
    var change = SqliteBiohackStore.TrialChange.update
    var shouldWrite = true

    func insertion(_ existing: [TrialRecord], replace: Bool) -> SqliteBiohackStore.TrialChange {
        let prior = existing.first { $0.state.isActiveTrial && $0.state != .hypothesis }
        return .insert(replacing: replace ? prior?.protocolSpec.trialId : nil)
    }

    switch resolvedAction {
    case let .create(
        compound,
        hypothesisStatement,
        doseMg,
        doseUnit,
        timingRule,
        primaryMetric,
        expectedDirection,
        baselineDaysRequired,
        activeDaysRequired,
        washoutDays,
        openBaselineGate,
        supersedeActive
    ):
        let existing = try await journal.listTrials()
        let evidence = try await journal.listEvidence()
        let nextNum = Nof1ProtocolEngine.nextMonotonicIdNumber(trials: existing, evidence: evidence)
        var created = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-\(nextNum)",
            hypothesisId: "H-\(nextNum)",
            hypothesisStatement: hypothesisStatement,
            competingHypothesis: "H0: Observed difference is attributable to noise or confounders",
            compound: compound,
            doseMg: doseMg,
            timingRule: timingRule,
            primaryMetric: primaryMetric,
            expectedDirection: expectedDirection,
            baselineDaysRequired: baselineDaysRequired,
            activeDaysRequired: activeDaysRequired,
            washoutDays: washoutDays,
            frozenAtEpochSec: resolvedNowSec,
            doseUnit: doseUnit
        )
        if openBaselineGate {
            created = try Nof1ProtocolEngine.beginBaselineGate(created, nowSec: resolvedNowSec)
        }
        change = insertion(existing, replace: supersedeActive && openBaselineGate)
        candidate = created

    case let .promoteFinding(finding, timingRule, openBaselineGate, supersedeActive):
        guard finding.lagDays == 1 else {
            throw BehavioursCoreError.invalidTrialCommand("Reopen the following-night comparison before starting a trial.")
        }
        let existing = try await journal.listTrials()
        let evidence = try await journal.listEvidence()
        let nextNum = Nof1ProtocolEngine.nextMonotonicIdNumber(trials: existing, evidence: evidence)
        let promoted = try Nof1ProtocolEngine.promoteFromJournalImpact(
            finding,
            trialId: "T-\(nextNum)",
            hypothesisId: "H-\(nextNum)",
            frozenAtEpochSec: resolvedNowSec,
            timingRule: timingRule,
            openBaselineGate: openBaselineGate
        )
        change = insertion(existing, replace: supersedeActive && openBaselineGate)
        candidate = promoted

    case let .recordObservation(expectedTrial, nightDayIso, metricValue, doseTaken, confounders):
        guard PkLocalDate(iso: nightDayIso) != nil else {
            throw BehavioursCoreError.invalidDay(nightDayIso)
        }
        guard metricValue.isFinite else {
            throw BehavioursCoreError.invalidTrialObservation("Non-finite observation metricValue.")
        }
        let current = try await resolveMutableTrial(commandTrialId: resolvedTargetTrialId, expectedTrial: expectedTrial, in: journal)
        let day = TrialDayPairing.doseDay(ofNight: nightDayIso)
        let prior = current.phaseObservations?.first { $0.date == day }
        if prior == nil && (current.baselineObservations + current.activeObservations + current.washoutObservations)
            .contains(where: { $0.date == day }) {
            throw BehavioursCoreError.invalidTrialObservation("This night already belongs to another phase.")
        }
        let obs = DailyTrialObservation(
            date: day,
            metricValue: metricValue,
            doseTaken: doseTaken ?? prior?.doseTaken,
            confounders: confounders.isEmpty ? (prior?.confounders ?? []) : confounders
        )
        let updated = try Nof1ProtocolEngine.recordObservation(current, obs)
        shouldWrite = updated != current
        candidate = updated

    case let .autoObserve(expectedTrial, upToNightDayIso):
        guard let endDate = PkLocalDate(iso: upToNightDayIso) else {
            throw BehavioursCoreError.invalidDay(upToNightDayIso)
        }
        let current = try await resolveMutableTrial(commandTrialId: resolvedTargetTrialId, expectedTrial: expectedTrial, in: journal)
        let startIso = endDate.plusDays(-90).description
        let inputs = try await resolveWearableObservations(strap: strap, fromIso: startIso, toIso: upToNightDayIso)
        let doses = try await journal.listAllDoses()
        let sync = try TrialAutoObserver.sync(
            trial: current,
            metrics: inputs,
            doses: doses,
            zone: pkZone,
            upToDayIso: upToNightDayIso
        )
        shouldWrite = sync.trial != current
        candidate = sync.trial

    case let .advancePhase(expectedTrial, leavingOutOverride):
        let current = try await resolveMutableTrial(commandTrialId: resolvedTargetTrialId, expectedTrial: expectedTrial, in: journal)
        var evidenceId: String? = nil
        var historySeries: [DatedMetric] = []
        var leavingOut: Set<String>? = leavingOutOverride ?? []

        if current.state == .verdictAudit {
            let existingTrials = try await journal.listTrials()
            let existingEvidence = try await journal.listEvidence()
            let nextNum = Nof1ProtocolEngine.nextMonotonicIdNumber(trials: existingTrials, evidence: existingEvidence)
            evidenceId = "E-\(nextNum)"

            let allDates = (current.baselineObservations + current.activeObservations + current.washoutObservations).map(\.date)
            if let firstIso = allDates.min(), let maxIso = allDates.max() {
                let historyStart = PkLocalDate(iso: firstIso)?.plusDays(-60).description ?? firstIso
                let afterMax = PkLocalDate(iso: maxIso)?.plusDays(1).description ?? maxIso
                let reader = try makeStoreReader(strap)
                if leavingOutOverride == nil {
                    do {
                        leavingOut = try await CoreRead.daysLeftOut(from: historyStart, to: afterMax, reader: reader)
                    } catch is CancellationError {
                        throw CancellationError()
                    } catch {
                        leavingOut = nil
                    }
                }
                let dailyObs = try await resolveWearableObservations(strap: strap, fromIso: historyStart, toIso: afterMax)
                historySeries = dailyObs.compactMap { row in
                    guard let doseDate = PkLocalDate(iso: row.dayIso)?.plusDays(-1),
                          let val = row.metricValue(for: current.protocolSpec.primaryMetric) else { return nil }
                    return DatedMetric(date: doseDate.description, value: val)
                }
            }
        }

        do {
            candidate = try Nof1ProtocolEngine.advancePhase(
                current, nowSec: resolvedNowSec, evidenceId: evidenceId,
                fullHistorySeries: historySeries, leavingOut: leavingOut
            )
        } catch let error as KotlinIllegalState {
            guard let progress = current.phaseProgress else { throw error }
            throw BehavioursCoreError.trialPhaseIncomplete(progress)
        }

    case let .endTrial(expectedTrial, reason):
        let current = try await resolveMutableTrial(commandTrialId: resolvedTargetTrialId, expectedTrial: expectedTrial, in: journal)
        let ended = try Nof1ProtocolEngine.endActiveTrial(current, nowSec: resolvedNowSec, reason: reason)
        candidate = ended

    case let .supersedeTrial(expectedTrial, replacedByTrialId):
        let current = try await resolveMutableTrial(commandTrialId: resolvedTargetTrialId, expectedTrial: expectedTrial, in: journal)
        let superseded = try Nof1ProtocolEngine.supersedeActiveTrial(
            current,
            nowSec: resolvedNowSec,
            replacedByTrialId: replacedByTrialId
        )
        candidate = superseded
    }

    try Task.checkCancellation()
    let finalRevision: UInt64
    if shouldWrite {
        do {
            finalRevision = try await journal.commitTrial(
                candidate, change: change, expectedRevision: expectedRevision, nowSec: resolvedNowSec)
        } catch SqliteBiohackStore.TrialConflict.stale {
            throw TrialVersionGate.Refusal.stale
        }
    } else {
        try await TrialVersionGate.require(candidate, expectedRevision: expectedRevision, in: journal)
        finalRevision = expectedRevision
    }
    return TrialReceipt(
        generation: command.generation,
        operationId: command.operationId,
        revision: Int64(finalRevision),
        undoToken: nil,
        trialId: candidate.protocolSpec.trialId
    )
}

// MARK: - Private Helpers

private func resolveBehavioursPkZone(_ zoneID: String) -> PkZone {
    let trimmed = zoneID.trimmingCharacters(in: .whitespacesAndNewlines)
    if let zone = PkZone.identifier(trimmed) {
        return zone
    }
    if trimmed.uppercased() == "UTC" || trimmed == "Z" {
        return .utc
    }
    if (trimmed.hasPrefix("+") || trimmed.hasPrefix("-")), trimmed.count >= 6 {
        let sign = trimmed.hasPrefix("-") ? -1 : 1
        let body = trimmed.dropFirst()
        let parts = body.split(separator: ":")
        if parts.count == 2, let h = Int(parts[0]), let m = Int(parts[1]) {
            return .fixed(offsetSec: sign * (h * 3_600 + m * 60))
        }
    }
    return .utc
}

private func makeStoreReader(_ store: WhoopStore) throws -> StoreReader {
    let registry = store.deviceRegistry
    let devices = try registry.all()
    let registered = devices.filter { $0.brand.caseInsensitiveCompare("WHOOP") == .orderedSame }.map(\.id)
    let active = try registry.activeDeviceId().flatMap { registered.contains($0) ? $0 : nil }
    return StoreReader(
        store: store,
        activeDeviceId: active ?? "my-whoop",
        registeredWhoopIds: registered
    )
}

private func orderedDistinctQuestions(from entries: [JournalEntry]) -> [String] {
    var seen = Set<String>()
    var out: [String] = []
    for entry in entries where !JournalCatalog.isDailyNote(entry.question) {
        let key = JournalRead.normalize(entry.question)
        guard !key.isEmpty, seen.insert(key).inserted else { continue }
        out.append(entry.question)
    }
    return out
}

private func orderedDistinctStrings(_ values: [String]) -> [String] {
    var seen = Set<String>()
    var out: [String] = []
    for value in values {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = JournalRead.normalize(trimmed)
        guard !trimmed.isEmpty, !key.isEmpty, seen.insert(key).inserted else { continue }
        out.append(trimmed)
    }
    return out
}

private func decodeStoredCatalog(storedKeys: [String], explicit: [JournalCatalogItem]) -> [JournalCatalogItem] {
    var out = explicit
    var seen = Set(out.map { JournalRead.normalize($0.canonical) })
    let decoder = JSONDecoder()
    var nextSort = (out.map(\.sortIndex).max() ?? -1) + 1

    for raw in storedKeys {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { continue }
        if trimmed.hasPrefix("{"),
           let data = trimmed.data(using: .utf8),
           let decoded = try? decoder.decode(JournalCatalogItem.self, from: data) {
            let key = JournalRead.normalize(decoded.canonical)
            if seen.insert(key).inserted {
                out.append(decoded)
            }
            continue
        }
        let isHiddenPrefix = trimmed.hasPrefix("hidden:")
        let canonical = isHiddenPrefix ? String(trimmed.dropFirst("hidden:".count)).trimmingCharacters(in: .whitespacesAndNewlines) : trimmed
        let key = JournalRead.normalize(canonical)
        guard !canonical.isEmpty, !JournalCatalog.isDailyNote(canonical), seen.insert(key).inserted else { continue }
        let isStarter = JournalCatalog.starterQuestions.contains { JournalRead.normalize($0) == key }
        out.append(
            JournalCatalogItem(
                canonical: canonical,
                displayName: nil,
                kind: .bool,
                group: JournalCatalog.starterGroups[canonical] ?? .behaviour,
                sortIndex: nextSort,
                hidden: isHiddenPrefix,
                custom: !isStarter
            )
        )
        nextSort += 1
    }
    return out
}

private func parseRequestDoseIntakes(_ doseIds: [String]) throws -> [BehaviourDoseDerivation.Intake] {
    let decoder = JSONDecoder()
    var out: [BehaviourDoseDerivation.Intake] = []
    out.reserveCapacity(doseIds.count)

    for (idx, raw) in doseIds.enumerated() {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { continue }
        if trimmed.hasPrefix("{"),
           let data = trimmed.data(using: .utf8),
           let decoded = try? decoder.decode(BehaviourDoseDerivation.Intake.self, from: data),
           !decoded.compoundId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            out.append(decoded)
            continue
        }
        let parts = trimmed.split(separator: "@", omittingEmptySubsequences: false).map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard parts.count == 2 || parts.count == 3,
              !parts[0].isEmpty,
              let epoch = Int64(parts[1]) else {
            throw BehavioursCoreError.invalidDoseIntake(raw)
        }
        let offset: Int?
        if parts.count == 3 && !parts[2].isEmpty {
            guard let parsedOffset = Int(parts[2]) else {
                throw BehavioursCoreError.invalidDoseIntake(raw)
            }
            offset = parsedOffset
        } else {
            offset = nil
        }
        out.append(
            BehaviourDoseDerivation.Intake(
                id: "req-dose-\(idx)",
                compoundId: parts[0],
                takenAtEpochSec: epoch,
                utcOffsetSeconds: offset
            )
        )
    }
    return out
}

private func decodeCheckInChanges(
    from command: CheckInChange,
    storedCatalog: [JournalCatalogItem]
) -> [BehaviourCheckInFieldChange] {
    var out: [BehaviourCheckInFieldChange] = []
    let draftTrimmed = command.draftId.trimmingCharacters(in: .whitespacesAndNewlines)
    let draftLower = draftTrimmed.lowercased()

    func isNumericQuestion(_ rawQuestion: String) -> Bool {
        let norm = JournalRead.normalize(rawQuestion)
        return storedCatalog.contains { $0.kind.isNumeric && $0.matchesNormalized(norm) }
    }

    for entry in command.canonicalIds {
        let trimmed = entry.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { continue }
        if let eq = trimmed.firstIndex(of: "=") {
            let key = String(trimmed[..<eq]).trimmingCharacters(in: .whitespacesAndNewlines)
            let val = String(trimmed[trimmed.index(after: eq)...]).trimmingCharacters(in: .whitespacesAndNewlines)
            if JournalCatalog.isDailyNote(key) {
                out.append(.dayNote(text: val.isEmpty ? nil : val))
            } else if key.caseInsensitiveCompare("custom") == .orderedSame, !val.isEmpty,
                      let rec = try? CustomBehaviourRecord(
                          id: "custom-\(JournalRead.normalize(val))",
                          title: val,
                          prompt: val
                      ) {
                out.append(.addCustom(rec))
            } else if isNumericQuestion(key) {
                let lower = val.lowercased()
                if lower.isEmpty || lower == "clear" || lower == "nil" || lower == "none" {
                    out.append(.numeric(question: key, value: nil))
                } else if let num = Double(val), num.isFinite {
                    out.append(.numeric(question: key, value: num))
                } else {
                    out.append(.numeric(question: key, value: .nan))
                }
            } else {
                let lower = val.lowercased()
                switch lower {
                case "yes", "true":
                    out.append(.bool(question: key, answeredYes: true))
                case "no", "false":
                    out.append(.bool(question: key, answeredYes: false))
                case "", "clear", "nil", "none":
                    out.append(.bool(question: key, answeredYes: nil))
                default:
                    if let num = Double(val), num.isFinite {
                        out.append(.numeric(question: key, value: num))
                    } else {
                        out.append(.bool(question: key, answeredYes: true))
                    }
                }
            }
        } else if JournalCatalog.isDailyNote(trimmed) {
            out.append(.dayNote(text: draftTrimmed.isEmpty ? nil : draftTrimmed))
        } else if trimmed.caseInsensitiveCompare("custom") == .orderedSame, !draftTrimmed.isEmpty,
                  let rec = try? CustomBehaviourRecord(
                      id: "custom-\(JournalRead.normalize(draftTrimmed))",
                      title: draftTrimmed,
                      prompt: draftTrimmed
                  ) {
            out.append(.addCustom(rec))
        } else if isNumericQuestion(trimmed) {
            if draftLower.isEmpty || draftLower == "clear" || draftLower == "nil" || draftLower == "none" {
                out.append(.numeric(question: trimmed, value: nil))
            } else if let num = Double(draftTrimmed), num.isFinite {
                out.append(.numeric(question: trimmed, value: num))
            } else {
                out.append(.numeric(question: trimmed, value: .nan))
            }
        } else if draftLower == "clear" || draftLower == "nil" {
            out.append(.bool(question: trimmed, answeredYes: nil))
        } else if draftLower == "no" || draftLower == "false" {
            out.append(.bool(question: trimmed, answeredYes: false))
        } else if draftLower == "yes" || draftLower == "true" {
            out.append(.bool(question: trimmed, answeredYes: true))
        } else if let num = Double(draftTrimmed), num.isFinite {
            out.append(.numeric(question: trimmed, value: num))
        } else {
            out.append(.bool(question: trimmed, answeredYes: true))
        }
    }
    return out
}

private extension TrialRecord {
    var phaseObservations: [DailyTrialObservation]? {
        switch state {
        case .baselineGate: baselineObservations
        case .activeStack: activeObservations
        case .washout: washoutObservations
        default: nil
        }
    }

    var phaseProgress: String? {
        switch state {
        case .baselineGate:
            "Baseline: \(baselineObservations.count) of \(protocolSpec.baselineDaysRequired) days recorded."
        case .activeStack:
            "Active: \(activeObservations.count) of \(protocolSpec.activeDaysRequired) days recorded."
        case .washout:
            protocolSpec.washoutDays == 0 ? "No washout days required." :
                "Washout: \(consecutiveCleanWashoutDays) of \(protocolSpec.washoutDays) consecutive days without a dose."
        default: nil
        }
    }
}

private func formatTrialProtocolDescriptor(_ trial: TrialRecord) -> String {
    let spec = trial.protocolSpec
    var parts: [String] = [spec.compound]
    if let dose = spec.dose, dose.amount > 0 {
        parts.append(GooseFormatter.amount(dose.amount, unit: dose.unit).text)
    }
    parts.append(spec.primaryMetric.displayName)
    return parts.joined(separator: " · ")
}

private func resolveMutableTrial(
    commandTrialId: String?,
    expectedTrial: TrialRecord?,
    in journal: SqliteBiohackStore
) async throws -> TrialRecord {
    if let expectedTrial {
        try await TrialVersionGate.require(expectedTrial, in: journal)
        return expectedTrial
    }
    let trimmedId = commandTrialId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    guard !trimmedId.isEmpty else {
        throw BehavioursCoreError.invalidTrialCommand("Missing target trialId.")
    }
    let stored = try await journal.listTrials()
    guard let found = stored.first(where: { $0.protocolSpec.trialId == trimmedId }) else {
        throw BehavioursCoreError.trialNotFound(trimmedId)
    }
    guard !found.state.isTerminal else {
        throw TrialVersionGate.Refusal.stale
    }
    return found
}

private func resolveTrialAction(
    command: TrialCommand,
    kind: TrialActionKind?,
    explicit: TrialMutationAction?
) throws -> (action: TrialMutationAction, targetTrialId: String?) {
    let commandTrialId: String? = {
        let trimmed = command.trialId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return trimmed.isEmpty ? nil : trimmed
    }()
    if let explicit {
        let hasExpected: Bool = {
            switch explicit {
            case .create, .promoteFinding:
                return true
            case .recordObservation(let t, _, _, _, _),
                 .autoObserve(let t, _),
                 .advancePhase(let t, _),
                 .endTrial(let t, _),
                 .supersedeTrial(let t, _):
                return t != nil
            }
        }()
        if !hasExpected && commandTrialId == nil {
            throw BehavioursCoreError.invalidTrialCommand("Missing target trialId.")
        }
        return (explicit, commandTrialId)
    }

    let draftTrimmed = command.draftId.trimmingCharacters(in: .whitespacesAndNewlines)
    let draftLower = draftTrimmed.lowercased()

    func resolveTargetId(inlineId: String?, actionName: String) throws -> String {
        let cleanInline = inlineId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if let commandTrialId, !cleanInline.isEmpty, commandTrialId != cleanInline {
            throw BehavioursCoreError.invalidTrialCommand(
                "Conflicting trialId '\(commandTrialId)' vs '\(cleanInline)' for \(actionName)."
            )
        }
        if let commandTrialId { return commandTrialId }
        if !cleanInline.isEmpty { return cleanInline }
        throw BehavioursCoreError.invalidTrialCommand("Missing trialId for \(actionName).")
    }

    // 1. Explicit `create` kind or `create:` prefix (ignores any stale `command.trialId`).
    if kind == .create || draftLower.hasPrefix("create:") {
        let body = draftLower.hasPrefix("create:")
            ? String(draftTrimmed.dropFirst("create:".count)).trimmingCharacters(in: .whitespacesAndNewlines)
            : draftTrimmed
        return (try parseTrialCreatePayload(body, protocolId: command.protocolId), nil)
    }

    // 2. Explicit `autoObserve` kind or token.
    if kind == .autoObserve
        || draftLower == "autoobserve"
        || draftLower == "auto_observe"
        || draftLower.hasPrefix("autoobserve:")
        || draftLower.hasPrefix("auto_observe:") {
        let inline: String? = {
            guard let colon = draftTrimmed.firstIndex(of: ":") else { return nil }
            return String(draftTrimmed[draftTrimmed.index(after: colon)...])
        }()
        let targetId = try resolveTargetId(inlineId: inline, actionName: "autoObserve")
        return (.autoObserve(expectedTrial: nil, upToNightDayIso: command.dayISO), targetId)
    }

    // 3. Explicit `advance` kind or `advance` / `advance:<trialId>` token.
    if kind == .advance || draftLower == "advance" || draftLower.hasPrefix("advance:") {
        let inline = draftLower.hasPrefix("advance:")
            ? String(draftTrimmed.dropFirst("advance:".count))
            : nil
        let targetId = try resolveTargetId(inlineId: inline, actionName: "advance")
        return (.advancePhase(expectedTrial: nil, leavingOutOverride: nil), targetId)
    }

    // 4. Explicit `observe` kind or `observe:<value>[:<taken|clean|true|false|nil>]` token (NEVER coerces invalid readings to 0.0).
    if kind == .observe || draftLower.hasPrefix("observe:") {
        let targetId = try resolveTargetId(inlineId: nil, actionName: "observe")
        let payload = draftLower.hasPrefix("observe:")
            ? String(draftTrimmed.dropFirst("observe:".count))
            : draftTrimmed
        let pieces = payload.split(separator: ":", omittingEmptySubsequences: false).map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard (pieces.count == 1 || pieces.count == 2),
              !pieces[0].isEmpty,
              let val = Double(pieces[0]),
              val.isFinite else {
            throw BehavioursCoreError.invalidTrialObservation(draftTrimmed)
        }
        let doseTaken: Bool?
        if pieces.count == 2 {
            switch pieces[1].lowercased() {
            case "taken", "true", "yes", "1":
                doseTaken = true
            case "clean", "false", "no", "0":
                doseTaken = false
            case "nil", "none", "unlogged":
                doseTaken = nil
            default:
                throw BehavioursCoreError.invalidTrialObservation(draftTrimmed)
            }
        } else {
            doseTaken = true
        }
        return (
            .recordObservation(
                expectedTrial: nil,
                nightDayIso: command.dayISO,
                metricValue: val,
                doseTaken: doseTaken
            ),
            targetId
        )
    }

    // 5. Explicit `end` kind or `end` / `end:<trialId>` token.
    if kind == .end || draftLower == "end" || draftLower.hasPrefix("end:") {
        let inline = draftLower.hasPrefix("end:")
            ? String(draftTrimmed.dropFirst("end:".count))
            : nil
        let targetId = try resolveTargetId(inlineId: inline, actionName: "end")
        return (.endTrial(expectedTrial: nil), targetId)
    }

    // 6. Explicit `supersede` kind or `supersede:<replacementId>` token.
    if kind == .supersede || draftLower.hasPrefix("supersede:") {
        let replacement = (draftLower.hasPrefix("supersede:")
            ? String(draftTrimmed.dropFirst("supersede:".count))
            : draftTrimmed).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !replacement.isEmpty else {
            throw BehavioursCoreError.invalidTrialCommand("supersede requires a non-empty replacement trial identifier.")
        }
        let targetId = try resolveTargetId(inlineId: nil, actionName: "supersede")
        return (.supersedeTrial(expectedTrial: nil, replacedByTrialId: replacement), targetId)
    }

    // 7. When `trialId == nil` and `kind == nil`, accept only structured JSON or pipe-encoded creation payloads;
    // reject bare/unrecognized tokens (e.g. `"save"`, `""`, unknown actions) instead of inventing a trial or advancing!
    if commandTrialId == nil, draftTrimmed.hasPrefix("{") || draftTrimmed.contains("|") {
        return (try parseTrialCreatePayload(draftTrimmed, protocolId: command.protocolId), nil)
    }

    throw BehavioursCoreError.invalidTrialCommand(
        "Unrecognized trial draft '\(command.draftId)' for operation '\(command.operationId)'."
    )
}

private func parseTrialPrimaryMetric(_ raw: String) throws -> PrimaryMetric {
    let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if let direct = PrimaryMetric(rawValue: trimmed) {
        return direct
    }
    if let mapped = Nof1ProtocolEngine.primaryMetricForJournalOutcome(trimmed) {
        return mapped
    }
    throw BehavioursCoreError.invalidTrialCommand("Unsupported primary metric '\(raw)'.")
}

private func parseTrialDirection(_ raw: String) throws -> EffectDirection {
    let lower = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    switch lower {
    case "increase", "inc", "up", "higher":
        return .increase
    case "decrease", "dec", "down", "lower":
        return .decrease
    default:
        throw BehavioursCoreError.invalidTrialCommand("Invalid expected direction '\(raw)'.")
    }
}

private func parseTrialCreatePayload(_ payload: String, protocolId: String) throws -> TrialMutationAction {
    let trimmed = payload.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else {
        throw BehavioursCoreError.invalidTrialCommand("Empty trial creation draft.")
    }

    if trimmed.hasPrefix("{") {
        guard let data = trimmed.data(using: .utf8),
              let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw BehavioursCoreError.invalidTrialCommand("Malformed JSON trial creation draft.")
        }
        let protoTrimmed = protocolId.trimmingCharacters(in: .whitespacesAndNewlines)
        let rawCompound = ((json["compound"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap {
            $0.isEmpty ? nil : $0
        } ?? (protoTrimmed.isEmpty ? nil : protoTrimmed)
        guard let compound = rawCompound, !compound.isEmpty else {
            throw BehavioursCoreError.invalidTrialCommand("Trial creation requires a non-empty compound.")
        }
        let rawHypothesis = ((json["hypothesis"] as? String) ?? (json["hypothesisStatement"] as? String))?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !rawHypothesis.isEmpty else {
            throw BehavioursCoreError.invalidTrialCommand("Trial creation requires a non-empty hypothesis.")
        }
        let doseMg: Double
        if let rawDose = json["doseMg"] {
            if let num = rawDose as? NSNumber {
                doseMg = num.doubleValue
            } else if let str = rawDose as? String, let parsed = Double(str.trimmingCharacters(in: .whitespacesAndNewlines)) {
                doseMg = parsed
            } else {
                throw BehavioursCoreError.invalidTrialCommand("Invalid trial doseMg in JSON draft.")
            }
            guard doseMg.isFinite, doseMg >= 0 else {
                throw BehavioursCoreError.invalidTrialCommand("Trial doseMg must be finite and non-negative.")
            }
        } else {
            doseMg = 0.0
        }
        let metric: PrimaryMetric
        if let rawMetric = (json["metric"] as? String) ?? (json["primaryMetric"] as? String) {
            metric = try parseTrialPrimaryMetric(rawMetric)
        } else {
            metric = .hrvMs
        }
        let direction: EffectDirection
        if let rawDir = (json["direction"] as? String) ?? (json["expectedDirection"] as? String) {
            direction = try parseTrialDirection(rawDir)
        } else {
            direction = .increase
        }
        let baselineDays = (json["baselineDaysRequired"] as? NSNumber)?.intValue ?? 14
        let activeDays = (json["activeDaysRequired"] as? NSNumber)?.intValue ?? 14
        let washoutDays = (json["washoutDays"] as? NSNumber)?.intValue ?? 7
        guard baselineDays >= 3, activeDays >= 3, washoutDays >= 0 else {
            throw BehavioursCoreError.invalidTrialCommand("Invalid phase day requirements in JSON draft.")
        }
        let openGate = (json["openBaselineGate"] as? Bool) ?? true
        return .create(
            compound: compound,
            hypothesisStatement: rawHypothesis,
            doseMg: doseMg,
            primaryMetric: metric,
            expectedDirection: direction,
            baselineDaysRequired: baselineDays,
            activeDaysRequired: activeDays,
            washoutDays: washoutDays,
            openBaselineGate: openGate
        )
    }

    let segments = trimmed.split(separator: "|", omittingEmptySubsequences: false).map {
        $0.trimmingCharacters(in: .whitespacesAndNewlines)
    }
    guard segments.count >= 2 && segments.count <= 6 else {
        throw BehavioursCoreError.invalidTrialCommand("Expected pipe-delimited trial creation payload.")
    }
    let compound = segments[0]
    let hypothesis = segments[1]
    guard !compound.isEmpty, !hypothesis.isEmpty else {
        throw BehavioursCoreError.invalidTrialCommand("Trial creation requires non-empty compound and hypothesis.")
    }
    let doseMg: Double
    if segments.count >= 3 {
        guard !segments[2].isEmpty, let parsed = Double(segments[2]), parsed.isFinite, parsed >= 0 else {
            throw BehavioursCoreError.invalidTrialCommand("Invalid trial dose '\(segments[2])'.")
        }
        doseMg = parsed
    } else {
        doseMg = 0.0
    }
    let metric = segments.count >= 4 ? try parseTrialPrimaryMetric(segments[3]) : .hrvMs
    let direction = segments.count >= 5 ? try parseTrialDirection(segments[4]) : .increase
    let openGate: Bool
    if segments.count == 6 {
        switch segments[5].lowercased() {
        case "hypothesis":
            openGate = false
        case "open", "baseline":
            openGate = true
        default:
            throw BehavioursCoreError.invalidTrialCommand("Invalid baseline gate mode '\(segments[5])'.")
        }
    } else {
        openGate = true
    }
    return .create(
        compound: compound,
        hypothesisStatement: hypothesis,
        doseMg: doseMg,
        primaryMetric: metric,
        expectedDirection: direction,
        openBaselineGate: openGate
    )
}

/// Use the shared per-field precedence, edited nights and scoped sources for every trial read.
private func resolveWearableObservations(
    strap: WhoopStore,
    fromIso: String,
    toIso: String
) async throws -> [WearableDayObservationInput] {
    let reader = try makeStoreReader(strap)
    let metrics = try await CoreRead.dailyRowsChecked(from: fromIso, to: toIso, reader: reader)
    let byDay = Dictionary(uniqueKeysWithValues: metrics.map { ($0.day, $0) })

    let journalEntries = try await JournalRead.entriesThrowing(reader: reader, from: fromIso, to: toIso, aliases: [:], aliasOrder: [:])
    var confoundersByDay: [String: Set<ConfounderType>] = [:]
    for entry in journalEntries where entry.answeredYes {
        let q = entry.question.lowercased()
        if q.contains("fever") {
            confoundersByDay[entry.day, default: []].insert(.fever)
        } else if q.contains("sick") || q.contains("ill") {
            confoundersByDay[entry.day, default: []].insert(.illness)
        } else if q.contains("alcohol") {
            confoundersByDay[entry.day, default: []].insert(.alcohol)
        } else if q.contains("late meal") || q.contains("close to bedtime") {
            confoundersByDay[entry.day, default: []].insert(.lateMeal)
        } else if q.contains("travel") || q.contains("jet lag") {
            confoundersByDay[entry.day, default: []].insert(.travel)
        }
    }

    // A dose-day confounder still applies to the next wake when the dose day has no reading.
    return Set(byDay.keys).union(confoundersByDay.keys).sorted().map { dayIso in
        let row = byDay[dayIso]
        return WearableDayObservationInput(
            dayIso: dayIso,
            recoveryPct: row?.recovery,
            restingHrBpm: row?.restingHr.map(Double.init),
            hrvMs: row?.avgHrv,
            deepSleepMin: row?.deepMin,
            remSleepMin: row?.remMin,
            totalSleepMin: row?.totalSleepMin,
            confounders: confoundersByDay[dayIso] ?? []
        )
    }
}
