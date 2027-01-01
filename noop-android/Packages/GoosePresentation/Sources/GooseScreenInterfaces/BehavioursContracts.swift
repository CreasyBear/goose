import Foundation

public struct BehavioursState: Equatable, Hashable, Sendable {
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
    public let answeredDays: Int32?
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
        answeredDays: Int32? = nil,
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

public struct BehavioursIntent: Equatable, Hashable, Sendable {
    public let action: PageAction
    public let generation: Int64
    public let dayISO: String?
    public let entityId: String?
    public let selectedEpochSec: Int64?
    public let draftId: String?
    public let operationId: String?

    public init(
        action: PageAction,
        generation: Int64,
        dayISO: String? = nil,
        entityId: String? = nil,
        selectedEpochSec: Int64? = nil,
        draftId: String? = nil,
        operationId: String? = nil
    ) {
        self.action = action
        self.generation = generation
        self.dayISO = dayISO
        self.entityId = entityId
        self.selectedEpochSec = selectedEpochSec
        self.draftId = draftId
        self.operationId = operationId
    }
}

public struct BehaviourImpactState: Equatable, Hashable, Sendable {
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
        lagDays: Int = 0,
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

public struct BehaviourImpactIntent: Equatable, Hashable, Sendable {
    public let action: PageAction
    public let generation: Int64
    public let dayISO: String?
    public let entityId: String?
    public let selectedEpochSec: Int64?
    public let draftId: String?
    public let operationId: String?

    public init(
        action: PageAction,
        generation: Int64,
        dayISO: String? = nil,
        entityId: String? = nil,
        selectedEpochSec: Int64? = nil,
        draftId: String? = nil,
        operationId: String? = nil
    ) {
        self.action = action
        self.generation = generation
        self.dayISO = dayISO
        self.entityId = entityId
        self.selectedEpochSec = selectedEpochSec
        self.draftId = draftId
        self.operationId = operationId
    }
}

public struct TrialsState: Equatable, Hashable, Sendable {
    public struct FinishedResult: Hashable, Sendable {
        public let summary: String
        public let detail: String

        public init(summary: String, detail: String) {
            self.summary = summary
            self.detail = detail
        }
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

public struct TrialsIntent: Equatable, Hashable, Sendable {
    public let action: PageAction
    public let generation: Int64
    public let dayISO: String?
    public let entityId: String?
    public let selectedEpochSec: Int64?
    public let draftId: String?
    public let operationId: String?

    public init(
        action: PageAction,
        generation: Int64,
        dayISO: String? = nil,
        entityId: String? = nil,
        selectedEpochSec: Int64? = nil,
        draftId: String? = nil,
        operationId: String? = nil
    ) {
        self.action = action
        self.generation = generation
        self.dayISO = dayISO
        self.entityId = entityId
        self.selectedEpochSec = selectedEpochSec
        self.draftId = draftId
        self.operationId = operationId
    }
}
