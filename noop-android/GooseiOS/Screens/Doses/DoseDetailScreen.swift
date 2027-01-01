import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// One compound with its open dose: page type 2. The level, its history, the dose as it is stored, the night after it, and the doses
/// before it. The twin of `DoseDetailScreen.kt`.
///
/// `doseId` is the dose a list row was tapped for. Without one the last dose is open. It works nothing out: the levels are the core's
/// (`JournalLevels`), what else the journal knows is in `DosePageReads`, and the words are the formatter's.
struct DoseDetailScreen: View {
    let compoundId: String
    var doseId: String? = nil
    var historySelection: DoseHistory.Selection? = nil

    /// How far back the plot reaches.
    enum Span: Int, CaseIterable {
        case week = 7, month = 30, quarter = 90, all = 0

        var id: String { String(rawValue) }
        var label: String { self == .all ? "All" : GooseFormatter.counted(rawValue, "day") }
    }

    private struct Key: Equatable {
        let day: PkLocalDate
        let serial: Int
        let source: DoseHistory.Source
        let isRead: Bool
    }

    private struct SpanKey: Equatable {
        let key: Key
        let doses: [GooseDoseRecord]
        let first: PkLocalDate
        let last: PkLocalDate
        let zone: PkZone

        var start: Int64 { DoseDueSlots.logicalDayWindow(first, zone: zone).start }
        var end: Int64 { DoseDueSlots.logicalDayWindow(last, zone: zone).end }

        @MainActor init(_ page: Page, span: Span) {
            key = page.key
            doses = page.doses
            zone = page.plotZone
            // "All" includes the first dose and never shows less than a week.
            let day = page.key.day
            let oldest = page.doses.last?.logicalDay(or: page.zone) ?? day
            let days = span == .all ? max(Span.week.rawValue, Int(day.epochDay - oldest.epochDay) + 1) : span.rawValue
            first = day.plusDays(-Int64(days - 1))
            last = page.isToday ? day.plusDays(Int64(DoseHistory.daysAhead(days))) : day
        }
    }

    private struct DoseKey: Equatable {
        let key: Key
        let dose: GooseDoseRecord?
    }

    private enum Sheet: String, Identifiable {
        case edit, felt, sites

        var id: Self { self }
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    @State private var span = Span.month
    @State private var spanned: (key: SpanKey, levels: RecoveryRead<JournalLevels>)?
    @State private var reads: (key: Key, reads: DosePageReads)?
    @State private var opened: (key: DoseKey, reads: DoseReads)?
    @State private var origin: DoseHistory.Origin?
    @State private var followedDay: PkLocalDate?
    /// The dose this page was open for was deleted here. Its place then holds the list of the others.
    @State private var deletedId: String?
    @State private var sheet: Sheet?
    @State private var working = false
    /// Why the last Delete did nothing.
    @State private var problem: String?

    var body: some View {
        let page = Page(self)
        let spanKey = SpanKey(page, span: span), doseKey = DoseKey(key: page.key, dose: page.open)
        GooseDetailPage(header: header, card: {
            if let error = model.pageRead.error { notLoaded(error) }
        }, figure: {
            figure(page)
        }, stateLine: {
            if let words = page.stateLine { GooseText(words, role: .body) }
            if page.isBedAssumed { AssumedBedtimeLine(bed: page.bed, zone: page.zone, canBeSet: false) }
        }, history: {
            history(page, spanKey)
        }, parts: dose(page), source: page.open.map { [nightAfter($0, page)] } ?? [], earlier: earlier(page), related: [response(page), related(page)])
        .onAppear {
            origin?.restore(model)
            origin = nil
        }
        .task(id: page.key) {
            guard let bundle = page.bundle, historySelection == nil || historySelection?.source == page.key.source else { return }
            let removed = deletedId
            await model.loadDoseDetail(compoundId)
            let next = await DosePageReads.read(model, bundle, compoundId: id)
            guard !Task.isCancelled, page.key.source == DoseHistory.Source(model), model.pageDay == page.key.day,
                  page.key.serial == model.bundleSerial else { return }
            reads = (page.key, next)
            // Undo can also come from the full Undo list after the notice has left.
            if let removed, removed == deletedId, next.all.answer?.contains(where: { $0.id == removed }) == true {
                deletedId = nil
            }
            // Follow an edit or its Undo only when still on the selected record's day.
            // A refusal, missing ID or manual day step must not choose another event.
            if let selection = historySelection, origin == nil,
               let moved = selection.movedDay(in: next.all.answer, from: followedDay ?? selection.day,
                                              showing: page.key.day, zone: page.zone, today: model.journalToday) {
                followedDay = moved
                model.stepPage(moved.epochDay - page.key.day.epochDay)
            }
        }
        .task(id: spanKey) { await readSpan(spanKey, page) }
        .task(id: doseKey) {
            guard let open = page.open, let bundle = page.bundle else { return }
            let next = await DoseReads.read(model, bundle, dose: open)
            if !Task.isCancelled { opened = (doseKey, next) }
        }
        .sheet(item: $sheet) { item in
            // These editors live outside the shell modal. Keep the Journal push through
            // pane changes, failed saves and cancelled dismissals until the sheet leaves.
            content(item, page)
                .modifier(GooseJournalEditorHold(visible: item == .edit || item == .felt))
        }
        .onChange(of: page.key.source) { _, _ in
            sheet = nil
            deletedId = nil
            problem = nil
        }
        .accessibilityIdentifier("screen.doseDetail")
    }

