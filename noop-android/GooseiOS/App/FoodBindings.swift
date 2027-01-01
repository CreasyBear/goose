import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import GooseScreens
import StrandCore
import SwiftUI
import UIKit
import WhoopStore

// MARK: - Host Projection Mappers (P3-P4-INTERFACE-SPEC)

private func foodChartWindow(_ window: FoodEnergyWindow?, bedtimeSec: Int64?) -> FoodChartWindow? {
    window.map {
        FoodChartWindow(startSec: $0.startSec, endSec: $0.endSec, cutoffSec: $0.cutoffSec,
                        estimatedGap: $0.estimatedGap, bedtimeSec: bedtimeSec)
    }
}

@MainActor
func presentFoodDay(_ source: GooseCore.FoodDayProjection) -> GooseScreenInterfaces.FoodDayState {
    presentFoodDay(source, meals: [])
}

@MainActor
func presentFoodDay(
    _ source: GooseCore.FoodDayProjection,
    meals: [GooseScreenInterfaces.FoodMealSummary],
    bedtimeSec: Int64? = nil
) -> GooseScreenInterfaces.FoodDayState {
    GooseScreenInterfaces.FoodDayState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        mealIds: source.mealIds,
        energyKcal: source.energyKcal,
        proteinG: source.proteinG,
        carbsG: source.carbsG,
        fatG: source.fatG,
        fiberG: source.fiberG,
        caffeineMg: source.caffeineMg,
        alcoholG: source.alcoholG,
        goalKcal: source.goalKcal,
        mealTimesSec: source.mealTimesSec,
        fedState: source.fedState,
        traceEpochSec: source.traceEpochSec,
        eatenKcal: source.eatenKcal,
        burnedKcal: source.burnedKcal,
        burnedThroughNowKcal: source.burnedThroughNowKcal,
        window: foodChartWindow(source.window, bedtimeSec: bedtimeSec),
        complete: source.complete,
        undoTokens: source.undoTokens,
        meals: meals
    )
}

@MainActor
func presentFoodCapture(_ source: GooseCore.FoodCaptureProjection,
                        history: FoodCaptureHistory? = nil) -> GooseScreenInterfaces.FoodCaptureState {
    GooseScreenInterfaces.FoodCaptureState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        draftId: source.draftId,
        barcode: source.barcode,
        requiresConsent: source.requiresConsent,
        canSubmit: source.canSubmit,
        rankedIds: source.rankedIds,
        portionsG: source.portionsG,
        sources: source.sources,
        warnings: source.warnings,
        dayKcal: history?.dayKcal,
        recentMeals: history?.recent.compactMap { row in
            let nutrients = NutrientAmounts(stored: row.totals)
            guard let kcal = nutrients[.energyKcal] else { return nil }
            return FoodMealSummary(id: row.id, title: row.name, epochSec: Int64(row.loggedAt), kcal: kcal,
                                   proteinG: nutrients[.proteinG], carbsG: nutrients[.carbsG], fatG: nutrients[.fatG],
                                   grams: row.grams, alcoholG: nutrients[.alcoholG])
        }
    )
}

@MainActor
func presentQuickNote(_ source: GooseCore.QuickNoteProjection) -> GooseScreenInterfaces.QuickNoteState {
    GooseScreenInterfaces.QuickNoteState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        draftId: source.draftId,
        note: source.note,
        canSubmit: source.canSubmit,
        itemIds: source.itemIds,
        itemKinds: source.itemKinds,
        evidenceLabels: source.evidenceLabels
    )
}

@MainActor
func presentMealEdit(_ source: GooseCore.MealEditProjection) -> GooseScreenInterfaces.MealEditState {
    GooseScreenInterfaces.MealEditState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        mealId: source.mealId,
        revision: source.revision,
        title: source.title,
        kcal: source.kcal,
        fieldErrors: source.fieldErrors
    )
}

@MainActor
func presentMealDetail(_ source: GooseCore.MealDetailProjection) -> GooseScreenInterfaces.MealDetailState {
    GooseScreenInterfaces.MealDetailState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        mealId: source.mealId,
        title: source.title,
        kcal: source.kcal,
        proteinG: source.proteinG,
        entryIds: source.entryIds,
        historyIds: source.historyIds,
        channels: source.channels,
        capabilities: source.capabilities
    )
}

@MainActor
func presentFoodWeek(_ source: GooseCore.FoodWeekProjection, highlightedDay: String? = nil) -> GooseScreenInterfaces.FoodWeekState {
    GooseScreenInterfaces.FoodWeekState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: highlightedDay ?? source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        days: source.days,
        kcal: source.kcal,
        measuredDays: source.measuredDays,
        meanKcal: source.meanKcal,
        openDayISO: source.openDayISO,
        cutoffSec: source.cutoffSec,
        burnKcal: source.burnKcal,
        targetsKcal: source.targetsKcal,
        complete: source.complete
    )
}

@MainActor
func presentFoodEnergy(_ source: GooseCore.FoodEnergyProjection, bedtimeSec: Int64? = nil) -> GooseScreenInterfaces.FoodEnergyState {
    GooseScreenInterfaces.FoodEnergyState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        consumedKcal: source.consumedKcal,
        expendedKcal: source.expendedKcal,
        balanceKcal: source.balanceKcal,
        rate: source.rate,
        measuredKcal: source.measuredKcal,
        predictedKcal: source.predictedKcal,
        coverage: source.coverage,
        uncoveredBasalKcal: source.uncoveredBasalKcal,
        formulaTdeeKcal: source.formulaTdeeKcal,
        sourceLabel: source.sourceLabel,
        confidenceLabel: source.confidenceLabel,
        window: foodChartWindow(source.window, bedtimeSec: bedtimeSec),
        traceEpochSec: source.traceEpochSec,
        eatenKcal: source.eatenKcal,
        burnedKcal: source.burnedKcal,
        assumptions: source.assumptions,
        bands: source.bands,
        hasPlan: source.hasPlan
    )
}

@MainActor
func presentDietPlan(_ source: GooseCore.DietPlanProjection) -> GooseScreenInterfaces.DietPlanState {
    GooseScreenInterfaces.DietPlanState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        revision: source.revision,
        targetKcal: source.targetKcal,
        changePending: source.changePending,
        advice: source.advice.map { line in
            switch line {
            case "weighMore:openWeight": "Weigh in at least 3 times this week."
            case "logMore:openLog": "Log meals on at least 5 days this week."
            case "proteinLow:showProteinFoods": "Your protein intake was below target. Try including more protein-rich foods."
            case "lossStalled:takeBreakWeek": "Weight loss has slowed. Consider a week at maintenance."
            case "strengthStalled:addKcal": "Strength has levelled off. Consider adding 100 kcal to your daily target."
            default: line
            }
        },
        trainingGoals: source.trainingGoals,
        weighInsKg: source.weighInsKg,
        weeklyChangeKg: source.weeklyChangeKg,
        goal: source.goal,
        style: source.style
    )
}

@MainActor
func presentDietQuality(_ source: GooseCore.DietQualityProjection) -> GooseScreenInterfaces.DietQualityState {
    var state = GooseScreenInterfaces.DietQualityState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        daysMeasured: source.daysMeasured,
        ahei: source.ahei,
        components: source.components,
        processedShare: source.processedShare,
        nutrientIds: source.nutrientIds,
        averages: source.averages,
        references: source.references
    )
    guard let detail = source.detail else { return state }
    state.start = detail.start
    state.cutoff = detail.cutoff
    state.usesDefaults = detail.usesDefaults
    state.nutrientDays = detail.nutrientDays
    state.loggedDays = detail.loggedDays
    state.neededDays = detail.neededDays
    state.nutrients = detail.nutrients.map {
        .init(id: $0.id, amount: $0.amount, reference: $0.reference, referenceSource: $0.referenceSource,
              coverage: $0.coverage, known: $0.known, partial: $0.partial, estimated: $0.estimated,
              modelled: $0.modelled, comparable: $0.comparable)
    }
    state.parts = detail.parts.map { part in
        let group = "Food groups or portions unknown"
        let (title, unit, missing): (String, String, String) = switch part.component {
        case .vegetables: ("Vegetables", "portions/day", group)
        case .fruit: ("Whole fruit", "portions/day", group)
        case .wholeGrains: ("Whole grains", "g/day", "Portion weights unknown")
        case .sugaryDrinks: ("Sugar-sweetened drinks", "portions/day", "Drink or sugar data missing")
        case .nutsLegumes: ("Nuts and legumes", "portions/day", group)
        case .redMeat: ("Red and processed meat", "portions/day", group)
        case .fishOmega3: ("Long-chain omega-3", "mg/day", "EPA and DHA unknown")
        case .polyFats: ("Polyunsaturated fat", "% of energy", "Fat or energy unknown")
        case .sodium: ("Sodium", "mg/day", "Sodium and salt unknown")
        case .alcohol: ("Alcohol", "drinks/day", "Alcohol amount unknown")
        }
        return .init(id: part.component.rawValue, title: title, unit: unit,
                     criterion: part.component.isLimit ? "Lower adds points" : "Higher adds points",
                     missing: missing, amount: part.amount, points: part.points, partial: part.partial)
    }
    return state
}

@MainActor
func presentFoodSettings(_ source: GooseCore.FoodSettingsProjection) -> GooseScreenInterfaces.FoodSettingsState {
    GooseScreenInterfaces.FoodSettingsState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        consent: source.consent,
        metric: source.metric,
        revision: source.revision,
        packCounts: source.packCounts,
        countries: source.countries,
        pinnedNutrients: source.pinnedNutrients,
        online: source.online,
        estimates: source.estimates,
        writeBack: source.writeBack
    )
}

// MARK: - Host Intent Dispatchers (P3-P4-INTERFACE-SPEC)

@MainActor
final class FoodHostDispatcher {
    static let shared = FoodHostDispatcher()

    var onFoodDay: ((FoodDayIntent) -> Void)?
    var onFoodCapture: ((FoodCaptureIntent) -> Void)?
    var onQuickNote: ((QuickNoteIntent) -> Void)?
    var onMealEdit: ((MealEditIntent) -> Void)?
    var onMealDetail: ((MealDetailIntent) -> Void)?
    var onFoodWeek: ((FoodWeekIntent) -> Void)?
    var onFoodEnergy: ((FoodEnergyIntent) -> Void)?
    var onDietPlan: ((DietPlanIntent) -> Void)?
    var onDietQuality: ((DietQualityIntent) -> Void)?
    var onFoodSettings: ((FoodSettingsIntent) -> Void)?
}

@MainActor
func sendFoodDay(_ intent: FoodDayIntent) {
    FoodHostDispatcher.shared.onFoodDay?(intent)
}

@MainActor
func sendFoodCapture(_ intent: FoodCaptureIntent) {
    FoodHostDispatcher.shared.onFoodCapture?(intent)
}

@MainActor
func sendQuickNote(_ intent: QuickNoteIntent) {
    FoodHostDispatcher.shared.onQuickNote?(intent)
}

@MainActor
func sendMealEdit(_ intent: MealEditIntent) {
    FoodHostDispatcher.shared.onMealEdit?(intent)
}

