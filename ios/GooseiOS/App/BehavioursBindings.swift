import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import GooseScreens
import StrandCore
import SwiftUI
import WhoopStore

// MARK: - Host Projection Mappers (P3-P4-INTERFACE-SPEC)

@MainActor
func presentBehaviours(_ source: GooseCore.BehavioursProjection) -> GooseScreenInterfaces.BehavioursState {
    GooseScreenInterfaces.BehavioursState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        orderedIds: source.orderedIds,
        labels: source.labels,
        hiddenIds: source.hiddenIds,
        answers: source.answers,
        answered: source.answered,
        answeredDays: source.answeredDays,
        total: source.total,
        derivedIds: source.derivedIds,
        defaultIds: source.defaultIds,
        nextId: source.nextId
    )
}

@MainActor
func presentBehaviourImpact(_ source: GooseCore.BehaviourImpactProjection) -> GooseScreenInterfaces.BehaviourImpactState {
    GooseScreenInterfaces.BehaviourImpactState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        questionId: source.questionId,
        exposed: source.exposed,
        comparison: source.comparison,
        lagDays: source.lagDays,
        effect: source.effect,
        confidence: source.confidence,
        excluded: source.excluded,
        adjustedP: source.adjustedP,
        lower: source.lower,
        upper: source.upper,
        disclosure: source.disclosure,
        trialEligible: source.trialEligible
    )
}

@MainActor
func presentTrials(_ source: GooseCore.TrialsProjection) -> GooseScreenInterfaces.TrialsState {
    GooseScreenInterfaces.TrialsState(
        generation: source.generation,
        sourceRevision: source.sourceRevision,
        dayISO: source.dayISO,
        zoneID: source.zoneID,
        source: source.source,
        missingReasons: source.missingReasons,
        trialIds: source.trialIds,
        eligibleDays: source.eligibleDays,
        delta: source.delta,
        phases: source.phases,
        protocolIds: source.protocolIds,
        dayKeys: source.dayKeys,
        confounders: source.confounders,
        observations: source.observations,
        lower: source.lower,
        upper: source.upper,
        phaseProgress: source.phaseProgress,
        recordableDoseDay: source.recordableDoseDay,
        resultsByTrialId: source.resultsByTrialId.mapValues(presentTrialResult)
    )
}

private func presentTrialResult(_ result: GooseCore.TrialsProjection.FinishedResult) -> TrialsState.FinishedResult {
    let plan = result.plan
    var detail = [
        plan.hypothesisStatement.trimmingCharacters(in: .whitespacesAndNewlines),
        "Planned days · \(plan.baselineDaysRequired) baseline, \(plan.activeDaysRequired) active, \(plan.washoutDays) washout"
    ]
    var summary = result.reason
    if let effect = result.effect {
        let unit = effect.metric.unit
        let change = String(format: "%+.1f", effect.pointEstimate) + " \(unit)"
        // Some saved engine explanations already include the signed estimate.
        if !summary.contains(change) {
            summary = summary.isEmpty ? change : "\(change) · \(summary)"
        }
        let interval = String(format: "%.1f to %.1f", effect.ciLower95, effect.ciUpper95)
        detail.append("95% confidence interval · \(interval) \(unit)")
        detail.append("Nights used · \(effect.baselineCount) baseline, \(effect.activeCount) active")
    }
    return .init(summary: summary, detail: detail.filter { !$0.isEmpty }.joined(separator: "\n"))
}

// MARK: - Host Intent Dispatchers (P3-P4-INTERFACE-SPEC)

@MainActor
final class BehavioursHostDispatcher {
    static let shared = BehavioursHostDispatcher()

    var onBehaviours: ((BehavioursIntent) -> Void)?
    var onBehaviourImpact: ((BehaviourImpactIntent) -> Void)?
    var onTrials: ((TrialsIntent) -> Void)?
}

@MainActor
func sendBehaviours(_ intent: BehavioursIntent) {
    BehavioursHostDispatcher.shared.onBehaviours?(intent)
}

@MainActor
func sendBehaviourImpact(_ intent: BehaviourImpactIntent) {
    BehavioursHostDispatcher.shared.onBehaviourImpact?(intent)
}

@MainActor
func sendTrials(_ intent: TrialsIntent) {
    BehavioursHostDispatcher.shared.onTrials?(intent)
}

// MARK: - Unowned Test Formatter Delegation (CoreSeamContractTests.swift:257)

extension BehaviourDoseDerivation.Derived {
    /// Formats derived intake times and recorded amounts via `GooseFormat` without colliding if `GooseAppState` exposes a 1-arg overload.
    func detail(timeZone: TimeZone, separator: String = " · ") -> String {
        intakes.map { intake in
            let time = GooseFormat.clock24(intake.takenAtEpochSec, timeZone)
            guard let amount = intake.amount, let unit = intake.unit else { return time }
            return "\(GooseFormat.dose(amount, unit)) \(time)"
        }.joined(separator: separator)
    }
}

// MARK: - Shared 13-Key Union Check-In Resolver (TodayScreen & Journal Behaviours Parity)