    private var id: String { JournalPage.canonical(compoundId) }

    // MARK: The day

    /// What the slots share.
    @MainActor private struct Page {
        let bundle: GooseSnapshotBundle?
        let key: Key
        let hasFailed: Bool
        let reads: DosePageReads?
        /// Every dose of the compound up to this day, the latest first.
        let doses: [GooseDoseRecord]
        let historyCount: Int?
        let open: GooseDoseRecord?
        let spec: PkCompoundSpec?
        let name: String
        let zone: PkZone
        let plotZone: PkZone
        let now: Int64
        let bed: Int64
        let today: PkLocalDate
        /// What the core says of the compound on board, for today.
        let onBoard: SubstancesSnapshot.OnBoard?
        let level: JournalLevels.Level?

        var isToday: Bool { bundle?.isPastDay != true }
        var hasCurve: Bool { spec.map(GoosePkSampling.isDrawn) ?? false }
        var stateLine: String? {
            if let leftOut = onBoard?.dosesLeftOut?.text { return leftOut }
            if case .bloodAlcohol? = level?.curve.measure { return bundle?.weightAssumed }
            return nil
        }
        /// The figure of a past day is of its bedtime, which nobody set. That of today is of now.
        var isBedAssumed: Bool { !isToday && bundle?.bedtimeAssumed != nil }

        init(_ screen: DoseDetailScreen) {
            let model = screen.model, bundle = model.pageRead.bundle, id = screen.id
            // Keep an open editor through a refresh. A history action requires
            // the selected record from the current read before it can reappear.
            let source = DoseHistory.Source(model)
            let reads = screen.reads.flatMap {
                $0.key.day == model.pageDay && $0.key.source == source &&
                    (screen.historySelection == nil || $0.key.serial == model.bundleSerial || screen.sheet != nil) ? $0.reads : nil
            }
            let time = model.sessionSnapshot(), now = bundle?.today.nowEpochSec ?? time.epochSeconds, spec = bundle?.compounds.spec(id)
            let zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone)
            let all = reads?.all.answer?.filter { $0.id != screen.deletedId }
            let records = all ?? DoseHistory.history(bundle?.inputs.today.doses ?? [], of: id).filter { $0.id != screen.deletedId }
            self.bundle = bundle
            self.key = Key(day: model.pageDay, serial: model.bundleSerial, source: source, isRead: bundle != nil)
            self.hasFailed = model.pageRead.error != nil
            self.reads = reads
            self.historyCount = all?.count
            if let selection = screen.historySelection {
                let open = selection.source == source ? selection.record(in: all, showing: model.pageDay, zone: zone, now: time.epochSeconds) : nil
                self.open = open
                self.plotZone = open.map { selection.plotZone(for: $0, on: model.pageDay, phone: zone) } ?? zone
                self.doses = records.filter { $0.takenAtEpochSec <= time.epochSeconds && $0.logicalDay(or: zone) <= model.pageDay }
            } else {
                let doses = records.filter { $0.takenAtEpochSec <= now }
                self.doses = doses
                self.open = screen.deletedId != nil ? nil : doses.first { screen.doseId == nil || $0.id == screen.doseId }
                self.plotZone = zone
            }
            self.spec = spec
            self.name = spec?.name ?? GooseAppModel.compoundName(id)
            self.zone = zone
            self.now = now
            self.bed = bundle?.today.bedtimeEpochSec ?? now
            self.today = model.today
            self.onBoard = bundle?.isPastDay == false ? bundle?.substances.onBoard.first { JournalPage.canonical($0.compoundId) == id } : nil
            self.level = bundle.flatMap { JournalLevels($0)[id] }
        }

        var labelZone: PkZone { bundle.map { PkZone.timeZone($0.timeZone) } ?? zone }

        func when(_ dose: GooseDoseRecord) -> String {
            GooseFormatter.doseDateTime(dose.takenAtEpochSec, zone: labelZone, today: today, loggedOffsetSec: dose.utcOffsetSeconds)
        }
    }

