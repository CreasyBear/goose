import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

// MARK: - Typed Food Errors & Session Context Registry

public enum FoodCoreError: Error, Equatable, Sendable {
    case invalidDayISO(String)
    case invalidZoneID(String)
    case invalidWindow(fromSec: Int64, throughSec: Int64)
    case emptyOperationId
    case staleRevision(expected: Int64, actual: Int64)
    case storeUnavailable(String)
    case draftNotFound(String)
    case mealNotFound(String)
    case validationFailed([String])
    case writeRejected(String)
}

/// Starter preset option for food capture (`DC-P3FBW-053`).
public struct FoodCapturePreset: Codable, Equatable, Hashable, Sendable {
    public let name: String
    public let kcal: Double
    public let protein: Double
    public let carbs: Double
    public let fat: Double

    public init(name: String, kcal: Double, protein: Double, carbs: Double, fat: Double) {
        self.name = name
        self.kcal = kcal
        self.protein = protein
        self.carbs = carbs
        self.fat = fat
    }
}

/// Session-owned food capture draft (`DC-P3FBW-033`, `DC-P3FBW-053`).
/// Retained above the `Dose | Food | Activity` kind switch and frozen into an immutable submission on commit.
public struct FoodCaptureDraft: Equatable, Sendable {
    public static let gramsPerDrink: Double = 14.0
    public static let recentLimit: Int = 3
    public static let kcalRange: ClosedRange<Double> = 0.0...1_800.0
    public static let kcalStep: Double = 25.0

    public static let presets: [FoodCapturePreset] = [
        FoodCapturePreset(name: "Oat porridge", kcal: 350, protein: 12, carbs: 55, fat: 8),
        FoodCapturePreset(name: "Chicken rice bowl", kcal: 620, protein: 42, carbs: 70, fat: 16),
        FoodCapturePreset(name: "Greek yoghurt", kcal: 180, protein: 17, carbs: 9, fat: 8),
        FoodCapturePreset(name: "Salad with eggs", kcal: 410, protein: 22, carbs: 14, fat: 29),
    ]

    /// Starter presets whose names are not already carried by a recent meal, preventing duplicate option pills.
    public static func offeredPresets(beside recents: [GooseFoodEntry]) -> [FoodCapturePreset] {
        let taken = Set(recents.map { $0.name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() })
        return presets.filter { !taken.contains($0.name.lowercased()) }
    }

    public let requestId: String
    public var name: String
    public var kcal: String
    public var protein: String
    public var carbs: String
    public var fat: String
    public var caffeine: String
    public var drinks: Int
    public var selectedFood: FoodItem?
    public var servingGrams: String

    public init(
        requestId: String = UUID().uuidString.lowercased(),
        name: String = "",
        kcal: String = "",
        protein: String = "",
        carbs: String = "",
        fat: String = "",
        caffeine: String = "",
        drinks: Int = 0,
        selectedFood: FoodItem? = nil,
        servingGrams: String = ""
    ) {
        self.requestId = requestId
        self.name = name
        self.kcal = kcal
        self.protein = protein
        self.carbs = carbs
        self.fat = fat
        self.caffeine = caffeine
        self.drinks = drinks
        self.selectedFood = selectedFood
        self.servingGrams = servingGrams
    }

    /// Replaces the meal item while clearing caffeine and alcoholic drinks typed for the previous meal.
    public mutating func fill(
        name: String,
        kcal: String = "",
        protein: String = "",
        carbs: String = "",
        fat: String = "",
        drinks: Int = 0
    ) {
        self.name = name
        self.kcal = kcal
        self.protein = protein
        self.carbs = carbs
        self.fat = fat
        self.caffeine = ""
        self.drinks = drinks
    }

    public static func number(_ text: String) -> Double? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
        guard let value = Double(trimmed), value.isFinite, value >= 0 else { return nil }
        return value
    }

    /// True when non-empty caffeine text cannot be parsed as a finite non-negative amount; blocks silent omission.
    public var caffeineUnreadable: Bool {
        !caffeine.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && Self.number(caffeine) == nil
    }

    /// Summary of co-logged caffeine and alcoholic drinks (`"79.5 mg caffeine · 2 alcoholic drinks"`), or `nil`.
    public var storedWithMeal: String? {
        var parts: [String] = []
        if let mg = Self.number(caffeine), mg > 0 {
            parts.append("\(DoseQuantity(mg, .mg).exactText) caffeine")
        }
        if drinks > 0 {
            parts.append("\(drinks) alcoholic drink\(drinks == 1 ? "" : "s")")
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }
}

/// Outcome of a meal + optional caffeine commit for `FoodCommitPhase` transitions (`DC-P3FBW-053`, `DC-P3FBW-537`).
public enum FoodCommitOutcome: Equatable, Sendable {
    case saved
    case partial(String)
    case failed(String)
}

/// Frozen validated capture submission held through pending and partial-caffeine retry states (`DC-P3FBW-053`, `DC-P3FBW-537`).
public struct FoodCommitSubmission<Context: Equatable & Sendable>: Equatable, Sendable {
    public let context: Context
    public let entry: GooseFoodEntry
    public let caffeine: GooseDoseRecord?

    public init(context: Context, entry: GooseFoodEntry, caffeine: GooseDoseRecord?) {
        self.context = context
        self.entry = entry
        self.caffeine = caffeine
    }
}

/// Frozen state machine for meal + caffeine commits: full failure returns to `.editing`; partial save locks into
/// `.mealSaved(submission)` so retries attempt only the frozen caffeine dose (`DC-P3FBW-053`, `DC-P3FBW-537`).
public enum FoodCommitPhase<Context: Equatable & Sendable>: Equatable, Sendable {
    case editing
    case submitting(FoodCommitSubmission<Context>)
    case mealSaved(FoodCommitSubmission<Context>)
    case retryingCaffeine(FoodCommitSubmission<Context>)

    public var isPending: Bool {
        switch self {
        case .submitting, .retryingCaffeine: return true
        case .editing, .mealSaved: return false
        }
    }

    public func after(_ outcome: FoodCommitOutcome) -> (state: FoodCommitPhase<Context>, done: Bool) {
        switch (self, outcome) {
        case (_, .saved):
            return (self, true)
        case (.submitting, .failed):
            return (.editing, false)
        case (.submitting(let s), .partial), (.retryingCaffeine(let s), _), (.mealSaved(let s), _):
            return (.mealSaved(s), false)
        case (.editing, _):
            return (.editing, false)
        }
    }
}

// MARK: - Frozen Interface Specification DTOs (`P3-P4-INTERFACE-SPEC.md` lines 318-488)

public struct DietPlanProjection: Codable, Equatable, Hashable, Sendable {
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

public struct DietPlanReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let burnRevision: Int64

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        burnRevision: Int64
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.burnRevision = burnRevision
    }
}

public struct DietPlanRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let personId: String
    public let planRevision: Int64
    public let burnBasis: String
    public let trainingDays: [String]

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        personId: String,
        planRevision: Int64,
        burnBasis: String,
        trainingDays: [String]
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.personId = personId
        self.planRevision = planRevision
        self.burnBasis = burnBasis
        self.trainingDays = trainingDays
    }
}

public struct DietQualityProjection: Codable, Equatable, Hashable, Sendable {
    public struct Part: Codable, Hashable, Sendable {
        public let component: FoodScore.Component
        public let amount: Double?
        public let points: Double?
        public let partial: Bool
    }

    public struct Nutrient: Codable, Hashable, Sendable {
        public let id: String
        public let amount: Double?
        public let reference: Double?
        public let referenceSource: String?
        public let coverage: Double
        public let known: Bool
        public let partial: Bool
        public let estimated: Bool
        public let modelled: Bool
        public let comparable: Bool
    }

    public struct Detail: Codable, Hashable, Sendable {
        public let start: String
        public let cutoff: Int64?
        public let parts: [Part]
        public let usesDefaults: Bool
        public let nutrientDays: Int
        public let loggedDays: Int
        public let neededDays: Int
        public let nutrients: [Nutrient]
    }
    public let detail: Detail?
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
        references: [Double?],
        detail: Detail? = nil
    ) {
        self.detail = detail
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

public struct DietQualityRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let sexCode: String?
    public let scoreKey: String
    public let nutrientDays: Int32

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        sexCode: String?,
        scoreKey: String,
        nutrientDays: Int32
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.sexCode = sexCode
        self.scoreKey = scoreKey
        self.nutrientDays = nutrientDays
    }
}

/// Local capture context. Keep the source rows out of the catalogue wire format and
/// use the same log read for both the selected day and the portions offered to copy.
public struct FoodCaptureHistory: Sendable {
    public let dayKcal: Double?
    public let recent: [FoodLogEntry]
}

public func foodCaptureHistory(_ request: FoodCaptureRequest) async throws -> FoodCaptureHistory {
    let day = try validatedDay(request.dayISO)
    let zone = PkZone.timeZone(try validatedZone(request.zoneID))
    let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
    let binding = try resolveAttachedBinding(sessionId: request.sessionId)
    let rows = try await binding.strap.foodLogEntries(from: day.plusDays(-13).description, to: request.dayISO)
    try Task.checkCancellation()
    let cutoff = min(window.end, request.nowSec)
    let eligible = rows.filter { Int64($0.loggedAt) <= cutoff }
    let amounts = eligible.filter { $0.day == request.dayISO && Int64($0.loggedAt) >= window.start }
        .map { NutrientAmounts(stored: $0.totals) }
    let total = amounts.isEmpty ? 0 : NutrientAmounts.sum(amounts)[.energyKcal]
    let recent = eligible.reversed().lazy.filter {
        guard let kcal = $0.totals["energy_kcal"] else { return false }
        return kcal > 0 && kcal <= 20_000 && !$0.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }.prefix(FoodCaptureDraft.recentLimit)
    return FoodCaptureHistory(dayKcal: amounts.allSatisfy { $0[.energyKcal] != nil } ? total : nil,
                              recent: Array(recent))
}

public struct FoodCaptureProjection: Codable, Equatable, Hashable, Sendable {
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
        warnings: [String]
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
    }
}

public struct FoodCaptureRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let entryId: String?
    public let consent: Bool
    public let selectedEpochSec: Int64?
    public let query: String?
    public let stagedLineIds: [String]

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        entryId: String?,
        consent: Bool,
        selectedEpochSec: Int64?,
        query: String?,
        stagedLineIds: [String]
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.entryId = entryId
        self.consent = consent
        self.selectedEpochSec = selectedEpochSec
        self.query = query
        self.stagedLineIds = stagedLineIds
    }
}

public struct FoodCommitRequest: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let draftId: String
    public let lineIds: [String]
    public let selectedEpochSec: Int64?

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        draftId: String,
        lineIds: [String] = [],
        selectedEpochSec: Int64? = nil
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.draftId = draftId
        self.lineIds = lineIds
        self.selectedEpochSec = selectedEpochSec
    }
}

public struct FoodEnergyWindow: Codable, Hashable, Sendable {
    public let startSec, endSec, cutoffSec: Int64
    public let estimatedGap: [Bool]
}

public struct FoodDayProjection: Codable, Equatable, Hashable, Sendable {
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
    public let window: FoodEnergyWindow?
    public let complete: Bool
    public let undoTokens: [String]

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
        window: FoodEnergyWindow? = nil,
        complete: Bool,
        undoTokens: [String]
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
    }
}

public struct FoodDayRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let fromSec: Int64
    public let throughSec: Int64

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        fromSec: Int64,
        throughSec: Int64
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.fromSec = fromSec
        self.throughSec = throughSec
    }
}

public struct FoodEnergyProjection: Codable, Equatable, Hashable, Sendable {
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
    public let window: FoodEnergyWindow?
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
        window: FoodEnergyWindow? = nil,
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

public struct FoodEnergyRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let profileId: String
    public let comparisonDayISO: String?

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        profileId: String,
        comparisonDayISO: String?
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.profileId = profileId
        self.comparisonDayISO = comparisonDayISO
    }
}

public struct FoodSettingChange: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let draftId: String

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        draftId: String
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.draftId = draftId
    }
}

public struct FoodSettingReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let settingId: String

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        settingId: String
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.settingId = settingId
    }
}

public struct FoodSettingsProjection: Codable, Equatable, Hashable, Sendable {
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

public struct FoodSettingsRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let localeId: String
    public let capabilities: [String]
    public let granted: [Bool]

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        localeId: String,
        capabilities: [String],
        granted: [Bool]
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.localeId = localeId
        self.capabilities = capabilities
        self.granted = granted
    }
}

public struct FoodWeekProjection: Codable, Equatable, Hashable, Sendable {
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

public struct FoodWeekRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let calendarWeek: Bool

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        calendarWeek: Bool
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.calendarWeek = calendarWeek
    }
}

public enum MealAction: String, Codable, Equatable, Hashable, Sendable {
    case remove
    case repeatMeal
    case copy
    case recipe
}

public struct MealActionReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let resultId: String?

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        resultId: String?
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.resultId = resultId
    }
}

public struct MealActionRequest: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let mealId: String
    public let action: MealAction
    public let targetDayISO: String?

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        mealId: String,
        action: MealAction,
        targetDayISO: String?
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.mealId = mealId
        self.action = action
        self.targetDayISO = targetDayISO
    }
}

public struct MealDetailProjection: Codable, Equatable, Hashable, Sendable {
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

public struct MealDetailRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let mealId: String
    public let itemId: String?

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        mealId: String,
        itemId: String?
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.mealId = mealId
        self.itemId = itemId
    }
}

public struct MealEditProjection: Codable, Equatable, Hashable, Sendable {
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

public struct MealEditReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let previousVersion: Int64
    public let updatedVersion: Int64
    public let mirrored: Bool

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        previousVersion: Int64,
        updatedVersion: Int64,
        mirrored: Bool
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.previousVersion = previousVersion
        self.updatedVersion = updatedVersion
        self.mirrored = mirrored
    }
}

public struct MealEditRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let mealId: String
    public let expectedRevision: Int64
    public let grams: Double?
    public let kcal: Double?
    public let proteinG: Double?
    public let fatG: Double?
    public let carbsG: Double?
    public let instantSec: Int64?
    public let slotId: String?

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        mealId: String,
        expectedRevision: Int64,
        grams: Double?,
        kcal: Double?,
        proteinG: Double?,
        fatG: Double?,
        carbsG: Double?,
        instantSec: Int64?,
        slotId: String?
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.mealId = mealId
        self.expectedRevision = expectedRevision
        self.grams = grams
        self.kcal = kcal
        self.proteinG = proteinG
        self.fatG = fatG
        self.carbsG = carbsG
        self.instantSec = instantSec
        self.slotId = slotId
    }
}

public struct MealReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let mealId: String?
    public let pendingDoseId: String?
    /// Only a single captured meal can be taken back by the phone's immediate meal Undo.
    public let savedName: String?
    public let typedDoseId: String?
    /// Cached along with the result so delivery of the same operation cannot restart the notice.
    public let completedUptimeMs: Int64?

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        mealId: String?,
        pendingDoseId: String?,
        savedName: String? = nil,
        typedDoseId: String? = nil
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.mealId = mealId
        self.pendingDoseId = pendingDoseId
        self.savedName = savedName
        self.typedDoseId = typedDoseId
        self.completedUptimeMs = savedName != nil && pendingDoseId == nil
            ? Int64(ProcessInfo.processInfo.systemUptime * 1_000) : nil
    }
}

public struct NoteCommitRequest: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let draftId: String
    public let confirmedItemIds: [String]

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        draftId: String,
        confirmedItemIds: [String]
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.draftId = draftId
        self.confirmedItemIds = confirmedItemIds
    }
}

public struct NoteReceipt: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let operationId: String
    public let revision: Int64
    public let undoToken: String?
    public let actionReceiptIds: [String]
    public let failedItemIds: [String]?

    public var mealIds: [String] { storedIds(prefix: "note-meal-") }
    public var doseIds: [String] { storedIds(prefix: "note-dose-") }

    private func storedIds(prefix: String) -> [String] {
        actionReceiptIds.filter { $0.hasPrefix(prefix) }.map { "\(operationId)-\($0)" }
    }

    public init(
        generation: Int64,
        operationId: String,
        revision: Int64,
        undoToken: String?,
        actionReceiptIds: [String],
        failedItemIds: [String]? = nil
    ) {
        self.generation = generation
        self.operationId = operationId
        self.revision = revision
        self.undoToken = undoToken
        self.actionReceiptIds = actionReceiptIds
        self.failedItemIds = failedItemIds
    }
}

public struct PlanChange: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let draftId: String
    public let burnRevision: Int64

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        draftId: String,
        burnRevision: Int64
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.draftId = draftId
        self.burnRevision = burnRevision
    }
}

public struct QuickNoteProjection: Codable, Equatable, Hashable, Sendable {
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

public struct QuickNoteRequest: Codable, Equatable, Hashable, Sendable {
    public let generation: Int64
    public let sessionId: String
    public let sourceRevision: Int64
    public let nowSec: Int64
    public let dayISO: String
    public let zoneID: String
    public let draftId: String?
    public let captureEpochSec: Int64
    public let text: String?
    public let attachmentId: String?

