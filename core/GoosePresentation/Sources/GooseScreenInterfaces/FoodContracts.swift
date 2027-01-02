import Foundation

/// Closed screen interaction vocabulary shared across Design B renderers (`GooseScreenInterfaces`).
public enum PageAction: String, Codable, Equatable, Hashable, Sendable {
    case selectDay
    case selectItem
    case selectWindow
    case selectHour
    case openTimeline
    case openSleep
    case openMealDetail
    case openQuickNote
    case edit
    case save
    case retry
    case cancel
    case confirm
    case delete
    case undo
    case restore
    case revoke
    case requestPermission
    case start
    case pause
    case seek
    case compare
    case rotate
    case dismiss
    case back
}

/// Closed screen lifecycle phase shared across Design B renderers (`GooseScreenInterfaces`).
public enum PagePhase: String, Codable, Equatable, Hashable, Sendable {
    case loading
    case ready
    case empty
    case sparse
    case unavailable
    case denied
    case stale
    case failed
    case partialCommit
}

/// Value-only screen status summary (`GooseScreenInterfaces`).
public struct PageStatus: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let phase: PagePhase
    public let failureCode: String?
    public let retryAllowed: Bool
    public let commitId: String?

    public init(
        generation: Int64,
        phase: PagePhase,
        failureCode: String? = nil,
        retryAllowed: Bool = false,
        commitId: String? = nil
    ) {
        self.generation = generation
        self.phase = phase
        self.failureCode = failureCode
        self.retryAllowed = retryAllowed
        self.commitId = commitId
    }
}

/// Value-only logged meal summary row displayed on `FoodDayPage` and consumed by Today summaries.
public struct FoodMealSummary: Equatable, Hashable, Sendable {
    public let id: String
    public let title: String
    public let epochSec: Int64
    public let kcal: Double
    public let proteinG: Double?
    public let carbsG: Double?
    public let fatG: Double?
    public let slot: String?
    public let grams: Double?
    public let alcoholG: Double?

    public init(
        id: String,
        title: String,
        epochSec: Int64,
        kcal: Double,
        proteinG: Double? = nil,
        carbsG: Double? = nil,
        fatG: Double? = nil,
        slot: String? = nil,
        grams: Double? = nil,
        alcoholG: Double? = nil
    ) {
        self.id = id
        self.title = title
        self.epochSec = epochSec
        self.kcal = kcal
        self.proteinG = proteinG
        self.carbsG = carbsG
        self.fatG = fatG
        self.slot = slot
        self.grams = grams
        self.alcoholG = alcoholG
    }
}

public struct FoodChartWindow: Hashable, Sendable {
    public let startSec, endSec, cutoffSec: Int64
    public let estimatedGap: [Bool]
    public let bedtimeSec: Int64?

    public init(startSec: Int64, endSec: Int64, cutoffSec: Int64, estimatedGap: [Bool], bedtimeSec: Int64? = nil) {
        self.startSec = startSec
        self.endSec = endSec
        self.cutoffSec = cutoffSec
        self.estimatedGap = estimatedGap
        self.bedtimeSec = bedtimeSec.flatMap { $0 >= startSec && $0 < endSec ? $0 : nil }
    }

    public func fraction(at epoch: Int64) -> Double? {
        guard endSec > startSec, epoch >= startSec, epoch <= endSec else { return nil }
        return Double(epoch - startSec) / Double(endSec - startSec)
    }
}