@MainActor
func sendMealDetail(_ intent: MealDetailIntent) {
    FoodHostDispatcher.shared.onMealDetail?(intent)
}

@MainActor
func sendFoodWeek(_ intent: FoodWeekIntent) {
    FoodHostDispatcher.shared.onFoodWeek?(intent)
}

@MainActor
func sendFoodEnergy(_ intent: FoodEnergyIntent) {
    FoodHostDispatcher.shared.onFoodEnergy?(intent)
}

@MainActor
func sendDietPlan(_ intent: DietPlanIntent) {
    FoodHostDispatcher.shared.onDietPlan?(intent)
}

@MainActor
func sendDietQuality(_ intent: DietQualityIntent) {
    FoodHostDispatcher.shared.onDietQuality?(intent)
}

@MainActor
func sendFoodSettings(_ intent: FoodSettingsIntent) {
    FoodHostDispatcher.shared.onFoodSettings?(intent)
}

// MARK: - Session-Owned Food Capture Draft (DC-P3FBW-033)

struct FoodCaptureSessionDraft: Equatable, Sendable {
    struct Origin: Equatable, Sendable {
        let session: String
        let generation: UInt64
        let writer: UInt64
        let day: String
    }
    var origin: Origin?
    var draftId: String
    var targetDayISO: String?
    var query: String
    var selectedFoodId: String?
    var selectedMeal: FoodLogEntry?
    var fields: FoodCaptureFields?
    var title: String
    var grams: Double?
    var kcal: Double?
    var proteinG: Double
    var carbsG: Double
    var fatG: Double
    var caffeineMg: Double?
    private(set) var caffeineText = ""
    var pastTime = GoosePastTimeDraft()
    var selectedEpochSec: Int64?
    var stagedLineIds: [String]
    var encodedPayload: String?
    var onlineConsent: Bool

    init(target: GooseEntryTarget) {
        self.draftId = "food-draft-\(UUID().uuidString.lowercased())"
        self.targetDayISO = target.pastDay?.description
        self.query = ""
        self.selectedFoodId = nil
        self.title = ""
        self.grams = nil
        self.kcal = nil
        self.proteinG = 0
        self.carbsG = 0
        self.fatG = 0
        self.caffeineMg = nil
        self.selectedEpochSec = nil
        self.stagedLineIds = []
        self.encodedPayload = nil
        self.onlineConsent = false
    }

    var hasTypedContent: Bool {
        (!title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && (kcal ?? 0) > 0)
            || !stagedLineIds.isEmpty
            || (encodedPayload != nil && (kcal ?? 0) > 0)
    }

    mutating func applyEncodedPayload(_ raw: String?) {
        guard let raw, !raw.isEmpty else { return }
        guard raw.contains("=") else { return }
        encodedPayload = raw
        var fields: [String: String] = [:]
        for part in raw.split(separator: "|", omittingEmptySubsequences: false) {
            let kv = part.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            if kv.count == 2 {
                fields[String(kv[0]).trimmingCharacters(in: .whitespacesAndNewlines)] =
                    String(kv[1]).trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }
        if let name = fields["name"] { title = name }
        if let kcalStr = fields["kcal"] { kcal = Double(kcalStr) }
        if let gStr = fields["g"] ?? fields["grams"] { grams = Double(gStr) }
        if let pStr = fields["p"] { proteinG = Double(pStr) ?? 0 }
        if let cStr = fields["c"] { carbsG = Double(cStr) ?? 0 }
        if let fStr = fields["f"] { fatG = Double(fStr) ?? 0 }
        if let cafStr = fields["caf"] {
            caffeineText = cafStr
            caffeineMg = Double(cafStr.replacingOccurrences(of: ",", with: "."))
        }
    }

    func resolvedStagingPayload(selectedEpochSec fallbackEpochSec: Int64) -> String {
        if let encodedPayload, encodedPayload.contains("=") {
            var pieces = [encodedPayload]
            if let selectedFoodId, !selectedFoodId.isEmpty, !encodedPayload.contains("item="), !encodedPayload.contains("id=") {
                pieces.append("id=\(selectedFoodId)")
            }
            if let grams, !encodedPayload.contains("g=") {
                pieces.append("g=\(grams)")
            }
            pieces.append("at=\(selectedEpochSec ?? fallbackEpochSec)")
            return pieces.joined(separator: "|")
        }
        let itemPart = selectedFoodId.map { "id=\($0)|" } ?? ""
        let gramsPart = grams.map { "g=\($0)|" } ?? ""
        let kcalPart = kcal.map { "kcal=\($0)|" } ?? ""
        let cafPart = caffeineMg.map { "caf=\($0)|" } ?? ""
        return "\(itemPart)name=\(title)|\(gramsPart)\(kcalPart)p=\(proteinG)|c=\(carbsG)|f=\(fatG)|\(cafPart)at=\(selectedEpochSec ?? fallbackEpochSec)"
    }
}

// MARK: - Shared Helpers & Admitted Session Attachment

@MainActor
private enum FoodBindingSupport {
    static func logicalDay(
        for model: GooseAppModel,
        explicit: GooseScreenInterfaces.LogicalDay? = nil,
        usePageDay: Bool = false
    ) -> GooseScreenInterfaces.LogicalDay {
        if let explicit { return explicit }
        let iso = (usePageDay ? model.pageDay : model.selectedDay).description
        return GooseScreenInterfaces.LogicalDay.parse(isoDate: iso)
            ?? GooseScreenInterfaces.LogicalDay.parse(isoDate: "2026-12-22")!
    }

    static func sessionId(for model: GooseAppModel) -> String {
        (model.inSample || model.patientSeed == .sample ? "sample:" : "live:") + model.store.id.uuidString
    }

    /// Attaches the active admitted `WhoopStore`, `SqliteBiohackStore?`, scoped `UserDefaults`, and registered
    /// active device ID before executing any `GooseCore` Food read or write (`Blockers #13, #15, #16`).
    static func withAttachedSession<T: Sendable>(
        model: GooseAppModel,
        writing: Bool = false,
        _ operation: @escaping @MainActor @Sendable (String) async throws -> T
    ) async throws -> T {
        let storeId = model.store.id
        let sessionId = Self.sessionId(for: model)
        let generation = model.sources.modeGeneration
        let attached: @Sendable (WhoopStore, SqliteBiohackStore) async throws -> T = { strap, journal in
            let activeId = try strap.deviceRegistry.activeDeviceId()
            try await MainActor.run {
                guard model.store.id == storeId, model.sources.modeGeneration == generation else {
                    throw GooseWriterAdmission.Refusal.stale
                }
                GooseCore.attachFoodSession(
                    sessionId: sessionId, strap: strap, journal: journal,
                    defaults: model.prefsStore.defaults, activeDeviceId: activeId
                )
            }
            return try await operation(sessionId)
        }
        if writing { return try await model.writeBothStores(attached) }
        return try await model.readBothStores(attached)
    }

    static func mealSummaries(from bundle: GooseSnapshotBundle?) -> [FoodMealSummary] {
        guard let bundle else { return [] }
        let entriesById = Dictionary(bundle.inputs.foodDay.entries.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let nowSec = bundle.isPastDay ? Int64.max : bundle.today.nowEpochSec
        return bundle.food.macroRows
            .filter { $0.loggedAtEpochSec <= nowSec }
            .map { row in
                let entry = entriesById[row.entryId]
                let nutrients = row.nutrients
                let date = Date(timeIntervalSince1970: TimeInterval(row.loggedAtEpochSec))
                var calendar = Calendar(identifier: .gregorian)
                calendar.timeZone = bundle.timeZone
                let slot = FoodLog.MealKind.around(date, calendar: calendar).rawValue
                return FoodMealSummary(
                    id: row.entryId,
                    title: entry?.name ?? "Meal",
                    epochSec: row.loggedAtEpochSec,
                    kcal: row.kcal,
                    proteinG: nutrients[.proteinG],
                    carbsG: nutrients[.carbsG],
                    fatG: nutrients[.fatG],
                    slot: slot
                )
            }
    }

    static func synchronousFoodDayState(model: GooseAppModel, bundle: GooseSnapshotBundle?, dayISO: String) -> FoodDayState {
        let zoneID = bundle?.timeZone.identifier ?? model.sessionSnapshot().zone.identifier
        if let bundle {
            return presentFoodDay(bundle.foodDay, meals: mealSummaries(from: bundle),
                                  bedtimeSec: bundle.inputs.today.plannedBedtimeEpochSec)
        }
        return FoodDayState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: dayISO,
            zoneID: zoneID,
            source: nil,
            missingReasons: model.loadError.map { [$0] } ?? [],
            mealIds: [],
            energyKcal: nil,
            proteinG: nil,
            goalKcal: nil,
            mealTimesSec: [],
            fedState: [],
            traceEpochSec: [],
            eatenKcal: [],
            burnedKcal: [],
            complete: false,
            undoTokens: []
        )
    }

    static func selectDay(_ iso: String?, in model: GooseAppModel, scope: GooseDateStepper.Scope) {
        guard let iso, let picked = PkLocalDate(iso: iso) else { return }
        scope.select(picked, model)
    }
}

// MARK: - Journal Food Host (DC-P3FBW-002, DC-P3FBW-016, DC-P3FBW-152)

struct FoodDayHostView: View {
    private struct Problem {
        let text: String
        var atRepeat = false
    }

    @Binding var segment: GooseJournalSegment

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.openURL) private var openURL

    @State private var projectedDay: GooseCore.FoodDayProjection?
    @State private var problem: Problem?