    private var header: GooseHeader {
        let day = model.pageDay, today = model.today, isToday = day >= today
        func go(_ next: PkLocalDate) { model.stepPage(next.epochDay - model.pageDay.epochDay) }
        // A compound's page has no strap chip, so it has no time of the last sync either.
        return GooseHeader(title: model.pageRead.bundle?.compounds.spec(compoundId)?.name ?? GooseAppModel.compoundName(compoundId), titleShrinks: true, back: GooseAction(label: "Back") { dismiss() }, day: GooseHeaderDay(
            dateText: GooseFormatter.shortDate(day, today: today), isToday: isToday, previous: { go(day.plusDays(-1)) },
            next: isToday ? nil : { go(day.plusDays(1)) }, goToToday: { model.resetPage() },
            openCalendar: { navigator?.modal = .calendar(.page) }, spokenDate: GooseFormatter.longDate(day)))
    }

    private func notLoaded(_ why: String) -> some View {
        let again = GooseSheetButton(action: GooseAction(label: "Try again") { model.refresh() }, kind: .main)
        let back = GooseSheetButton(action: GooseAction(label: "Go to today") { model.resetPage() }, kind: .secondary)
        let isToday = !model.showsPastDay
        return GooseCard(title: GooseFormatter.dayDidNotLoad(model.pageDay, today: model.today),
                         lines: [isToday ? why : "Goose could not read this day from the phone. Other days still work."], buttons: isToday ? [again] : [back, again])
    }

    // MARK: The figure

    private func figure(_ page: Page) -> some View {
        let label = page.bundle == nil ? "Level" : page.isBedAssumed ? GooseFormatter.levelTitleAt(page.bed, zone: page.zone)
            : GooseFormatter.levelTitle(page.isToday ? page.now : page.bed, atBed: !page.isToday, zone: page.zone)
        let half = page.spec?.halfLifeHours
        return GooseFigure(shown: level(page), label: label, size: .medium, supporting: half.map { hours in
            let range = page.spec?.provenance.halfLifeRangeHours.flatMap { $0.contains(hours) && $0.lowerBound < $0.upperBound ? $0 : nil }
            return .reading(label: "Half-life", shown: .value(GooseFormatter.halfLife(hours: hours)),
                            line: range.map { GooseFormatter.halfLifeRange(low: $0.lowerBound, high: $0.upperBound) })
        })
        .accessibilityIdentifier("doseDetail.currentLevel")
    }

    /// Always a level where there can be one: a compound's own page shows also what is too little for the lists.
    private func level(_ page: Page) -> GooseShown {
        guard let bundle = page.bundle else { return page.hasFailed ? .missing(.notLoaded) : .loading }
        guard page.hasCurve else { return .missing(.noCurve) }
        if let onBoard = page.onBoard { return GooseShown.value(JournalPage.levelReadout(onBoard, in: bundle)).withReason() }
        let moment = page.isToday ? page.now : page.bed
        if let level = page.level, let now = GooseLevelMath.level(level.curve.points, at: moment) { return GooseShown.value(level.curve.measure.readout(now)).withReason() }
        guard page.reads?.all.isRead == true else { return page.doses.isEmpty ? .loading : .missing(.notMeasured) }
        if page.reads?.all.hasFailed == true { return .missing(.notLoaded) }
        guard !page.doses.isEmpty else { return .missing(.notLogged) }
        // Nothing of it reaches this day any more.
        return page.doses.contains { $0.doseUnknown != true } ? page.spec.map { .value(GooseFormatter.level(0, unit: $0.defaultDose.unit)) } ?? .missing(.notLoaded)
            : .missing(.notMeasured)
    }

    // MARK: The history

    private func readSpan(_ key: SpanKey, _ page: Page) async {
        guard let bundle = page.bundle, page.hasCurve else { return }
        let doses = key.doses, id = self.id, start = key.start, end = key.end
        let read = await Task.detached { () -> RecoveryRead<JournalLevels> in
            do { return .done(try JournalLevels(bundle, from: start, to: end, doses: doses, only: id)) } catch { return .notLoaded }
        }.value
        if !Task.isCancelled { spanned = (key, read) }
    }