    public init(
        generation: Int64,
        sessionId: String,
        sourceRevision: Int64,
        nowSec: Int64,
        dayISO: String,
        zoneID: String,
        draftId: String?,
        captureEpochSec: Int64,
        text: String?,
        attachmentId: String?
    ) {
        self.generation = generation
        self.sessionId = sessionId
        self.sourceRevision = sourceRevision
        self.nowSec = nowSec
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.draftId = draftId
        self.captureEpochSec = captureEpochSec
        self.text = text
        self.attachmentId = attachmentId
    }
}

public struct VersionedMealChange: Codable, Equatable, Hashable, Sendable {
    public let sessionId: String
    public let generation: Int64
    public let dayISO: String
    public let zoneID: String
    public let operationId: String
    public let expectedRevision: Int64
    public let mealId: String
    public let draftId: String

    public init(
        sessionId: String,
        generation: Int64,
        dayISO: String,
        zoneID: String,
        operationId: String,
        expectedRevision: Int64,
        mealId: String,
        draftId: String
    ) {
        self.sessionId = sessionId
        self.generation = generation
        self.dayISO = dayISO
        self.zoneID = zoneID
        self.operationId = operationId
        self.expectedRevision = expectedRevision
        self.mealId = mealId
        self.draftId = draftId
    }
}

// MARK: - Portable Plan & Unified Target Helpers (`DC-DUR-047`, `DC-DUR-048`, `DC-P3FBW-138`, `DC-P3FBW-140`)

public func exportPortableDietPlan(from defaults: any GoalPreferenceStorage) -> String? {
    CoreDietPlan.exportPortablePlan(from: defaults)
}

@discardableResult
public func applyPortableDietPlan(_ raw: Any?, to defaults: any GoalPreferenceStorage) -> Bool {
    CoreDietPlan.applyPortablePlan(raw, to: defaults)
}

public func exportPortablePlanBurnKcal(from defaults: any GoalPreferenceStorage) -> Double? {
    CoreDietPlan.exportPortablePlanBurnKcal(from: defaults)
}

@discardableResult
public func applyPortablePlanBurnKcal(_ raw: Any?, to defaults: any GoalPreferenceStorage) -> Bool {
    CoreDietPlan.applyPortablePlanBurnKcal(raw, to: defaults)
}

public func resolveFoodDayTargets(
    day: String? = nil,
    fullDayBurnKcal: Double = 0,
    male: Bool? = nil,
    weightKg: Double? = nil,
    heightCm: Double? = nil,
    age: Int? = nil,
    isSampleMode: Bool = false,
    defaults: any GoalPreferenceStorage
) -> CoreDietPlan.ResolvedDayTargets? {
    CoreDietPlan.resolveTargets(
        day: day,
        fullDayBurnKcal: fullDayBurnKcal,
        male: male,
        weightKg: weightKg,
        heightCm: heightCm,
        age: age,
        isSampleMode: isSampleMode,
        forFoodDisplay: true,
        defaults: defaults
    )
}

// MARK: - Deterministic Snapshot -> Projection Builder (`w5-cross-lane-contracts.md` §5)

/// Meal-derived and typed caffeine have already been reconciled in the journal by MealDoses.
/// Sum the recorded intake once, independently of the PK levels and meal absorption curve.
private func foodCaffeineMg(_ doses: [PkDoseInput], dayISO: String, zone: PkZone, reasons: inout [String]) -> Double? {
    let spec = PkCompoundCatalog.caffeine
    let known = spec.usable(doses.filter {
        DoseDueSlots.canonicalCompoundId($0.compoundId) == spec.id &&
            DoseDueSlots.logicalDay(nowSec: $0.takenAtEpochSec, zone: $0.captureZoneOr(zone)).description == dayISO
    })
    if let omitted = known.leftOut { reasons.append("caffeine_excluded:\(omitted.text)") }
    guard !known.doses.isEmpty else { return nil }
    return known.doses.reduce(0) { $0 + $1.quantity.toCanonical() }
}

/// CONTRACT: foodDayProjection(from:nowEpochSec:dayISO:zoneID:generation:sourceRevision:)
///   Requires: `snapshot` was built for `dayISO`; `nowEpochSec` is the evaluation clock instant.
///   Ensures:  returns an immutable `FoodDayProjection` whose through-now step eaten and trapezoidally integrated burn series
///             never project measured values past `nowEpochSec`, keeping unlogged intake as `nil` while retaining measured `0.0`.
///   Invariant: pure transformation; mutates no store or preference domain.
///   On violation: sanitizes empty/unlogged totals to `nil` with explicit `missingReasons`.
public func foodDayProjection(
    from snapshot: FoodDaySnapshot,
    nowEpochSec: Int64,
    dayISO: String,
    zoneID: String,
    generation: Int64 = 0,
    sourceRevision: Int64 = 0,
    doses: [GooseDoseRecord] = []
) -> FoodDayProjection {
    let eval = snapshot.evaluateIntraday(nowEpochSec: nowEpochSec)
    var reasons: [String] = []
    if eval.eatenRows.isEmpty {
        reasons.append("not_logged")
    }
    if eval.burnedThroughNowKcal == nil {
        reasons.append("no_burn_measured")
    }
    if let assumed = snapshot.weightAssumed {
        reasons.append("assumed_body:\(assumed)")
    }
    let resolvedDay = dayISO.isEmpty ? snapshot.dayIso : dayISO
    let resolvedZone = zoneID.isEmpty ? "UTC" : zoneID
    let zone = PkZone.timeZone(TimeZone(identifier: resolvedZone) ?? .gmt)
    let taken = doses.filter { $0.takenAtEpochSec <= nowEpochSec }
    let caffeineMg = foodCaffeineMg(taken.compactMap { try? $0.pkInput() }, dayISO: resolvedDay, zone: zone, reasons: &reasons)
    let sourceLabel = eval.eatenRows.first?.source.rawValue
    return FoodDayProjection(
        generation: generation,
        sourceRevision: sourceRevision,
        dayISO: resolvedDay,
        zoneID: resolvedZone,
        source: sourceLabel,
        missingReasons: reasons,
        mealIds: eval.eatenRows.map(\.entryId),
        energyKcal: eval.energyKcal,
        proteinG: eval.proteinG,
        carbsG: eval.carbsG,
        fatG: eval.fatG,
        fiberG: eval.fiberG,
        caffeineMg: caffeineMg,
        alcoholG: eval.alcoholG,
        goalKcal: nil, // The snapshot has no admitted preference source.
        mealTimesSec: eval.eatenRows.map { Optional($0.loggedAtEpochSec) },
        fedState: eval.fedState,
        traceEpochSec: eval.traceEpochSec,
        eatenKcal: eval.eatenKcal,
        burnedKcal: eval.burnedKcal,
        burnedThroughNowKcal: eval.burnedThroughNowKcal,
        window: FoodEnergyWindow(startSec: snapshot.dayStartEpochSec, endSec: snapshot.dayStartEpochSec + 86_400,
                                 cutoffSec: min(nowEpochSec, snapshot.dayStartEpochSec + 86_400), estimatedGap: eval.estimatedGap),
        complete: false,
        undoTokens: []
    )
}

// MARK: - Session Attachment & Draft Staging

/// Attaches admitted session stores and scoped preferences for `sessionId`.
public func attachFoodSession(
    sessionId: String,
    strap: WhoopStore,
    journal: SqliteBiohackStore?,
    defaults: UserDefaults,
    activeDeviceId: String? = nil
) {
    let trimmed = sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    let lower = trimmed.lowercased()
    let isSample = lower.contains("sample") || lower.contains("demo")
    FoodSessionRegistry.shared.register(
        sessionId: trimmed,
        binding: FoodSessionRegistry.SessionBinding(
            strap: strap,
            journal: journal,
            defaults: defaults,
            activeDeviceId: activeDeviceId,
            isSampleMode: isSample
        )
    )
}

/// Detaches `sessionId` and clears any transient drafts staged for it.
public func detachFoodSession(sessionId: String) {
    let trimmed = sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty else { return }
    FoodSessionRegistry.shared.unregister(sessionId: trimmed)
}

/// Parses, validates, and stages a `FoodCapturePage` draft payload for `sessionId` and `draftId`.
/// Rejects unattached sessions, malformed numeric fields, unknown placeholder IDs, and 0-kcal drafts.
public func stageFoodCaptureDraft(sessionId: String, draftId: String, payload: String) throws {
    try stageFoodCaptureDraft(sessionId: sessionId, draftId: draftId, payload: payload, pastDaySavedAtSec: nil)
}

public func stageFoodCaptureDraft(sessionId: String, draftId: String, payload: String, pastDaySavedAtSec: Int64?,
                                  recent: FoodLogEntry? = nil) throws {
    let cleanSession = sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanDraft = draftId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanSession.isEmpty, FoodSessionRegistry.shared.binding(for: cleanSession) != nil else {
        throw FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")
    }
    guard !cleanDraft.isEmpty else {
        throw FoodCoreError.draftNotFound(draftId)
    }
    FoodSessionRegistry.shared.stageCaptureSpec(sessionId: cleanSession, draftId: cleanDraft, spec: nil)
    var parsed = try parseCaptureDraftPayload(payload)
    parsed.pastDaySavedAtSec = pastDaySavedAtSec
    parsed.recent = recent
    FoodSessionRegistry.shared.stageCaptureSpec(sessionId: cleanSession, draftId: cleanDraft, spec: parsed)
}

/// Parses, validates, and stages a `MealEditPage` draft payload for `sessionId` and `draftId`.
/// Rejects unattached sessions, unrecognized keys, empty names, and out-of-range numeric edits.
public func stageMealEditDraft(sessionId: String, draftId: String, payload: String) throws {
    let cleanSession = sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
    let cleanDraft = draftId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanSession.isEmpty, FoodSessionRegistry.shared.binding(for: cleanSession) != nil else {
        throw FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")
    }
    guard !cleanDraft.isEmpty else {
        throw FoodCoreError.draftNotFound(draftId)
    }
    FoodSessionRegistry.shared.stageMealEdit(sessionId: cleanSession, draftId: cleanDraft, draft: nil)
    let parsed = try parseMealEditDraftPayload(draftId: cleanDraft, payload: payload)
    FoodSessionRegistry.shared.stageMealEdit(sessionId: cleanSession, draftId: cleanDraft, draft: parsed)
}

// MARK: - Internal Session Store & Idempotent Draft Registry

public final class FoodSessionRegistry: @unchecked Sendable {
    public static let shared = FoodSessionRegistry()

    public struct SessionBinding: Sendable {
        public let strap: WhoopStore
        public let journal: SqliteBiohackStore?
        public let defaults: any GoalPreferenceStorage
        public let activeDeviceId: String?
        public let isSampleMode: Bool

        public init(
            strap: WhoopStore,
            journal: SqliteBiohackStore? = nil,
            defaults: any GoalPreferenceStorage,
            activeDeviceId: String? = nil,
            isSampleMode: Bool = false
        ) {
            self.strap = strap
            self.journal = journal
            self.defaults = defaults
            self.activeDeviceId = activeDeviceId
            self.isSampleMode = isSampleMode
        }
    }

    public struct StagedMealDraft: Sendable {
        public let draftId: String
        public let entries: [FoodLogEntry]
        public let typedCaffeineMg: Double?

        public init(draftId: String, entries: [FoodLogEntry], typedCaffeineMg: Double? = nil) {
            self.draftId = draftId
            self.entries = entries
            self.typedCaffeineMg = typedCaffeineMg
        }
    }

    fileprivate struct ParsedCaptureSpec: Sendable, Equatable {
        var pastDaySavedAtSec: Int64? = nil
        var recent: FoodLogEntry? = nil
        let selectedItemId: String?
        let name: String?
        let grams: Double?
        let kcal: Double?
        let proteinG: Double?
        let carbsG: Double?
        let fatG: Double?
        let caffeineMg: Double?
        let epochSec: Int64?
        let slotId: String?
    }

    public struct StagedMealEditDraft: Sendable {
        public let draftId: String
        public let mealId: String
        public let expectedRevision: Int64?
        public let title: String?
        public let grams: Double?
        public let kcal: Double?
        public let proteinG: Double?
        public let fatG: Double?
        public let carbsG: Double?
        public let instantSec: Int64?
        public let slotId: String?

        public init(
            draftId: String,
            mealId: String,
            expectedRevision: Int64? = nil,
            title: String? = nil,
            grams: Double? = nil,
            kcal: Double? = nil,
            proteinG: Double? = nil,
            fatG: Double? = nil,
            carbsG: Double? = nil,
            instantSec: Int64? = nil,
            slotId: String? = nil
        ) {
            self.draftId = draftId
            self.mealId = mealId
            self.expectedRevision = expectedRevision
            self.title = title
            self.grams = grams
            self.kcal = kcal
            self.proteinG = proteinG
            self.fatG = fatG
            self.carbsG = carbsG
            self.instantSec = instantSec
            self.slotId = slotId
        }
    }

    private struct SessionData {
        var mealDrafts: [String: StagedMealDraft] = [:]
        var captureSpecs: [String: ParsedCaptureSpec] = [:]
        var noteDrafts: [String: SmartCaptureParser.QuickNotePreview] = [:]
        var editDrafts: [String: StagedMealEditDraft] = [:]
        var mealReceipts: [String: (draftId: String, receipt: MealReceipt, pending: TypedMealDose?)] = [:]
        var noteReceipts: [NoteCommitRequest: NoteReceipt] = [:]
        var editReceipts: [VersionedMealChange: MealEditReceipt] = [:]
        var actionReceipts: [MealActionRequest: MealActionReceipt] = [:]
        var planReceipts: [PlanChange: DietPlanReceipt] = [:]
        var settingReceipts: [FoodSettingChange: FoodSettingReceipt] = [:]
    }

    private let lock = NSLock()
    private var sessions: [String: SessionBinding] = [:]
    private var revisions: [String: Int64] = [:]
    private var data: [String: SessionData] = [:]

    public func register(sessionId: String, binding: SessionBinding) {
        lock.withLock {
            if let old = sessions[sessionId], old.strap !== binding.strap ||
                old.journal !== binding.journal || old.defaults !== binding.defaults {
                data[sessionId] = nil
                revisions[sessionId] = nil
            }
            sessions[sessionId] = binding
        }
    }

    public func unregister(sessionId: String) {
        lock.withLock {
            sessions[sessionId] = nil
            revisions[sessionId] = nil
            data[sessionId] = nil
        }
    }

    public func binding(for sessionId: String) -> SessionBinding? {
        lock.withLock { sessions[sessionId] }
    }

    public func currentRevision(for sessionId: String) -> Int64 {
        lock.withLock { revisions[sessionId] ?? 0 }
    }

    fileprivate func observeReadRevision(for sessionId: String, sourceRevision: Int64) -> Int64 {
        lock.withLock {
            let next = max(revisions[sessionId] ?? 0, sourceRevision)
            if next > 0 {
                revisions[sessionId] = next
            }
            return next
        }
    }

    fileprivate func bumpRevision(for sessionId: String, minimum: Int64 = 0) -> Int64 {
        lock.withLock {
            let next = max(revisions[sessionId] ?? 0, minimum) + 1
            revisions[sessionId] = next
            return next
        }
    }

    public func stageMealDraft(_ draft: StagedMealDraft, sessionId: String) {
        lock.withLock {
            guard sessions[sessionId] != nil else { return }
            data[sessionId, default: SessionData()].mealDrafts[draft.draftId] = draft
            data[sessionId]?.captureSpecs[draft.draftId] = nil
        }
    }

    fileprivate func mealDraft(sessionId: String, draftId: String) -> StagedMealDraft? {
        lock.withLock { data[sessionId]?.mealDrafts[draftId] }
    }

    fileprivate func stageCaptureSpec(sessionId: String, draftId: String, spec: ParsedCaptureSpec?) {
        lock.withLock {
            data[sessionId, default: SessionData()].captureSpecs[draftId] = spec
            data[sessionId]?.mealDrafts[draftId] = nil
        }
    }

    fileprivate func captureSpec(sessionId: String, draftId: String) -> ParsedCaptureSpec? {
        lock.withLock { data[sessionId]?.captureSpecs[draftId] }
    }

    fileprivate func stageNotePreview(sessionId: String, draftId: String, preview: SmartCaptureParser.QuickNotePreview) {
        lock.withLock { data[sessionId, default: SessionData()].noteDrafts[draftId] = preview }
    }

    fileprivate func notePreview(sessionId: String, draftId: String) -> SmartCaptureParser.QuickNotePreview? {
        lock.withLock { data[sessionId]?.noteDrafts[draftId] }
    }

    fileprivate func stageMealEdit(sessionId: String, draftId: String, draft: StagedMealEditDraft?) {
        lock.withLock { data[sessionId, default: SessionData()].editDrafts[draftId] = draft }
    }

    fileprivate func mealEditDraft(sessionId: String, draftId: String) -> StagedMealEditDraft? {
        lock.withLock { data[sessionId]?.editDrafts[draftId] }
    }

    fileprivate func previousMeal(_ command: FoodCommitRequest) throws -> (receipt: MealReceipt, pending: TypedMealDose?)? {
        try lock.withLock {
            guard let prior = data[command.sessionId]?.mealReceipts[command.operationId] else { return nil }
            guard prior.draftId == command.draftId else { throw FoodCoreError.validationFailed(["operation_id_reused"]) }
            return (prior.receipt, prior.pending)
        }
    }

    fileprivate func recordMealReceipt(_ receipt: MealReceipt, pending: TypedMealDose?, for command: FoodCommitRequest) {
        lock.withLock {
            data[command.sessionId, default: SessionData()].mealReceipts[command.operationId] = (command.draftId, receipt, pending)
        }
    }