    var body: some View {
        let bundle = model.pageBundle
        let dayISO = model.pageDay.description
        let activeDay = FoodBindingSupport.logicalDay(for: model, usePageDay: true)
        // A Journal step can finish the energy read before the page bundle supplies meal names.
        // Join them when rendering so a late bundle replaces the numbered meal placeholders.
        let state: FoodDayState = if let cached = projectedDay, cached.dayISO == dayISO,
                                    cached.generation == Int64(model.sources.modeGeneration) {
            presentFoodDay(cached, meals: FoodBindingSupport.mealSummaries(from: bundle),
                           bedtimeSec: bundle?.inputs.today.plannedBedtimeEpochSec)
        } else {
            FoodBindingSupport.synchronousFoodDayState(model: model, bundle: bundle, dayISO: dayISO)
        }

        let atRepeat = problem?.atRepeat == true && !model.showsPastDay
            && (!state.meals.isEmpty || !state.mealIds.isEmpty)
        let line = problem.map { failure in
            GooseProblemLine(text: failure.text, retry: GooseAction(label: "Try again") {
                self.problem = nil
                model.refresh()
            })
        }
        let page = GooseJournalPage(
            header: JournalHeader.of(model, navigator, strap, openURL),
            tabs: { JournalTabs(segment: $segment) },
            logged: [
                GooseSection(nil) {
                    if !atRepeat { line }
                    GooseScreens.foodDayPage(state, repeatProblem: atRepeat ? line?.id("food.repeat.problem") : nil) { intent in
                        handle(intent, state: state, activeDay: activeDay, bundle: bundle)
                    }
                }
            ],
            undo: {
                if model.showsPastDay, let bundle {
                    GoosePastLogDock(kind: .meal, bundle: bundle) { target in
                        navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .meal))
                    }
                    GooseLogOnTodayAction(identifier: "food.goToToday")
                } else {
                    GooseUndoList()
                }
            },
            related: [relatedSection(activeDay: activeDay, bundle: bundle)]
        )
        ScrollViewReader { scroll in
            page.onChange(of: atRepeat) { _, shown in
                // Journal owns the visible viewport, including the space under the dock.
                if shown { scroll.scrollTo("food.repeat.problem", anchor: .center) }
            }
        }
        .task(id: "\(dayISO)|\(model.shownRevision)|\(model.bundleSerial)") {
            FoodHostDispatcher.shared.onFoodDay = { intent in
                handle(intent, state: state, activeDay: activeDay, bundle: model.pageBundle)
            }
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let pkZone = bundle?.inputs.today.zone.pkZone ?? .timeZone(snap.zone)
            let window = DoseDueSlots.logicalDayWindow(model.pageDay, zone: pkZone)
            do {
                let fresh = try await FoodBindingSupport.withAttachedSession(model: model) { sessionId in
                    let req = FoodDayRequest(
                        generation: Int64(model.sources.modeGeneration),
                        sessionId: sessionId,
                        sourceRevision: Int64(model.shownRevision),
                        nowSec: snap.epochSeconds,
                        dayISO: dayISO,
                        zoneID: snap.zone.identifier,
                        fromSec: window.start,
                        throughSec: window.end
                    )
                    return try await GooseCore.foodDay(req)
                }
                guard !Task.isCancelled else { return }
                projectedDay = fresh
                problem = nil
            } catch is CancellationError {
                return
            } catch {
                // Keep the last valid projection for this day on transient failures.
                problem = Problem(text: GooseAppModel.reason(error))
            }
        }
    }

    private func relatedSection(activeDay: GooseScreenInterfaces.LogicalDay, bundle: GooseSnapshotBundle?) -> GooseSection {
        let entryTarget = bundle.flatMap { model.showsPastDay ? GooseEntryTarget.past($0) : GooseEntryTarget.present($0.mode) }
            ?? .present(model.mode)
        return GooseSection("Explore") {
            GooseListRow(title: "Week", kind: .link()) {
                navigator?.open(.foodWeekDay(day: activeDay, origin: .journal))
            }
            .accessibilityIdentifier("journal.food.week")

            GooseListRow(title: "Energy and plan", kind: .link()) {
                navigator?.open(.foodEnergy(day: activeDay, origin: .journal))
            }
            .accessibilityIdentifier("food.energyAndPlan")

            GooseListRow(title: "Diet plan", kind: .link()) {
                navigator?.open(.dietPlan(day: activeDay, origin: .journal))
            }
            .accessibilityIdentifier("journal.food.plan")

            GooseListRow(title: "Diet quality", kind: .link()) {
                navigator?.open(.dietQuality(day: activeDay, origin: .journal))
            }
            .accessibilityIdentifier("journal.food.quality")

            GooseListRow(title: "Quick note", kind: .link()) {
                navigator?.modal = .conciergeComposer(entryTarget)
            }
            .accessibilityIdentifier("journal.food.quickNote")

            GooseListRow(title: "Food settings", kind: .link()) {
                navigator?.open(.foodSettings(day: activeDay, origin: .journal))
            }
            .accessibilityIdentifier("journal.food.settings")
        }
    }

    private func routeKnownFoodDestination(
        _ rawEntityId: String?,
        activeDay: GooseScreenInterfaces.LogicalDay,
        entryTarget: GooseEntryTarget
    ) -> Bool {
        guard let key = rawEntityId?.trimmingCharacters(in: .whitespacesAndNewlines), !key.isEmpty else {
            return false
        }
        switch key {
        case "food_week", "week":
            navigator?.open(.foodWeekDay(day: activeDay, origin: .journal))
            return true
        case "food_energy", "energy":
            navigator?.open(.foodEnergy(day: activeDay, origin: .journal))
            return true
        case "diet_plan", "plan", "targets":
            navigator?.open(.dietPlan(day: activeDay, origin: .journal))
            return true
        case "diet_quality", "quality":
            navigator?.open(.dietQuality(day: activeDay, origin: .journal))
            return true
        case "food_settings", "settings":
            navigator?.open(.foodSettings(day: activeDay, origin: .journal))
            return true
        case "quick_note":
            navigator?.modal = .conciergeComposer(entryTarget)
            return true
        case "capture":
            navigator?.modal = .capture(GooseCaptureRequest(target: entryTarget, mode: .meal))
            return true
        case "caffeine":
            navigator?.openJournal(.doses)
            return true
        case "day":
            return true
        default:
            return false
        }
    }

    private func handle(
        _ intent: FoodDayIntent,
        state: FoodDayState,
        activeDay: GooseScreenInterfaces.LogicalDay,
        bundle: GooseSnapshotBundle?
    ) {
        let entryTarget = bundle.flatMap { model.showsPastDay ? GooseEntryTarget.past($0) : GooseEntryTarget.present($0.mode) }
            ?? .present(model.mode)
        switch intent.action {
        case .selectDay:
            FoodBindingSupport.selectDay(intent.entityId == "today" ? model.today.description : intent.dayISO, in: model, scope: .page)
        case .selectWindow:
            if !routeKnownFoodDestination(intent.entityId, activeDay: activeDay, entryTarget: entryTarget) {
                navigator?.open(.foodWeekDay(day: activeDay, origin: .journal))
            }
        case .start:
            if !routeKnownFoodDestination(intent.entityId, activeDay: activeDay, entryTarget: entryTarget) {
                navigator?.modal = .capture(GooseCaptureRequest(target: entryTarget, mode: .meal))
            }
        case .openQuickNote:
            navigator?.modal = .conciergeComposer(entryTarget)
        case .openMealDetail:
            if routeKnownFoodDestination(intent.entityId, activeDay: activeDay, entryTarget: entryTarget) { return }
            if let mealId = intent.entityId, !mealId.isEmpty {
                navigator?.open(.mealDetail(mealId: mealId, day: activeDay, origin: .journal))
            }
        case .edit:
            if routeKnownFoodDestination(intent.entityId, activeDay: activeDay, entryTarget: entryTarget) { return }
            if let mealId = intent.entityId, !mealId.isEmpty {
                navigator?.open(.mealEdit(mealId: mealId, expectedRevision: 0, day: activeDay, origin: .journal))
            } else {
                navigator?.modal = .capture(GooseCaptureRequest(target: entryTarget, mode: .meal))
            }
        case .selectItem:
            if routeKnownFoodDestination(intent.entityId, activeDay: activeDay, entryTarget: entryTarget) { return }
            if let mealId = intent.entityId, !mealId.isEmpty {
                navigator?.open(.mealDetail(mealId: mealId, day: activeDay, origin: .journal))
            }
        case .confirm:
            guard !model.isFixtureLaunch else { return }
            let targetMealId = intent.entityId
                ?? intent.operationId.flatMap { $0.hasPrefix("repeat:") ? String($0.dropFirst(7)) : nil }
            guard let mealId = targetMealId, !mealId.isEmpty else { return }
            let targetDayISO = model.today.description
            let opId = intent.operationId ?? "repeat-\(mealId)-\(UUID().uuidString.lowercased())"
            Task {
                do {
                    _ = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                        let req = MealActionRequest(
                            sessionId: sessionId,
                            generation: Int64(model.sources.modeGeneration),
                            dayISO: state.dayISO,
                            zoneID: state.zoneID,
                            operationId: opId,
                            expectedRevision: state.sourceRevision,
                            mealId: mealId,
                            action: .repeatMeal,
                            targetDayISO: targetDayISO
                        )
                        return try await GooseCore.applyMealAction(req)
                    }
                    problem = nil
                    model.refresh()
                } catch is CancellationError {
                    return
                } catch {
                    problem = Problem(text: GooseAppModel.reason(error), atRepeat: true)
                }
            }
        case .delete:
            if let mealId = intent.entityId, !mealId.isEmpty {
                observe(model.deleteFoodMeal(id: mealId, source: bundle?.mode ?? model.mode))
            }
        case .undo:
            guard let token = intent.operationId ?? intent.entityId, state.undoTokens.contains(token) else {
                problem = Problem(text: "This change is no longer available to undo.")
                return
            }
            Task {
                do {
                    guard let operation = try await model.undoable().first(where: { $0.id == token }) else {
                        throw GooseStoreError.undoIsOver
                    }
                    observe(model.undo(operation))
                } catch {
                    problem = Problem(text: GooseAppModel.reason(error))
                }
            }
        case .retry:
            problem = nil
            model.refresh()
        default:
            break
        }
    }

    private func observe(_ write: GooseWrite?) {
        guard let write else {
            problem = Problem(text: "This change could not be started.")
            return
        }
        Task {
            switch await write.value {
            case .saved: problem = nil
            case .partial(let message), .failed(let message): problem = Problem(text: message)
            }
        }
    }
}

// MARK: - Food Capture Sheet Host (DC-P3FBW-005, DC-P3FBW-033, DC-P3FBW-034)

struct FoodCaptureSheetHost: View {
    let target: GooseEntryTarget
    let captureMode: Binding<GooseCaptureMode>?
    @Binding var draft: FoodCaptureSessionDraft

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var projected: FoodCaptureState?
    @State private var history: FoodCaptureHistory?
    @State private var loadedRevision: Int64?
    @State private var refreshHistory = 0
    @State private var pendingCaffeine: FoodCommitRequest?
    @State private var problem: String?
    @State private var saving = false

    private var dayISO: String {
        target.pastDay?.description ?? model.today.description
    }

    // Sample also projects a live bundle. Bind the draft to the actual coordinator
    // behind the sheet, including when the user changes capture modes and returns.
    private var origin: FoodCaptureSessionDraft.Origin {
        .init(session: FoodBindingSupport.sessionId(for: model), generation: model.sources.modeGeneration,
              writer: model.store.admission.generation, day: dayISO)
    }

    private var current: Bool {
        !model.isSwitchingSample && draft.origin == origin && target.zone.identifier == GooseEntryTime.fixedZone(target.source).identifier
    }