public struct FoodDayState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let mealIds: [String]
    public let energyKcal: Double?
    public let proteinG: Double?
    public let carbsG: Double?
    public let fatG: Double?
    public let fiberG: Double?
    public let caffeineMg: Double?
    public let alcoholG: Double?
    public let goalKcal: Double?
    public let mealTimesSec: [Int64?]
    /// Intake rate in kcal/h at each trace time.
    public let fedState: [Double?]
    public let traceEpochSec: [Int64]
    public let eatenKcal: [Double?]
    public let burnedKcal: [Double?]
    public let burnedThroughNowKcal: Double?
    public let window: FoodChartWindow?
    public let complete: Bool
    public let undoTokens: [String]
    public let meals: [FoodMealSummary]

    public var latestMealEpochSec: Int64? {
        meals.map(\.epochSec).max() ?? mealTimesSec.compactMap { $0 }.max()
    }

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        mealIds: [String],
        energyKcal: Double?,
        proteinG: Double?,
        carbsG: Double? = nil,
        fatG: Double? = nil,
        fiberG: Double? = nil,
        caffeineMg: Double? = nil,
        alcoholG: Double? = nil,
        goalKcal: Double?,
        mealTimesSec: [Int64?],
        fedState: [Double?],
        traceEpochSec: [Int64],
        eatenKcal: [Double?],
        burnedKcal: [Double?],
        burnedThroughNowKcal: Double? = nil,
        window: FoodChartWindow? = nil,
        complete: Bool,
        undoTokens: [String],
        meals: [FoodMealSummary] = []
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.mealIds = mealIds
        self.energyKcal = energyKcal
        self.proteinG = proteinG
        self.carbsG = carbsG
        self.fatG = fatG
        self.fiberG = fiberG
        self.caffeineMg = caffeineMg
        self.alcoholG = alcoholG
        self.goalKcal = goalKcal
        self.mealTimesSec = mealTimesSec
        self.fedState = fedState
        self.traceEpochSec = traceEpochSec
        self.eatenKcal = eatenKcal
        self.burnedKcal = burnedKcal
        self.burnedThroughNowKcal = burnedThroughNowKcal
        self.window = window
        self.complete = complete
        self.undoTokens = undoTokens
        self.meals = meals
    }
}

public struct FoodDayIntent: Equatable, Hashable, Sendable {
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

/// Keep the original selection and the editable text separately when changing capture modes.
public struct FoodCaptureFields: Equatable, Hashable, Sendable {
    public var optionId: String?
    public var meal: FoodMealSummary?
    public var epochSec: Int64?
    public var name = "", kcal = "", grams = "", protein = "", carbs = "", fat = "", caffeine = ""

    public init() {}
}

public struct FoodCaptureState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let draftId: String?
    public let barcode: String?
    public let requiresConsent: Bool
    public let canSubmit: Bool
    public let rankedIds: [String]
    public let portionsG: [Double?]
    public let sources: [String]
    public let warnings: [String]
    public let dayKcal: Double?
    /// Nil while the read is unavailable. Only a completed read can offer starters.
    public let recentMeals: [FoodMealSummary]?
    public let fields: FoodCaptureFields?

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        draftId: String?,
        barcode: String?,
        requiresConsent: Bool,
        canSubmit: Bool,
        rankedIds: [String],
        portionsG: [Double?],
        sources: [String],
        warnings: [String],
        dayKcal: Double? = nil,
        recentMeals: [FoodMealSummary]? = nil,
        fields: FoodCaptureFields? = nil
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.draftId = draftId
        self.barcode = barcode
        self.requiresConsent = requiresConsent
        self.canSubmit = canSubmit
        self.rankedIds = rankedIds
        self.portionsG = portionsG
        self.sources = sources
        self.warnings = warnings
        self.dayKcal = dayKcal
        self.recentMeals = recentMeals
        self.fields = fields
    }
}

public struct FoodCaptureIntent: Equatable, Hashable, Sendable {
    public let action: PageAction
    public let generation: Int64
    public let dayISO: String?
    public let entityId: String?
    public let selectedEpochSec: Int64?
    public let draftId: String?
    public let operationId: String?
    public let fields: FoodCaptureFields?

    public init(
        action: PageAction,
        generation: Int64,
        dayISO: String? = nil,
        entityId: String? = nil,
        selectedEpochSec: Int64? = nil,
        draftId: String? = nil,
        operationId: String? = nil,
        fields: FoodCaptureFields? = nil
    ) {
        self.action = action
        self.generation = generation
        self.dayISO = dayISO
        self.entityId = entityId
        self.selectedEpochSec = selectedEpochSec
        self.draftId = draftId
        self.operationId = operationId
        self.fields = fields
    }
}

public struct QuickNoteState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let draftId: String?
    public let note: String
    public let canSubmit: Bool
    public let itemIds: [String]
    public let itemKinds: [String]
    public let evidenceLabels: [String]

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        draftId: String?,
        note: String,
        canSubmit: Bool,
        itemIds: [String],
        itemKinds: [String],
        evidenceLabels: [String]
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.draftId = draftId
        self.note = note
        self.canSubmit = canSubmit
        self.itemIds = itemIds
        self.itemKinds = itemKinds
        self.evidenceLabels = evidenceLabels
    }
}