    fileprivate func cachedNoteReceipt(_ command: NoteCommitRequest) -> NoteReceipt? {
        lock.withLock { data[command.sessionId]?.noteReceipts[command] }
    }

    fileprivate func recordNoteReceipt(_ receipt: NoteReceipt, for command: NoteCommitRequest) {
        lock.withLock { data[command.sessionId, default: SessionData()].noteReceipts[command] = receipt }
    }

    fileprivate func cachedEditReceipt(_ command: VersionedMealChange) -> MealEditReceipt? {
        lock.withLock { data[command.sessionId]?.editReceipts[command] }
    }

    fileprivate func recordEditReceipt(_ receipt: MealEditReceipt, for command: VersionedMealChange) {
        lock.withLock { data[command.sessionId, default: SessionData()].editReceipts[command] = receipt }
    }

    fileprivate func cachedActionReceipt(_ command: MealActionRequest) -> MealActionReceipt? {
        lock.withLock { data[command.sessionId]?.actionReceipts[command] }
    }

    fileprivate func recordActionReceipt(_ receipt: MealActionReceipt, for command: MealActionRequest) {
        lock.withLock { data[command.sessionId, default: SessionData()].actionReceipts[command] = receipt }
    }

    fileprivate func cachedPlanReceipt(_ command: PlanChange) -> DietPlanReceipt? {
        lock.withLock { data[command.sessionId]?.planReceipts[command] }
    }

    fileprivate func recordPlanReceipt(_ receipt: DietPlanReceipt, for command: PlanChange) {
        lock.withLock { data[command.sessionId, default: SessionData()].planReceipts[command] = receipt }
    }

    fileprivate func cachedSettingReceipt(_ command: FoodSettingChange) -> FoodSettingReceipt? {
        lock.withLock { data[command.sessionId]?.settingReceipts[command] }
    }

    fileprivate func recordSettingReceipt(_ receipt: FoodSettingReceipt, for command: FoodSettingChange) {
        lock.withLock { data[command.sessionId, default: SessionData()].settingReceipts[command] = receipt }
    }
}

// MARK: - Validation, Active StoreReader & Draft Payload Parsers

private func validatedZone(_ zoneID: String) throws -> TimeZone {
    let trimmed = zoneID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, let tz = TimeZone(identifier: trimmed) else {
        throw FoodCoreError.invalidZoneID(zoneID)
    }
    return tz
}

private func validatedDay(_ dayISO: String) throws -> PkLocalDate {
    guard let parsed = PkLocalDate(iso: dayISO) else {
        throw FoodCoreError.invalidDayISO(dayISO)
    }
    return parsed
}

private func calendarForZone(_ tz: TimeZone) -> Calendar {
    var cal = Calendar(identifier: .gregorian)
    cal.timeZone = tz
    return cal
}

/// Explicit stores and registered sessions both require scoped preferences.
private func resolveAttachedBinding(
    sessionId: String,
    strap: WhoopStore? = nil,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil,
    activeDeviceId: String? = nil
) throws -> FoodSessionRegistry.SessionBinding {
    let cleanSession = sessionId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !cleanSession.isEmpty, cleanSession == sessionId else {
        throw FoodCoreError.storeUnavailable("invalid_food_session")
    }
    let registered = FoodSessionRegistry.shared.binding(for: cleanSession)
    if let registered {
        guard strap.map({ $0 === registered.strap }) ?? true,
              journal.map({ $0 === registered.journal }) ?? true,
              defaults.map({ $0 === registered.defaults }) ?? true else {
            throw FoodCoreError.storeUnavailable("food_session_store_mismatch")
        }
    }
    guard let resolvedStrap = strap ?? registered?.strap else {
        throw FoodCoreError.storeUnavailable("food_session_not_attached:\(sessionId)")
    }
    guard let resolvedDefaults = defaults ?? registered?.defaults else {
        throw FoodCoreError.storeUnavailable("food_preferences_not_attached:\(sessionId)")
    }
    let lower = cleanSession.lowercased()
    let isSample = registered?.isSampleMode ?? (lower.contains("sample") || lower.contains("demo"))
    return FoodSessionRegistry.SessionBinding(
        strap: resolvedStrap,
        journal: journal ?? registered?.journal,
        defaults: resolvedDefaults,
        activeDeviceId: activeDeviceId ?? registered?.activeDeviceId,
        isSampleMode: isSample
    )
}

/// Builds a `StoreReader` from the session's active registered device and `dashboardDailySources`.
private func makeActiveStoreReader(
    store: WhoopStore,
    explicitActiveDeviceId: String?,
    dayFrom: String,
    dayTo: String
) async throws -> StoreReader {
    let explicit = explicitActiveDeviceId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let activeId: String
    if explicit.isEmpty {
        activeId = try store.deviceRegistry.activeDeviceId() ?? ""
    } else {
        activeId = explicit
    }
    let registered = CoreAnalysis.resolvedRegisteredWhoopIds(store: store, activeDeviceId: activeId)
    let reader = StoreReader(store: store, activeDeviceId: activeId, registeredWhoopIds: registered)
    guard activeId.isEmpty else { return reader }

    // Registry-less imports can have a populated source outside the default reader's list.
    let sources = try await reader.dashboardDailySources(from: dayFrom, to: dayTo)
    let discovered = sources.first { !$0.rows.isEmpty }?.id ?? registered.first ?? ""
    let ids = CoreAnalysis.resolvedRegisteredWhoopIds(store: store, activeDeviceId: discovered, provided: registered)
    return StoreReader(store: store, activeDeviceId: ids.first ?? discovered, registeredWhoopIds: ids)
}

private func parseDecimalValue(_ raw: String) -> Double? {
    let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    guard !trimmed.isEmpty, let val = Double(trimmed), val.isFinite else { return nil }
    return val
}

private func resolvePreset(matching token: String) -> FoodCapturePreset? {
    let lower = token.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    guard !lower.isEmpty else { return nil }
    let normalized: String
    if lower.hasPrefix("preset:") {
        normalized = String(lower.dropFirst("preset:".count))
            .replacingOccurrences(of: "_", with: " ")
            .replacingOccurrences(of: "-", with: " ")
    } else {
        normalized = lower
            .replacingOccurrences(of: "_", with: " ")
            .replacingOccurrences(of: "-", with: " ")
    }
    return FoodCaptureDraft.presets.first { $0.name.lowercased() == normalized }
}

private func isRecognizedCatalogOrLibraryId(_ id: String) -> Bool {
    let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, trimmed != "own:new" else { return false }
    if resolvePreset(matching: trimmed) != nil { return true }
    let prefixes = ["bls:", "fdc:", "en:", "off:", "own:", "recipe:", "usda:"]
    guard prefixes.contains(where: { trimmed.hasPrefix($0) }),
          let colon = trimmed.firstIndex(of: ":") else {
        return false
    }
    let suffix = trimmed[trimmed.index(after: colon)...].trimmingCharacters(in: .whitespacesAndNewlines)
    return !suffix.isEmpty
}

private func parseCaptureDraftPayload(_ payload: String) throws -> FoodSessionRegistry.ParsedCaptureSpec {
    let trimmedPayload = payload.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmedPayload.isEmpty else {
        throw FoodCoreError.validationFailed(["empty_capture_payload"])
    }
    guard trimmedPayload.contains("=") else {
        throw FoodCoreError.validationFailed(["unrecognized_capture_payload"])
    }

    var itemId: String?
    var name: String?
    var grams: Double?
    var kcal: Double?
    var proteinG: Double?
    var carbsG: Double?
    var fatG: Double?
    var caffeineMg: Double?
    var epochSec: Int64?
    var slotId: String?
    var errors: [String] = []
    var sawRecognizedKey = false

    for segment in trimmedPayload.split(separator: "|", omittingEmptySubsequences: false) {
        let part = String(segment)
        guard !part.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
        guard let eq = part.firstIndex(of: "=") else {
            errors.append("malformed_capture_segment")
            continue
        }
        let key = part[..<eq].trimmingCharacters(in: .whitespacesAndNewlines)
        let val = part[part.index(after: eq)...].trimmingCharacters(in: .whitespacesAndNewlines)

        switch key {
        case "draft", "draftId":
            sawRecognizedKey = true
        case "item", "id", "foodId":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let itemId, itemId != val { errors.append("conflicting_food_ids") }
                itemId = val
            }
        case "name", "title":
            sawRecognizedKey = true
            if !val.isEmpty { name = val }
        case "g", "grams", "portionG":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed > 0, parsed <= 10_000 {
                    grams = parsed
                } else {
                    errors.append("invalid_grams")
                }
            }
        case "kcal", "energy_kcal":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed > 0, parsed <= 20_000 {
                    kcal = parsed
                } else {
                    errors.append("invalid_kcal")
                }
            }
        case "p", "protein", "protein_g":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    proteinG = parsed
                } else {
                    errors.append("invalid_protein")
                }
            }
        case "c", "carbs", "carbs_g":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    carbsG = parsed
                } else {
                    errors.append("invalid_carbs")
                }
            }
        case "f", "fat", "fat_g":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    fatG = parsed
                } else {
                    errors.append("invalid_fat")
                }
            }
        case "caf", "caffeine", "caffeine_mg":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 5_000 {
                    caffeineMg = parsed > 0 ? parsed : nil
                } else {
                    errors.append("invalid_caffeine")
                }
            }
        case "at", "epochSec", "selectedEpochSec":
            sawRecognizedKey = true
            if !val.isEmpty {
                if let sec = Int64(val), (1...253_402_300_799).contains(sec) {
                    epochSec = sec
                } else {
                    errors.append("invalid_timestamp")
                }
            }
        case "slot", "meal":
            sawRecognizedKey = true
            if !val.isEmpty {
                if FoodLog.MealKind(rawValue: val) != nil {
                    slotId = val
                } else {
                    errors.append("invalid_slot")
                }
            }
        default:
            errors.append("unknown_capture_field:\(key)")
        }
    }

    if !sawRecognizedKey {
        errors.append("unrecognized_capture_payload")
    }
    if !errors.isEmpty {
        throw FoodCoreError.validationFailed(errors)
    }

    let hasExplicitFood = (name != nil && kcal != nil && (kcal ?? 0) > 0)
    if let itemId {
        if !isRecognizedCatalogOrLibraryId(itemId) {
            throw FoodCoreError.validationFailed(["unknown_or_zero_kcal_item:\(itemId)"])
        }
    } else if !hasExplicitFood {
        throw FoodCoreError.validationFailed(["missing_food_or_positive_kcal"])
    }

    return FoodSessionRegistry.ParsedCaptureSpec(
        selectedItemId: itemId,
        name: name,
        grams: grams,
        kcal: kcal,
        proteinG: proteinG,
        carbsG: carbsG,
        fatG: fatG,
        caffeineMg: caffeineMg,
        epochSec: epochSec,
        slotId: slotId
    )
}

private func parseMealEditDraftPayload(draftId: String, payload: String) throws -> FoodSessionRegistry.StagedMealEditDraft {
    let trimmed = payload.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty, trimmed.contains("=") else {
        throw FoodCoreError.validationFailed(["unrecognized_edit_payload"])
    }

    var mealId = ""
    var expectedRev: Int64?
    var title: String?
    var grams: Double?
    var kcal: Double?
    var proteinG: Double?
    var fatG: Double?
    var carbsG: Double?
    var instantSec: Int64?
    var slotId: String?
    var errors: [String] = []
    var sawMutationField = false

    for segment in trimmed.split(separator: "|", omittingEmptySubsequences: false) {
        let part = String(segment)
        guard !part.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { continue }
        guard let eq = part.firstIndex(of: "=") else {
            errors.append("malformed_edit_segment")
            continue
        }
        let key = part[..<eq].trimmingCharacters(in: .whitespacesAndNewlines)
        let val = part[part.index(after: eq)...].trimmingCharacters(in: .whitespacesAndNewlines)

        switch key {
        case "mealId", "id":
            mealId = val
        case "rev", "revision":
            if !val.isEmpty {
                if let r = Int64(val), r >= 0 {
                    expectedRev = r
                } else {
                    errors.append("invalid_revision")
                }
            }
        case "title", "name":
            sawMutationField = true
            if val.isEmpty {
                errors.append("empty_name")
            } else {
                title = val
            }
        case "g", "grams":
            if !val.isEmpty {
                sawMutationField = true
                if let parsed = parseDecimalValue(val), parsed > 0, parsed <= 10_000 {
                    grams = parsed
                } else {
                    errors.append("invalid_grams")
                }
            }
        case "kcal", "energy_kcal":
            if !val.isEmpty {
                sawMutationField = true
                if let parsed = parseDecimalValue(val), parsed > 0, parsed <= 20_000 {
                    kcal = parsed
                } else {
                    errors.append("invalid_kcal")
                }
            }
        case "p", "protein", "protein_g":
            if !val.isEmpty {
                sawMutationField = true
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    proteinG = parsed
                } else {
                    errors.append("invalid_protein")
                }
            }
        case "c", "carbs", "carbs_g":
            if !val.isEmpty {
                sawMutationField = true
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    carbsG = parsed
                } else {
                    errors.append("invalid_carbs")
                }
            }
        case "f", "fat", "fat_g":
            if !val.isEmpty {
                sawMutationField = true
                if let parsed = parseDecimalValue(val), parsed >= 0, parsed <= 2_000 {
                    fatG = parsed
                } else {
                    errors.append("invalid_fat")
                }
            }
        case "at", "instantSec", "epochSec":
            if !val.isEmpty {
                sawMutationField = true
                if let sec = Int64(val), (1...253_402_300_799).contains(sec) {
                    instantSec = sec
                } else {
                    errors.append("invalid_timestamp")
                }
            }
        case "slot", "meal":
            sawMutationField = true
            if !val.isEmpty && FoodLog.MealKind(rawValue: val) == nil {
                errors.append("invalid_slot")
            } else {
                slotId = val
            }
        default:
            errors.append("unknown_edit_field:\(key)")
        }
    }

    if mealId.isEmpty { errors.append("missing_meal_id") }
    if !sawMutationField {
        errors.append("no_edit_fields")
    }
    if !errors.isEmpty {
        throw FoodCoreError.validationFailed(errors)
    }

    return FoodSessionRegistry.StagedMealEditDraft(
        draftId: draftId,
        mealId: mealId,
        expectedRevision: expectedRev,
        title: title,
        grams: grams,
        kcal: kcal,
        proteinG: proteinG,
        fatG: fatG,
        carbsG: carbsG,
        instantSec: instantSec,
        slotId: slotId
    )
}

private func materializeCaptureEntries(
    spec: FoodSessionRegistry.ParsedCaptureSpec,
    store: WhoopStore,
    defaultEpochSec: Int64,
    zone: TimeZone,
    entryIdSeed: String
) async throws -> [FoodLogEntry] {
    let resolvedSec = Int(spec.epochSec ?? defaultEpochSec)
    guard (1...253_402_300_799).contains(resolvedSec) else {
        throw FoodCoreError.validationFailed(["invalid_timestamp"])
    }
    let atDate = Date(timeIntervalSince1970: TimeInterval(resolvedSec))
    let logicalDay = DoseDueSlots.logicalDay(nowSec: Int64(resolvedSec), zone: .timeZone(zone)).description
    let slot = spec.slotId.flatMap(FoodLog.MealKind.init(rawValue:))

    if let recent = spec.recent {
        guard spec.selectedItemId == nil, try await store.foodLogEntry(id: recent.id) == recent else {
            throw FoodCoreError.writeRejected("recent_meal_changed")
        }
    }

    if let itemId = spec.selectedItemId {
        if let preset = resolvePreset(matching: itemId) {
            let scale = spec.grams.map { $0 / 100.0 } ?? 1.0
            let kcal = spec.kcal ?? (preset.kcal * scale)
            guard kcal.isFinite, kcal > 0, kcal <= 20_000 else {
                throw FoodCoreError.validationFailed(["invalid_kcal"])
            }
            var entry = FoodLog.quickEntry(
                name: spec.name ?? preset.name,
                kcal: kcal,
                proteinG: spec.proteinG ?? (preset.protein * scale),
                carbsG: spec.carbsG ?? (preset.carbs * scale),
                fatG: spec.fatG ?? (preset.fat * scale),
                at: atDate,
                meal: slot,
                id: entryIdSeed,
                now: atDate
            )
            entry.day = logicalDay
            entry.grams = spec.grams
            return [entry]
        }

        if let catalogItem = await FoodLibrary.item(store: store, id: itemId) {
            guard let energy = catalogItem.captureKcal, energy.isFinite, energy > 0 else {
                throw FoodCoreError.validationFailed(["zero_kcal_catalog_item:\(itemId)"])
            }
            let grams = spec.grams ?? catalogItem.defaultGrams
            if let grams, !grams.isFinite || grams <= 0 || grams > 10_000 {
                throw FoodCoreError.validationFailed(["invalid_grams"])
            }
            var entry = FoodLog.entry(
                for: catalogItem,
                grams: grams,
                at: atDate,
                origin: .search,
                meal: slot,
                id: entryIdSeed,
                now: atDate
            )
            entry.day = logicalDay
            var typedOverrides: FoodNutrientValues = [:]
            if let k = spec.kcal { typedOverrides["energy_kcal"] = k }
            if let p = spec.proteinG { typedOverrides["protein_g"] = p }
            if let c = spec.carbsG { typedOverrides["carbs_g"] = c }
            if let f = spec.fatG { typedOverrides["fat_g"] = f }
            let customName: String? = (spec.name != nil && spec.name != itemId) ? spec.name : nil
            if !typedOverrides.isEmpty || (customName != nil && customName != entry.name) {
                entry = FoodLog.retyped(entry, name: customName ?? entry.name, typed: typedOverrides, now: atDate)
            }
            let resolvedKcal = NutrientAmounts(stored: entry.totals)[.energyKcal] ?? 0
            guard resolvedKcal.isFinite, resolvedKcal > 0, resolvedKcal <= 20_000 else {
                throw FoodCoreError.validationFailed(["zero_kcal_catalog_item:\(itemId)"])
            }
            return [entry]
        }

        throw FoodCoreError.mealNotFound(itemId)
    }

    guard let explicitName = spec.name, !explicitName.isEmpty,
          let explicitKcal = spec.kcal, explicitKcal > 0, explicitKcal <= 20_000 else {
        throw FoodCoreError.validationFailed(["missing_food_or_positive_kcal"])
    }
    var quick = FoodLog.quickEntry(
        name: explicitName,
        kcal: explicitKcal,
        proteinG: spec.proteinG,
        carbsG: spec.carbsG,
        fatG: spec.fatG,
        at: atDate,
        meal: slot,
        id: entryIdSeed,
        now: atDate
    )
    quick.day = logicalDay
    quick.grams = spec.grams
    if let recent = spec.recent {
        // Copy the nutrient snapshot, never the original health, photo or write identifiers.
        // Giving an unweighed portion its first measured weight does not change the portion.
        let scale = recent.grams.flatMap { old in old > 0 ? spec.grams.map { $0 / old } : nil } ?? 1
        var totals = recent.totals.mapValues { $0 * scale }
        for key in ["energy_kcal", "protein_g", "carbs_g", "fat_g"] {
            totals[key] = quick.totals[key]
        }
        quick.totals = totals
        quick.estimatedKeys = recent.estimatedKeys.filter { totals[$0] == recent.totals[$0].map { $0 * scale } }
        quick.foodId = recent.foodId
        quick.recipeId = recent.recipeId
        quick.brand = recent.brand
        if let grams = spec.grams, recent.per100g != nil {
            quick.per100g = totals.mapValues { $0 * 100 / grams }
        }
    }
    return [quick]
}