enum BehavioursCheckInResolver {
    static let dailyNoteCanonical = "Daily note"

    static func isDailyNote(_ question: String) -> Bool {
        JournalRead.normalize(question) == JournalRead.normalize(dailyNoteCanonical)
    }

    static let recurringDefaultsKey = "noop.journalRecurringDefaults.v1"

    static func recurringDefaults(_ settings: UserDefaults) -> [String: Bool] {
        let key = recurringDefaultsKey
        if let values = settings.dictionary(forKey: key) as? [String: Bool] { return values }
        guard let data = settings.data(forKey: key) ?? settings.string(forKey: key)?.data(using: .utf8) else { return [:] }
        return (try? JSONDecoder().decode([String: Bool].self, from: data)) ?? [:]
    }

    /// Single shared catalogue resolver across Today (`DC-P3FBW-202`) and Journal (`DC-P3FBW-180`):
    /// - Resolves the 13-key starter union (`JournalProfile.full`), persisted catalogue overrides/aliases, custom behaviours,
    ///   and native/journal-only answered questions (excluding `"Daily note"`).
    /// - Withdraws manual starter questions ONLY when a matching dose-derived row is present on `dayIso` AND no explicit
    ///   manual answer was already recorded for that question on `dayIso`.
    static func catalogItems(
        for bundle: GooseSnapshotBundle,
        liveCustom: [CustomBehaviourRecord]?,
        defaults: UserDefaults = .standard,
        dayIso: String
    ) -> [JournalCatalogItem] {
        let zone = bundle.inputs.today.zone.pkZone
        let derived = BehaviourDoseDerivation.derive(bundle.behaviourIntakes, dayIso: dayIso, zone: zone)
        let activeReplacedKeys = Set(
            derived.flatMap { row in
                BehaviourDoseDerivation.rules.first(where: { $0.id == row.id })?.replacesQuestions ?? []
            }.map(JournalRead.normalize)
        )

        let persisted = bundle.mode == .demo ? [] : JournalCatalogStore.persistedItems(defaults)
        let customTitles = bundle.mode == .demo ? bundle.inputs.customBehaviours
            : (liveCustom?.map(\.title) ?? bundle.inputs.customBehaviours)

        let starterKeys = Set(JournalProfile.full.questions.map(JournalRead.normalize))
        var storedByKey = Dictionary(persisted.map { (JournalRead.normalize($0.canonical), $0) }, uniquingKeysWith: { first, _ in first })
        var nextSort = (persisted.map(\.sortIndex).max() ?? -1) + 1
        for title in customTitles {
            let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = JournalRead.normalize(trimmed)
            guard !trimmed.isEmpty, !isDailyNote(trimmed), !starterKeys.contains(key), storedByKey[key] == nil else { continue }
            storedByKey[key] = JournalCatalogItem(
                canonical: trimmed,
                displayName: nil,
                kind: .bool,
                group: .behaviour,
                sortIndex: nextSort,
                hidden: false,
                custom: true
            )
            nextSort += 1
        }
        let stored = storedByKey.values.sorted { $0.sortIndex < $1.sortIndex }
        let customKeys = Set(stored.filter(\.custom).map { JournalRead.normalize($0.canonical) })

        let observedQuestions = Array(
            Set(
                bundle.inputs.journalEntries
                    .map(\.question)
                    .filter { !isDailyNote($0) }
            )
        ).sorted()

        let extraObserved = observedQuestions.filter { q in
            let key = JournalRead.normalize(q)
            return !starterKeys.contains(key) && !customKeys.contains(key)
        }

        let candidates = JournalProfile.full.questions + extraObserved
        let resolved = JournalCatalog.resolve(imported: candidates, stored: stored, profile: .full)

        let explicitDayKeys = Set(
            bundle.inputs.journalEntries
                .filter { $0.day == dayIso && !isDailyNote($0.question) }
                .map { JournalRead.normalize($0.question) }
        )

        return resolved
            .filter { item in
                let key = JournalRead.normalize(item.canonical)
                guard !isDailyNote(item.canonical) else { return false }
                if activeReplacedKeys.contains(key), !explicitDayKeys.contains(key) {
                    return false
                }
                return true
            }
            .enumerated()
            .map { index, item in
                var copy = item
                copy.sortIndex = index
                return copy
            }
    }

    static func dayAnswers(
        entries: [JournalEntry],
        dayIso: String,
        items: [JournalCatalogItem] = []
    ) -> [String: Bool] {
        let aliases = JournalCatalogStore.aliasMap(items)
        var out: [String: Bool] = [:]
        for entry in entries where entry.day == dayIso && !isDailyNote(entry.question) {
            let rawKey = JournalRead.normalize(entry.question)
            let canonical = aliases[rawKey].map(JournalRead.normalize) ?? rawKey
            out[canonical] = entry.answeredYes
        }
        return out
    }