    private func history(_ page: Page, _ key: SpanKey) -> some View {
        let read = spanned.flatMap { $0.key == key ? $0.levels : nil } ?? .loading
        let curve = read.answer?[id]?.curve
        let hasFailed = page.hasFailed || read.hasFailed
        let isWaiting = page.bundle == nil ? !page.hasFailed : page.hasCurve && !read.isRead
        let mark = page.bundle.map { RecoveryBoard.mark(id, $0) } ?? .noCurve
        return VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            edgeToEdge {
                if isWaiting || hasFailed {
                    GooseLevelPlot(curves: [], start: key.start, end: key.end, zone: key.zone,
                                   height: 138, emptyReason: .notLoaded, loading: isWaiting)
                } else {
                    GooseHistoryPlot(points: (curve?.points ?? []).map { GooseHistoryPoint(at: $0.at, level: $0.level) },
                                     measure: curve?.measure ?? .dose(page.spec?.defaultDose.unit ?? .mg), doses: page.doses.map(\.takenAtEpochSec), openDose: page.open?.takenAtEpochSec, mark: mark, first: key.first,
                                     last: key.last, today: page.today, zone: key.zone, now: page.isToday ? page.now : nil)
                }
            }
            .accessibilityIdentifier("doseDetail.exposure")
            GooseChoice(options: Span.allCases.map { GooseChoiceOption(id: $0.id, label: $0.label) }, selected: span.id, layout: .range) { id in
                if let next = Int(id).flatMap(Span.init(rawValue:)) { span = next }
            }
        }
    }

    // MARK: The open dose

    private func dose(_ page: Page) -> [GooseSection] {
        guard page.bundle != nil else {
            return [GooseSection("Doses") { GooseListRow(title: "Doses", kind: .reading(page.hasFailed ? .missing(.notLoaded) : .loading)) }]
        }
        guard let open = page.open else {
            if historySelection != nil, page.reads?.all.hasFailed == true {
                return [GooseSection("Doses") { GooseListRow(title: "Doses", kind: .reading(.missing(.notLoaded))) }]
            }
            if page.doses.isEmpty, page.reads?.all.isRead != true { return [GooseSection("Doses") { GooseListRow(title: "Doses", kind: .reading(.loading)) }] }
            if page.doses.isEmpty {
                return [GooseSection("Doses", rows: {}, above: {
                    GooseEmptyState(title: "No doses logged", sentence: "Its level and its history show once a dose is logged.").accessibilityIdentifier("doseDetail.empty")
                })]
            }
            return []
        }
        let amount = JournalPage.amount(open), route = open.route, extra = opened.flatMap { $0.key == DoseKey(key: page.key, dose: open) ? $0.reads : nil }
        let isInjected = route.map(InjectionSiteRotationAdvisor.requiresRotation) ?? false, isReadable = open.unreadable != true
        let repeated = GooseFormatter.repeatedDoseTime(open.takenAtEpochSec, zone: page.labelZone, loggedOffsetSec: open.utcOffsetSeconds)
        return [GooseSection(page.when(open), detail: GooseFormatter.onThisPhone(open.takenAtEpochSec, loggedOffsetSec: open.utcOffsetSeconds, zone: page.labelZone, today: page.today)) {
            GooseListRow(title: "Amount", kind: isReadable ? .fact("", readout: amount) : .reading(.missing(.notLoaded)))
            GooseListRow(title: "Route", kind: .fact(GooseFormatter.route(route)))
            if isInjected || open.injectionSite != nil { GooseListRow(title: "Site", kind: .fact(GooseFormatter.site(open.injectionSite?.rawValue) ?? GooseMissing.notRecorded.text)) }
            if isInjected || route == .ivBolus || open.lotId != nil { vial(open, extra) }
            if let own = open.overrideHalfLifeHours { GooseListRow(title: "Half-life for this dose", kind: .fact("", readout: GooseFormatter.halfLife(hours: own))) }
            note(extra)
            GooseListRow(title: "How it felt", kind: felt(extra)) { sheet = .felt }
                .accessibilityIdentifier("doseDetail.felt")
        } below: {
            VStack(alignment: .leading, spacing: GooseSpacing.s40) {
                GooseButton(label: "Edit dose", kind: .secondary, enabled: isReadable && !model.writing && extra?.isRead == true,
                            spoken: repeated.map { "Edit dose, \($0)" }) { sheet = .edit }
                    .accessibilityIdentifier("doseDetail.edit")
                VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                    GooseButton(label: GooseFormatter.deleteDoseButton(amount, moment: open.takenAtEpochSec, zone: page.labelZone, today: page.today,
                                                                       loggedOffsetSec: open.utcOffsetSeconds),
                                kind: .destructive, enabled: isReadable && !model.writing, working: working) { delete(open, page, extra) }
                        .accessibilityIdentifier("doseDetail.delete")
                    if let problem { GooseProblemLine(text: problem) }
                }
            }
        }]
    }

    /// The vial and what was drawn from it, whole. A vial that was closed or deleted since is still named.
    @ViewBuilder private func vial(_ dose: GooseDoseRecord, _ extra: DoseReads?) -> some View {
        if dose.lotId == nil {
            GooseListRow(title: "Vial", kind: .fact("No vial"))
        } else if let lot = extra?.vial {
            GooseVialRow(draw: DoseDrawing.draw(dose.doseUnknown == true ? nil : DoseQuantity(dose.amount, dose.unit), from: lot, among: extra?.vials ?? []),
                         canBeUsed: 1) { openVials() }
        } else {
            GooseListRow(title: "Vial", kind: .reading(extra == nil ? .loading : .missing(.notLoaded)))
        }
    }

    @ViewBuilder private func note(_ extra: DoseReads?) -> some View {
        switch extra?.note {
        case nil, .loading?: GooseListRow(title: "Note", kind: .reading(.loading))
        case .notLoaded?: GooseListRow(title: "Note", kind: .reading(.missing(.notLoaded)))
        case .done(let words)?:
            if words.isEmpty { GooseListRow(title: "Note", kind: .fact("None")) } else { GooseListRow(title: "Note", detail: words, kind: .fact()) }
        }
    }

    private func openVials() { navigator?.path.append(VialsRoute()) }

    private func felt(_ extra: DoseReads?) -> GooseRowKind {
        switch extra?.felt {
        case nil, .loading?: .value(.loading)
        case .notLoaded?: .value(.missing(.notLoaded))
        case .done(let notes)?: .link(notes.isEmpty ? "None" : GooseFormatter.counted(notes.count, "note"))
        }
    }

    /// It goes at once. The notice names it and what came back into its vial, and Undo is there for 15 minutes.
    private func delete(_ dose: GooseDoseRecord, _ page: Page, _ extra: DoseReads?) {
        let source = page.key.source
        guard !working, let bundle = page.bundle, source == DoseHistory.Source(model), model.pageDay == page.key.day else { return }
        let operationId = "del-undo:\(dose.id):\(model.sessionSnapshot().epochMillis)"
        guard let write = model.journal.removeDose(id: dose.id, operationId: operationId, source: bundle.mode) else { return }
        let title = GooseFormatter.deletedDose(JournalPage.amount(dose), compound: page.name, moment: dose.takenAtEpochSec, zone: page.labelZone, today: page.today,
                                               loggedOffsetSec: dose.utcOffsetSeconds)
        let model = self.model, notices = self.notices
        working = true
        problem = nil
        Task {
            let result = await write.value
            working = false
            guard source == DoseHistory.Source(model) else { return }
            guard result == .saved else {
                if case .failed(let message) = result { problem = message }
                return
            }
            // A page opened for this dose stays, with the others in its place.
            deletedId = dose.id
            await model.settle()
            guard source == DoseHistory.Source(model) else { return }
            let vial = await DoseNotices.vial(dose.lotId, in: model).map { GooseFormatter.vialBackTo($0.name, left: $0.left, unit: $0.unit) }
            guard source == DoseHistory.Source(model) else { return }
            notices?.show(id: operationId, title: title, detail: GooseFormatter.withUndo([vial].compactMap { $0 })) {
                let failed = await DoseNotices.undo(operationId, in: model, board: notices, source: source)
                if failed == nil, source == DoseHistory.Source(model) { deletedId = nil }
                return failed
            }
        }
    }

    // MARK: The night after it

    private func nightAfter(_ dose: GooseDoseRecord, _ page: Page) -> GooseSection {
        let night = DoseDueSlots.nightDay(afterDoseOn: dose.logicalDay(or: page.zone))
        let read = opened.flatMap { $0.key == DoseKey(key: page.key, dose: dose) ? $0.reads.night : nil } ?? .loading
        guard night <= page.today else {
            return GooseSection("The night after", fact: GooseFormatter.shortDate(night, today: page.today), rows: {}, above: {
                GooseText("That night is still to come.", role: .body)
            })
        }
        func shown(_ value: Double?, _ write: (Double) -> GooseReadout) -> GooseShown {
            switch read {
            case .loading: .loading
            case .notLoaded: .missing(.notLoaded)
            case .done(let figures): value.map { GooseShown.value(write($0)) } ?? .missing(figures.why)
            }
        }
        let figures = read.answer
        return GooseSection("The night after", fact: GooseFormatter.shortDate(night, today: page.today)) {
            GooseListRow(title: "Sleep", kind: .value(shown(figures?.sleepMinutes) { GooseFormatter.duration(minutes: $0) })) { open(night, .instrument(.nightBreakdown)) }
            GooseListRow(title: "Recovery", kind: .value(shown(figures?.recovery) { GooseFormatter.percent($0) })) { open(night, .recoveryDetail) }
            GooseListRow(title: "HRV", kind: .value(shown(figures?.hrvMs) { GooseFormatter.hrv(ms: $0) })) { open(night, .metricHistory(metricKey: "hrv")) }
        }
    }

    /// The pages of a night show the day that is chosen for the whole app. Journal's own day is held first, so that Back finds this page
    /// as it was.
    private func open(_ night: PkLocalDate, _ route: GooseRoute) {
        model.stepPage(0)
        model.selectDay(night)
        navigator?.open(route)
    }

    // MARK: Earlier doses

    private func earlier(_ page: Page) -> [GooseSection] {
        let before = page.open.map { open in page.doses.filter { ($0.takenAtEpochSec, $0.id) < (open.takenAtEpochSec, open.id) } } ?? page.doses
        guard !page.doses.isEmpty, !before.isEmpty || page.doses.count > 1 else { return [] }
        return [GooseSection(page.open == nil ? "Doses" : "Earlier doses", count: before.count) {
            ForEach(before.prefix(3), id: \.id) { dose in
                DoseHistoryRow(dose: dose, bundle: page.bundle, zone: page.zone, today: page.today) {
                    origin = DoseHistory.open(dose, zone: page.zone, source: page.key.source, model: model, navigator: navigator)
                }
            }
            if page.reads?.all.isRead == true {
                GooseListRow(title: "All doses", kind: .link(page.historyCount.map { String($0) })) {
                    guard page.key.source == DoseHistory.Source(model) else { return }
                    navigator?.path.append(DoseHistoryRoute.list(id, page.key.source))
                }
                .accessibilityIdentifier("doseDetail.history")
            }
        }]
    }

    // MARK: Body response

    /// The nights with it against the nights without. Until the core has enough of both, how far it is.
    private func response(_ page: Page) -> GooseSection {
        let detail = model.doseDetail(compoundId)
        guard let detail, page.bundle != nil else {
            return GooseSection("Body response") { GooseListRow(title: "Nights after a dose", kind: .reading(page.hasFailed ? .missing(.notLoaded) : .loading)) }
        }
        if detail.daysNotLoaded {
            return GooseSection("Body response") { GooseListRow(title: "Nights after a dose", kind: .reading(.missing(.notLoaded))) }
        }
        let tabs = detail.snapshot.tabs.filter { ComparedNights(nWith: $0.nWith, nWithout: $0.nWithout).isEnough }
        guard tabs.isEmpty else {
            return GooseSection("Body response") {
                ForEach(tabs, id: \.metricKey) { tab in
                    let words = GooseMetricWords.forKey(tab.metricKey), from = Double(tab.meanWithout), to = Double(tab.meanWith)
                    GooseListRow(title: words.label, detail: GooseFormatter.comparedNights(with: tab.nWith, without: tab.nWithout),
                                 kind: .reading(.value(tab.metricKey == "sleep" ? GooseFormatter.lengthChange(from: from, to: to)
                                     : GooseFormatter.change(from: from, to: to, unit: words.unit))))
                        .accessibilityIdentifier("doseDetail.tab.\(tab.metricKey)")
                }
            } note: {
                GooseText("The average night after a dose, against the average of the other nights.", role: .detail)
            }
        }
        // Every outcome waits for its own nights. The one that has the most says how far the page is.
        let most = detail.nights.max { $0.with < $1.with }.map { ComparedNights(nWith: $0.with, nWithout: $0.without) } ?? ComparedNights(nWith: 0, nWithout: 0)
        let leftOut = detail.nights.first.flatMap { GooseFormatter.restOrSickAmong($0.leftOut) }
        return GooseSection("Body response") {
            GooseListRow(title: most.isShortWithout ? "Nights without a dose" : "Nights after a dose", kind: .fact("", readout: GooseFormatter.nightsSoFar(most.have, need: most.need)))
        } note: {
            if let leftOut { GooseText(leftOut, role: .detail) }
        } above: {
            GooseText(GooseFormatter.nightsCompared(needed: most.need, without: most.isShortWithout), role: .body)
        }
    }

    // MARK: Related

    private func related(_ page: Page) -> GooseSection {
        let isInjected = Self.injectedRoute(of: id, doses: page.doses, page: page.bundle) != nil
        let reads = page.reads
        return GooseSection("Related") {
            GooseListRow(title: "Program", kind: .link(program(page))) {
                if let programId = reads?.programId, page.bundle?.substances.programs.contains(where: { $0.id == programId }) == true {
                    navigator?.open(.stackDetail(programId: programId))
                } else {
                    navigator?.modal = .schedule(.list)
                }
            }
            .accessibilityIdentifier("doseDetail.program")
            if isInjected || reads?.hasVial == true {
                GooseListRow(title: "Vials", kind: reads?.supply.hasFailed == true ? .value(.missing(.notLoaded)) : .link(vials(page))) { openVials() }
                    .accessibilityIdentifier("doseDetail.vials")
            }
            if isInjected {
                GooseListRow(title: "Sites", kind: .link(reads?.nextSite.flatMap { GooseFormatter.siteNext($0.rawValue) })) { sheet = .sites }
                    .accessibilityIdentifier("doseDetail.sites")
            }
        }
    }

    private func program(_ page: Page) -> String? {
        guard let bundle = page.bundle else { return nil }
        guard let record = bundle.inputs.today.schedules.first(where: { $0.active != false && JournalPage.canonical($0.compoundId) == id }) else { return "None" }
        return JournalPage.state(record, in: bundle).flatMap { $0.stepCount > 1 ? GooseFormatter.stepOf($0.stepNumber, of: $0.stepCount) : nil }
    }

    private func vials(_ page: Page) -> String? {
        guard let supply = page.reads?.supply.answer else { return nil }
        if supply.open == 0 { return "None" }
        if supply.open > 1 { return GooseFormatter.inUse(supply.open) }
        return supply.left.map { GooseFormatter.dosesLeft($0.count, useBy: $0.useByIso.flatMap(PkLocalDate.init(iso:)), today: page.today) }
            ?? GooseFormatter.inUse(supply.open)
    }

    // MARK: Sheets

    @ViewBuilder private func content(_ sheet: Sheet, _ page: Page) -> some View {
        Group {
            switch sheet {
            case .edit:
                if let open = page.open, let bundle = page.bundle, let extra = opened.flatMap({ $0.key.key.source == page.key.source && $0.key.dose?.id == open.id ? $0.reads : nil }) {
                    DoseEditSheet(dose: open, name: page.name, bundle: bundle, stored: extra, history: page.reads?.injections ?? JournalPage.allDoses(bundle),
                                  now: model.sessionSnapshot().epochSeconds, source: page.key.source) { self.sheet = nil }
                }
            case .felt:
                if let open = page.open {
                    DoseFeltSheet(dose: open, name: page.name, zone: page.zone, today: page.today, source: page.key.source) { self.sheet = nil }
                }
            case .sites: sites(page)
            }
        }
        .environment(\.gooseTheme, theme)
        .preferredColorScheme(.dark)
    }

    private func sites(_ page: Page) -> some View {
        let route = Self.injectedRoute(of: id, doses: page.doses, page: page.bundle) ?? .subcutaneous
        let status = SiteRotationSheet.rotation(route: route, doses: page.reads?.injections ?? page.bundle.map(JournalPage.allDoses) ?? [], nowEpochSec: page.now)
        return SiteRotationSheet(zones: SiteRotationSheet.zones(from: status, route: route), cooldownDays: status.cooldownDays, historyState: status.historyState, onSelect: nil)
    }

    /// The route this compound is injected by, or nil for one that is not: as last logged, as it is due, else as the library
    /// has it. The core says which routes are injected. Sites and vials are offered only for one that has it.
    static func injectedRoute(of compoundId: String, doses: [GooseDoseRecord], page: GooseSnapshotBundle?) -> Route? {
        let id = JournalPage.canonical(compoundId)
        let due = page?.today.dueGroups.flatMap(\.items).filter { JournalPage.canonical($0.compoundId) == id }.map(\.route) ?? []
        let usual = page?.compounds.spec(id)?.defaultRoute ?? PkCompoundCatalog.findByIdOrAlias(id)?.defaultRoute
        return (doses.compactMap(\.route) + due + [usual].compactMap { $0 }).first(where: InjectionSiteRotationAdvisor.requiresRotation)
    }
}