// MARK: - 10 Required Public Core Projections (`P3-W1-B` `core_offers`)

/// Food Day, Energy and Food Week use the same admitted store, body and basal formula.
private func foodEnergySettings(_ store: WhoopStore) async throws -> (settings: CoreEnergyPlan.Settings, assumptions: [String]) {
    let body = try CoreAnalysis.bodyDetailsChecked(from: store)
    let maxHR = await CoreAnalysis.passHRmax(overrideBpm: body.maxHeartRate ?? 0, age: body.ageYears ?? 0, store: store).bpm
    let energy = body.forEnergy(basalFormula: BmrFormulaLog.seeded.current, maxHR: maxHR)
    let assumptions = energy.assumed.map { detail -> String in
        switch detail {
        case .weight: return "\(Int(energy.profile.weightKg)) kg"
        case .height: return "\(Int(energy.profile.heightCm)) cm"
        case .birthDate: return "\(Int(energy.profile.age)) years"
        case .sex: return "unspecified sex"
        }
    }
    return (CoreEnergyPlan.Settings(profileSex: body.sex ?? "", energyProfile: energy.profile), assumptions)
}

private func foodWindow(_ elapsed: CoreEnergyDetail.Elapsed?, fallback: (start: Int64, end: Int64),
                        now: Int64, gaps: [Bool]) -> FoodEnergyWindow {
    FoodEnergyWindow(startSec: elapsed.map { Int64($0.dayStartSec) } ?? fallback.start,
                     endSec: elapsed.map { Int64($0.dayEndSec) } ?? fallback.end,
                     cutoffSec: min(now, elapsed.map { Int64($0.cutoffSec) } ?? fallback.end),
                     estimatedGap: gaps)
}

/// CONTRACT: foodDay(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO`, valid `zoneID`,
///             and `request.fromSec <= request.throughSec`.
///   Ensures:  returns `FoodDayProjection` with timed/untimed meal IDs, through-now eaten/burned series,
///             unified target kcal, completion state, missing reasons, and active Undo operation IDs (`DC-P3FBW-001`).
///   Invariant: separate strap and journal clocks respected; zero future burn points past `request.nowSec`.
///   On violation: throws `CancellationError` or typed `FoodCoreError` (fails closed when session is unattached).
public func foodDay(_ request: FoodDayRequest) async throws -> FoodDayProjection {
    try await foodDay(request, strap: nil)
}

public func foodDay(
    _ request: FoodDayRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodDayProjection {
    try Task.checkCancellation()
    let localDay = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    guard request.fromSec <= request.throughSec else {
        throw FoodCoreError.invalidWindow(fromSec: request.fromSec, throughSec: request.throughSec)
    }
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap
    let pkZone = PkZone.timeZone(tz)
    let window = DoseDueSlots.logicalDayWindow(localDay, zone: pkZone)
    if let jStore = binding.journal {
        _ = try? await MealDoses.settle(day: localDay, meals: store, journal: jStore, zone: pkZone)
    }
    try Task.checkCancellation()
    let rawEntries = try await store.foodLogEntries(from: request.dayISO, to: request.dayISO)
    let namedEntries = await FoodLog.named(rawEntries)
    let entries = namedEntries.map(GooseFoodEntry.init(stored:))
    let isComplete = (try await store.foodCompleteDays(from: request.dayISO, to: request.dayISO)).contains(request.dayISO)

    let reader = try await makeActiveStoreReader(
        store: store,
        explicitActiveDeviceId: binding.activeDeviceId,
        dayFrom: request.dayISO,
        dayTo: request.dayISO
    )
    let profile = try await foodEnergySettings(store)
    let cutoff = min(request.nowSec, request.throughSec)
    let history = try await ZoneHistory.read(store)
    let detail = await HostTimeZone.withSessionZone(tz, history: history) {
        await CoreEnergyDetail.read(reader: reader, settings: profile.settings, day: request.dayISO,
                                    comparison: "sevenDay", now: Date(timeIntervalSince1970: Double(request.nowSec)))
    }
    let elapsed = detail.elapsed
    try Task.checkCancellation()
    let snapshot = try FoodDaySnapshot.build(FoodDayInputs(dayIso: request.dayISO, dayStartEpochSec: window.start, entries: entries))
    let eval = snapshot.evaluateIntraday(nowEpochSec: cutoff, fromEpochSec: max(window.start, request.fromSec),
                                         throughEpochSec: min(request.throughSec, window.end), elapsed: elapsed)
    let chart = foodWindow(elapsed, fallback: window, now: cutoff, gaps: eval.estimatedGap)
    let isPast = request.nowSec >= chart.endSec
    let fullDayBurn = isPast ? (elapsed?.totalKcal ?? 0) : 0
    let resolvedTarget = resolveFoodDayTargets(
        day: request.dayISO,
        fullDayBurnKcal: fullDayBurn,
        isSampleMode: binding.isSampleMode,
        defaults: binding.defaults
    )

    let undoOps = (try? await CanBeUndone.list(
        strap: store,
        journal: binding.journal,
        zone: pkZone,
        nowMs: request.nowSec * 1_000
    )) ?? []

    var reasons: [String] = []
    if isPast { reasons.append("past_day") }
    if resolvedTarget == nil, DietPlan.decode(binding.defaults.string(forKey: DietPlan.storageKey))?.hideNumbers == true {
        reasons.append("numbers_hidden")
    }
    if eval.eatenRows.isEmpty { reasons.append("not_logged") }
    if eval.burnedThroughNowKcal == nil { reasons.append("no_burn_measured") }
    if let assumes = resolvedTarget?.assumesWeightText ?? snapshot.weightAssumed {
        reasons.append("assumed_body:\(assumes)")
    }

    var caffeineMg: Double?
    // A dose keeps its capture clock. For a full day, query all supported UTC offsets (±18 h)
    // and let foodCaffeineMg select the 04:00 day on that clock. Preserve explicit partial bounds.
    let utc = DoseDueSlots.logicalDayWindow(localDay, zone: .fixed(offsetSec: 0))
    let lower = request.fromSec <= window.start ? utc.start - 18 * 3_600 : request.fromSec
    let upper = min(request.nowSec, request.throughSec >= window.end ? utc.end + 18 * 3_600 - 1 : request.throughSec)
    if let journal = binding.journal, lower <= upper {
        let doses = try await journal.dosesForWindow(startEpochSec: lower, endEpochSec: upper)
        caffeineMg = foodCaffeineMg(doses.compactMap { try? $0.toPkDoseInput() }, dayISO: request.dayISO,
                                    zone: pkZone, reasons: &reasons)
    } else if binding.journal == nil {
        reasons.append("journal_store_unattached")
    }

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return FoodDayProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: eval.eatenRows.first?.source.rawValue ?? "store",
        missingReasons: reasons,
        mealIds: eval.eatenRows.map(\.entryId),
        energyKcal: eval.energyKcal,
        proteinG: eval.proteinG,
        carbsG: eval.carbsG,
        fatG: eval.fatG,
        fiberG: eval.fiberG,
        caffeineMg: caffeineMg,
        alcoholG: eval.alcoholG,
        goalKcal: resolvedTarget.map { Double($0.kcal) },
        mealTimesSec: eval.eatenRows.map { Optional($0.loggedAtEpochSec) },
        fedState: eval.fedState,
        traceEpochSec: eval.traceEpochSec,
        eatenKcal: eval.eatenKcal,
        burnedKcal: eval.burnedKcal,
        burnedThroughNowKcal: eval.burnedThroughNowKcal,
        window: chart,
        complete: isComplete,
        undoTokens: undoOps.map(\.id)
    )
}

/// CONTRACT: foodCapture(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`.
///   Ensures:  returns ranked food candidates, portion weights, provenance sources, consent gate status for online barcode lookup,
///             and `canSubmit` reflecting real staged/resolved items and valid timestamp (`DC-P3FBW-004`).
public func foodCapture(_ request: FoodCaptureRequest) async throws -> FoodCaptureProjection {
    try await foodCapture(request, strap: nil)
}

public func foodCapture(
    _ request: FoodCaptureRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodCaptureProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    _ = try validatedZone(request.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    let trimmedQuery = request.query?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    let isBarcodeQuery = !trimmedQuery.isEmpty && trimmedQuery.allSatisfy(\.isNumber) && (8...14).contains(trimmedQuery.count)
    let storedConsent = (binding.defaults.object(forKey: "food.online.consent") as? Bool)
        ?? (binding.defaults.object(forKey: "food.online.enabled") as? Bool)
        ?? false
    let effectiveConsent = request.consent || (storedConsent && binding.defaults.bool(forKey: "food.online.enabled"))

    var items: [FoodItem] = []
    var portions: [Double?] = []
    var itemSources: [String] = []
    var warnings: [String] = []
    var requiresConsent = false

    if isBarcodeQuery {
        if let hit = await FoodLibrary.item(store: store, barcode: trimmedQuery) {
            items = [hit]
            portions = [hit.servingG]
            itemSources = [hit.source.rawValue]
        } else if !effectiveConsent {
            requiresConsent = true
            warnings.append("online_barcode_requires_consent")
        }
    } else if !trimmedQuery.isEmpty {
        let found = await FoodLibrary.search(store: store, query: trimmedQuery, limit: 25)
        items = found
        portions = found.map(\.servingG)
        itemSources = found.map(\.source.rawValue)
    } else {
        let recents = await FoodLibrary.recents(store: store, limit: 12)
        items = recents.map(\.item)
        portions = recents.map { $0.lastGrams ?? $0.item.servingG }
        itemSources = recents.map { _ in "recent" }
    }

    if items.isEmpty && trimmedQuery.isEmpty {
        for preset in FoodCaptureDraft.presets {
            items.append(FoodItem(
                id: "preset:\(preset.name.lowercased().replacingOccurrences(of: " ", with: "-"))",
                source: .own,
                name: preset.name,
                per100g: NutrientAmounts([
                    .energyKcal: preset.kcal,
                    .proteinG: preset.protein,
                    .carbsG: preset.carbs,
                    .fatG: preset.fat,
                ])
            ))
            portions.append(nil)
            itemSources.append("preset")
        }
    }

    if let selectedSec = request.selectedEpochSec, selectedSec > request.nowSec + 60 {
        warnings.append("future_time_refused")
    }

    let resolvedDraftId = request.entryId ?? "draft-\(request.sessionId)-\(request.dayISO)"
    let hasStagedDraft: Bool
    if let staged = FoodSessionRegistry.shared.mealDraft(sessionId: request.sessionId, draftId: resolvedDraftId) {
        hasStagedDraft = !staged.entries.isEmpty && staged.entries.allSatisfy { ($0.totals["energy_kcal"] ?? 0) > 0 }
    } else if let spec = FoodSessionRegistry.shared.captureSpec(sessionId: request.sessionId, draftId: resolvedDraftId) {
        if let id = spec.selectedItemId, resolvePreset(matching: id) == nil {
            let food = await FoodLibrary.item(store: store, id: id)
            hasStagedDraft = (food?.captureKcal ?? 0) > 0
            if !hasStagedDraft { warnings.append("unresolved_line:\(id)") }
        } else {
            hasStagedDraft = true
        }
        if spec.caffeineMg != nil && binding.journal == nil { warnings.append("journal_store_unattached") }
    } else {
        hasStagedDraft = false
    }
    let canSubmit = hasStagedDraft && !warnings.contains("journal_store_unattached")
        && !warnings.contains("future_time_refused")
        && !requiresConsent

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return FoodCaptureProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: "store",
        missingReasons: items.isEmpty ? ["no_matching_foods"] : [],
        draftId: resolvedDraftId,
        barcode: isBarcodeQuery ? trimmedQuery : nil,
        requiresConsent: requiresConsent,
        canSubmit: canSubmit,
        rankedIds: items.map(\.id),
        portionsG: portions,
        sources: itemSources,
        warnings: warnings
    )
}

/// CONTRACT: quickNote(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO`, `zoneID`, and non-negative `captureEpochSec`.
///   Ensures:  parses free-text input into validated meal/dose preview items with resolved positive nutrition,
///             withholds `canSubmit` when doses lack an attached journal or meals fail catalogue resolution (`DC-P3FBW-007`).
public func quickNote(_ request: QuickNoteRequest) async throws -> QuickNoteProjection {
    try await quickNote(request, strap: nil)
}

public func quickNote(
    _ request: QuickNoteRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> QuickNoteProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let offsetMinutes = tz.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(request.captureEpochSec))) / 60
    guard let captureInstant = CaptureInstant(utcSeconds: Int(request.captureEpochSec), tzOffsetMinutes: offsetMinutes) else {
        throw FoodCoreError.invalidZoneID(request.zoneID)
    }

    let noteText = request.text ?? ""
    let resolvedDraftId = request.draftId ?? "note-\(request.sessionId)-\(request.dayISO)"
    let rawPreview = SmartCaptureParser.previewQuickNote(noteText, now: captureInstant)
    var reasons = rawPreview.missingReasons
    if binding.journal == nil { reasons.append("journal_store_unattached") }
    var resolvedItems: [SmartCaptureParser.QuickNoteItem] = []

    if let attachment = request.attachmentId, !attachment.isEmpty, noteText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        reasons = ["attachment_pending_ocr:\(attachment)"]
    } else {
        for item in rawPreview.items {
            switch item.kind {
            case .dose:
                if binding.journal != nil { resolvedItems.append(item) }
            case .meal:
                guard let meal = item.meal else { continue }
                if let existingKcal = meal.totals?["energy_kcal"], existingKcal.isFinite, existingKcal > 0 {
                    resolvedItems.append(item)
                } else if let preset = resolvePreset(matching: meal.name) {
                    let scale = meal.grams.map { $0 / 100.0 } ?? (meal.count ?? 1.0)
                    let kcal = preset.kcal * scale
                    let hydratedMeal = CaptureMealItem(
                        name: preset.name,
                        foodId: "preset:\(preset.name.lowercased().replacingOccurrences(of: " ", with: "-"))",
                        grams: meal.grams,
                        count: meal.count,
                        per100g: nil,
                        totals: [
                            "energy_kcal": kcal,
                            "protein_g": preset.protein * scale,
                            "carbs_g": preset.carbs * scale,
                            "fat_g": preset.fat * scale,
                        ],
                        portionLabel: meal.portionLabel
                    )
                    resolvedItems.append(SmartCaptureParser.QuickNoteItem(
                        id: item.id,
                        kind: .meal,
                        label: "\(Int(kcal.rounded())) kcal \(preset.name)",
                        dose: nil,
                        meal: hydratedMeal,
                        at: item.at
                    ))
                } else if let found = await FoodLibrary.search(store: binding.strap, query: meal.name, limit: 1).first,
                          (found.captureKcal ?? 0) > 0 {
                    let count = meal.count ?? 1
                    let grams = meal.grams ?? found.defaultGrams.map { count * $0 }
                    let selection = FoodLog.entry(for: found, grams: grams, at: Date(timeIntervalSince1970: TimeInterval(item.at.utcSeconds)),
                                                  origin: .search, portions: count, portionLabel: meal.portionLabel)
                    let kcal = selection.totals["energy_kcal"] ?? 0
                    if kcal > 0 {
                        let amount = grams.map { "\(Int($0.rounded())) g" } ?? selection.portionLabel ?? "\(count) portions, weight not recorded"
                        let hydratedMeal = CaptureMealItem(
                            name: found.name,
                            foodId: found.id,
                            grams: grams,
                            count: meal.count,
                            per100g: selection.per100g,
                            totals: selection.totals,
                            portionLabel: selection.portionLabel
                        )
                        resolvedItems.append(SmartCaptureParser.QuickNoteItem(
                            id: item.id,
                            kind: .meal,
                            label: "\(Int(kcal.rounded())) kcal \(found.name) (\(amount))",
                            dose: nil,
                            meal: hydratedMeal,
                            at: item.at
                        ))
                    } else {
                        reasons.append("unresolved_food:\(meal.name)")
                    }
                } else {
                    reasons.append("unresolved_food:\(meal.name)")
                }
            }
        }
    }

    let finalPreview = SmartCaptureParser.QuickNotePreview(
        items: resolvedItems,
        unusedPhrases: rawPreview.unusedPhrases,
        missingReasons: reasons
    )
    for unused in rawPreview.unusedPhrases {
        reasons.append("unused:\(unused)")
    }
    FoodSessionRegistry.shared.stageNotePreview(sessionId: request.sessionId, draftId: resolvedDraftId, preview: finalPreview)

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return QuickNoteProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: request.attachmentId != nil ? "attachment" : "text",
        missingReasons: reasons,
        draftId: resolvedDraftId,
        note: noteText,
        canSubmit: finalPreview.canSubmit,
        itemIds: finalPreview.items.map(\.id),
        itemKinds: finalPreview.items.map { $0.kind.rawValue },
        evidenceLabels: finalPreview.items.map(\.label)
    )
}