    @MainActor
    static func synchronousBehavioursState(
        model: GooseAppModel,
        bundle: GooseSnapshotBundle?,
        liveCustom: [CustomBehaviourRecord]?,
        dayIso: String
    ) -> BehavioursState {
        let zoneID = bundle?.timeZone.identifier ?? model.sessionSnapshot().zone.identifier
        guard let bundle else {
            return BehavioursState(
                generation: Int64(model.sources.modeGeneration),
                sourceRevision: Int64(model.shownRevision),
                dayISO: dayIso,
                zoneID: zoneID,
                source: nil,
                missingReasons: model.loadError.map { [$0] } ?? [],
                orderedIds: [],
                labels: [],
                hiddenIds: [],
                answers: [],
                answered: 0,
                total: 0,
                derivedIds: [],
                defaultIds: [],
                nextId: nil
            )
        }
        let items = catalogItems(for: bundle, liveCustom: liveCustom, defaults: model.pageSettings, dayIso: dayIso)
        let boolAnswers = dayAnswers(entries: bundle.inputs.journalEntries, dayIso: dayIso, items: items)
        let pending = JournalCatalog.pendingDefaults(defaults: recurringDefaults(model.pageSettings),
                                                      visible: items, answeredKeys: Set(boolAnswers.keys))
        let numericByKey: [String: Double] = Dictionary(
            bundle.inputs.journalEntries
                .filter { $0.day == dayIso && !isDailyNote($0.question) }
                .compactMap { entry in entry.numericValue.map { (JournalRead.normalize(entry.question), $0) } },
            uniquingKeysWith: { _, latest in latest }
        )
        let values: [Double?] = items.map { item in
            let key = JournalRead.normalize(item.canonical)
            if let num = numericByKey[key] { return num }
            if let yes = boolAnswers[key] { return yes ? 1.0 : 0.0 }
            return nil
        }
        let answeredCount = values.filter { $0 != nil }.count
        let zone = bundle.inputs.today.zone.pkZone
        let derived = BehaviourDoseDerivation.derive(bundle.behaviourIntakes, dayIso: dayIso, zone: zone)
        let minuteOfDay = Int(((zone.localSeconds(atEpoch: bundle.today.nowEpochSec) % 86_400) + 86_400) % 86_400 / 60)
        let next = TodayLogged.question(items, answers: boolAnswers, minuteOfDay: minuteOfDay)?.canonical
        return BehavioursState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: dayIso,
            zoneID: zoneID,
            source: bundle.mode.rawValue,
            missingReasons: [],
            orderedIds: items.map(\.canonical),
            labels: items.map { $0.displayName ?? $0.canonical },
            hiddenIds: [],
            answers: values,
            answered: Int32(answeredCount),
            total: Int32(items.count),
            derivedIds: derived.map(\.id),
            defaultIds: items.compactMap { pending[$0.canonical] == nil ? nil : JournalRead.normalize($0.canonical) },
            nextId: next
        )
    }
}

// MARK: - Journal Behaviours Host (DC-P3FBW-180, DC-P3FBW-188)

private struct RecurringAnswersSheet: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let items: [JournalCatalogItem]
    @State private var answers: [String: Bool]
    @State private var generation: UInt64

    init(items: [JournalCatalogItem], settings: UserDefaults, generation: UInt64) {
        self.items = items.filter { !$0.hidden && $0.kind == .bool }
        _answers = State(initialValue: BehavioursCheckInResolver.recurringDefaults(settings))
        _generation = State(initialValue: generation)
    }

    var body: some View {
        let choices = JournalCatalog.pendingDefaults(defaults: answers, visible: items, answeredKeys: [])
        GooseSettingsPage(
            header: GooseHeader(title: "Recurring answers", back: GooseAction(label: "Done") { dismiss() }),
            sections: [
                GooseSection("Tap a selected answer to clear it") {
                    ForEach(items) { item in
                        GooseListRow(title: item.display, kind: .answer(choices[item.canonical], change: { answer in
                            guard model.setRecurringAnswer(answer, for: item, generation: generation) else {
                                dismiss()
                                return
                            }
                            answers = BehavioursCheckInResolver.recurringDefaults(model.pageSettings)
                        }))
                    }
                }
            ]
        )
    }
}

/// Journal supplies the scrolling. Only resolved colours cross into GooseScreens.
struct JournalBehavioursContent: View {
    @Environment(\.gooseCoreTheme) private var theme
    @Environment(\.colorScheme) private var scheme
    let state: BehavioursState
    let send: (BehavioursIntent) -> Void

    private var colors: BehavioursColors {
        var colors = BehavioursColors()
        if scheme == .light {
            colors.sheet = Color(uiColor: .secondarySystemBackground)
            colors.raised = Color(uiColor: .systemGray5)
            colors.pressed = Color(uiColor: .systemGray4)
            colors.faintLine = Color(uiColor: .separator)
            colors.line = Color(uiColor: .opaqueSeparator)
            colors.textPrimary = .primary
            colors.textSecondary = .secondary
            colors.textTertiary = Color(uiColor: .secondaryLabel)
            colors.low = Color(uiColor: .systemRed)
        } else {
            colors.sheet = theme.slab
            colors.raised = theme.elevated
            colors.pressed = theme.color(.pressed)
            colors.faintLine = theme.color(.faintLine)
            colors.line = theme.color(.line)
            colors.textPrimary = theme.color(.textPrimary)
            colors.textSecondary = theme.color(.textSecondary)
            colors.textTertiary = theme.color(.textTertiary)
            colors.low = theme.color(.low)
        }
        colors.compoundAmber = theme.color(.textTertiary, compoundSlot: 0)
        colors.compoundRose = theme.color(.textTertiary, compoundSlot: 1)
        colors.compoundCyan = theme.color(.textTertiary, compoundSlot: 2)
        colors.compoundBlue = theme.color(.textTertiary, compoundSlot: 3)
        colors.compoundLavender = theme.color(.sleep)
        return colors
    }