// MARK: - What the page reads

/// What the journal knows of a compound besides the day's bundle. Each has its own answer.
struct DosePageReads: Sendable {
    struct Supply: Sendable {
        /// The vials of the compound a dose can still come out of.
        let open: Int
        /// The doses left in the one that is open.
        let left: DosesLeft?
    }

    /// Every dose of the compound, however old, the latest first.
    var all = RecoveryRead<[GooseDoseRecord]>.loading
    var supply = RecoveryRead<Supply>.loading
    var hasVial = false
    /// Every injection of every compound: a site rests from the needle and not from what was in it.
    var injections: [GooseDoseRecord]?
    /// The core's suggestion. Never a record.
    var nextSite: InjectionSite?
    var programId: String?

    @MainActor
    static func read(_ model: GooseAppModel, _ bundle: GooseSnapshotBundle, compoundId id: String) async -> DosePageReads {
        var out = DosePageReads()
        let zone = bundle.inputs.today.zone.pkZone, now = bundle.today.nowEpochSec
        out.programId = bundle.inputs.today.schedules.first { $0.active != false && JournalPage.canonical($0.compoundId) == id }?.programId
        if model.isFixtureLaunch {
            out.all = .done(DoseHistory.history(bundle.inputs.today.doses, of: id))
            out.supply = .done(Supply(open: 0, left: nil))
        } else {
            do {
                let every = try await model.readJournal { try await DoseHistory.stored($0) }
                out.all = .done(DoseHistory.history(every, of: id))
                out.injections = every
            } catch { out.all = .notLoaded }
            do {
                let (supply, hasVial) = try await model.readJournal { journal -> (Supply, Bool) in
                    let lots = try await journal.listInventoryLots(compoundId: nil, activeOnly: false).filter { JournalPage.canonical($0.compoundId) == id }
                    let use = VialRule.inUse(lots, atSec: now, zone: zone)
                    guard let vial = use.vial else { return (Supply(open: use.open.count, left: nil), !lots.isEmpty) }
                    let schedules = try await journal.listSchedules()
                    let left = try LotSupplyEvaluator.supply(lot: vial, presets: try await journal.listPresets(compoundId: nil), schedules: schedules,
                                                             history: try await journal.supplyHistory(schedules, nowEpochSec: now, zone: zone), nowEpochSec: now, zone: zone)
                    return (Supply(open: 1, left: left.dosesLeft), true)
                }
                (out.supply, out.hasVial) = (.done(supply), hasVial)
            } catch { out.supply = .notLoaded }
        }
        if let route = DoseDetailScreen.injectedRoute(of: id, doses: out.all.answer ?? [], page: bundle) {
            let uses = SiteUse.of((out.injections ?? JournalPage.allDoses(bundle)).filter { $0.takenAtEpochSec <= now }, zone: zone)
            out.nextSite = InjectionSiteRotationAdvisor.recommendNextSite(route: route, uses: uses, nowEpochSec: now)?.recommendedSite
        }
        return out
    }
}