/// CONTRACT: mealEdit(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO`, `zoneID`, and non-empty `mealId`.
///   Ensures:  validates versioned edits against the stored entry without mutating the store (`DC-P3FBW-010`).
public func mealEdit(_ request: MealEditRequest) async throws -> MealEditProjection {
    try await mealEdit(request, strap: nil)
}

public func mealEdit(
    _ request: MealEditRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> MealEditProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    let cal = calendarForZone(tz)
    let trimmedId = request.mealId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmedId.isEmpty else {
        throw FoodCoreError.mealNotFound(request.mealId)
    }
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    var found = try await store.foodLogEntries(ids: [trimmedId]).first
    if found == nil {
        let dayEntries = try await store.foodLogEntries(from: request.dayISO, to: request.dayISO)
        found = FoodLog.resolveMeal(dayEntries, mealId: trimmedId, calendar: cal)?.entries.first
    }
    guard let entry = found else {
        throw FoodCoreError.mealNotFound(trimmedId)
    }

    let validation = FoodLog.validateEdit(
        entry: entry,
        expectedRevision: request.expectedRevision,
        grams: request.grams,
        kcal: request.kcal,
        proteinG: request.proteinG,
        fatG: request.fatG,
        carbsG: request.carbsG,
        instantSec: request.instantSec,
        slotId: request.slotId,
        zone: tz,
        now: Date(timeIntervalSince1970: TimeInterval(request.nowSec))
    )
    let candidate = validation.updated ?? entry
    var reasons: [String] = []
    if entry.per100g != nil || entry.foodId?.hasPrefix("recipe:") == true {
        reasons.append("portion_basis:grams")
    }
    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return MealEditProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: candidate.day,
        zoneID: request.zoneID,
        source: candidate.origin.rawValue,
        missingReasons: reasons,
        mealId: entry.id,
        revision: Int64(entry.updatedAt),
        title: candidate.name,
        kcal: NutrientAmounts(stored: candidate.totals)[.energyKcal],
        fieldErrors: validation.fieldErrors
    )
}

/// CONTRACT: mealDetail(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO`, `zoneID`, and non-empty `mealId`.
///   Ensures:  groups entries into a stable `FoodLog.Meal`, computes item history, totals, derived channels,
///             and truthful action capabilities including whether Undo is available (`DC-P3FBW-013`).
public func mealDetail(_ request: MealDetailRequest) async throws -> MealDetailProjection {
    try await mealDetail(request, strap: nil)
}

public func mealDetail(
    _ request: MealDetailRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> MealDetailProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    let cal = calendarForZone(tz)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    let dayEntries = await FoodLog.named(try await store.foodLogEntries(from: request.dayISO, to: request.dayISO))
    var resolvedMeal = FoodLog.resolveMeal(dayEntries, mealId: request.mealId, itemId: request.itemId, calendar: cal)
    if resolvedMeal == nil {
        let direct = await FoodLog.named(try await store.foodLogEntries(ids: [request.mealId]))
        resolvedMeal = FoodLog.meals(direct, calendar: cal).first
    }
    guard let meal = resolvedMeal else {
        throw FoodCoreError.mealNotFound(request.mealId)
    }

    let foodIds = Set(meal.entries.compactMap(\.foodId))
    let history = await FoodLog.recentEntries(
        store: store,
        foodIds: foodIds,
        days: 30,
        now: Date(timeIntervalSince1970: TimeInterval(request.nowSec))
    )

    let carbs = meal.totals[.carbsG]
    let fat = meal.totals[.fatG]
    let fiber = meal.totals[.fiberG]
    let alcohol = meal.totals[.alcoholG]

    var caps = ["edit", "add", "repeat", "repeatMeal", "copy", "delete"]
    if !binding.isSampleMode {
        caps.append("recipe")
    }
    if binding.journal != nil && !binding.isSampleMode {
        caps.append("undoAvailable")
    } else {
        caps.append("confirmDeleteWithoutUndo")
    }

    let title = meal.entries.count == 1
        ? meal.entries[0].name
        : "\(meal.kind.rawValue.capitalized) (\(meal.entries.count) items)"

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return MealDetailProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: meal.entries.first?.origin.rawValue,
        missingReasons: [],
        mealId: meal.id,
        title: title,
        kcal: meal.totals[.energyKcal],
        proteinG: meal.totals[.proteinG],
        entryIds: meal.entries.map(\.id),
        historyIds: history.map(\.id),
        channels: [carbs, fat, fiber, alcohol],
        capabilities: caps
    )
}

/// CONTRACT: foodWeek(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`.
///   Ensures:  returns seven dated intake and burn pairs (Monday-first calendar week or 7-day rolling window),
///             keeping unlogged days as `nil` (distinct from `0 kcal`), and excluding unfinished today burn from finished averages (`DC-P3FBW-111`).
public func foodWeek(_ request: FoodWeekRequest) async throws -> FoodWeekProjection {
    try await foodWeek(request, strap: nil)
}

public func foodWeek(
    _ request: FoodWeekRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodWeekProjection {
    try await foodSeries(request, month: false, strap: strap, journal: journal, defaults: defaults)
}

/// Energy uses the same dated intake and elapsed burn as the Food week. The
/// longer window is one summary read, not thirty independent day rebuilds.
public func foodEnergyHistory(
    _ request: FoodEnergyRequest, days: Int,
    strap: WhoopStore? = nil, journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodWeekProjection {
    guard days == 7 || days == 30 else { throw FoodCoreError.validationFailed(["invalid_energy_range"]) }
    let range = FoodWeekRequest(generation: request.generation, sessionId: request.sessionId,
                                sourceRevision: request.sourceRevision, nowSec: request.nowSec,
                                dayISO: request.dayISO, zoneID: request.zoneID, calendarWeek: false)
    return try await foodSeries(range, month: days == 30, strap: strap, journal: journal, defaults: defaults)
}

private func foodSeries(
    _ request: FoodWeekRequest, month: Bool, strap: WhoopStore?,
    journal: SqliteBiohackStore?, defaults: (any GoalPreferenceStorage)?
) async throws -> FoodWeekProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    let cal = calendarForZone(tz)
    let pkZone = PkZone.timeZone(tz)
    let todayIso = DoseDueSlots.logicalDay(nowSec: request.nowSec, zone: pkZone).description
    let anchor = min(request.dayISO, todayIso)
    let days: [String]
    if month {
        let last = try validatedDay(anchor)
        guard PkLocalDate.validEpochDayRange.contains(last.epochDay - 29) else {
            throw FoodCoreError.invalidDayISO(anchor)
        }
        days = (0..<30).reversed().map { last.plusDays(-Int64($0)).description }
    } else {
        days = FoodLog.weekWindow(shown: anchor, today: todayIso, calendarWeek: request.calendarWeek, calendar: cal)
    }
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    var intakeByDay: [String: Double] = [:]
    var burnByDay: [String: Double] = [:]
    var targetByDay: [String: Double] = [:]
    var completeSet: Set<String> = []
    var reasons: [String] = []

    // The calendar grid includes future dates. Only read observations up to the session day.
    if let firstDay = days.first, let lastDay = days.last(where: { $0 <= todayIso }) {
        let nutrition = await NutritionReads.nutritionByDay(store: store, from: firstDay, to: lastDay)
        for (d, summary) in nutrition where d <= todayIso {
            if d == todayIso, summary.caloriesSource == .foodLog {
                let entries = try await store.foodLogEntries(from: d, to: d)
                let throughNow = entries.filter { Int64($0.loggedAt) <= request.nowSec }
                intakeByDay[d] = NutrientAmounts.sum(throughNow.map { NutrientAmounts(stored: $0.totals) })[.energyKcal]
            } else {
                intakeByDay[d] = summary.calories
            }
        }
        completeSet = try await store.foodCompleteDays(from: firstDay, to: lastDay)

        let reader = try await makeActiveStoreReader(
            store: store,
            explicitActiveDeviceId: binding.activeDeviceId,
            dayFrom: firstDay,
            dayTo: lastDay
        )
        if let profile = try? await foodEnergySettings(store) {
            let history = try await ZoneHistory.read(store)
            let burns = await HostTimeZone.withSessionZone(tz, history: history) {
                await CoreEnergyDetail.burns(reader: reader, settings: profile.settings,
                                             from: firstDay, to: lastDay,
                                             now: Date(timeIntervalSince1970: TimeInterval(request.nowSec)))
            }
            try Task.checkCancellation()
            for b in burns {
                if let total = b.total, total > 0 {
                    burnByDay[b.day] = total
                }
            }
        } else {
            reasons.append("no_burn_profile")
        }

        for d in days {
            let isPast = d < todayIso
            let dayBurn = isPast ? (burnByDay[d] ?? 0) : 0
            targetByDay[d] = resolveFoodDayTargets(
                day: d,
                fullDayBurnKcal: dayBurn,
                isSampleMode: binding.isSampleMode,
                defaults: binding.defaults
            ).map { Double($0.kcal) }
        }
    }

    let evaluated = FoodLog.evaluateWeekSeries(
        days: days,
        intakeByDay: intakeByDay,
        burnByDay: burnByDay,
        targetsByDay: targetByDay,
        completeDays: completeSet
    )
    if evaluated.measuredDays == 0 {
        reasons.append("not_logged")
    }

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return FoodWeekProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: anchor,
        zoneID: request.zoneID,
        source: request.calendarWeek ? "calendar" : "rolling",
        missingReasons: reasons,
        days: evaluated.days,
        kcal: evaluated.kcal,
        measuredDays: evaluated.measuredDays,
        meanKcal: evaluated.meanKcal,
        openDayISO: days.contains(todayIso) ? todayIso : nil,
        cutoffSec: days.contains(todayIso) ? request.nowSec : nil,
        burnKcal: evaluated.burnKcal,
        targetsKcal: evaluated.targetsKcal,
        complete: evaluated.complete
    )
}

/// CONTRACT: foodEnergy(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`.
///   Ensures:  returns `FoodEnergyProjection` backed by `CoreEnergyDetail.read` and `CoreEnergyPlan.resolveBurnBasis`,
///             with measured burn clamped to `<= nowSec`, distinct measured vs predicted burn, signed net balance, and explicit body assumptions (`DC-P3FBW-114`, `DC-P3FBW-167`, `DC-P3FBW-168`).
public func foodEnergy(_ request: FoodEnergyRequest) async throws -> FoodEnergyProjection {
    try await foodEnergy(request, strap: nil)
}

public func foodEnergy(
    _ request: FoodEnergyRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodEnergyProjection {
    try Task.checkCancellation()
    let day = try validatedDay(request.dayISO)
    let zone = try validatedZone(request.zoneID)
    if let cmp = request.comparisonDayISO, !cmp.isEmpty {
        _ = try validatedDay(cmp)
    }
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    let reader = try await makeActiveStoreReader(
        store: store,
        explicitActiveDeviceId: binding.activeDeviceId,
        dayFrom: request.comparisonDayISO ?? request.dayISO,
        dayTo: request.dayISO
    )
    let profile = try await foodEnergySettings(store)
    let history = try await ZoneHistory.read(store)
    let output = await HostTimeZone.withSessionZone(zone, history: history) {
        await CoreEnergyDetail.read(reader: reader, settings: profile.settings, day: request.dayISO,
                                    comparison: request.comparisonDayISO != nil ? "previousDay" : "sevenDay",
                                    now: Date(timeIntervalSince1970: Double(request.nowSec)))
    }
    let elapsed = output.elapsed
    let fallback = DoseDueSlots.logicalDayWindow(day, zone: .timeZone(zone))
    let start = elapsed.map { Int64($0.dayStartSec) } ?? fallback.start
    let end = elapsed.map { Int64($0.dayEndSec) } ?? fallback.end
    let rows = try await store.foodLogEntries(from: request.dayISO, to: request.dayISO)
    let nutrition = await NutritionReads.nutritionByDay(store: store, from: request.dayISO, to: request.dayISO)[request.dayISO]
    // A manual or imported daily aggregate carries no meal times. Keep its number off the step curve.
    let timed = nutrition?.caloriesSource == .foodLog || nutrition?.caloriesSource == nil
    let meals = timed ? rows.map(GooseFoodEntry.init(stored:)) : []
    let snapshot = try FoodDaySnapshot.build(FoodDayInputs(dayIso: request.dayISO, dayStartEpochSec: start, entries: meals))
    let eval = snapshot.evaluateIntraday(nowEpochSec: request.nowSec, throughEpochSec: end, elapsed: elapsed)
    let chart = foodWindow(elapsed, fallback: fallback, now: request.nowSec, gaps: eval.estimatedGap)
    let consumed = timed ? eval.energyKcal : nutrition?.calories
    let expended = elapsed?.totalKcal
    let net = consumed.flatMap { eaten in expended.map { eaten - $0 } }
    var missing: [String] = []
    if consumed == nil { missing.append("not_logged") }
    if expended == nil { missing.append("no_burn_measured") }
    if request.nowSec >= end { missing.append("past_day") }
    if let unavail = output.comparisonUnavailable { missing.append(unavail) }

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return FoodEnergyProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: output.selected?.source,
        missingReasons: missing,
        consumedKcal: consumed,
        expendedKcal: expended,
        balanceKcal: net,
        rate: elapsed?.rateKcalPerHour,
        measuredKcal: elapsed?.coveredKcal,
        predictedKcal: output.selected?.projected,
        coverage: elapsed?.coverage,
        uncoveredBasalKcal: elapsed?.uncoveredBasalKcal,
        formulaTdeeKcal: output.burnBasis?.formulaTdeeKcal,
        sourceLabel: output.selected?.sourceLabel,
        confidenceLabel: output.selected?.confidenceLabel,
        window: chart,
        traceEpochSec: eval.traceEpochSec,
        eatenKcal: eval.eatenKcal,
        burnedKcal: eval.burnedKcal,
        assumptions: profile.assumptions,
        bands: output.bands.map { "\($0.sport):\(Int($0.start.rounded()))-\(Int($0.end.rounded()))" },
        hasPlan: DietPlan.decode(binding.defaults.string(forKey: DietPlan.storageKey)) != nil
    )
}

/// CONTRACT: dietPlan(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`.
///   Ensures:  resolves the single `DietPlan` and `CoreDietPlan` target owner from the session's scoped preferences,
///             excluding unfinished today from 7-day protein advice (`OPEN-1`), hiding numbers when `plan.hideNumbers` is active, and surfacing body assumptions (`DC-P3FBW-117`).
public func dietPlan(_ request: DietPlanRequest) async throws -> DietPlanProjection {
    try await dietPlan(request, strap: nil)
}