public struct QuickNoteIntent: Equatable, Hashable, Sendable {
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

public struct MealEditState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let mealId: String
    public let revision: Int64
    public let title: String
    public let kcal: Double?
    public let fieldErrors: [String]

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        mealId: String,
        revision: Int64,
        title: String,
        kcal: Double?,
        fieldErrors: [String]
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.mealId = mealId
        self.revision = revision
        self.title = title
        self.kcal = kcal
        self.fieldErrors = fieldErrors
    }
}

public struct MealEditIntent: Equatable, Hashable, Sendable {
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

public struct MealDetailState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let mealId: String
    public let title: String
    public let kcal: Double?
    public let proteinG: Double?
    public let entryIds: [String]
    public let historyIds: [String]
    public let channels: [Double?]
    public let capabilities: [String]

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        mealId: String,
        title: String,
        kcal: Double?,
        proteinG: Double?,
        entryIds: [String],
        historyIds: [String],
        channels: [Double?],
        capabilities: [String]
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.mealId = mealId
        self.title = title
        self.kcal = kcal
        self.proteinG = proteinG
        self.entryIds = entryIds
        self.historyIds = historyIds
        self.channels = channels
        self.capabilities = capabilities
    }
}

public struct MealDetailIntent: Equatable, Hashable, Sendable {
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

public struct FoodWeekState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let days: [String]
    public let kcal: [Double?]
    public let measuredDays: Int32
    public let meanKcal: Double?
    public let openDayISO: String?
    public let cutoffSec: Int64?
    public let burnKcal: [Double?]
    public let targetsKcal: [Double?]
    public let complete: [Bool]

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        days: [String],
        kcal: [Double?],
        measuredDays: Int32,
        meanKcal: Double?,
        openDayISO: String? = nil,
        cutoffSec: Int64? = nil,
        burnKcal: [Double?],
        targetsKcal: [Double?],
        complete: [Bool]
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.days = days
        self.kcal = kcal
        self.measuredDays = measuredDays
        self.meanKcal = meanKcal
        self.openDayISO = openDayISO
        self.cutoffSec = cutoffSec
        self.burnKcal = burnKcal
        self.targetsKcal = targetsKcal
        self.complete = complete
    }
}

public struct FoodWeekIntent: Equatable, Hashable, Sendable {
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

public enum FoodEnergyPeriod: String, Sendable {
    case day, week = "7d", month = "30d"

    public var historyDays: Int? {
        switch self {
        case .day: nil
        case .week: 7
        case .month: 30
        }
    }
}

public struct FoodEnergyState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let consumedKcal: Double?
    public let expendedKcal: Double?
    public let balanceKcal: Double?
    public let rate: Double?
    public let measuredKcal: Double?
    public let predictedKcal: Double?
    public let coverage: Double?
    public let uncoveredBasalKcal: Double?
    public let formulaTdeeKcal: Double?
    public let sourceLabel: String?
    public let confidenceLabel: String?
    public let window: FoodChartWindow?
    public let traceEpochSec: [Int64]?
    public let eatenKcal: [Double?]?
    public let burnedKcal: [Double?]?
    public let assumptions: [String]
    public let bands: [String]
    public let hasPlan: Bool?

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        consumedKcal: Double?,
        expendedKcal: Double?,
        balanceKcal: Double?,
        rate: Double?,
        measuredKcal: Double?,
        predictedKcal: Double?,
        coverage: Double?,
        uncoveredBasalKcal: Double? = nil,
        formulaTdeeKcal: Double? = nil,
        sourceLabel: String? = nil,
        confidenceLabel: String? = nil,
        window: FoodChartWindow? = nil,
        traceEpochSec: [Int64]? = nil,
        eatenKcal: [Double?]? = nil,
        burnedKcal: [Double?]? = nil,
        assumptions: [String],
        bands: [String],
        hasPlan: Bool? = nil
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.consumedKcal = consumedKcal
        self.expendedKcal = expendedKcal
        self.balanceKcal = balanceKcal
        self.rate = rate
        self.measuredKcal = measuredKcal
        self.predictedKcal = predictedKcal
        self.coverage = coverage
        self.uncoveredBasalKcal = uncoveredBasalKcal
        self.formulaTdeeKcal = formulaTdeeKcal
        self.sourceLabel = sourceLabel
        self.confidenceLabel = confidenceLabel
        self.window = window
        self.traceEpochSec = traceEpochSec
        self.eatenKcal = eatenKcal
        self.burnedKcal = burnedKcal
        self.assumptions = assumptions
        self.bands = bands
        self.hasPlan = hasPlan
    }
}