/// What the journal and the strap's store know of the one dose that is open.
struct DoseReads: Sendable {
    struct Night: Sendable {
        let sleepMinutes: Double?
        let recovery: Double?
        let hrvMs: Double?
        /// Why one of them is missing.
        let why: GooseMissing
    }

    var note = RecoveryRead<String>.loading
    var felt = RecoveryRead<[DoseSessionNote]>.loading
    /// The vial it names, also one that was closed or deleted since.
    var vial: InventoryLot?
    var vials: [InventoryLot] = []
    var presets: [PkPreset] = []
    var night = RecoveryRead<Night>.loading

    /// Nothing is changed of a dose whose note or vials could not be read: the form would write back less than there was.
    var isRead: Bool { note.answer != nil }

    @MainActor
    static func read(_ model: GooseAppModel, _ bundle: GooseSnapshotBundle, dose: GooseDoseRecord) async -> DoseReads {
        var out = DoseReads()
        let zone = bundle.inputs.today.zone.pkZone, nightIso = DoseDueSlots.nightDay(afterDoseOn: dose.logicalDay(or: zone)).description
        guard !model.isFixtureLaunch else {
            (out.note, out.felt) = (.done(""), .done([]))
            let day = bundle.inputs.trends.days.first { $0.dayIso == nightIso }?.finished
            out.night = .done(Night(sleepMinutes: day?.sleepMinutes, recovery: day?.recoveryPct, hrvMs: day?.hrvMs, why: .noSleep))
            return out
        }
        let id = dose.id, lotId = dose.lotId
        do {
            let stored = try await model.readJournal { journal -> (String, [DoseSessionNote], InventoryLot?, [InventoryLot], [PkPreset]) in
                guard let event = try await journal.getDoseById(id) else { throw GooseStoreError.notFound }
                var vial: InventoryLot?
                if let lotId { vial = try await journal.getInventoryLot(lotId) }
                return (event.note, try await journal.getDoseNotes(id), vial, try await journal.listInventoryLots(compoundId: nil, activeOnly: false),
                        try await journal.listPresets(compoundId: nil))
            }
            (out.note, out.felt, out.vial, out.vials, out.presets) = (.done(stored.0), .done(stored.1), stored.2, stored.3, stored.4)
        } catch { (out.note, out.felt) = (.notLoaded, .notLoaded) }
        let now = model.sessionNow()
        do {
            out.night = .done(try await model.readStrapStore { whoop in
                let day = try await CoreRead.dayChecked(nightIso, reader: try GooseLiveInputs.reader(whoop), now: now)
                let why: GooseMissing = day?.sleepSettled == false ? .settling : day?.scoresBeingWorkedOut == true ? .beingWorkedOut : .noSleep
                return Night(sleepMinutes: day?.sleepMinutes, recovery: day?.sleepSettled == false ? nil : day?.charge, hrvMs: day?.hrv, why: why)
            })
        } catch { out.night = .notLoaded }
        return out
    }
}