    var body: some View {
        GooseScreens.behavioursPage(state, journalColors: colors, send: send)
            .background(scheme == .light ? Color(uiColor: .systemBackground) : theme.color(.page))
    }
}

struct BehavioursDayHostView: View {
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Binding var segment: GooseJournalSegment

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.openURL) private var openURL

    @State private var editingDefaults = false
    @State private var projected: BehavioursState?
    @State private var problem: String?
    @State private var saving = false
    @State private var editingDayNote = false
    @State private var dayNoteText = ""
    @State private var refreshTick = 0

    var body: some View {
        let bundle = model.pageBundle
        let dayIso = model.pageDay.description
        let activeDay = GooseScreenInterfaces.LogicalDay.parse(isoDate: dayIso)
            ?? GooseScreenInterfaces.LogicalDay.parse(isoDate: "2026-12-22")!
        let baseline = BehavioursCheckInResolver.synchronousBehavioursState(
            model: model,
            bundle: bundle,
            liveCustom: nil,
            dayIso: dayIso
        )
        let generation = model.sources.modeGeneration
        let state = projected.flatMap {
            $0.dayISO == dayIso && $0.generation == Int64(generation) ? $0 : nil
        } ?? baseline
        let catalog = bundle.map {
            BehavioursCheckInResolver.catalogItems(
                for: $0,
                liveCustom: nil,
                defaults: model.pageSettings,
                dayIso: dayIso
            )
        } ?? JournalCatalogStore.persistedItems(model.pageSettings)

        GooseJournalPage(
            header: JournalHeader.of(model, navigator, strap, openURL),
            tabs: { JournalTabs(segment: $segment) },
            logged: [
                GooseSection(nil) {
                    if let problem {
                        GooseProblemLine(text: problem, retry: nil)
                    }
                    JournalBehavioursContent(state: state) { intent in
                        handle(
                            intent,
                            state: state,
                            catalog: catalog,
                            activeDay: activeDay,
                            bundle: bundle
                        )
                    }
                }
            ],
            related: [
                GooseSection("Check-in settings") {
                    GooseListRow(title: "Recurring answers", detail: "Choose the answers to offer when you apply defaults.",
                                 kind: .link(), enabled: !model.isFixtureLaunch && !model.isSwitchingSample) {
                        editingDefaults = true
                    }
                    .accessibilityIdentifier("behaviours.defaults")
                },
                GooseSection("Analysis and trials") {
                    GooseListRow(title: "Behaviour impact", kind: .link()) {
                        let firstQuestion = state.orderedIds.first ?? "Did you read before bed?"
                        navigator?.open(.behaviourImpact(questionId: firstQuestion, outcome: "recovery", day: activeDay, origin: .journal))
                    }
                    .accessibilityIdentifier("behaviours.impact")

                    GooseListRow(title: "Trials", kind: .link()) {
                        navigator?.open(.trials(findingId: nil, trialId: nil, origin: .journal))
                    }
                    .accessibilityIdentifier("behaviours.trials")
                }
            ]
        )
        .sheet(isPresented: $editingDefaults, onDismiss: { refreshTick += 1 }) {
            RecurringAnswersSheet(items: catalog, settings: model.pageSettings, generation: generation)
                .modifier(GooseJournalEditorHold(visible: true))
        }
        .alert("Day note", isPresented: $editingDayNote) {
            TextField("Note", text: $dayNoteText)
            Button("Cancel", role: .cancel) {}
            Button("Save") {
                save([.dayNote(text: dayNoteText)], state: state, catalog: catalog)
            }
        }
        .modifier(GooseJournalEditorHold(visible: editingDayNote))
        .task(id: "\(dayIso)|\(model.shownRevision)|\(model.bundleSerial)|\(refreshTick)|\(generation)") {
            BehavioursHostDispatcher.shared.onBehaviours = {
                handle(
                    $0,
                    state: state,
                    catalog: catalog,
                    activeDay: activeDay,
                    bundle: model.pageBundle
                )
            }
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let persistedItems = JournalCatalogStore.persistedItems(model.pageSettings)
            let recurringDefaults = BehavioursCheckInResolver.recurringDefaults(model.pageSettings)
            let sessionId = model.store.id.uuidString
            let generation = Int64(model.sources.modeGeneration)
            do {
                let fresh = try await model.readBothStores { strapStore, journalStore in
                    let activeCustoms = try await journalStore.listCustomBehaviours(activeOnly: true)
                    let journalRev = Int64(try await journalStore.journalRevision())
                    let intakes = try await journalStore.listAllDoses().filter { !$0.doseUnknown }.map {
                        BehaviourDoseDerivation.Intake(
                            id: $0.id, compoundId: $0.compoundId, takenAtEpochSec: $0.takenAtEpochSec,
                            amount: $0.doseAmount, unit: $0.doseUnit, utcOffsetSeconds: $0.utcOffsetSeconds, route: $0.route
                        )
                    }
                    let storedKeys = persistedItems.map(\.canonical) + activeCustoms.map(\.title)
                    let req = BehavioursRequest(
                        generation: generation,
                        sessionId: sessionId,
                        sourceRevision: journalRev,
                        nowSec: snap.epochSeconds,
                        dayISO: dayIso,
                        zoneID: snap.zone.identifier,
                        union13: true,
                        importedKeys: [],
                        storedKeys: storedKeys,
                        nativeKeys: [],
                        numericAnswers: [],
                        doseIds: [],
                        doseIntakes: intakes
                    )
                    let projection = try await GooseCore.behaviours(
                        req,
                        strap: strapStore,
                        journal: journalStore,
                        storedCatalog: persistedItems,
                        customRecords: activeCustoms,
                        recurringDefaults: recurringDefaults
                    )
                    guard try await journalStore.journalRevision() == UInt64(journalRev) else {
                        throw GooseWriterAdmission.Refusal.stale
                    }
                    return projection
                }
                guard !Task.isCancelled else { return }
                projected = presentBehaviours(fresh)
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled else { return }
                projected = nil
                if bundle == nil {
                    problem = GooseAppModel.reason(error)
                }
            }
        }
    }

    private func save(_ changes: [BehaviourCheckInFieldChange], state: BehavioursState, catalog: [JournalCatalogItem]) {
        guard !changes.isEmpty, !saving else { return }
        guard !model.isFixtureLaunch, let current = projected, current.dayISO == state.dayISO,
              current.generation == Int64(model.sources.modeGeneration), current.sourceRevision == state.sourceRevision else {
            problem = "Wait for the current journal to load before saving."
            return
        }
        let keys = changes.map { change in
            switch change {
            case .bool(let q, _), .numeric(let q, _): q
            case .dayNote: JournalCatalog.dailyNoteCanonical
            case .addCustom(let record): record.title
            }
        }
        let command = CheckInChange(
            sessionId: model.store.id.uuidString, generation: current.generation,
            dayISO: current.dayISO, zoneID: current.zoneID, operationId: UUID().uuidString,
            expectedRevision: current.sourceRevision, draftId: "checkIn", canonicalIds: keys
        )
        problem = nil
        saving = true
        Task {
            defer { saving = false }
            do {
                let receipt = try await model.writeBothStores { strap, journal in
                    try await GooseCore.applyCheckIn(command, strap: strap, journal: journal,
                                                    changes: changes, storedCatalog: catalog)
                }
                if !receipt.unapplied.isEmpty {
                    problem = "Could not save: " + receipt.unapplied.joined(separator: ", ")
                }
                refreshTick += 1
                model.refresh()
            } catch {
                problem = GooseAppModel.reason(error)
            }
        }
    }

    private func handle(
        _ intent: BehavioursIntent,
        state: BehavioursState,
        catalog: [JournalCatalogItem],
        activeDay: GooseScreenInterfaces.LogicalDay,
        bundle: GooseSnapshotBundle?
    ) {
        let dayIso = intent.dayISO ?? activeDay.isoDate
        switch intent.action {
        case .selectDay:
            if let iso = intent.dayISO, let picked = PkLocalDate(iso: iso) {
                GooseDateStepper.Scope.page.select(picked, model)
            }
        case .openTimeline:
            guard let day = GooseScreenInterfaces.LogicalDay.parse(isoDate: dayIso),
                  let picked = PkLocalDate(iso: day.isoDate), picked == model.pageDay else { return }
            model.snapshots.selectTimelineDay(picked)
            navigator?.open(.timeline(TimelineRoute(day: day, selectedEpochSec: intent.selectedEpochSec,
                                                    landscape: verticalSizeClass == .compact)))
        case .start:
            if intent.entityId == "trials" {
                navigator?.open(.trials(findingId: intent.draftId, trialId: nil, origin: .journal))
            }
        case .openQuickNote:
            dayNoteText = bundle?.inputs.journalEntries.first {
                $0.day == dayIso && JournalCatalog.isDailyNote($0.question)
            }?.notes ?? ""
            editingDayNote = true
        case .compare:
            if let questionId = intent.entityId, !questionId.isEmpty {
                let targetOutcome = intent.draftId ?? "recovery"
                navigator?.open(.behaviourImpact(questionId: questionId, outcome: targetOutcome, day: activeDay, origin: .journal))
            }
        case .selectWindow:
            if intent.entityId == "trials" {
                navigator?.open(.trials(findingId: intent.draftId, trialId: nil, origin: .journal))
            } else if let questionId = intent.entityId, !questionId.isEmpty {
                let outcomeKey = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines)
                navigator?.open(
                    .behaviourImpact(
                        questionId: questionId,
                        outcome: (outcomeKey?.isEmpty == false) ? outcomeKey! : "recovery",
                        day: activeDay,
                        origin: .journal
                    )
                )
            }
        case .selectItem:
            if intent.draftId == "dose" {
                navigator?.openJournal(.doses)
            } else if let questionId = intent.entityId, !questionId.isEmpty {
                navigator?.open(.behaviourImpact(questionId: questionId, outcome: "recovery", day: activeDay, origin: .journal))
            }
        case .save, .confirm, .edit, .delete:
            if intent.entityId == "defaults" || intent.draftId == "applyDefaults" {
                let defaults = BehavioursCheckInResolver.recurringDefaults(model.pageSettings)
                let answered = Set(zip(state.orderedIds, state.answers).compactMap { key, value in
                    value == nil ? nil : JournalRead.normalize(key)
                })
                let pending = JournalCatalog.pendingDefaults(defaults: defaults, visible: catalog, answeredKeys: answered)
                let changes: [BehaviourCheckInFieldChange] = catalog.compactMap { item in
                    guard state.defaultIds.contains(JournalRead.normalize(item.canonical)),
                          let value = pending[item.canonical] else { return nil }
                    return .bool(question: item.canonical, answeredYes: value)
                }
                save(changes, state: state, catalog: catalog)
                return
            }
            guard let id = intent.entityId, !id.isEmpty else { return }
            let raw = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let change: BehaviourCheckInFieldChange
            if id == "custom" {
                do {
                    let now = model.sessionSnapshot().epochSeconds
                    change = .addCustom(try CustomBehaviourRecord(
                        id: "custom-\(JournalRead.normalize(raw))", title: raw, prompt: raw,
                        createdAtEpochSec: now, updatedAtEpochSec: now
                    ))
                } catch {
                    problem = GooseAppModel.reason(error)
                    return
                }
            } else if id == "dayNote" || JournalCatalog.isDailyNote(id) {
                change = .dayNote(text: intent.action == .delete ? nil : raw)
            } else {
                let item = catalog.first { JournalRead.normalize($0.canonical) == JournalRead.normalize(id) }
                let question = item?.canonical ?? id
                // The numeric stepper emits delete for a clear and decimal text even for zero and one.
                if intent.action == .delete {
                    change = .numeric(question: question, value: nil)
                } else if let number = Double(raw), number.isFinite {
                    change = .numeric(question: question, value: number)
                } else if raw == "clear", item?.kind.isNumeric == true {
                    change = .numeric(question: question, value: nil)
                } else if ["yes", "no", "clear"].contains(raw), item?.kind.isNumeric != true {
                    change = .bool(question: question, answeredYes: raw == "clear" ? nil : raw == "yes")
                } else {
                    problem = "Check the value for \(question)."
                    return
                }
            }
            save([change], state: state, catalog: catalog)
        case .retry:
            problem = nil
            refreshTick += 1
            model.refresh()
        default:
            break
        }
    }
}