    var body: some View {
        let currentState = captureState
        let displayedHistory = history
        // The Food page owns its scroll view, close button and pinned submit/retry action.
        VStack(spacing: 0) {
            kinds.disabled(saving || pendingCaffeine != nil)
            GooseScreens.foodCapturePage(currentState, pastTime: pastTime) { intent in
                handle(intent, state: currentState, displayedHistory: displayedHistory)
            }
        }
        .scrollDismissesKeyboard(.immediately)
        .interactiveDismissDisabled(saving || pendingCaffeine != nil)
        .onAppear { if draft.origin == nil { draft.origin = origin } }
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") {
                    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                }
                .accessibilityIdentifier("entry.keyboardDone")
            }
        }
        .task(id: "\(dayISO)|\(draft.query)|\(draft.onlineConsent)|\(draft.selectedEpochSec ?? 0)|\(model.shownRevision)|\(refreshHistory)") {
            FoodHostDispatcher.shared.onFoodCapture = { handle($0, state: captureState, displayedHistory: history) }
            guard !model.isFixtureLaunch, !saving, pendingCaffeine == nil else { return }
            let snap = model.sessionSnapshot()
            let currentDraft = draft
            let revision = Int64(model.shownRevision)
            do {
                let (fresh, meals) = try await FoodBindingSupport.withAttachedSession(model: model) { sessionId in
                    let req = FoodCaptureRequest(
                        generation: Int64(model.sources.modeGeneration),
                        sessionId: sessionId,
                        sourceRevision: revision,
                        nowSec: snap.epochSeconds,
                        dayISO: dayISO,
                        zoneID: target.zone.identifier,
                        entryId: currentDraft.draftId,
                        consent: currentDraft.onlineConsent,
                        selectedEpochSec: currentDraft.selectedEpochSec,
                        query: currentDraft.query.isEmpty ? nil : currentDraft.query,
                        stagedLineIds: currentDraft.stagedLineIds
                    )
                    let meals = try await GooseCore.foodCaptureHistory(req)
                    return (try await GooseCore.foodCapture(req), meals)
                }
                if !Task.isCancelled, current, revision == Int64(model.shownRevision) {
                    projected = presentFoodCapture(fresh, history: meals)
                    history = meals
                    loadedRevision = revision
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled, !saving, pendingCaffeine == nil {
                    projected = nil
                    history = nil
                    problem = GooseAppModel.reason(error)
                }
            }
        }
    }

    private var pastTime: FoodCapturePastTime? {
        guard let day = target.pastDay else { return nil }
        let instant = draft.pastTime.instant(day: day, zone: target.zone)
        let state = GooseTakenState.resolve(draft.pastTime, day: day, zone: target.zone, refusal: nil)
        let when = instant.map { "\(GooseEntryTime.clock($0.hour, $0.minute)) on \(GooseFormat.fullDay(day))" }
        return FoodCapturePastTime(confirmation: when) {
            GoosePastTakenBlock(day: day, zone: target.zone, draft: $draft.pastTime, state: state,
                                frozen: saving || pendingCaffeine != nil)
        }
    }

    private var captureState: FoodCaptureState {
        let projected = current && loadedRevision == Int64(model.shownRevision)
            && self.projected?.dayISO == dayISO && self.projected?.zoneID == target.zone.identifier
            && self.projected?.generation == Int64(model.sources.modeGeneration) ? self.projected : nil
        var warnings = projected?.warnings ?? []
        if let problem { warnings.insert(problem, at: 0) }
        if saving || model.writing || model.isFixtureLaunch { warnings.append("saving") }
        if pendingCaffeine != nil {
            warnings.append("retry_caffeine:\(draft.caffeineText)")
        }
        if !current { warnings.append("stale_generation") }
        return FoodCaptureState(
            generation: projected?.generation ?? Int64(model.sources.modeGeneration),
            sourceRevision: projected?.sourceRevision ?? Int64(model.shownRevision),
            dayISO: dayISO,
            zoneID: target.zone.identifier,
            source: target.pastDay == nil ? target.source.rawValue : "past_day",
            missingReasons: projected?.missingReasons ?? [],
            draftId: draft.draftId,
            barcode: projected?.barcode,
            requiresConsent: projected?.requiresConsent ?? !draft.onlineConsent,
            canSubmit: projected?.canSubmit == true || draft.hasTypedContent,
            rankedIds: projected?.rankedIds ?? [],
            portionsG: projected?.portionsG ?? draft.grams.map { [$0] } ?? [],
            sources: projected?.sources ?? [],
            warnings: warnings,
            dayKcal: pendingCaffeine == nil ? projected?.dayKcal : nil,
            recentMeals: projected?.recentMeals,
            fields: current ? draft.fields : nil
        )
    }

    @ViewBuilder
    private var kinds: some View {
        if let captureMode {
            GooseChoice(
                options: GooseCaptureMode.allCases.map {
                    GooseChoiceOption(id: "capture.mode.\($0.key)", label: $0.label, enabled: !saving && !model.writing)
                },
                selected: "capture.mode.\(captureMode.wrappedValue.key)"
            ) { id in
                if let next = GooseCaptureMode.allCases.first(where: { id == "capture.mode.\($0.key)" }) {
                    captureMode.wrappedValue = next
                }
            }
        }
    }

    private func handle(_ intent: FoodCaptureIntent, state: FoodCaptureState, displayedHistory: FoodCaptureHistory?) {
        guard !saving else { return }
        if pendingCaffeine != nil {
            if intent.action == .retry { commitCurrentDraft(state: state) }
            if intent.action == .dismiss { dismiss() }
            return
        }
        if let fields = intent.fields { draft.fields = fields }
        draft.applyEncodedPayload(intent.draftId)
        if let selected = intent.selectedEpochSec { draft.selectedEpochSec = selected }
        switch intent.action {
        case .selectItem:
            if let itemId = intent.entityId, !itemId.isEmpty {
                draft.selectedMeal = displayedHistory?.recent.first { "recent:\($0.id)" == itemId }
                draft.selectedFoodId = itemId
                if !draft.stagedLineIds.contains(itemId) {
                    draft.stagedLineIds.append(itemId)
                }
                if let idx = state.rankedIds.firstIndex(of: itemId), state.portionsG.indices.contains(idx), let g = state.portionsG[idx] {
                    draft.grams = g
                }
            }
        case .edit:
            if let entity = intent.entityId {
                if entity.hasPrefix("query:") {
                    draft.query = String(entity.dropFirst("query:".count))
                } else if entity.hasPrefix("kcal:"), let nextKcal = Double(entity.dropFirst("kcal:".count)) {
                    draft.kcal = nextKcal
                }
            }
        case .start:
            if let entity = intent.entityId, entity.hasPrefix("barcode:") {
                draft.query = String(entity.dropFirst("barcode:".count))
            }
        case .openQuickNote:
            navigator?.modal = .conciergeComposer(target)
        case .confirm, .save, .retry:
            if let itemId = intent.entityId, !itemId.isEmpty, draft.selectedFoodId == nil {
                draft.selectedFoodId = itemId
            }
            commitCurrentDraft(state: state)
        case .requestPermission:
            draft.onlineConsent = true
        case .cancel, .dismiss:
            dismiss()
        default:
            break
        }
    }

    private func commitCurrentDraft(state: FoodCaptureState) {
        guard !saving, !model.writing, !model.isFixtureLaunch, current,
              state.generation == Int64(model.sources.modeGeneration) else { return }
        if let pendingCaffeine {
            submit(pendingCaffeine, payload: nil)
            return
        }
        if let selected = draft.fields?.meal, draft.selectedMeal?.id != selected.id {
            problem = "The original meal is unavailable. Choose it again before logging."
            return
        }
        let snap = model.sessionSnapshot()
        let loggedAtSec: Int64
        if let pastDay = target.pastDay {
            guard let resolved = draft.pastTime.instant(day: pastDay, zone: target.zone) else {
                problem = "Choose a valid local time on \(GooseFormat.fullDay(pastDay))."
                return
            }
            if let refusal = model.pastRefusal(resolved, source: target.source) {
                problem = refusal
                return
            }
            loggedAtSec = resolved.epochSec
        } else {
            loggedAtSec = draft.selectedEpochSec ?? snap.epochSeconds
        }

        let draftSnapshot = draft
        let payload = draftSnapshot.resolvedStagingPayload(selectedEpochSec: loggedAtSec)
        let request = FoodCommitRequest(
            sessionId: FoodBindingSupport.sessionId(for: model),
            generation: state.generation,
            dayISO: dayISO,
            zoneID: target.zone.identifier,
            operationId: "meal-commit-\(draftSnapshot.draftId)",
            expectedRevision: state.sourceRevision,
            draftId: draftSnapshot.draftId,
            selectedEpochSec: loggedAtSec
        )
        submit(request, payload: payload, pastDaySavedAtSec: target.pastDay == nil ? nil : snap.epochSeconds)
    }

    private func submit(_ request: FoodCommitRequest, payload: String?, pastDaySavedAtSec: Int64? = nil) {
        let selectedMeal = draft.selectedMeal
        let source = model.mode
        let past = target.pastDay.flatMap { draft.pastTime.instant(day: $0, zone: target.zone) }
        saving = true
        problem = nil
        Task {
            do {
                let receipt = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                    guard sessionId == request.sessionId, Int64(model.sources.modeGeneration) == request.generation,
                          current else { throw GooseWriterAdmission.Refusal.stale }
                    if let payload {
                        try GooseCore.stageFoodCaptureDraft(sessionId: sessionId, draftId: request.draftId, payload: payload,
                                                            pastDaySavedAtSec: pastDaySavedAtSec, recent: selectedMeal)
                    }
                    return try await GooseCore.commitMeal(request)
                }
                guard current, model.mode == source, request.sessionId == FoodBindingSupport.sessionId(for: model),
                      request.draftId == draft.draftId else { throw GooseWriterAdmission.Refusal.stale }
                model.refresh()
                if let pendingDoseId = receipt.pendingDoseId, !pendingDoseId.isEmpty {
                    pendingCaffeine = request
                    saving = false
                } else {
                    // Keep submit disabled through dismissal. A receipt is not another write.
                    model.journal.publishCapturedMeal(receipt, for: request, source: source, past: past)
                    dismiss()
                }
            } catch is CancellationError {
                saving = false
            } catch FoodCoreError.writeRejected("recent_meal_changed") {
                saving = false
                problem = "The original meal changed. Choose it again before logging."
                refreshHistory += 1
            } catch {
                saving = false
                problem = GooseAppModel.reason(error)
            }
        }
    }
}

// MARK: - Quick Note Sheet Host (DC-P3FBW-008, DC-P3FBW-062)

extension QuickNoteState {
    func excluding(_ removedItemIds: Set<String>, revision: Int64? = nil) -> QuickNoteState {
        let base = self
        let keptIndices = base.itemIds.indices.filter { !removedItemIds.contains(base.itemIds[$0]) }
        let keptIds = keptIndices.map { base.itemIds[$0] }
        let keptKinds = keptIndices.compactMap { base.itemKinds.indices.contains($0) ? base.itemKinds[$0] : nil }
        let keptEvidence = keptIndices.compactMap { base.evidenceLabels.indices.contains($0) ? base.evidenceLabels[$0] : nil }
        return QuickNoteState(
            generation: base.generation,
            sourceRevision: revision ?? base.sourceRevision,
            dayISO: base.dayISO,
            zoneID: base.zoneID,
            source: base.source,
            missingReasons: base.missingReasons,
            draftId: base.draftId,
            note: base.note,
            canSubmit: base.canSubmit && !keptIds.isEmpty,
            itemIds: keptIds,
            itemKinds: keptKinds,
            evidenceLabels: keptEvidence
        )
    }

    // Only receipt-confirmed items leave the preview. Missing acknowledgements remain retryable.
    func remaining(after receipt: GooseCore.NoteReceipt) -> QuickNoteState {
        excluding(Set(receipt.actionReceiptIds), revision: receipt.revision)
    }
}