public func dietPlan(
    _ request: DietPlanRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> DietPlanProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    _ = try validatedZone(request.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    let effectiveNoPlanRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: max(request.sourceRevision, request.planRevision)
    )
    let savedRaw = binding.defaults.object(forKey: DietPlan.storageKey) as? String
    guard let plan = DietPlan.decode(savedRaw) else {
        var noPlanReasons = ["no_plan"]
        if binding.isSampleMode { noPlanReasons.append("sample_mode_isolated") }
        return DietPlanProjection(
            generation: request.generation,
            sourceRevision: effectiveNoPlanRev,
            dayISO: request.dayISO,
            zoneID: request.zoneID,
            source: binding.isSampleMode ? "demo" : nil,
            missingReasons: noPlanReasons,
            revision: effectiveNoPlanRev,
            targetKcal: nil,
            changePending: false,
            advice: [],
            trainingGoals: [],
            weighInsKg: [],
            weeklyChangeKg: nil
        )
    }

    let nowDate = Date(timeIntervalSince1970: TimeInterval(request.nowSec))
    let fromDay = HostTimeZone.calendar(at: nowDate).date(byAdding: .day, value: -30, to: nowDate).map(StoreReader.localDayKey) ?? request.dayISO
    let reader = try await makeActiveStoreReader(
        store: store,
        explicitActiveDeviceId: binding.activeDeviceId,
        dayFrom: fromDay,
        dayTo: request.dayISO
    )

    var weightKg: Double?
    var heightCm: Double?
    var ageYears: Int?
    var male: Bool?
    var computedBurn: Double?

    if let body = try? CoreAnalysis.bodyDetailsChecked(from: store) {
        weightKg = body.weightKg
        heightCm = body.heightCm
        ageYears = body.ageYears
        let sexLower = (body.sex ?? "").lowercased()
        male = sexLower == "male" ? true : (sexLower == "female" ? false : nil)
        let maxHR = await CoreAnalysis.passHRmax(overrideBpm: body.maxHeartRate ?? 0, age: body.ageYears ?? 0, store: store).bpm
        let energyBody = body.forEnergy(basalFormula: .mifflinStJeor, maxHR: maxHR)
        let settings = CoreEnergyPlan.Settings(profileSex: body.sex ?? "", energyProfile: energyBody.profile)
        let energyPlan = await CoreEnergyPlan.plan(reader: reader, settings: settings, activity: .light, targetKgPerWeek: 0, now: nowDate)
        computedBurn = energyPlan.burnBasis?.resolvedDailyBurnKcal
    }

    let weightRows = await WeightSeries.series(reader: reader, from: fromDay, to: request.dayISO)
    let weighIns = weightRows.map(\.value)
    if weightKg == nil { weightKg = weighIns.last }

    let resolvedBurn = computedBurn ?? CoreDietPlan.exportPortablePlanBurnKcal(from: binding.defaults) ?? FoodTargets.minimumKcal
    let person = DietPerson(
        weightKg: weightKg ?? CoreDietPlan.assumedWeightKg,
        heightCm: heightCm,
        age: ageYears,
        male: male
    )
    let ctx = await CoreDietPlan.dayContext(
        plan: plan,
        person: person,
        burn: resolvedBurn,
        kcalPerKg: nil,
        args: [:],
        store: store,
        reader: reader,
        day: request.dayISO,
        now: nowDate,
        assumedBodyFields: weightKg == nil ? ["weight_assumed_70kg"] : []
    )
    let dismissedRaw = binding.defaults.stringArray(forKey: "food.plan.dismissedAdvice") ?? []
    let adv = await CoreDietPlan.advice(plan: plan, context: ctx, kcalPerKg: nil, dismissedRaw: dismissedRaw, store: store, now: nowDate)
    let pendingProposal = DietPlanChange.decode(binding.defaults.string(forKey: DietPlanChange.storageKey))
    var adviceStrings = adv.suggestions.map { "\($0.kind.rawValue):\($0.action.rawValue)" }
    if let proposal = pendingProposal, !proposal.rationale.isEmpty {
        adviceStrings.insert(proposal.rationale, at: 0)
    }
    let midDay = HostTimeZone.calendar(at: nowDate).date(byAdding: .day, value: -10, to: nowDate).map(StoreReader.localDayKey) ?? request.dayISO
    let weeklyRate = DietAdjust.slopePerWeek(weightRows.map { (day: $0.day, kg: $0.value) }, halves: midDay)

    let resolvedTargets = CoreDietPlan.resolveTargets(
        day: request.dayISO,
        fullDayBurnKcal: computedBurn ?? 0,
        male: male,
        weightKg: weightKg,
        heightCm: heightCm,
        age: ageYears,
        isSampleMode: binding.isSampleMode,
        defaults: binding.defaults
    )

    var reasons: [String] = []
    if binding.isSampleMode {
        reasons.append("sample_mode_isolated")
    }
    if let assumes = resolvedTargets?.assumesWeightText {
        reasons.append("assumed_body:\(assumes)")
    }
    if resolvedTargets == nil {
        reasons.append("missing_plan_burn")
    }
    if plan.hideNumbers {
        reasons.append("numbers_hidden")
    }

    let shownTarget: Double? = plan.hideNumbers ? nil : resolvedTargets.map { Double($0.kcal) }
    let shownGoals: [Double?] = plan.hideNumbers
        ? []
        : (resolvedTargets.map { [$0.proteinG, $0.carbsG, $0.fatG, $0.fiberG] } ?? [])
    let currentRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: max(request.sourceRevision, request.planRevision)
    )

    return DietPlanProjection(
        generation: request.generation,
        sourceRevision: currentRev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: binding.isSampleMode ? "demo" : (request.burnBasis.isEmpty ? (plan.burnSource?.rawValue ?? "strap") : request.burnBasis),
        missingReasons: reasons,
        revision: max(1, max(request.planRevision, currentRev)),
        targetKcal: shownTarget,
        changePending: pendingProposal != nil || !adv.suggestions.isEmpty,
        advice: adviceStrings,
        trainingGoals: shownGoals,
        weighInsKg: plan.hideNumbers ? [] : weighIns,
        weeklyChangeKg: plan.hideNumbers ? nil : weeklyRate,
        goal: plan.goal.rawValue,
        style: plan.form == .highProtein ? "high_protein" : plan.form == .lowCarb ? "low_carb" : plan.form.rawValue
    )
}

/// CONTRACT: dietQuality(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`; `nutrientDays` >= 1.
///   Ensures:  evaluates 7-day AHEI-2010 independently of plan enrolment, returning `ahei == nil` (never `0`)
///             when fewer than 5 distinct days in `[dayISO - 6 ... dayISO]` carry logs or no component can be judged,
///             plus NOVA-4 share and EFSA references (`DC-P3FBW-120`, `DC-P3FBW-544`).
public func dietQuality(_ request: DietQualityRequest) async throws -> DietQualityProjection {
    try await dietQuality(request, strap: nil)
}

public func dietQuality(
    _ request: DietQualityRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> DietQualityProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    let tz = try validatedZone(request.zoneID)
    let cal = calendarForZone(tz)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    let body = try CoreAnalysis.bodyDetailsChecked(from: store)
    let sexLower: String = switch (body.sex ?? request.sexCode ?? "").lowercased() {
    case "m", "male": "male"
    case "f", "female": "female"
    default: ""
    }
    let male: Bool? = sexLower == "male" ? true : (sexLower == "female" ? false : nil)
    let spanDays = max(1, min(30, Int(request.nutrientDays)))

    let today = DoseDueSlots.logicalDay(nowSec: request.nowSec, zone: .timeZone(tz)).description
    let anchor = try validatedDay(min(request.dayISO, today))
    let scoreStart = anchor.plusDays(1 - Int64(FoodScore.window)).description
    let reportStart = anchor.plusDays(1 - Int64(spanDays)).description
    let raw = try await store.foodLogEntries(from: min(scoreStart, reportStart), to: anchor.description)
    let entries = await FoodLog.named(raw.filter { Int64($0.loggedAt) <= request.nowSec })
    let week = entries.filter { $0.day >= scoreStart }
    var facts: [String: FoodScore.FoodFacts] = [:]
    for id in Set(week.compactMap(\.foodId)) where !id.hasPrefix("bls:") {
        try Task.checkCancellation()
        if let food = await FoodLibrary.item(store: store, id: id) {
            facts[id] = FoodScore.FoodFacts(group: food.group, nova: food.nova)
        }
    }

    let evaluation = FoodScore.qualityWeek(
        entries: week,
        lastDay: anchor.description,
        facts: facts,
        male: male,
        calendar: cal
    )

    let reportEntries = entries.filter { $0.day >= reportStart }
    let goal = resolveFoodDayTargets(day: anchor.description, male: male, weightKg: body.weightKg,
                                    heightCm: body.heightCm, age: body.ageYears,
                                    isSampleMode: binding.isSampleMode, defaults: binding.defaults)
    let refValues = FoodReference.values(
        profileSex: sexLower,
        age: body.ageYears ?? CoreDietPlan.assumedAgeYears,
        weightKg: body.weightKg,
        heightCm: body.heightCm,
        energyKcal: goal.map { Double($0.kcal) }
    )
    let report = FoodNutrientReport.report(entries: reportEntries, from: reportStart, to: anchor.description, references: refValues)
    let needed = spanDays == 1 ? 1 : MeanStretch.week.daysNeeded
    let nutrients = report.rows.map { row -> DietQualityProjection.Nutrient in
        let available = row.known && report.loggedDays >= needed
        return .init(id: row.nutrient.rawValue, amount: available ? (spanDays == 1 ? row.today : row.average) : nil,
                     reference: row.reference?.amount, referenceSource: row.reference?.source,
                     coverage: row.coverage, known: row.known, partial: row.partial,
                     estimated: row.estimatedShare > 0, modelled: row.modelShare > 0,
                     comparable: spanDays > 1 && (row.status == .fine || row.status == .attention))
    }

    let parts = evaluation.parts.map {
        DietQualityProjection.Part(component: $0.component, amount: $0.amountPerDay, points: $0.points,
                                   partial: $0.evidence == .partial)
    }
    try Task.checkCancellation()

    let effectiveRev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )
    return DietQualityProjection(
        generation: request.generation,
        sourceRevision: effectiveRev,
        dayISO: anchor.description,
        zoneID: request.zoneID,
        source: "ahei2010",
        missingReasons: evaluation.missingReasons,
        daysMeasured: Int32(evaluation.loggedDays),
        ahei: evaluation.figure,
        components: parts.map(\.points),
        processedShare: evaluation.processedShare,
        nutrientIds: nutrients.map(\.id),
        averages: nutrients.map(\.amount),
        references: nutrients.map(\.reference),
        detail: .init(start: scoreStart, cutoff: today == anchor.description ? request.nowSec : nil,
                      parts: parts, usesDefaults: evaluation.usesDefaults, nutrientDays: spanDays, loggedDays: report.loggedDays,
                      neededDays: needed, nutrients: nutrients)
    )
}

/// CONTRACT: foodSettings(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), valid `dayISO` and `zoneID`.
///   Ensures:  returns truthful bundled + installed pack counts, country order, pinned nutrients, online barcode setting,
///             estimate policy, and Health write-back state from the session's scoped preferences (`DC-P3FBW-123`).
public func foodSettings(_ request: FoodSettingsRequest) async throws -> FoodSettingsProjection {
    try await foodSettings(request, strap: nil)
}

public func foodSettings(
    _ request: FoodSettingsRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> FoodSettingsProjection {
    try Task.checkCancellation()
    _ = try validatedDay(request.dayISO)
    _ = try validatedZone(request.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: request.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )

    let catalogInfo = await FoodCatalog.shared.catalogSummary()
    let pinnedRaw = binding.defaults.object(forKey: FoodTargets.Keys.pinned) as? String
    let pinned = FoodTargets.pinned(from: pinnedRaw).map(\.rawValue)

    let onlineEnabled = (binding.defaults.object(forKey: "food.online.enabled") as? Bool) ?? false
    let onlineConsent = (binding.defaults.object(forKey: "food.online.consent") as? Bool) ?? onlineEnabled
    let estimatesEnabled = (binding.defaults.object(forKey: "food.estimates.enabled") as? Bool) ?? true
    let writeBackPref = (binding.defaults.object(forKey: "health.writeBack.meals") as? Bool) ?? false
    let storedMetric = binding.defaults.object(forKey: "food.units.metric") as? Bool
    let usesMetric = storedMetric ?? !request.localeId.uppercased().contains("US")

    let decodedPlan = DietPlan.decode(binding.defaults.object(forKey: DietPlan.storageKey) as? String)
    let activeDaysOn = (binding.defaults.object(forKey: "food.plan.activeDays") as? Bool)
        ?? decodedPlan?.activeDays
        ?? false

    var healthGranted = true
    for (idx, cap) in request.capabilities.enumerated() where idx < request.granted.count {
        if cap.lowercased().contains("health") {
            healthGranted = request.granted[idx]
        }
    }

    var reasons: [String] = [activeDaysOn ? "active_days_on" : "active_days_off"]
    if decodedPlan != nil {
        reasons.append("has_plan")
    }
    if binding.isSampleMode {
        reasons.append("sample_mode_isolated")
    }
    let rev = FoodSessionRegistry.shared.observeReadRevision(
        for: request.sessionId,
        sourceRevision: request.sourceRevision
    )

    return FoodSettingsProjection(
        generation: request.generation,
        sourceRevision: rev,
        dayISO: request.dayISO,
        zoneID: request.zoneID,
        source: binding.isSampleMode ? "demo" : "live",
        missingReasons: reasons,
        consent: onlineConsent,
        metric: usesMetric,
        revision: max(rev, request.sourceRevision),
        packCounts: catalogInfo.packCounts,
        countries: catalogInfo.countries,
        pinnedNutrients: pinned,
        online: onlineEnabled && !binding.isSampleMode,
        estimates: estimatesEnabled,
        writeBack: writeBackPref && healthGranted && !binding.isSampleMode
    )
}

// MARK: - 6 Required Public Write Operations (`P3-P4-INTERFACE-SPEC.md` lines 472-488)

/// MealDoses can settle a pending save before the explicit retry. Only the original
/// single-dose receipt can pair that row with this meal for Undo.
private func confirmsTypedDose(_ typed: TypedMealDose, receipt: StackConfirmReceipt?,
                               journal: SqliteBiohackStore) async throws -> Bool {
    let dose = typed.dose
    guard let receipt, receipt.status == "COMMITTED" || receipt.status == "REPLAYED",
          receipt.requestId == dose.id, receipt.stackCaptureId == "log:\(dose.id)",
          receipt.insertedDoseIds == [dose.id],
          let saved = try await journal.getDoseById(dose.id) else { return false }
    return saved.compoundId == dose.compoundId && saved.doseMg == dose.doseMg
        && saved.takenAtEpochSec == dose.takenAtEpochSec
}

/// CONTRACT: commitMeal(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), non-empty `operationId`, a staged draft,
///             valid `dayISO` and `zoneID`.
///   Ensures:  resolves real catalogue/preset/explicit positive-kcal entries (never 0-kcal placeholders!), commits durably via
///             `MealDoses.change`, checks store write results, and returns `pendingDoseId` on partial caffeine save (`DC-P3FBW-004`).
public func commitMeal(_ command: FoodCommitRequest) async throws -> MealReceipt {
    try await commitMeal(command, strap: nil)
}

public func commitMeal(
    _ command: FoodCommitRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> MealReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    let tz = try validatedZone(command.zoneID)
    let pkZone = PkZone.timeZone(tz)
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap
    if let prior = try FoodSessionRegistry.shared.previousMeal(command) {
        guard let pending = prior.pending else { return prior.receipt }
        // A retry owns the original dose and instant. Never overwrite the saved meal.
        guard let journal = binding.journal, try await store.foodLogEntry(id: pending.mealId) != nil else {
            throw FoodCoreError.storeUnavailable("pending_meal_or_journal_unavailable")
        }
        let result = try await journal.commitDoseWithReceipt(
            pending.dose, stackCaptureId: "log:\(pending.dose.id)", commitUtcMs: pending.tapMs, requestId: pending.dose.id
        )
        guard try await confirmsTypedDose(pending, receipt: result, journal: journal) else {
            throw FoodCoreError.writeRejected("caffeine_retry_rejected")
        }
        let receipt = MealReceipt(
            generation: command.generation, operationId: opId,
            revision: FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision),
            undoToken: prior.receipt.undoToken, mealId: pending.mealId, pendingDoseId: nil,
            savedName: prior.receipt.savedName, typedDoseId: pending.dose.id
        )
        FoodSessionRegistry.shared.recordMealReceipt(receipt, pending: nil, for: command)
        return receipt
    }

    let currentRev = FoodSessionRegistry.shared.currentRevision(for: command.sessionId)
    if command.expectedRevision > 0 && currentRev > 0 && command.expectedRevision < currentRev {
        throw FoodCoreError.staleRevision(expected: command.expectedRevision, actual: currentRev)
    }

    let defaultSec = command.selectedEpochSec ?? Int64(Date().timeIntervalSince1970)
    let entriesToSave: [FoodLogEntry]
    let caffeineMg: Double?

    if let stagedEntries = FoodSessionRegistry.shared.mealDraft(sessionId: command.sessionId, draftId: command.draftId),
       !stagedEntries.entries.isEmpty {
        for e in stagedEntries.entries {
            let k = NutrientAmounts(stored: e.totals)[.energyKcal] ?? 0
            guard k.isFinite, k > 0 else {
                throw FoodCoreError.validationFailed(["zero_kcal_staged_entry:\(e.id)"])
            }
        }
        entriesToSave = stagedEntries.entries
        caffeineMg = stagedEntries.typedCaffeineMg
    } else if let stagedSpec = FoodSessionRegistry.shared.captureSpec(sessionId: command.sessionId, draftId: command.draftId) {
        var entries = try await materializeCaptureEntries(
            spec: stagedSpec,
            store: store,
            defaultEpochSec: defaultSec,
            zone: tz,
            entryIdSeed: "meal-\(opId)"
        )
        // A missed meal belongs to the explicitly chosen civil date, including 00:00–03:59.
        // Its creation timestamp still records the save, independently of the meal time.
        if let savedAt = stagedSpec.pastDaySavedAtSec {
            guard let instant = command.selectedEpochSec, instant <= savedAt,
                  PkLocalDate(epochSec: instant, zone: pkZone).description == command.dayISO,
                  entries.allSatisfy({ Int64($0.loggedAt) == instant }) else {
                throw FoodCoreError.validationFailed(["invalid_past_meal_time"])
            }
            for index in entries.indices {
                entries[index].day = command.dayISO
                entries[index].createdAt = Int(savedAt)
                entries[index].updatedAt = Int(savedAt)
            }
        }
        entriesToSave = entries
        caffeineMg = stagedSpec.caffeineMg
    } else {
        throw FoodCoreError.draftNotFound(command.draftId)
    }

    guard !entriesToSave.isEmpty, let primaryMealId = entriesToSave.first?.id else {
        throw FoodCoreError.draftNotFound(command.draftId)
    }

    let typedDose: TypedMealDose?
    if let mg = caffeineMg, !mg.isFinite || mg < 0 || mg > 5_000 {
        throw FoodCoreError.validationFailed(["invalid_caffeine"])
    }
    if let mg = caffeineMg, mg > 0 {
        guard binding.journal != nil else {
            throw FoodCoreError.storeUnavailable("journal_store_unattached")
        }
        let atSec = Int64(entriesToSave[0].loggedAt)
        let doseId = "meal-caff-\(opId)"
        let event = try DoseEvent(
            doseId,
            "caffeine",
            "Caffeine",
            mg,
            atSec,
            5.5,
            doseAmount: mg,
            doseUnit: .mg,
            route: .oral,
            formulation: .immediateRelease
        )
        typedDose = TypedMealDose(event, mealId: primaryMealId, tapMs: Int64(Date().timeIntervalSince1970 * 1_000))
    } else {
        typedDose = nil
    }

    let outcome = try await MealDoses.change(
        Set(entriesToSave.map(\.day)),
        ids: [],
        typed: typedDose,
        meals: store,
        journal: binding.journal,
        zone: pkZone
    ) {
        try await store.saveFoodLogEntries(entriesToSave)
    }
    guard outcome.value else {
        throw FoodCoreError.writeRejected("meal_save_rejected")
    }
    let persisted = try await store.foodLogEntries(ids: entriesToSave.map(\.id))
    guard Set(persisted.map(\.id)) == Set(entriesToSave.map(\.id)), persisted.count == entriesToSave.count else {
        throw FoodCoreError.writeRejected("meal_readback_incomplete")
    }

    // MealDoses can finish settlement even when the journal refused a typed dose.
    var pendingDoseId: String?
    if let typedDose, let journal = binding.journal {
        let result = try? await journal.existingCommitReceipt(requestId: typedDose.dose.id, payloadHash: nil)
        if (try? await confirmsTypedDose(typedDose, receipt: result, journal: journal)) != true {
            pendingDoseId = typedDose.dose.id
        }
    }
    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = MealReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: nil,
        mealId: primaryMealId,
        pendingDoseId: pendingDoseId,
        savedName: persisted.count == 1 ? persisted.first?.name : nil,
        typedDoseId: pendingDoseId == nil ? typedDose?.dose.id : nil
    )
    FoodSessionRegistry.shared.recordMealReceipt(receipt, pending: pendingDoseId == nil ? nil : typedDose, for: command)
    return receipt
}