// MARK: - Behaviour Impact Analysis Host (DC-P3FBW-183)

struct BehaviourImpactHostView: View {
    let questionId: String
    var initialOutcome: String = "recovery"
    var initialDay: GooseScreenInterfaces.LogicalDay? = nil
    var origin: RouteOrigin = .journal

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var outcome: String
    @State private var projected: BehaviourImpactState?
    @State private var problem: String?

    init(
        questionId: String,
        outcome: String = "recovery",
        day: GooseScreenInterfaces.LogicalDay? = nil,
        origin: RouteOrigin = .journal
    ) {
        self.questionId = questionId
        self.initialOutcome = outcome
        self.initialDay = day
        self.origin = origin
        _outcome = State(initialValue: outcome)
    }

    private var activeDayISO: String {
        initialDay?.isoDate ?? model.pageDay.description
    }

    var body: some View {
        let state = projected ?? BehaviourImpactState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: activeDayISO,
            zoneID: model.sessionSnapshot().zone.identifier,
            source: outcome,
            missingReasons: model.isFixtureLaunch ? [] : [problem == nil ? "loading" : "failed"],
            questionId: questionId,
            exposed: 0,
            comparison: 0,
            lagDays: 1,
            effect: nil,
            confidence: nil,
            excluded: Int32((model.pageBundle ?? model.selectedBundle)?.baselineExcludedDays?.count ?? 0),
            adjustedP: nil,
            lower: nil,
            upper: nil,
            disclosure: nil,
            trialEligible: false
        )
        GooseAnalysisPage(
            header: GooseHeader(
                title: "Behaviour impact",
                back: GooseAction(label: "Back") { dismiss() }
            ),
            plots: {
                if let problem {
                    GooseProblemLine(text: problem, retry: nil)
                }
                GooseScreens.behaviourImpactPage(state) { intent in
                    handle(intent, state: state)
                }
            }
        )
        .task(id: "\(questionId)|\(outcome)|\(activeDayISO)|\(model.shownRevision)|\(model.sources.modeGeneration)") {
            BehavioursHostDispatcher.shared.onBehaviourImpact = { handle($0, state: state) }
            guard !model.isFixtureLaunch else { return }
            projected = nil
            problem = nil
            let snap = model.sessionSnapshot()
            let persistedItems = JournalCatalogStore.persistedItems(model.pageSettings)
            let sessionId = model.store.id.uuidString
            let generation = Int64(model.sources.modeGeneration)
            let dayISO = activeDayISO
            let targetQuestion = questionId
            let targetOutcome = outcome
            do {
                let fresh = try await model.readBothStores { strapStore, journalStore in
                    let journalRev = Int64(try await journalStore.journalRevision())
                    let req = BehaviourImpactRequest(
                        generation: generation,
                        sessionId: sessionId,
                        sourceRevision: journalRev,
                        nowSec: snap.epochSeconds,
                        dayISO: dayISO,
                        zoneID: snap.zone.identifier,
                        questionId: targetQuestion,
                        outcome: targetOutcome,
                        lagDays: 1,
                        cohortIds: []
                    )
                    return try await GooseCore.behaviourImpact(
                        req,
                        strap: strapStore,
                        journal: journalStore,
                        storedCatalog: persistedItems
                    )
                }
                if !Task.isCancelled {
                    projected = presentBehaviourImpact(fresh)
                    problem = nil
                }
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled else { return }
                problem = GooseAppModel.reason(error)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("sheet.journalImpactDetail")
    }

    private func handle(_ intent: BehaviourImpactIntent, state: BehaviourImpactState) {
        switch intent.action {
        case .selectWindow:
            if let nextOutcome = intent.entityId ?? intent.draftId, !nextOutcome.isEmpty {
                outcome = nextOutcome
            }
        case .selectDay:
            if let iso = intent.dayISO, let picked = PkLocalDate(iso: iso) {
                GooseDateStepper.Scope.page.select(picked, model)
                dismiss()
            }
        case .start, .confirm:
            let finding = state.trialEligible ? "\(state.questionId)|\(outcome)" : nil
            navigator?.open(.trials(findingId: finding, trialId: nil, origin: .journal))
        case .back, .dismiss:
            dismiss()
        case .retry:
            problem = nil
            model.refresh()
        default:
            break
        }
    }
}

// MARK: - Trials Library Host (DC-P3FBW-186, DC-P3FBW-264)

private struct TrialsHostGroupItem: Identifiable {
    let id: String
}

struct TrialsHostView: View {
    var findingId: String? = nil
    var initialTrialId: String? = nil
    var origin: RouteOrigin = .more

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.dismiss) private var dismiss