struct QuickNoteSheetHost: View {
    let target: GooseEntryTarget

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var draftId = "note-\(UUID().uuidString.lowercased())"
    @State private var text = ""
    @State private var projected: QuickNoteState?
    @State private var removedItemIds: Set<String> = []
    @State private var retryingPartial = false
    @State private var problem: String?
    @State private var saving = false

    private var dayISO: String {
        target.pastDay?.description ?? model.selectedDay.description
    }

    var body: some View {
        let baseState = projected ?? QuickNoteState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: dayISO,
            zoneID: target.zone.identifier,
            source: target.source.rawValue,
            missingReasons: [],
            draftId: draftId,
            note: text,
            canSubmit: false,
            itemIds: [],
            itemKinds: [],
            evidenceLabels: []
        )
        let state = baseState.excluding(removedItemIds)
        GooseCapturePage(
            title: "Quick note",
            dismiss: { dismiss() },
            settings: {
                GooseScreens.quickNotePage(state) { intent in
                    handle(intent, state: state)
                }
                .disabled(saving || retryingPartial)
            },
            footer: {
                GooseSheetFooter(
                    lines: [],
                    problem: problem,
                    buttons: [
                        GooseSheetButton(
                            action: GooseAction(
                                label: saving ? "Saving…" : (retryingPartial ? "Retry unsaved items" : "Confirm"),
                                enabled: !saving && !model.writing && state.canSubmit,
                                run: { confirm(state) }
                            ),
                            kind: .main,
                            identifier: "quickNote.confirm"
                        )
                    ],
                    working: saving
                )
            }
        )
        .interactiveDismissDisabled(saving)
        .task(id: draftId) {
            FoodHostDispatcher.shared.onQuickNote = { handle($0, state: state) }
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            guard !retryingPartial else { return }
            let currentText = text
            let currentDraftId = draftId
            do {
                let fresh = try await FoodBindingSupport.withAttachedSession(model: model) { sessionId in
                    let req = QuickNoteRequest(
                        generation: Int64(model.sources.modeGeneration),
                        sessionId: sessionId,
                        sourceRevision: Int64(model.shownRevision),
                        nowSec: snap.epochSeconds,
                        dayISO: dayISO,
                        zoneID: target.zone.identifier,
                        draftId: currentDraftId,
                        captureEpochSec: snap.epochSeconds,
                        text: currentText.isEmpty ? nil : currentText,
                        attachmentId: nil
                    )
                    return try await GooseCore.quickNote(req)
                }
                if !Task.isCancelled {
                    projected = presentQuickNote(fresh)
                }
            } catch is CancellationError {
                return
            } catch {
                if !Task.isCancelled {
                    problem = GooseAppModel.reason(error)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("sheet.conciergeComposer")
    }

    private func handle(_ intent: QuickNoteIntent, state: QuickNoteState) {
        guard !saving, !retryingPartial else { return }
        switch intent.action {
        case .edit:
            if intent.entityId != "focus_input", let updated = intent.draftId, updated != text {
                text = updated
                draftId = "note-\(UUID().uuidString.lowercased())"
                projected = nil
                removedItemIds.removeAll()
                problem = nil
            }
        case .delete:
            if let itemId = intent.entityId, !itemId.isEmpty {
                removedItemIds.insert(itemId)
            }
        case .confirm, .save:
            confirm(state)
        case .openQuickNote, .start:
            navigator?.modal = .capture(GooseCaptureRequest(target: target, mode: .meal))
        case .cancel, .dismiss:
            dismiss()
        default:
            break
        }
    }

    private func confirm(_ state: QuickNoteState) {
        guard !saving, !model.isFixtureLaunch else { return }
        guard let preview = projected, preview.canSubmit, state.draftId == draftId,
              preview.draftId == draftId, preview.dayISO == dayISO,
              preview.generation == Int64(model.sources.modeGeneration) else {
            problem = "Review this note again before saving."
            return
        }
        let submitted = preview.excluding(removedItemIds)
        let retainedIds = submitted.itemIds
        guard !retainedIds.isEmpty else {
            problem = "Keep at least one reviewed item before confirming."
            return
        }
        saving = true
        problem = nil
        let opId = "note-commit-\(UUID().uuidString.lowercased())"
        let activeDraftId = draftId
        let expectedRev = submitted.sourceRevision
        let targetZoneID = target.zone.identifier
        let targetDay = dayISO
        Task {
            do {
                let receipt = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                    let req = NoteCommitRequest(
                        sessionId: sessionId,
                        generation: Int64(model.sources.modeGeneration),
                        dayISO: targetDay,
                        zoneID: targetZoneID,
                        operationId: opId,
                        expectedRevision: expectedRev,
                        draftId: activeDraftId,
                        confirmedItemIds: retainedIds
                    )
                    return try await GooseCore.confirmNote(req)
                }
                let remaining = submitted.remaining(after: receipt)
                projected = remaining
                saving = false
                if remaining.itemIds.isEmpty {
                    dismiss()
                } else {
                    retryingPartial = true
                    problem = "Only the unsaved items are shown. Retry to finish saving them."
                }
                model.refresh()
            } catch is CancellationError {
                saving = false
            } catch {
                saving = false
                problem = GooseAppModel.reason(error)
            }
        }
    }
}

// MARK: - Food Week Analysis Host (DC-P3FBW-112, DC-P3FBW-153)

/// Paging and column selection are local to the pushed Week. Only opening a day row
/// changes the Journal page. A column highlight is not part of the data request.
struct FoodWeekNavigation {
    struct Window: Equatable, Sendable {
        let anchor: PkLocalDate
        let today: PkLocalDate
        let calendarWeek: Bool
        let days: [String]
        let zoneID: String

        var openDayISO: String? { days.contains(today.description) ? today.description : nil }
    }

    private var pagedDay: PkLocalDate?
    private var calendarWeek = false
    private(set) var highlightedDay: String?

    func window(initial: PkLocalDate, clock: GooseClock.Snapshot) -> Window {
        let today = clock.logicalDate
        let anchor = min(pagedDay ?? initial, today)
        let days = FoodLog.weekWindow(shown: anchor.description, today: today.description,
                                      calendarWeek: calendarWeek, calendar: clock.calendar)
        return Window(anchor: anchor, today: today, calendarWeek: calendarWeek, days: days,
                      zoneID: clock.zone.identifier)
    }

    @MainActor
    mutating func handle(_ intent: FoodWeekIntent, window: Window, origin: RouteOrigin,
                         model: GooseAppModel, navigator: GooseNavigator?, dismiss: () -> Void) {
        guard intent.generation == Int64(model.sources.modeGeneration) else { return }
        switch intent.action {
        case .selectWindow:
            guard intent.entityId == "calendar" || intent.entityId == "rolling" else { return }
            let next = intent.entityId == "calendar"
            guard next != calendarWeek else { return }
            calendarWeek = next
            highlightedDay = nil
        case .selectDay where intent.entityId == "previous_week" || intent.entityId == "next_week":
            let forward = intent.entityId == "next_week"
            guard !forward || window.openDayISO == nil else { return }
            let shifted = window.anchor.plusDays(forward ? 7 : -7)
            guard PkLocalDate.validEpochDayRange.contains(shifted.epochDay) else { return }
            pagedDay = min(shifted, window.today)
            highlightedDay = nil
        case .selectDay:
            guard let iso = intent.dayISO ?? intent.entityId, window.days.contains(iso),
                  iso <= window.today.description else { return }
            if intent.entityId == "highlight_day" {
                highlightedDay = iso
            } else if intent.entityId == nil || intent.entityId == iso {
                FoodBindingSupport.selectDay(iso, in: model, scope: .page)
                navigator?.openJournal(.food)
            }
        case .selectItem:
            let iso = intent.dayISO ?? highlightedDay ?? window.anchor.description
            guard window.days.contains(iso), iso <= window.today.description,
                  let day = GooseScreenInterfaces.LogicalDay.parse(isoDate: iso) else { return }
            switch intent.entityId {
            case "food_energy": navigator?.open(.foodEnergy(day: day, origin: origin))
            case "diet_plan": navigator?.open(.dietPlan(day: day, origin: origin))
            case "diet_quality": navigator?.open(.dietQuality(day: day, origin: origin))
            default: break
            }
        case .back, .dismiss: dismiss()
        case .retry: model.refresh()
        default: break
        }
    }
}

struct FoodWeekHostView: View {
    var initialDay: GooseScreenInterfaces.LogicalDay? = nil
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    private struct ReadKey: Equatable, Sendable {
        let window: FoodWeekNavigation.Window
        let generation: Int64
        let revision: Int64
        let bundleSerial: Int
    }

    @State private var navigation = FoodWeekNavigation()
    @State private var loaded: (key: ReadKey, projection: FoodWeekProjection)?

    var body: some View {
        let clock = model.sessionSnapshot()
        let initial = initialDay.flatMap { PkLocalDate(iso: $0.isoDate) } ?? model.pageDay
        let window = navigation.window(initial: initial, clock: clock)
        let key = ReadKey(window: window, generation: Int64(model.sources.modeGeneration),
                          revision: Int64(model.shownRevision), bundleSerial: model.bundleSerial)
        let state = loaded.flatMap {
            $0.key == key ? presentFoodWeek($0.projection, highlightedDay: navigation.highlightedDay) : nil
        } ?? fallbackState(window: window, clock: clock)
        GooseAnalysisPage(
            header: GooseHeader(
                title: "Food week",
                back: GooseAction(label: "Back") { dismiss() }
            ),
            plots: {
                GooseScreens.foodWeekPage(state) { handle($0, in: window) }
            }
        )
        .task(id: key) {
            guard key.generation == Int64(model.sources.modeGeneration), !Task.isCancelled else { return }
            FoodHostDispatcher.shared.onFoodWeek = { handle($0, in: window) }
            guard !model.isFixtureLaunch else { return }
            // Returning from a related page can reuse a closed week. Refresh a live cutoff
            // if the clock moved while Week was off screen.
            if let loaded, loaded.key == key,
               window.openDayISO == nil || loaded.projection.cutoffSec == clock.epochSeconds { return }
            if let fresh = try? await FoodBindingSupport.withAttachedSession(model: model, { sessionId in
                let req = FoodWeekRequest(
                    generation: key.generation,
                    sessionId: sessionId,
                    sourceRevision: key.revision,
                    nowSec: clock.epochSeconds,
                    dayISO: window.anchor.description,
                    zoneID: window.zoneID,
                    calendarWeek: window.calendarWeek
                )
                return try await GooseCore.foodWeek(req)
            }), !Task.isCancelled {
                loaded = (key, fresh)
            }
        }
    }