/// CONTRACT: confirmNote(_:)
///   Requires: attached session, staged `QuickNotePreview`, non-empty `operationId`, valid `dayISO` and `zoneID`,
///             and at least one confirmed item ID.
///   Ensures:  commits ONLY previewed items with admitted stores and verified write results, acknowledging solely
///             durably persisted items and throwing when zero items persist or required stores are missing (`DC-P3FBW-007`).
public func confirmNote(_ command: NoteCommitRequest) async throws -> NoteReceipt {
    try await confirmNote(command, strap: nil)
}

public func confirmNote(
    _ command: NoteCommitRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> NoteReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    let tz = try validatedZone(command.zoneID)
    let pkZone = PkZone.timeZone(tz)
    guard !command.confirmedItemIds.isEmpty else {
        throw FoodCoreError.validationFailed(["no_confirmed_items"])
    }
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    let store = binding.strap

    guard let preview = FoodSessionRegistry.shared.notePreview(sessionId: command.sessionId, draftId: command.draftId) else {
        throw FoodCoreError.draftNotFound(command.draftId)
    }

    guard let jStore = binding.journal else {
        throw FoodCoreError.storeUnavailable("journal_store_unattached")
    }
    if let cached = FoodSessionRegistry.shared.cachedNoteReceipt(command) {
        return cached
    }
    guard preview.canSubmit, Set(command.confirmedItemIds).count == command.confirmedItemIds.count else {
        throw FoodCoreError.validationFailed(["invalid_note_confirmation"])
    }
    let byId = Dictionary(uniqueKeysWithValues: preview.items.map { ($0.id, $0) })
    var selectedItems: [SmartCaptureParser.QuickNoteItem] = []
    for wantedId in command.confirmedItemIds {
        guard let item = byId[wantedId] else {
            throw FoodCoreError.validationFailed(["unknown_note_item:\(wantedId)"])
        }
        selectedItems.append(item)
    }

    for item in selectedItems where item.kind == .meal {
        let kcal = item.meal?.totals?["energy_kcal"] ?? 0
        guard kcal.isFinite, kcal > 0 else {
            throw FoodCoreError.validationFailed(["unresolved_meal_nutrition:\(item.id)"])
        }
    }

    var committedIds: [String] = []
    var firstFailure: Error?

    for item in selectedItems {
        do {
            switch item.kind {
            case .dose:
                guard let dose = item.dose, let quantity = dose.quantity else {
                    throw FoodCoreError.validationFailed(["missing_note_dose"])
                }
                let spec = PkCompoundCatalog.findByIdOrAlias(dose.compoundId)
                let doseEventId = "\(opId)-\(item.id)"
                let event = try DoseEvent(
                    doseEventId,
                    dose.compoundId,
                    spec?.name ?? dose.compoundId,
                    quantity.amount * quantity.unit.toCanonicalFactor,
                    Int64(item.at.utcSeconds),
                    spec?.halfLifeHours ?? 5.5,
                    doseAmount: quantity.amount,
                    doseUnit: quantity.unit,
                    route: spec?.defaultRoute ?? .oral,
                    formulation: spec?.defaultFormulation ?? .immediateRelease
                )
                let committed = try await jStore.commitDoseWithReceipt(
                    event,
                    stackCaptureId: "note:\(opId)",
                    commitUtcMs: Int64(item.at.utcSeconds) * 1_000,
                    requestId: doseEventId
                )
                guard committed.status == "COMMITTED", committed.insertedDoseIds.contains(doseEventId),
                      let stored = try await jStore.getDoseById(doseEventId),
                      stored.compoundId == event.compoundId, stored.doseMg == event.doseMg,
                      stored.takenAtEpochSec == event.takenAtEpochSec else {
                    throw FoodCoreError.writeRejected("dose_readback_missing:\(item.id)")
                }
                committedIds.append(item.id)

            case .meal:
                guard let meal = item.meal,
                      let kcal = meal.totals?["energy_kcal"],
                      kcal.isFinite, kcal > 0 else {
                    throw FoodCoreError.validationFailed(["unresolved_meal_nutrition:\(item.id)"])
                }
                let atDate = Date(timeIntervalSince1970: TimeInterval(item.at.utcSeconds))
                let logicalDay = DoseDueSlots.logicalDay(nowSec: Int64(item.at.utcSeconds), zone: pkZone).description
                let entryId = "\(opId)-\(item.id)"
                let entry: FoodLogEntry
                if let foodId = meal.foodId,
                   (meal.per100g != nil && (meal.grams ?? 0) > 0) || (foodId.hasPrefix("recipe:") && meal.grams == nil) {
                    let stamp = Int(atDate.timeIntervalSince1970)
                    entry = FoodLogEntry(
                        id: entryId,
                        loggedAt: stamp,
                        day: logicalDay,
                        foodId: foodId,
                        name: meal.name,
                        grams: meal.grams,
                        portionLabel: meal.portionLabel,
                        per100g: meal.per100g,
                        totals: meal.totals ?? ["energy_kcal": kcal],
                        origin: .search,
                        recipeId: foodId.hasPrefix("recipe:") ? String(foodId.dropFirst("recipe:".count)) : nil,
                        createdAt: stamp,
                        updatedAt: stamp
                    )
                } else {
                    var quick = FoodLog.quickEntry(
                        name: meal.name,
                        kcal: kcal,
                        proteinG: meal.totals?["protein_g"],
                        carbsG: meal.totals?["carbs_g"],
                        fatG: meal.totals?["fat_g"],
                        at: atDate,
                        id: entryId,
                        now: atDate
                    )
                    quick.day = logicalDay
                    quick.grams = meal.grams
                    entry = quick
                }
                let saved = try await MealDoses.change(
                    [entry.day],
                    ids: [],
                    meals: store,
                    journal: binding.journal,
                    zone: pkZone
                ) {
                    try await store.saveFoodLogEntries([entry])
                }
                guard saved.value,
                      !(try await store.foodLogEntries(ids: [entryId])).isEmpty else {
                    throw FoodCoreError.writeRejected("meal_save_rejected:\(item.id)")
                }
                committedIds.append(item.id)
            }
        } catch {
            if firstFailure == nil {
                firstFailure = error
            }
        }
    }

    if committedIds.isEmpty {
        throw firstFailure ?? FoodCoreError.writeRejected("note_commit_failed")
    }

    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = NoteReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: nil,
        actionReceiptIds: committedIds,
        failedItemIds: command.confirmedItemIds.filter { !committedIds.contains($0) }
    )
    if committedIds.count == selectedItems.count {
        FoodSessionRegistry.shared.recordNoteReceipt(receipt, for: command)
    }
    return receipt
}

/// CONTRACT: editMeal(_:)
///   Requires: attached session, staged edit draft, non-empty `operationId`, `mealId`, and `draftId`.
///   Ensures:  resolves the actual stored entry (direct or grouped meal ID), applies validated draft mutations under
///             `MealDoses.change`, checks store write results, and never silently resaves unedited rows (`DC-P3FBW-010`).
public func editMeal(_ command: VersionedMealChange) async throws -> MealEditReceipt {
    try await editMeal(command, strap: nil)
}

public func editMeal(
    _ command: VersionedMealChange,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> MealEditReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    let tz = try validatedZone(command.zoneID)
    let cal = calendarForZone(tz)
    let pkZone = PkZone.timeZone(tz)
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    if let cached = FoodSessionRegistry.shared.cachedEditReceipt(command) {
        return cached
    }
    let store = binding.strap

    var existingOpt = try await store.foodLogEntries(ids: [command.mealId]).first
    if existingOpt == nil {
        let dayEntries = try await store.foodLogEntries(from: command.dayISO, to: command.dayISO)
        existingOpt = FoodLog.resolveMeal(dayEntries, mealId: command.mealId, calendar: cal)?.entries.first
    }
    guard let existing = existingOpt else {
        throw FoodCoreError.mealNotFound(command.mealId)
    }

    guard let staged = FoodSessionRegistry.shared.mealEditDraft(sessionId: command.sessionId, draftId: command.draftId) else {
        throw FoodCoreError.draftNotFound(command.draftId)
    }
    guard staged.mealId == existing.id || staged.mealId == command.mealId else {
        throw FoodCoreError.validationFailed(["edit_meal_mismatch"])
    }

    let currentSessionRev = FoodSessionRegistry.shared.currentRevision(for: command.sessionId)
    let effectiveExpectedRev: Int64
    if let draftRev = staged.expectedRevision, draftRev > 0 {
        if command.expectedRevision > 0,
           command.expectedRevision != draftRev,
           currentSessionRev > 0,
           command.expectedRevision < currentSessionRev {
            throw FoodCoreError.staleRevision(expected: command.expectedRevision, actual: currentSessionRev)
        }
        effectiveExpectedRev = draftRev
    } else if command.expectedRevision > 0,
              currentSessionRev > 0,
              command.expectedRevision == currentSessionRev,
              Int64(existing.updatedAt) != currentSessionRev {
        effectiveExpectedRev = 0
    } else {
        effectiveExpectedRev = command.expectedRevision
    }

    let validated = FoodLog.validateEdit(
        entry: existing,
        expectedRevision: effectiveExpectedRev,
        title: staged.title,
        grams: staged.grams,
        kcal: staged.kcal,
        proteinG: staged.proteinG,
        fatG: staged.fatG,
        carbsG: staged.carbsG,
        instantSec: staged.instantSec,
        slotId: staged.slotId,
        zone: tz
    )
    if validated.isVersionConflict {
        throw FoodCoreError.staleRevision(expected: effectiveExpectedRev, actual: validated.previousVersion)
    }
    guard validated.fieldErrors.isEmpty, var updatedEntry = validated.updated else {
        throw FoodCoreError.validationFailed(validated.fieldErrors)
    }
    if staged.instantSec != nil {
        updatedEntry.day = DoseDueSlots.logicalDay(nowSec: Int64(updatedEntry.loggedAt), zone: pkZone).description
    }
    if existing.per100g == nil, let g = staged.grams {
        updatedEntry.grams = g
    }

    guard let kcal = updatedEntry.totals["energy_kcal"], kcal.isFinite, kcal > 0 else {
        throw FoodCoreError.validationFailed(["invalid_kcal"])
    }
    let replacement = updatedEntry
    let outcome = try await MealDoses.change(
        [existing.day, replacement.day],
        ids: [existing.id],
        meals: store,
        journal: binding.journal,
        zone: pkZone
    ) {
        try await store.editFoodVersion(existing, with: replacement) != nil
    }
    guard outcome.value else {
        throw FoodCoreError.writeRejected("meal_edit_rejected")
    }
    guard let readBack = try await store.foodLogEntries(ids: [updatedEntry.id]).first,
          readBack.updatedAt == updatedEntry.updatedAt else {
        throw FoodCoreError.writeRejected("meal_edit_readback_mismatch")
    }

    let prevVer = validated.previousVersion
    let nextVer = validated.updatedVersion
    let mirrored = existing.healthId != nil
    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = MealEditReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: nil,
        previousVersion: prevVer,
        updatedVersion: nextVer,
        mirrored: mirrored
    )
    FoodSessionRegistry.shared.recordEditReceipt(receipt, for: command)
    return receipt
}

/// CONTRACT: applyMealAction(_:)
///   Requires: attached session, non-empty `operationId` and `mealId`; valid `dayISO` and `zoneID`.
///   Ensures:  executes `.remove`, `.repeatMeal`, `.copy`, or `.recipe` against the attached `WhoopStore`,
///             checking write results and never skipping writes without stores (`DC-P3FBW-013`, `DC-P3FBW-098`).
public func applyMealAction(_ command: MealActionRequest) async throws -> MealActionReceipt {
    try await applyMealAction(command, strap: nil)
}

public func applyMealAction(
    _ command: MealActionRequest,
    strap: WhoopStore?,
    journal: SqliteBiohackStore? = nil,
    defaults: (any GoalPreferenceStorage)? = nil
) async throws -> MealActionReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    let tz = try validatedZone(command.zoneID)
    let cal = calendarForZone(tz)
    let pkZone = PkZone.timeZone(tz)
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: journal,
        defaults: defaults
    )
    if let cached = FoodSessionRegistry.shared.cachedActionReceipt(command) {
        return cached
    }
    let store = binding.strap

    let dayEntries = try await store.foodLogEntries(from: command.dayISO, to: command.dayISO)
    let mealEntries: [FoodLogEntry]
    if let grouped = FoodLog.resolveMeal(dayEntries, mealId: command.mealId, calendar: cal) {
        mealEntries = grouped.entries
    } else {
        mealEntries = try await store.foodLogEntries(ids: [command.mealId])
    }
    guard !mealEntries.isEmpty else {
        throw FoodCoreError.mealNotFound(command.mealId)
    }

    let nowDate = Date()
    let nowSec = Int64(nowDate.timeIntervalSince1970)
    let resultId: String?
    let undoToken: String?

    switch command.action {
    case .remove:
        let ids = mealEntries.map(\.id)
        let change = try await MealDoses.change(
            [],
            ids: ids,
            meals: store,
            journal: binding.journal,
            zone: pkZone
        ) {
            try await store.deleteFoodLogEntries(ids: ids)
        }
        guard Set(change.value.map(\.id)) == Set(ids) else {
            throw FoodCoreError.writeRejected("meal_delete_rejected")
        }
        await FoodLog.deletePhotos(of: change.value, store: store)
        undoToken = change.removal?.id
        resultId = ids.first

    case .repeatMeal:
        let todayLogical = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone).description
        let repeated = mealEntries.map { entry -> FoodLogEntry in
            var copy = entry
            copy.id = FoodLog.repeatEntryId(of: entry.id, atEpochSec: nowSec)
            copy.loggedAt = Int(nowSec)
            copy.day = todayLogical
            copy.healthId = nil
            copy.createdAt = Int(nowSec)
            copy.updatedAt = Int(nowSec)
            return copy
        }
        let repeatOutcome = try await MealDoses.change(
            Set(repeated.map(\.day)),
            ids: [],
            meals: store,
            journal: binding.journal,
            zone: pkZone
        ) {
            try await store.saveFoodLogEntries(repeated)
        }
        guard repeatOutcome.value else {
            throw FoodCoreError.writeRejected("meal_repeat_rejected")
        }
        resultId = repeated.first?.id
        undoToken = nil

    case .copy:
        let targetDay = try validatedDay(command.targetDayISO ?? command.dayISO).description
        let copies = FoodLog.copies(of: mealEntries, toDays: [targetDay], calendar: cal, now: nowDate)
        let copyOutcome = try await MealDoses.change(
            [targetDay],
            ids: [],
            meals: store,
            journal: binding.journal,
            zone: pkZone
        ) {
            try await store.saveFoodLogEntries(copies)
        }
        guard copyOutcome.value else {
            throw FoodCoreError.writeRejected("meal_copy_rejected")
        }
        resultId = copies.first?.id
        undoToken = nil

    case .recipe:
        let newRecipeId = "recipe-\(UUID().uuidString.lowercased())"
        guard let built = FoodLog.recipe(name: mealEntries[0].name, from: mealEntries, servings: 1, id: newRecipeId, now: nowDate),
              try await store.saveFoodRecipe(built) else {
            throw FoodCoreError.writeRejected("recipe_save_rejected")
        }
        resultId = built.id
        undoToken = nil
    }

    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = MealActionReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: undoToken,
        resultId: resultId
    )
    FoodSessionRegistry.shared.recordActionReceipt(receipt, for: command)
    return receipt
}