    @State private var selectedTrialId: String?
    @State private var projected: TrialsState?
    @State private var saving = false
    @State private var problem: String?
    @State private var refreshTick = 0

    private var activeDayISO: String {
        model.selectedDay.description
    }

    var body: some View {
        let state = projected ?? TrialsState(
            generation: Int64(model.sources.modeGeneration),
            sourceRevision: Int64(model.shownRevision),
            dayISO: activeDayISO,
            zoneID: model.sessionSnapshot().zone.identifier,
            source: model.mode.rawValue,
            missingReasons: [],
            trialIds: [],
            eligibleDays: 0,
            delta: nil,
            phases: [],
            protocolIds: [],
            dayKeys: [],
            confounders: [],
            observations: [],
            lower: nil,
            upper: nil
        )
        GooseLibraryPage(
            header: GooseHeader(
                title: "Trials",
                back: GooseAction(label: "Back") { dismiss() }
            ),
            groups: [
                GooseLibraryGroup(items: [TrialsHostGroupItem(id: "trials.body")])
            ],
            row: { _ in
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    if let problem {
                        GooseProblemLine(text: problem, retry: nil)
                    }
                    GooseScreens.trialsPage(state) { intent in
                        handle(intent, state: state)
                    }
                }
            },
            related: [
                GooseSection("Related") {
                    GooseListRow(title: "Blood markers", kind: .link()) {
                        navigator?.open(.bloodworkVault)
                    }
                    GooseListRow(title: "Food and energy", kind: .link()) {
                        let day = GooseScreenInterfaces.LogicalDay.parse(isoDate: activeDayISO)
                            ?? GooseScreenInterfaces.LogicalDay.parse(isoDate: "2026-12-22")!
                        navigator?.open(.foodEnergy(day: day, origin: .more))
                    }
                    GooseListRow(title: "Doses", kind: .link()) {
                        navigator?.openJournal(.doses)
                    }
                }
            ]
        )
        .task(id: "\(activeDayISO)|\(selectedTrialId ?? initialTrialId ?? "")|\(findingId ?? "")|\(model.shownRevision)|\(refreshTick)") {
            BehavioursHostDispatcher.shared.onTrials = { handle($0, state: state) }
            guard !model.isFixtureLaunch else { return }
            let snap = model.sessionSnapshot()
            let sessionId = model.store.id.uuidString
            let generation = Int64(model.sources.modeGeneration)
            let dayISO = activeDayISO
            let focusTrialId = selectedTrialId ?? initialTrialId
            let activeFindingId = findingId
            do {
                let fresh = try await model.readBothStores { strapStore, journalStore in
                    let journalRev = Int64(try await journalStore.journalRevision())
                    let req = TrialsRequest(
                        generation: generation,
                        sessionId: sessionId,
                        sourceRevision: journalRev,
                        nowSec: snap.epochSeconds,
                        dayISO: dayISO,
                        zoneID: snap.zone.identifier,
                        trialId: focusTrialId,
                        findingId: activeFindingId
                    )
                    return try await GooseCore.trials(req, strap: strapStore, journal: journalStore)
                }
                if !Task.isCancelled {
                    projected = presentTrials(fresh)
                }
            } catch is CancellationError {
                return
            } catch {
                if projected == nil {
                    problem = GooseAppModel.reason(error)
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.biohackLab")
    }

    static func observationNight(for state: TrialsState) -> String? {
        guard let iso = state.recordableDoseDay, let day = PkLocalDate(iso: iso) else { return nil }
        return DoseDueSlots.nightDay(afterDoseOn: day).description
    }

    private func handle(_ intent: TrialsIntent, state: TrialsState) {
        switch intent.action {
        case .selectItem:
            switch intent.entityId {
            case "programs", "doses":
                navigator?.openJournal(.doses)
            case "behaviourImpact":
                let day = GooseScreenInterfaces.LogicalDay.parse(isoDate: activeDayISO)
                    ?? GooseScreenInterfaces.LogicalDay.parse(isoDate: "2026-12-22")!
                navigator?.open(.behaviourImpact(questionId: "Did you read before bed?", outcome: "recovery", day: day, origin: origin))
            case "food":
                navigator?.openJournal(.food)
            case "bloodwork":
                navigator?.open(.bloodworkVault)
            default:
                selectedTrialId = intent.entityId
            }
        case .selectDay:
            if let iso = intent.dayISO, let picked = PkLocalDate(iso: iso) {
                model.selectDay(picked)
            }
        case .start, .save, .confirm, .pause, .restore, .delete:
            guard !model.isFixtureLaunch, !saving else { return }
            guard let current = projected, current.dayISO == activeDayISO,
                  current.generation == Int64(model.sources.modeGeneration),
                  current.sourceRevision == state.sourceRevision else {
                problem = "Wait for the current trials to load before saving."
                return
            }
            let isCreate = intent.operationId == "create"
                || intent.draftId?.hasPrefix("create:") == true
                || (intent.action == .save && intent.entityId == nil)
            let resolvedTrialId: String? = isCreate ? nil : (intent.entityId ?? selectedTrialId ?? initialTrialId)
            let rawDraft = intent.draftId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let formattedDraft: String = if intent.action == .restore {
                "autoObserve"
            } else if isCreate && !rawDraft.hasPrefix("create:") && !rawDraft.hasPrefix("{") {
                "create:\(rawDraft)"
            } else {
                rawDraft
            }
            guard !formattedDraft.isEmpty else {
                problem = "Missing trial command details."
                return
            }
            let opId = "trial-\(UUID().uuidString.lowercased())"
            let dayISO: String
            if formattedDraft.hasPrefix("observe:") {
                guard current.dayISO == state.dayISO, current.recordableDoseDay == state.recordableDoseDay,
                      let night = Self.observationNight(for: state) else {
                    problem = "Wait for a measured night before recording an observation."
                    return
                }
                dayISO = night
            } else {
                dayISO = intent.dayISO ?? activeDayISO
            }
            let zoneID = state.zoneID
            let expectedRev = state.sourceRevision
            let protocolId = isCreate ? "new-protocol" : (state.protocolIds.first ?? "default")
            let sessionId = model.store.id.uuidString
            let generation = Int64(model.sources.modeGeneration)
            let nowSec = model.sessionSnapshot().epochSeconds

            problem = nil
            saving = true
            Task {
                defer { saving = false }
                do {
                    let receipt = try await model.writeBothStores { strapStore, journalStore in
                        let cmd = TrialCommand(
                            sessionId: sessionId,
                            generation: generation,
                            dayISO: dayISO,
                            zoneID: zoneID,
                            operationId: opId,
                            expectedRevision: expectedRev,
                            trialId: resolvedTrialId,
                            protocolId: protocolId,
                            draftId: formattedDraft
                        )
                        return try await GooseCore.applyTrial(
                            cmd,
                            strap: strapStore,
                            journal: journalStore,
                            nowSec: nowSec
                        )
                    }
                    if isCreate {
                        selectedTrialId = receipt.trialId
                    }
                    projected = nil
                    refreshTick += 1
                    model.refresh()
                } catch is CancellationError {
                    return
                } catch BehavioursCoreError.trialPhaseIncomplete {
                    // The card already shows the frozen requirement and the current count.
                    problem = "Finish recording this phase before advancing."
                } catch TrialVersionGate.Refusal.stale {
                    projected = nil
                    refreshTick += 1
                    problem = "The trial changed. Check the current phase before trying again."
                } catch {
                    // Reload before allowing another mutation if a replacement stopped between writes.
                    projected = nil
                    refreshTick += 1
                    problem = GooseJournalController.reason(error, otherwise: "Goose could not save the trial. Check it and try again.")
                }
            }
        case .cancel:
            problem = nil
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