public struct FoodEnergyIntent: Equatable, Hashable, Sendable {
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

public struct DietPlanState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let revision: Int64
    public let targetKcal: Double?
    public let changePending: Bool
    public let advice: [String]
    public let trainingGoals: [Double?]
    public let weighInsKg: [Double]
    public let weeklyChangeKg: Double?
    public let goal: String?
    public let style: String?

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        revision: Int64,
        targetKcal: Double?,
        changePending: Bool,
        advice: [String],
        trainingGoals: [Double?],
        weighInsKg: [Double],
        weeklyChangeKg: Double?,
        goal: String? = nil,
        style: String? = nil
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.revision = revision
        self.targetKcal = targetKcal
        self.changePending = changePending
        self.advice = advice
        self.trainingGoals = trainingGoals
        self.weighInsKg = weighInsKg
        self.weeklyChangeKg = weeklyChangeKg
        self.goal = goal
        self.style = style
    }
}

public struct DietPlanIntent: Equatable, Hashable, Sendable {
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

public struct DietQualityState: Equatable, Hashable, Sendable {
    public struct Part: Hashable, Sendable {
        public let id, title, unit, criterion, missing: String
        public let amount, points: Double?
        public let partial: Bool

        public init(id: String, title: String, unit: String, criterion: String, missing: String,
                    amount: Double?, points: Double?, partial: Bool = false) {
            self.id = id
            self.title = title
            self.unit = unit
            self.criterion = criterion
            self.missing = missing
            self.amount = amount
            self.points = points
            self.partial = partial
        }
    }

    public struct Nutrient: Hashable, Sendable {
        public let id: String
        public let amount, reference: Double?
        public let referenceSource: String?
        public let coverage: Double
        public let known, partial, estimated, modelled, comparable: Bool

        public init(id: String, amount: Double?, reference: Double?, referenceSource: String?,
                    coverage: Double, known: Bool, partial: Bool, estimated: Bool, modelled: Bool, comparable: Bool) {
            self.id = id
            self.amount = amount
            self.reference = reference
            self.referenceSource = referenceSource
            self.coverage = coverage
            self.known = known
            self.partial = partial
            self.estimated = estimated
            self.modelled = modelled
            self.comparable = comparable
        }
    }

    public var start: String?
    public var cutoff: Int64?
    public var parts: [Part] = []
    public var usesDefaults = false
    public var nutrientDays = 7
    public var loggedDays = 0
    public var neededDays = 0
    public var nutrients: [Nutrient] = []
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let daysMeasured: Int32
    public let ahei: Double?
    public let components: [Double?]
    public let processedShare: Double?
    public let nutrientIds: [String]
    public let averages: [Double?]
    public let references: [Double?]

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        daysMeasured: Int32,
        ahei: Double?,
        components: [Double?],
        processedShare: Double?,
        nutrientIds: [String],
        averages: [Double?],
        references: [Double?]
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.daysMeasured = daysMeasured
        self.ahei = ahei
        self.components = components
        self.processedShare = processedShare
        self.nutrientIds = nutrientIds
        self.averages = averages
        self.references = references
    }
}

public struct DietQualityIntent: Equatable, Hashable, Sendable {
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

public struct FoodSettingsState: Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sourceRevision: Int64
    public let dayISO: String
    public let zoneID: String
    public let source: String?
    public let missingReasons: [String]
    public let consent: Bool
    public let metric: Bool
    public let revision: Int64
    public let packCounts: [Int32]
    public let countries: [String]
    public let pinnedNutrients: [String]
    public let online: Bool
    public let estimates: Bool
    public let writeBack: Bool

    public init(
        generation: Int64,
        sourceRevision: Int64,
        dayISO: String,
        zoneID: String,
        source: String?,
        missingReasons: [String],
        consent: Bool,
        metric: Bool,
        revision: Int64,
        packCounts: [Int32],
        countries: [String],
        pinnedNutrients: [String],
        online: Bool,
        estimates: Bool,
        writeBack: Bool
    ) {
        self.generation = generation
        self.sourceRevision = sourceRevision
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.source = source
        self.missingReasons = missingReasons
        self.consent = consent
        self.metric = metric
        self.revision = revision
        self.packCounts = packCounts
        self.countries = countries
        self.pinnedNutrients = pinnedNutrients
        self.online = online
        self.estimates = estimates
        self.writeBack = writeBack
    }
}

public struct FoodSettingsIntent: Equatable, Hashable, Sendable {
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