/// CONTRACT: saveDietPlan(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), non-empty `operationId`, and a valid recognized `draftId`.
///   Ensures:  maps `goal=...|style=...|rev=...`, `weight_kg=<kg>`, `end_plan`, `weekly_advice:confirm`, `weekly_advice:cancel`,
///             to durable plan, weight and scoped preference writes. Rejects unknown drafts (`DC-P3FBW-117`).
public func saveDietPlan(_ command: PlanChange) async throws -> DietPlanReceipt {
    try await saveDietPlan(command, strap: nil, defaults: nil)
}

public func saveDietPlan(
    _ command: PlanChange,
    strap: WhoopStore? = nil,
    defaults: (any GoalPreferenceStorage)?
) async throws -> DietPlanReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    _ = try validatedZone(command.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: nil,
        defaults: defaults
    )
    if let cached = FoodSessionRegistry.shared.cachedPlanReceipt(command) {
        return cached
    }
    let store = binding.strap

    let currentRev = FoodSessionRegistry.shared.currentRevision(for: command.sessionId)
    if command.expectedRevision > 0 && currentRev > 0 && command.expectedRevision < currentRev {
        throw FoodCoreError.staleRevision(expected: command.expectedRevision, actual: currentRev)
    }

    let rawDraft = command.draftId.trimmingCharacters(in: .whitespacesAndNewlines)
    if rawDraft == "end_plan" {
        guard CoreDietPlan.savePlan(nil, burnKcal: nil, to: binding.defaults),
              binding.defaults.object(forKey: DietPlan.storageKey) == nil,
              binding.defaults.object(forKey: CoreDietPlan.planBurnStorageKey) == nil else {
            throw FoodCoreError.writeRejected("end_plan_failed")
        }
        binding.defaults.removeObject(forKey: DietPlanChange.storageKey)
        binding.defaults.removeObject(forKey: "food.plan.dismissedAdvice")
    } else if rawDraft.hasPrefix("weight_kg=") || rawDraft.hasPrefix("weigh_in:weight_kg=") {
        let valText = String(rawDraft.drop(while: { $0 != "=" }).dropFirst())
        guard let kg = parseDecimalValue(valText), kg >= 30.0, kg <= 250.0 else {
            throw FoodCoreError.validationFailed(["invalid_weight_kg"])
        }
        let day = try validatedDay(command.dayISO)
        let zone = PkZone.timeZone(try validatedZone(command.zoneID))
        let takenAt = Int(DoseDueSlots.instant(ofLocalSecond: 12 * 3_600, onDay: day, zone: zone))
        let row = BodyWeightRow(
            id: "weigh-\(opId)",
            deviceId: WhoopStore.noopWeightSourceId,
            day: command.dayISO,
            takenAt: takenAt,
            weightKg: kg,
            source: BodyWeightRow.Source.manual.rawValue
        )
        let written = try await store.upsertBodyWeights([row])
        guard written > 0 else {
            throw FoodCoreError.writeRejected("weight_write_rejected")
        }
    } else if rawDraft == "weekly_advice:confirm" || rawDraft == "weekly_advice:cancel" {
        let confirmed = rawDraft == "weekly_advice:confirm"
        guard var activePlan = DietPlan.decode(binding.defaults.string(forKey: DietPlan.storageKey)) else {
            throw FoodCoreError.validationFailed(["no_active_plan"])
        }
        let existingBurn = CoreDietPlan.exportPortablePlanBurnKcal(from: binding.defaults)
        let reader = try await makeActiveStoreReader(
            store: store,
            explicitActiveDeviceId: binding.activeDeviceId,
            dayFrom: command.dayISO,
            dayTo: command.dayISO
        )
        let recentWeights = await WeightSeries.series(reader: reader, from: command.dayISO, to: command.dayISO)
        let currentWeight = recentWeights.last?.value
            ?? (try? CoreAnalysis.bodyDetailsChecked(from: store))?.weightKg
            ?? activePlan.startWeightKg

        if let proposal = DietPlanChange.decode(binding.defaults.string(forKey: DietPlanChange.storageKey)) {
            if confirmed {
                guard !proposal.isEmpty else { throw FoodCoreError.validationFailed(["empty_plan_proposal"]) }
                let updated = proposal.apply(to: activePlan, today: command.dayISO, weightKg: currentWeight)
                try persistFoodPlan(updated, burnKcal: existingBurn, defaults: binding.defaults)
            }
            binding.defaults.removeObject(forKey: DietPlanChange.storageKey)
            guard binding.defaults.object(forKey: DietPlanChange.storageKey) == nil else {
                throw FoodCoreError.writeRejected("proposal_clear_failed")
            }
        } else {
            let nowDate = WeightSeries.date(forDay: command.dayISO) ?? Date()
            let person = DietPerson(weightKg: currentWeight, heightCm: nil, age: nil, male: nil)
            let burnBasis = existingBurn ?? FoodTargets.minimumKcal
            let ctx = await CoreDietPlan.dayContext(
                plan: activePlan,
                person: person,
                burn: burnBasis,
                kcalPerKg: nil,
                args: [:],
                store: store,
                reader: reader,
                day: command.dayISO,
                now: nowDate
            )
            let dismissedRaw = binding.defaults.stringArray(forKey: "food.plan.dismissedAdvice") ?? []
            let adv = await CoreDietPlan.advice(plan: activePlan, context: ctx, kcalPerKg: nil, dismissedRaw: dismissedRaw, store: store, now: nowDate)
            guard !adv.suggestions.isEmpty else {
                throw FoodCoreError.validationFailed(["no_pending_advice"])
            }
            let weekKey = CoreDietPlan.adviceWeek(at: nowDate)
            if confirmed {
                for suggestion in adv.suggestions {
                    activePlan = DietAdvice.applying(suggestion, to: activePlan, today: command.dayISO) ?? activePlan
                }
                try persistFoodPlan(activePlan, burnKcal: existingBurn, defaults: binding.defaults)
            }
            let dismissed = dismissedRaw + adv.suggestions.map { "\(weekKey):\($0.kind.rawValue)" }
            binding.defaults.set(dismissed, forKey: "food.plan.dismissedAdvice")
            guard binding.defaults.stringArray(forKey: "food.plan.dismissedAdvice") == dismissed else {
                throw FoodCoreError.writeRejected("advice_dismissal_failed")
            }
        }
    } else if rawDraft.hasPrefix("goal=") {
        let resolvedPlanAndBurn = try await parseStructuredPlanDraft(
            rawDraft,
            expectedRevision: command.expectedRevision,
            dayISO: command.dayISO,
            store: store,
            binding: binding
        )
        try persistFoodPlan(resolvedPlanAndBurn.plan, burnKcal: resolvedPlanAndBurn.burnKcal, defaults: binding.defaults)
    } else {
        throw FoodCoreError.validationFailed(["unrecognized_plan_draft:\(rawDraft)"])
    }

    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = DietPlanReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: nil,
        burnRevision: command.burnRevision
    )
    FoodSessionRegistry.shared.recordPlanReceipt(receipt, for: command)
    return receipt
}

private func persistFoodPlan(_ plan: DietPlan, burnKcal: Double?, defaults: any GoalPreferenceStorage) throws {
    guard CoreDietPlan.savePlan(plan, burnKcal: burnKcal, to: defaults),
          DietPlan.decode(defaults.string(forKey: DietPlan.storageKey)) == plan,
          CoreDietPlan.exportPortablePlanBurnKcal(from: defaults) == burnKcal else {
        throw FoodCoreError.writeRejected("plan_write_failed")
    }
}

private func parseStructuredPlanDraft(
    _ draft: String,
    expectedRevision: Int64,
    dayISO: String,
    store: WhoopStore,
    binding: FoodSessionRegistry.SessionBinding
) async throws -> (plan: DietPlan, burnKcal: Double) {
    let fields = draft.split(separator: "|", omittingEmptySubsequences: false)
    guard fields.count == 3, fields[0].hasPrefix("goal="), fields[1].hasPrefix("style="),
          fields[2].hasPrefix("rev="), let revision = Int64(fields[2].dropFirst(4)), revision >= 0,
          let resolvedGoal = DietPlan.Goal(rawValue: String(fields[0].dropFirst(5))) else {
        throw FoodCoreError.validationFailed(["invalid_plan_draft"])
    }
    guard revision == expectedRevision else {
        throw FoodCoreError.staleRevision(expected: revision, actual: expectedRevision)
    }
    let resolvedForm: DietForm
    switch fields[1].dropFirst(6) {
    case "balanced": resolvedForm = .balanced
    case "high_protein": resolvedForm = .highProtein
    case "low_carb": resolvedForm = .lowCarb
    default: throw FoodCoreError.validationFailed(["invalid_plan_style"])
    }
    let existingPlan = DietPlan.decode(binding.defaults.string(forKey: DietPlan.storageKey))

    let reader = try await makeActiveStoreReader(
        store: store,
        explicitActiveDeviceId: binding.activeDeviceId,
        dayFrom: dayISO,
        dayTo: dayISO
    )
    let body = try? CoreAnalysis.bodyDetailsChecked(from: store)
    let latestWeight = (await WeightSeries.series(reader: reader, from: dayISO, to: dayISO)).last?.value
    let resolvedWeight = latestWeight
        ?? body?.weightKg
        ?? existingPlan?.startWeightKg
        ?? CoreDietPlan.assumedWeightKg

    let resolvedPace: Double
    switch resolvedGoal {
    case .lose: resolvedPace = 0.5
    case .gain: resolvedPace = 0.25
    case .maintain, .recomp: resolvedPace = 0.0
    }

    var computedBurn = CoreDietPlan.exportPortablePlanBurnKcal(from: binding.defaults)
    if computedBurn == nil {
        let b = body ?? BodyDetails()
        let maxHR = await CoreAnalysis.passHRmax(overrideBpm: b.maxHeartRate ?? 0, age: b.ageYears ?? 0, store: store).bpm
        let energyBody = b.forEnergy(basalFormula: .mifflinStJeor, maxHR: maxHR)
        let settings = CoreEnergyPlan.Settings(profileSex: b.sex ?? "", energyProfile: energyBody.profile)
        let nowDate = WeightSeries.date(forDay: dayISO) ?? Date()
        let energyPlan = await CoreEnergyPlan.plan(reader: reader, settings: settings, activity: .light, targetKgPerWeek: 0, now: nowDate)
        computedBurn = energyPlan.burnBasis?.resolvedDailyBurnKcal ?? energyPlan.formulaTdeeKcal
    }
    guard let computedBurn, computedBurn.isFinite, computedBurn > 0 else {
        throw FoodCoreError.validationFailed(["missing_plan_burn"])
    }
    let finalBurn = max(computedBurn, FoodTargets.minimumKcal)
    let activeDaysSetting = (binding.defaults.object(forKey: "food.plan.activeDays") as? Bool) ?? existingPlan?.activeDays

    if let existingPlan {
        let change = DietPlanChange(goal: resolvedGoal, pacePercent: resolvedPace, form: resolvedForm,
                                    rationale: "", createdAt: Int(Date().timeIntervalSince1970))
        var updated = change.apply(to: existingPlan, today: dayISO, weightKg: resolvedWeight)
        updated.activeDays = activeDaysSetting
        return (updated, finalBurn)
    }
    let built = DietPlan(
        goal: resolvedGoal,
        mode: .simple,
        pacePercent: resolvedPace,
        form: resolvedForm,
        strength: resolvedGoal == .gain || resolvedGoal == .recomp,
        startDay: dayISO,
        startWeightKg: resolvedWeight,
        activeDays: activeDaysSetting
    )
    return (built, finalBurn)
}

/// CONTRACT: applyFoodSetting(_:)
///   Requires: attached session (or explicit `strap` + `defaults`), non-empty `operationId`, and `"<settingKey>=<value>"` `draftId`.
///   Ensures:  validates known Food setting keys and values, writes strictly to the session's scoped `GoalPreferenceStorage`,
///             and rejects bare `"true"`/`"false"` or unknown setting keys with a thrown `FoodCoreError` (`DC-P3FBW-123`).
public func applyFoodSetting(_ command: FoodSettingChange) async throws -> FoodSettingReceipt {
    try await applyFoodSetting(command, strap: nil, defaults: nil)
}

public func applyFoodSetting(
    _ command: FoodSettingChange,
    strap: WhoopStore? = nil,
    defaults: (any GoalPreferenceStorage)?
) async throws -> FoodSettingReceipt {
    try Task.checkCancellation()
    let opId = command.operationId.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !opId.isEmpty else { throw FoodCoreError.emptyOperationId }
    _ = try validatedDay(command.dayISO)
    _ = try validatedZone(command.zoneID)
    let binding = try resolveAttachedBinding(
        sessionId: command.sessionId,
        strap: strap,
        journal: nil,
        defaults: defaults
    )
    if let cached = FoodSessionRegistry.shared.cachedSettingReceipt(command) {
        return cached
    }

    let currentRev = FoodSessionRegistry.shared.currentRevision(for: command.sessionId)
    if command.expectedRevision > 0 && currentRev > 0 && command.expectedRevision < currentRev {
        throw FoodCoreError.staleRevision(expected: command.expectedRevision, actual: currentRev)
    }

    let fields = command.draftId.split(separator: "=", omittingEmptySubsequences: false)
    guard fields.count == 2, !fields[0].isEmpty else {
        throw FoodCoreError.validationFailed(["malformed_setting_draft"])
    }
    let settingId = String(fields[0])
    try validateAndPersistFoodSetting(key: settingId, value: String(fields[1]), defaults: binding.defaults)

    let newRev = FoodSessionRegistry.shared.bumpRevision(for: command.sessionId, minimum: command.expectedRevision)
    let receipt = FoodSettingReceipt(
        generation: command.generation,
        operationId: opId,
        revision: newRev,
        undoToken: nil,
        settingId: settingId
    )
    FoodSessionRegistry.shared.recordSettingReceipt(receipt, for: command)
    return receipt
}

private func validateAndPersistFoodSetting(key: String, value: String, defaults: any GoalPreferenceStorage) throws {
    if key == "pinned_nutrients" {
        if value.isEmpty {
            defaults.removeObject(forKey: FoodTargets.Keys.pinned)
            guard defaults.object(forKey: FoodTargets.Keys.pinned) == nil else {
                throw FoodCoreError.writeRejected("pinned_nutrients_clear_failed")
            }
            return
        }
        var keys: [String] = []
        for token in value.split(separator: ",", omittingEmptySubsequences: false) {
            guard let nutrient = FoodNutrient(rawValue: token.trimmingCharacters(in: .whitespacesAndNewlines)) else {
                throw FoodCoreError.validationFailed(["unknown_pinned_nutrient:\(token)"])
            }
            if !keys.contains(nutrient.rawValue) { keys.append(nutrient.rawValue) }
        }
        guard keys.count <= 4 else { throw FoodCoreError.validationFailed(["too_many_pinned_nutrients"]) }
        let encoded = keys.joined(separator: ",")
        defaults.set(encoded, forKey: FoodTargets.Keys.pinned)
        guard defaults.string(forKey: FoodTargets.Keys.pinned) == encoded else {
            throw FoodCoreError.writeRejected("pinned_nutrients_write_failed")
        }
        return
    }

    guard let enabled = Bool(value) else { throw FoodCoreError.validationFailed(["invalid_bool_setting:\(key)"]) }
    let targets: [String]
    switch key {
    case "active_day_energy":
        if var plan = DietPlan.decode(defaults.string(forKey: DietPlan.storageKey)) {
            plan.activeDays = enabled
            try persistFoodPlan(plan, burnKcal: CoreDietPlan.exportPortablePlanBurnKcal(from: defaults), defaults: defaults)
        }
        targets = ["food.plan.activeDays"]
    case "online_barcode": targets = ["food.online.enabled"]
    case "online_barcode_consent": targets = ["food.online.consent", "food.online.enabled"]
    case "estimates": targets = ["food.estimates.enabled"]
    case "writeBack": targets = ["health.writeBack.meals"]
    case "metric": targets = ["food.units.metric"]
    default: throw FoodCoreError.validationFailed(["unknown_setting_key:\(key)"])
    }
    for target in targets {
        defaults.set(enabled, forKey: target)
        guard (defaults.object(forKey: target) as? Bool) == enabled else {
            throw FoodCoreError.writeRejected("setting_write_failed:\(key)")
        }
    }
}