    private func fallbackState(window: FoodWeekNavigation.Window, clock: GooseClock.Snapshot) -> FoodWeekState {
        let bundle = model.pageBundle ?? model.selectedBundle
        let days = window.days
        let now = clock.epochSeconds
        let entries = bundle?.inputs.weekFood.filter { $0.loggedAtEpochSec <= now } ?? []
        let byDay = Dictionary(grouping: entries) { entry in
            DoseDueSlots.logicalDay(nowSec: entry.loggedAtEpochSec, zone: .timeZone(clock.zone)).description
        }
        let kcals: [Double?] = days.map { day in
            guard let list = byDay[day], !list.isEmpty else { return nil }
            return list.reduce(0) { $0 + $1.kcal }
        }
        let measured = kcals.compactMap { $0 }
        return FoodWeekState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: navigation.highlightedDay ?? window.anchor.description,
            zoneID: window.zoneID,
            source: window.calendarWeek ? "calendar" : "rolling",
            missingReasons: [],
            days: days,
            kcal: kcals,
            measuredDays: Int32(measured.count),
            meanKcal: measured.isEmpty ? nil : measured.reduce(0, +) / Double(measured.count),
            openDayISO: window.openDayISO,
            cutoffSec: window.openDayISO == nil ? nil : now,
            burnKcal: Array(repeating: nil, count: days.count),
            targetsKcal: days.map { $0 == bundle?.foodDay.dayISO ? bundle?.foodDay.goalKcal : nil },
            complete: kcals.map { $0 != nil }
        )
    }

    private func handle(_ intent: FoodWeekIntent, in window: FoodWeekNavigation.Window) {
        navigation.handle(intent, window: window, origin: origin, model: model, navigator: navigator) { dismiss() }
    }
}

// MARK: - Food Energy Analysis Host (DC-P3FBW-115, DC-P3FBW-154, DC-P3FBW-155)

struct FoodEnergyHostView: View {
    var initialDay: GooseScreenInterfaces.LogicalDay? = nil
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var selectedDayISO: String?
    private struct ReadKey: Equatable, Sendable {
        let session: String
        let generation: Int64
        let revision: Int64
        let serial: Int
        let zone: String
        let today: String
        let day: String
        let period: FoodEnergyPeriod
    }

    @State private var period = FoodEnergyPeriod.day
    @State private var loaded: (key: ReadKey, day: FoodEnergyState, history: FoodWeekState?)?
    @State private var failed: ReadKey?

    private var activeDay: GooseScreenInterfaces.LogicalDay {
        if let selectedDayISO, let parsed = GooseScreenInterfaces.LogicalDay.parse(isoDate: selectedDayISO) {
            return parsed
        }
        return FoodBindingSupport.logicalDay(for: model, explicit: initialDay, usePageDay: true)
    }

    private func readKey(_ clock: GooseClock.Snapshot) -> ReadKey {
        ReadKey(session: FoodBindingSupport.sessionId(for: model), generation: Int64(model.sources.modeGeneration),
                revision: Int64(model.shownRevision), serial: model.bundleSerial, zone: clock.zone.identifier,
                today: clock.logicalDate.description, day: activeDay.isoDate, period: period)
    }

    var body: some View {
        let clock = model.sessionSnapshot()
        let key = readKey(clock)
        let current = loaded.flatMap { $0.key == key ? $0 : nil }
        let state = current?.day ?? fallbackState
        GooseAnalysisPage(
            header: GooseHeader(
                title: "Energy",
                back: GooseAction(label: "Back") { dismiss() }
            ),
            plots: {
                GooseScreens.foodEnergyPage(state, period: period, history: current?.history,
                                            unavailable: failed == key || model.isFixtureLaunch) { intent in
                    handle(intent)
                }
            },
            related: [
                GooseSection("Plan and quality") {
                    GooseListRow(title: "Diet plan", kind: .link()) {
                        navigator?.open(.dietPlan(day: activeDay, origin: origin))
                    }
                    GooseListRow(title: "Diet quality", kind: .link()) {
                        navigator?.open(.dietQuality(day: activeDay, origin: origin))
                    }
                    GooseListRow(title: "Food settings", kind: .link()) {
                        navigator?.open(.foodSettings(day: activeDay, origin: origin))
                    }
                    GooseListRow(title: "Profile", kind: .link()) {
                        navigator?.open(.profile)
                    }
                }
            ]
        )
        .task(id: key) {
            guard !Task.isCancelled, key == readKey(model.sessionSnapshot()) else { return }
            FoodHostDispatcher.shared.onFoodEnergy = { handle($0) }
            guard !model.isFixtureLaunch else { return }
            failed = nil
            do {
                let (day, series) = try await FoodBindingSupport.withAttachedSession(model: model) { sessionId in
                    guard sessionId == key.session else { throw CancellationError() }
                    let request = FoodEnergyRequest(
                        generation: key.generation, sessionId: sessionId, sourceRevision: key.revision,
                        nowSec: clock.epochSeconds, dayISO: key.day, zoneID: key.zone,
                        profileId: "default", comparisonDayISO: nil
                    )
                    let day = try await GooseCore.foodEnergy(request)
                    try Task.checkCancellation()
                    var history: FoodWeekProjection?
                    if let count = key.period.historyDays {
                        history = try await GooseCore.foodEnergyHistory(request, days: count)
                    }
                    return (day, history)
                }
                guard !Task.isCancelled, key == readKey(model.sessionSnapshot()) else { return }
                loaded = (key, presentFoodEnergy(day, bedtimeSec: model.pageBundle?.inputs.today.plannedBedtimeEpochSec),
                          series.map { presentFoodWeek($0) })
            } catch {
                guard !Task.isCancelled, key == readKey(model.sessionSnapshot()) else { return }
                loaded = nil
                failed = key
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.foodEnergyAndPlan")
    }

    private var fallbackState: FoodEnergyState {
        let bundle = (model.pageBundle ?? model.selectedBundle).flatMap {
            $0.mode == model.mode && ($0.storesId == nil || $0.storesId == model.store.id) ? $0 : nil
        }
        let foodDay = bundle?.foodDay.dayISO == activeDay.isoDate ? bundle?.foodDay : nil
        let consumed = foodDay?.energyKcal
        let expended = foodDay?.burnedThroughNowKcal
        let balance: Double? = if let consumed, let expended { consumed - expended } else { nil }
        return FoodEnergyState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: activeDay.isoDate,
            zoneID: bundle?.timeZone.identifier ?? model.sessionSnapshot().zone.identifier,
            source: foodDay?.source,
            missingReasons: foodDay?.missingReasons ?? [],
            consumedKcal: consumed,
            expendedKcal: expended,
            balanceKcal: balance,
            rate: nil,
            measuredKcal: nil,
            predictedKcal: nil,
            coverage: nil,
            window: foodChartWindow(foodDay?.window, bedtimeSec: bundle?.inputs.today.plannedBedtimeEpochSec),
            traceEpochSec: foodDay?.traceEpochSec,
            eatenKcal: foodDay?.eatenKcal,
            burnedKcal: foodDay?.burnedKcal,
            assumptions: [],
            bands: []
        )
    }

    private func handle(_ intent: FoodEnergyIntent) {
        guard intent.generation == Int64(model.sources.modeGeneration) else { return }
        switch intent.action {
        case .selectWindow:
            guard intent.dayISO == activeDay.isoDate, let id = intent.entityId,
                  let next = FoodEnergyPeriod(rawValue: id) else { return }
            period = next
        case .selectDay:
            let today = model.sessionSnapshot().logicalDate.description
            guard let iso = (intent.entityId == "today" ? today : intent.dayISO),
                  GooseScreenInterfaces.LogicalDay.parse(isoDate: iso) != nil, iso <= today else { return }
            selectedDayISO = iso
            FoodBindingSupport.selectDay(iso, in: model, scope: .page)
        case .selectItem, .edit:
            switch intent.entityId {
            case "food_week": navigator?.open(.foodWeekDay(day: activeDay, origin: origin))
            case "diet_plan", "plan": navigator?.open(.dietPlan(day: activeDay, origin: origin))
            case "diet_quality", "quality": navigator?.open(.dietQuality(day: activeDay, origin: origin))
            case "food_settings", "settings": navigator?.open(.foodSettings(day: activeDay, origin: origin))
            case "profile": navigator?.open(.profile)
            default: navigator?.open(.dietPlan(day: activeDay, origin: origin))
            }
        case .back, .dismiss:
            dismiss()
        case .retry:
            model.refresh()
        default:
            break
        }
    }
}

// MARK: - Diet Plan, Diet Quality, Food Settings, Meal Detail & Meal Edit Hosts

struct DietPlanHostView: View {
    let day: GooseScreenInterfaces.LogicalDay
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model

    var body: some View {
        DietPlanSessionView(day: day, origin: origin)
            .id("\(model.store.id)|\(model.sources.modeGeneration)|\(day.isoDate)|\(model.sessionSnapshot().zone.identifier)")
    }
}

private struct DietPlanSessionView: View {
    let day: GooseScreenInterfaces.LogicalDay
    let origin: RouteOrigin

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var projected: DietPlanState?
    @State private var problem: String?
    @State private var saving: String?
    @State private var confirmed: String?
    @State private var weightFailure: (id: String, reason: String)?
    @State private var refreshTick = 0

    var body: some View {
        let generation = Int64(model.sources.modeGeneration)
        let session = FoodBindingSupport.sessionId(for: model)
        let zone = model.sessionSnapshot().zone.identifier
        let current = projected.flatMap {
            $0.generation == generation && $0.zoneID == zone && $0.dayISO == day.isoDate ? $0 : nil
        }
        let state = current ?? DietPlanState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: day.isoDate,
            zoneID: model.sessionSnapshot().zone.identifier,
            source: model.mode.rawValue,
            missingReasons: [],
            revision: Int64(model.shownRevision),
            targetKcal: (model.pageBundle ?? model.selectedBundle)?.foodDay.goalKcal,
            changePending: false,
            advice: [],
            trainingGoals: [],
            weighInsKg: [(model.pageBundle ?? model.selectedBundle)?.inputs.weightKg].compactMap { $0 },
            weeklyChangeKg: nil
        )
        ScrollViewReader { scroll in
            GooseDetailPage(
                header: GooseHeader(title: "Diet plan", back: GooseAction(label: "Back") { dismiss() }),
                figure: {
                    if let problem {
                        GooseProblemLine(text: problem, retry: nil)
                    }
                    if current != nil || model.isFixtureLaunch {
                        GooseScreens.dietPlanPage(state, saving: saving != nil, confirmed: confirmed,
                                                  weightFailure: weightFailure, pageScroll: scroll) { intent in
                            handle(intent, state: state)
                        }
                    } else if problem == nil {
                        ProgressView()
                    }
                }
            )
        }
        .task(id: "\(session)|\(generation)|\(day.isoDate)|\(zone)|\(model.shownRevision)|\(refreshTick)") {
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let dayISO = day.isoDate
            let currentRev = state.revision
            do {
                let fresh = try await FoodBindingSupport.withAttachedSession(model: model) { sessionId in
                    try await GooseCore.dietPlan(DietPlanRequest(
                        generation: generation, sessionId: sessionId, sourceRevision: Int64(model.shownRevision),
                        nowSec: snap.epochSeconds, dayISO: dayISO, zoneID: snap.zone.identifier,
                        personId: "default", planRevision: currentRev, burnBasis: "measured", trainingDays: []
                    ))
                }
                guard !Task.isCancelled, generation == Int64(model.sources.modeGeneration),
                      session == FoodBindingSupport.sessionId(for: model) else { return }
                let updated = presentDietPlan(fresh)
                if current == nil { problem = nil }
                projected = updated
                FoodHostDispatcher.shared.onDietPlan = { handle($0, state: updated) }
            } catch {
                if !Task.isCancelled, current == nil { problem = GooseAppModel.reason(error) }
            }
        }
    }

    private func resolvePlanDraftPayload(_ intent: DietPlanIntent) -> String? {
        if intent.entityId == "weekly_advice" {
            switch intent.action {
            case .confirm, .save: return "weekly_advice:confirm"
            case .cancel: return "weekly_advice:cancel"
            default: break
            }
        }
        if intent.action == .delete || intent.entityId == "end_plan" {
            return "end_plan"
        }
        if intent.entityId == "weigh_in" {
            if let raw = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
                return raw.hasPrefix("weight_kg=") ? raw : "weight_kg=\(raw)"
            }
            return nil
        }
        if let raw = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
            return raw
        }
        return nil
    }

    private func handle(_ intent: DietPlanIntent, state: DietPlanState) {
        switch intent.action {
        case .edit:
            if intent.entityId == "profile" {
                navigator?.open(.profile)
            }
        case .selectItem:
            switch intent.entityId {
            case "food_energy", "energy":
                navigator?.open(.foodEnergy(day: day, origin: origin))
            case "food_settings", "settings":
                navigator?.open(.foodSettings(day: day, origin: origin))
            case "profile":
                navigator?.open(.profile)
            default:
                break
            }
        case .save, .confirm, .delete, .cancel:
            if intent.action == .cancel && intent.entityId != "weekly_advice" {
                dismiss()
                return
            }
            guard !model.isFixtureLaunch, saving == nil, intent.generation == state.generation,
                  state.generation == Int64(model.sources.modeGeneration),
                  state.dayISO == day.isoDate, state.zoneID == model.sessionSnapshot().zone.identifier else { return }
            guard let draftPayload = resolvePlanDraftPayload(intent) else {
                problem = "Invalid diet plan change."
                return
            }
            let opId = intent.operationId ?? "plan-\(UUID().uuidString.lowercased())"
            guard opId != confirmed else { return }
            let session = FoodBindingSupport.sessionId(for: model)
            let dayISO = day.isoDate
            let zoneID = state.zoneID
            let expectedRev = state.revision
            let burnRev = state.sourceRevision
            problem = nil
            saving = opId
            if intent.entityId == "weigh_in" { weightFailure = nil }
            Task {
                defer { if saving == opId { saving = nil } }
                do {
                    let receipt = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                        guard sessionId == session, state.generation == Int64(model.sources.modeGeneration) else {
                            throw GooseWriterAdmission.Refusal.stale
                        }
                        let change = PlanChange(
                            sessionId: sessionId,
                            generation: state.generation,
                            dayISO: dayISO,
                            zoneID: zoneID,
                            operationId: opId,
                            expectedRevision: expectedRev,
                            draftId: draftPayload,
                            burnRevision: burnRev
                        )
                        return try await GooseCore.saveDietPlan(change)
                    }
                    guard session == FoodBindingSupport.sessionId(for: model), saving == opId,
                          receipt.generation == Int64(model.sources.modeGeneration), receipt.operationId == opId else { return }
                    confirmed = opId
                    refreshTick += 1
                    model.refresh()
                } catch is CancellationError {
                    return
                } catch {
                    guard session == FoodBindingSupport.sessionId(for: model),
                          state.generation == Int64(model.sources.modeGeneration) else { return }
                    if intent.entityId == "weigh_in" {
                        weightFailure = (opId, GooseAppModel.reason(error))
                    } else {
                        problem = GooseAppModel.reason(error)
                    }
                }
            }
        case .back, .dismiss:
            dismiss()
        case .retry:
            problem = nil
            refreshTick += 1
            model.refresh()
        default:
            break
        }
    }
}

struct DietQualityHostView: View {
    let day: GooseScreenInterfaces.LogicalDay
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    private struct Scope: Equatable, Sendable {
        let session, day, today, zone: String
        let generation, revision: Int64
    }
    private struct Request: Equatable, Sendable {
        let scope: Scope
        let span: Int32
        let retry: Int
    }

    @State private var loaded: (scope: Scope, state: DietQualityState)?
    @State private var failed: Request?
    @State private var span: Int32 = 7
    @State private var retry = 0

    private func request(_ clock: GooseClock.Snapshot) -> Request {
        let scope = Scope(session: FoodBindingSupport.sessionId(for: model), day: day.isoDate,
                          today: clock.logicalDate.description, zone: clock.zone.identifier,
                          generation: Int64(model.sources.modeGeneration), revision: Int64(model.shownRevision))
        return Request(scope: scope, span: span, retry: retry)
    }

    var body: some View {
        let clock = model.sessionSnapshot()
        let key = request(clock)
        let scope = key.scope
        GooseDetailPage(
            header: GooseHeader(title: "Diet quality", back: GooseAction(label: "Back") { dismiss() }),
            figure: {
                if failed == key || model.isFixtureLaunch {
                    Text("Harvard AHEI-2010 · Food log · 7 days ending \(scope.day)")
                    GooseProblemLine(text: "Diet quality is unavailable.", retry: GooseAction(label: "Retry") { retry += 1 })
                } else if let loaded, loaded.scope == scope {
                    // The selected label and amounts change together, without remounting the form.
                    GooseScreens.dietQualityPage(loaded.state) { handle($0) }
                } else {
                    ProgressView()
                }
            }
        )
        .task(id: key) {
            guard !Task.isCancelled, !model.isFixtureLaunch else { return }
            FoodHostDispatcher.shared.onDietQuality = { handle($0) }
            do {
                let fresh = try await FoodBindingSupport.withAttachedSession(model: model) { session in
                    guard session == scope.session else { throw GooseWriterAdmission.Refusal.stale }
                    return try await GooseCore.dietQuality(DietQualityRequest(
                        generation: scope.generation, sessionId: session, sourceRevision: scope.revision,
                        nowSec: clock.epochSeconds, dayISO: scope.day, zoneID: scope.zone,
                        sexCode: nil, scoreKey: "ahei2010", nutrientDays: key.span
                    ))
                }
                guard !Task.isCancelled, key == request(model.sessionSnapshot()) else { return }
                failed = nil
                loaded = (scope, presentDietQuality(fresh))
            } catch {
                guard !Task.isCancelled, key == request(model.sessionSnapshot()) else { return }
                failed = key
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.dietQuality")
    }

    private func handle(_ intent: DietQualityIntent) {
        guard intent.generation == Int64(model.sources.modeGeneration) else { return }
        switch intent.action {
        case .back, .dismiss: dismiss()
        case .retry: retry += 1
        case .selectWindow:
            guard intent.dayISO == loaded?.state.dayISO else { return }
            if intent.entityId == "1d" { span = 1 }
            if intent.entityId == "7d" { span = 7 }
        default: break
        }
    }
}

struct FoodSettingsHostView: View {
    let day: GooseScreenInterfaces.LogicalDay
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var projected: FoodSettingsState?
    @State private var problem: String?
    @State private var refreshTick = 0

    var body: some View {
        let state = projected ?? FoodSettingsState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: day.isoDate,
            zoneID: model.sessionSnapshot().zone.identifier,
            source: model.mode.rawValue,
            missingReasons: [],
            consent: model.consentAccepted,
            metric: true,
            revision: Int64(model.shownRevision),
            packCounts: [],
            countries: [],
            pinnedNutrients: [],
            online: false,
            estimates: false,
            writeBack: false
        )
        GooseSettingsPage(
            header: GooseHeader(title: "Food settings", back: GooseAction(label: "Back") { dismiss() }),
            sections: [
                GooseSection(nil) {
                    if let problem {
                        GooseProblemLine(text: problem, retry: nil)
                    }
                    GooseScreens.foodSettingsPage(state) { intent in
                        handle(intent, state: state)
                    }
                }
            ]
        )
        .task(id: "\(day.isoDate)|\(model.shownRevision)|\(refreshTick)") {
            FoodHostDispatcher.shared.onFoodSettings = { handle($0, state: state) }
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let dayISO = day.isoDate
            let healthAuthorized = model.healthStatus == .available
            if let fresh = try? await FoodBindingSupport.withAttachedSession(model: model, { sessionId in
                let req = FoodSettingsRequest(
                    generation: Int64(model.sources.modeGeneration),
                    sessionId: sessionId,
                    sourceRevision: Int64(model.shownRevision),
                    nowSec: snap.epochSeconds,
                    dayISO: dayISO,
                    zoneID: snap.zone.identifier,
                    localeId: Locale.current.identifier,
                    capabilities: ["healthkit"],
                    granted: [healthAuthorized]
                )
                return try await GooseCore.foodSettings(req)
            }), !Task.isCancelled {
                projected = presentFoodSettings(fresh)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.foodSettings")
    }

    private func formatSettingDraft(_ intent: FoodSettingsIntent, state: FoodSettingsState) -> String? {
        let rawDraft = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines)
        let rawKey = intent.entityId?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let rawDraft, rawDraft.contains("=") {
            return rawDraft
        }
        guard let key = rawKey, !key.isEmpty else { return nil }
        if let rawDraft, !rawDraft.isEmpty {
            return "\(key)=\(rawDraft)"
        }
        if key == "pinned_nutrients" {
            return "pinned_nutrients=\(state.pinnedNutrients.joined(separator: ","))"
        }
        if intent.action == .requestPermission {
            return "\(key)=true"
        }
        if intent.action == .revoke {
            return "\(key)=false"
        }
        return nil
    }

    private func handle(_ intent: FoodSettingsIntent, state: FoodSettingsState) {
        switch intent.action {
        case .selectItem:
            switch intent.entityId {
            case "diet_plan", "plan":
                navigator?.open(.dietPlan(day: day, origin: origin))
            case "apple_health", "data_sources":
                navigator?.open(.privacyHealthData)
            default:
                break
            }
        case .start:
            if intent.entityId == "import_nutrition_file" {
                navigator?.open(.privacyHealthData)
            }
        case .save, .confirm, .edit, .requestPermission, .revoke:
            guard !model.isFixtureLaunch else { return }
            guard let formattedDraft = formatSettingDraft(intent, state: state) else {
                problem = "Choose a valid food setting."
                return
            }
            let opId = intent.operationId ?? "food-setting-\(UUID().uuidString.lowercased())"
            let dayISO = day.isoDate
            let zoneID = state.zoneID
            let expectedRev = state.revision
            problem = nil
            Task {
                do {
                    _ = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                        let change = FoodSettingChange(
                            sessionId: sessionId,
                            generation: Int64(model.sources.modeGeneration),
                            dayISO: dayISO,
                            zoneID: zoneID,
                            operationId: opId,
                            expectedRevision: expectedRev,
                            draftId: formattedDraft
                        )
                        return try await GooseCore.applyFoodSetting(change)
                    }
                    refreshTick += 1
                    model.refresh()
                } catch is CancellationError {
                    return
                } catch {
                    problem = GooseAppModel.reason(error)
                }
            }
        case .retry:
            problem = nil
            refreshTick += 1
            model.refresh()
        case .back, .dismiss:
            dismiss()
        default:
            break
        }
    }
}

struct MealDetailHostView: View {
    let mealId: String
    let day: GooseScreenInterfaces.LogicalDay
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var projected: MealDetailState?
    @State private var canUndoDelete = true
    @State private var problem: String?

    var body: some View {
        let bundle = model.pageBundle ?? model.selectedBundle
        let entry = bundle?.inputs.foodDay.entries.first(where: { $0.id == mealId })
        let state = projected ?? MealDetailState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: day.isoDate,
            zoneID: bundle?.timeZone.identifier ?? model.sessionSnapshot().zone.identifier,
            source: bundle?.mode.rawValue,
            missingReasons: [],
            mealId: mealId,
            title: entry?.name ?? "Meal",
            kcal: entry?.kcal,
            proteinG: entry?.proteinG,
            entryIds: entry.map { [$0.id] } ?? [],
            historyIds: [],
            channels: [entry?.proteinG, entry?.carbsG, entry?.fatG].map { $0 },
            capabilities: canUndoDelete ? ["edit", "delete", "undo", "recipe", "repeat"] : ["edit", "delete", "recipe", "repeat"]
        )
        GooseDetailPage(
            header: GooseHeader(title: state.title, back: GooseAction(label: "Back") { dismiss() }),
            figure: {
                if let problem {
                    GooseProblemLine(text: problem, retry: nil)
                }
                GooseScreens.mealDetailPage(state) { intent in
                    handle(intent, state: state, bundle: bundle)
                }
            }
        )
        .task(id: "\(mealId)|\(day.isoDate)|\(model.shownRevision)") {
            FoodHostDispatcher.shared.onMealDetail = { handle($0, state: state, bundle: bundle) }
            canUndoDelete = await model.canUndoMealDelete(source: bundle?.mode ?? model.mode)
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let dayISO = day.isoDate
            let targetMealId = mealId
            if let fresh = try? await FoodBindingSupport.withAttachedSession(model: model, { sessionId in
                let req = MealDetailRequest(
                    generation: Int64(model.sources.modeGeneration),
                    sessionId: sessionId,
                    sourceRevision: Int64(model.shownRevision),
                    nowSec: snap.epochSeconds,
                    dayISO: dayISO,
                    zoneID: snap.zone.identifier,
                    mealId: targetMealId,
                    itemId: nil
                )
                return try await GooseCore.mealDetail(req)
            }), !Task.isCancelled {
                projected = presentMealDetail(fresh)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.mealDetail")
    }

    private func handle(_ intent: MealDetailIntent, state: MealDetailState, bundle: GooseSnapshotBundle?) {
        let source = bundle?.mode ?? model.mode
        switch intent.action {
        case .edit:
            navigator?.open(.mealEdit(mealId: mealId, expectedRevision: state.sourceRevision, day: day, origin: origin))
        case .delete:
            guard let write = model.deleteFoodMeal(id: mealId, source: source) else {
                problem = "This meal could not be removed."
                return
            }
            Task {
                switch await write.value {
                case .saved: dismiss()
                case .partial(let message), .failed(let message): problem = message
                }
            }
        case .save:
            guard let write = model.saveFoodRecipe(mealId: mealId, entryIds: state.entryIds, expectedRevision: nil, source: source) else {
                problem = "This recipe could not be saved."
                return
            }
            Task {
                switch await write.value {
                case .saved: problem = nil
                case .partial(let message), .failed(let message): problem = message
                }
            }
        case .confirm:
            guard !model.isFixtureLaunch else { return }
            let opId = intent.operationId ?? "meal-action-\(UUID().uuidString.lowercased())"
            let dayISO = day.isoDate
            let zoneID = state.zoneID
            let expectedRev = state.sourceRevision
            let targetMealId = mealId
            let targetDayISO = intent.dayISO ?? model.today.description
            Task {
                do {
                    _ = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                        let req = MealActionRequest(
                            sessionId: sessionId,
                            generation: Int64(model.sources.modeGeneration),
                            dayISO: dayISO,
                            zoneID: zoneID,
                            operationId: opId,
                            expectedRevision: expectedRev,
                            mealId: targetMealId,
                            action: .repeatMeal,
                            targetDayISO: targetDayISO
                        )
                        return try await GooseCore.applyMealAction(req)
                    }
                    problem = nil
                    model.refresh()
                } catch is CancellationError {
                    return
                } catch {
                    problem = GooseAppModel.reason(error)
                }
            }
        case .back, .dismiss:
            dismiss()
        default:
            break
        }
    }
}

struct MealEditHostView: View {
    let mealId: String
    let expectedRevision: Int64
    let day: GooseScreenInterfaces.LogicalDay
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    @State private var projected: MealEditState?
    @State private var loadedRevision: Int64?
    @State private var latestDraftPayload: String?
    @State private var selectedInstantSec: Int64?
    @State private var problem: String?
    @State private var saveProblem: String?
    @State private var saving = false

    var body: some View {
        let bundle = model.pageBundle ?? model.selectedBundle
        let baseEntry = bundle?.inputs.foodDay.entries.first(where: { $0.id == mealId })
        let revision = projected?.revision ?? loadedRevision ?? expectedRevision
        let state = projected ?? MealEditState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: day.isoDate,
            zoneID: bundle?.timeZone.identifier ?? model.sessionSnapshot().zone.identifier,
            source: bundle?.mode.rawValue,
            missingReasons: [],
            mealId: mealId,
            revision: revision,
            title: baseEntry?.name ?? "Meal",
            kcal: baseEntry?.kcal,
            fieldErrors: []
        )
        let refusal = saveProblem.map { GooseProblemLine(text: $0, retry: nil) }

        GooseDetailPage(
            header: GooseHeader(title: "Edit meal", back: GooseAction(label: "Back") { dismiss() }),
            figure: {
                if let problem {
                    GooseProblemLine(text: problem, retry: nil)
                }
                GooseScreens.mealEditPage(state, saveProblem: refusal) { intent in
                    handle(intent, state: state)
                }
            }
        )
        .task(id: "\(mealId)|\(day.isoDate)|\(model.shownRevision)") {
            FoodHostDispatcher.shared.onMealEdit = { handle($0, state: state) }
            guard !model.isFixtureLaunch else { return }
            if let stored = try? await model.readStrapStore({ try await $0.foodLogEntry(id: mealId) }) {
                loadedRevision = Int64(stored.updatedAt)
                if selectedInstantSec == nil {
                    selectedInstantSec = Int64(stored.loggedAt)
                }
            }
            let snap = model.sessionSnapshot()
            let dayISO = day.isoDate
            let targetMealId = mealId
            let rev = loadedRevision ?? expectedRevision
            let instant = selectedInstantSec ?? baseEntry?.loggedAtEpochSec
            if let fresh = try? await FoodBindingSupport.withAttachedSession(model: model, { sessionId in
                let req = MealEditRequest(
                    generation: Int64(model.sources.modeGeneration),
                    sessionId: sessionId,
                    sourceRevision: Int64(model.shownRevision),
                    nowSec: snap.epochSeconds,
                    dayISO: dayISO,
                    zoneID: snap.zone.identifier,
                    mealId: targetMealId,
                    expectedRevision: rev,
                    grams: baseEntry?.grams,
                    kcal: baseEntry?.kcal,
                    proteinG: baseEntry?.proteinG,
                    fatG: baseEntry?.fatG,
                    carbsG: baseEntry?.carbsG,
                    instantSec: instant,
                    slotId: nil
                )
                return try await GooseCore.mealEdit(req)
            }), !Task.isCancelled {
                projected = presentMealEdit(fresh)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.mealEdit")
    }

    private func handle(_ intent: MealEditIntent, state: MealEditState) {
        if let rawDraft = intent.draftId, !rawDraft.isEmpty {
            latestDraftPayload = rawDraft
        }
        switch intent.action {
        case .edit:
            saveProblem = nil
        case .selectHour:
            saveProblem = nil
            if let sec = intent.selectedEpochSec {
                selectedInstantSec = sec
            }
        case .start:
            guard !model.isFixtureLaunch else { return }
            if intent.entityId?.hasPrefix("duplicate:") == true {
                saveProblem = nil
                let opId = intent.operationId ?? "duplicate-\(mealId)-\(UUID().uuidString.lowercased())"
                let dayISO = day.isoDate
                let zoneID = state.zoneID
                let expectedRev = state.revision
                let targetMealId = mealId
                let todayISO = model.today.description
                Task {
                    do {
                        _ = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                            let req = MealActionRequest(
                                sessionId: sessionId,
                                generation: Int64(model.sources.modeGeneration),
                                dayISO: dayISO,
                                zoneID: zoneID,
                                operationId: opId,
                                expectedRevision: expectedRev,
                                mealId: targetMealId,
                                action: .repeatMeal,
                                targetDayISO: todayISO
                            )
                            return try await GooseCore.applyMealAction(req)
                        }
                        problem = nil
                        model.refresh()
                        dismiss()
                    } catch is CancellationError {
                        return
                    } catch {
                        problem = GooseAppModel.reason(error)
                    }
                }
            }
        case .save, .confirm:
            guard !saving, !model.isFixtureLaunch else { return }
            guard var payload = (intent.draftId ?? latestDraftPayload)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !payload.isEmpty
            else {
                saveProblem = "Enter your meal changes before saving."
                return
            }
            if let sec = intent.selectedEpochSec ?? selectedInstantSec, !payload.contains("at=") {
                payload += "|at=\(sec)"
            }
            let editPayload = payload
            let editDraftId = "meal-edit-\(mealId)-\(state.revision)"
            let opId = intent.operationId ?? "edit-\(mealId)-\(UUID().uuidString.lowercased())"
            let dayISO = day.isoDate
            let zoneID = state.zoneID
            let expectedRev = state.revision
            let targetMealId = mealId

            saving = true
            problem = nil
            saveProblem = nil
            Task {
                do {
                    _ = try await FoodBindingSupport.withAttachedSession(model: model, writing: true) { sessionId in
                        try GooseCore.stageMealEditDraft(
                            sessionId: sessionId,
                            draftId: editDraftId,
                            payload: editPayload
                        )
                        let change = VersionedMealChange(
                            sessionId: sessionId,
                            generation: Int64(model.sources.modeGeneration),
                            dayISO: dayISO,
                            zoneID: zoneID,
                            operationId: opId,
                            expectedRevision: expectedRev,
                            mealId: targetMealId,
                            draftId: editDraftId
                        )
                        return try await GooseCore.editMeal(change)
                    }
                    saving = false
                    model.refresh()
                    dismiss()
                } catch is CancellationError {
                    saving = false
                } catch FoodCoreError.staleRevision {
                    saving = false
                    saveProblem = "Not saved. This meal was updated elsewhere. Close and reopen it."
                } catch {
                    saving = false
                    let reason = GooseJournalController.reason(error, otherwise: "This meal could not be saved.")
                    saveProblem = "\(reason) Try saving again."
                }
            }
        case .cancel, .back, .dismiss:
            dismiss()
        default:
            break
        }
    }
}
