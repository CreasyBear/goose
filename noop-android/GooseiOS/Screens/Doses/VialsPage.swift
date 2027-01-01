import GooseAppState
import GooseBiohack
import struct StrandCore.GooseClock
import SwiftUI

/// The list of vials, pushed by value.
struct VialsRoute: Hashable {}

/// Every vial the journal has, with what the core says of each. Nothing here is worked out on the page.
struct VialsRead: Sendable {
    let lots: [InventoryLot]
    let supplies: [String: VialSupply]
    let notes: [String: SupplyNote]
    /// The vials a dose can still come out of, the one to use first on top.
    let open: [String]
    let presets: [PkPreset]
    let recipes: Int
    /// Compounds the user deleted. No list offers them.
    let deleted: Set<String>
    let now: Int64

    static let empty = VialsRead(lots: [], supplies: [:], notes: [:], open: [], presets: [], recipes: 0, deleted: [], now: 0)

    static func read(_ journal: SqliteBiohackStore, now: Int64, zone: PkZone) async throws -> VialsRead {
        let lots = try await journal.listInventoryLots(compoundId: nil, activeOnly: false)
        let presets = try await journal.listPresets(compoundId: nil), schedules = try await journal.activeSchedules()
        let history = try await journal.supplyHistory(schedules, nowEpochSec: now, zone: zone)
        var supplies: [String: VialSupply] = [:]
        for lot in lots {
            supplies[lot.id] = try LotSupplyEvaluator.supply(lot: lot, presets: presets, schedules: schedules, history: history, nowEpochSec: now, zone: zone)
        }
        return VialsRead(lots: lots, supplies: supplies, notes: try await journal.supplyNotes().vials,
                         open: VialRule.inUse(lots, atSec: now, zone: zone).open.map(\.id), presets: presets,
                         recipes: try await journal.listStackRecipes(activeOnly: true).count,
                         deleted: try await journal.deletedCompoundIds(), now: now)
    }
}

/// One vial as the list writes it.
struct VialLine: Identifiable {
    let id: String
    let name: String
    let shown: GooseShown
    let left: Double?
    let full: Double?
    let detail: String
    let mark: GooseMark
    /// One dose with its draw. Two programs with two doses have a line each.
    let draws: [String]
    /// What to look at before drawing: `More than one syringe`.
    let problem: String?
    /// How much longer it gives doses, or why it gives none.
    let limit: String?
    let tone: GooseTone
    /// Beside a count that Goose cannot be sure of.
    let doubt: String?

    /// The same words on both phones. The core says that a dose is not counted, and not how many.
    static let mayBeOff = "This count may be too high: a dose was taken from this vial, and nobody knows how much."

    init(_ lot: InventoryLot, in read: VialsRead, compound: String, mark: GooseMark, zone: PkZone) {
        let today = DoseDueSlots.logicalDay(nowSec: read.now, zone: zone), unit = DoseUnit(code: lot.unitLabel)
        func day(_ moment: Int64) -> PkLocalDate { DoseDueSlots.logicalDay(nowSec: moment, zone: zone) }
        let supply = read.supplies[lot.id], lastDay = VialRule.lastDay(of: lot, zone: zone)
        id = lot.id
        name = GooseVialBench.name(lot.id, lot.label, among: read.lots)
        self.mark = mark
        (left, full) = unit == nil ? (nil, nil) : (lot.remainingAmount, lot.initialAmount)
        shown = unit.map { GooseShown.value(GooseFormatter.leftValue(lot.remainingAmount, full: lot.initialAmount, unit: $0)) } ?? .missing(.notLoaded)
        let isMixed = lot.strength != nil
        // Its line below says that it is not mixed.
        detail = isMixed ? GooseFormatter.vialListed(compound, mixed: lot.reconstitutedAtEpochSec.map(day), today: today) : compound
        doubt = read.notes[lot.id] == .mayBeOff ? Self.mayBeOff : nil

        func drawn(_ quantity: DoseQuantity?) -> GooseDraw { DoseDrawing.draw(quantity, from: lot, among: read.lots) }
        func words(_ quantity: DoseQuantity?) -> String {
            drawn(quantity).detail(dose: quantity.map { GooseFormatter.amount($0.amount, unit: $0.unit) })
        }
        if !isMixed {
            (draws, problem, limit, tone) = ([], nil, words(nil), .none)
        } else if VialRule.hasExpired(lot, atSec: read.now, zone: zone), let lastDay {
            (draws, problem, limit, tone) = ([], nil, GooseFormatter.dosesLeft(0, useBy: lastDay, today: today), .low)
        } else if !lot.isActiveDraw {
            (draws, problem, limit, tone) = ([], nil, lot.closedAtEpochSec.map { GooseFormatter.closedOn(day($0), today: today) } ?? "Closed", .none)
        } else {
            let doses: [DoseQuantity?] = supply.map { $0.isOneDose ? [$0.dose] : $0.programs.map { Optional($0.dose) } } ?? [nil]
            draws = doses.reduce(into: []) { lines, dose in
                let line = words(dose)
                if !lines.contains(line) { lines.append(line) }
            }
            problem = doses.lazy.compactMap { drawn($0).problem }.first
            limit = supply?.dosesLeft.map { GooseFormatter.dosesLeft($0.count, useBy: $0.useByIso.flatMap(PkLocalDate.init(iso:)), today: today) }
                ?? lastDay.map { GooseFormatter.useBy($0, today: today) }
            tone = lot.isLowSupply || lot.remainingAmount <= 0 ? .middle : .none
        }
    }
}

/// The vials: page type 5. In use, the one to use first on top, then those that give no dose now, each with the reason. A vial opens its
/// form. Which vial a dose comes from is chosen with the dose, never here. The twin of `VialsPage.kt`.
struct VialsPage: View {
    private enum Item: Identifiable {
        case vial(VialLine)
        case loading(String)
        case notLoaded(String)

        var id: String {
            switch self {
            case .vial(let line): line.id
            case .loading(let id), .notLoaded(let id): id
            }
        }
    }

    enum Opened: Identifiable {
        case new, sites
        case vial(InventoryLot)

        var id: String {
            switch self {
            case .new: "new"
            case .sites: "sites"
            case .vial(let lot): lot.id
            }
        }

        var holdsJournalNavigation: Bool {
            switch self {
            case .new, .vial: true
            case .sites: false
            }
        }
    }

    /// Drawn in a sheet, where a page of the shell opens under it.
    let isInSheet: Bool

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss
    @State private var read = RecoveryRead<VialsRead>.loading
    @State private var opened: Opened?
    @State private var tries = 0

    init(isInSheet: Bool = false, initialOpened: Opened? = nil) {
        self.isInSheet = isInSheet
        _opened = State(initialValue: initialOpened)
    }

    private var bundle: GooseSnapshotBundle? { model.presentBundle }
    private var zone: PkZone { bundle?.inputs.today.zone.pkZone ?? .timeZone(model.sessionSnapshot().zone) }

    var body: some View {
        GooseLibraryPage(
            header: GooseHeader(title: "Vials", back: GooseAction(label: "Back") { dismiss() },
                                trailing: .action(GooseAction(label: "Add vial", enabled: read.answer != nil) { opened = .new }, icon: .plus)),
            card: {
                if read.hasFailed {
                    GooseCard(title: "Your vials did not load", lines: ["Goose could not read them from the phone. No vial or dose was changed."],
                              buttons: [GooseSheetButton(action: GooseAction(label: "Try again") {
                                  read = .loading
                                  tries += 1
                              }, kind: .main)])
                }
            },
            groups: groups,
            row: { row($0) },
            empty: {
                if read.answer != nil {
                    GooseEmptyState(title: "No vials yet", sentence: "A vial gives each injection its draw, and says how many doses are left.",
                                    button: GooseAction(label: "Add vial") { opened = .new })
                        .accessibilityIdentifier("vialBench.empty")
                }
            },
            related: [related]
        )
        .task(id: "\(model.bundleSerial)|\(model.mode.rawValue)|\(tries)") { await load() }
        .onChange(of: opened == nil) { _, isClosed in
            if isClosed { tries += 1 }
        }
        .sheet(item: $opened) { opened in
            sheet(opened)
                .modifier(GooseJournalEditorHold(visible: opened.holdsJournalNavigation))
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .accessibilityIdentifier("screen.vialBench")
    }

    private func load() async {
        let next: RecoveryRead<VialsRead>
        // A picture of a fixture has no journal behind it.
        if model.isFixtureLaunch { next = .done(VialsRead.empty) } else {
            let time = model.sessionSnapshot()
            let now = time.epochSeconds, zone = bundle?.inputs.today.zone.pkZone ?? .timeZone(time.zone)
            do { next = .done(try await model.readJournal { try await VialsRead.read($0, now: now, zone: zone) }) } catch { next = .notLoaded }
        }
        if !Task.isCancelled { read = next }
    }

    // MARK: Rows

    private var groups: [GooseLibraryGroup<Item>] {
        guard let vials = read.answer else {
            let rows: (String) -> [Item] = { group in
                read.hasFailed ? [.notLoaded(group)] : [.loading("\(group)1"), .loading("\(group)2")]
            }
            return [GooseLibraryGroup("In use", items: rows("open")), GooseLibraryGroup("Not in use", items: rows("rest"))]
        }
        guard !vials.lots.isEmpty else { return [] }
        let openRank = Dictionary(uniqueKeysWithValues: vials.open.enumerated().map { ($1, $0) })
        var compoundOrder: [String: (String, String)] = [:]
        for lot in vials.lots where openRank[lot.id] != nil {
            let key = JournalPage.canonical(lot.compoundId), pair = (lot.label, lot.id)
            if let best = compoundOrder[key], best <= pair { continue }
            compoundOrder[key] = pair
        }
        let open = vials.lots.filter { openRank[$0.id] != nil }.sorted { a, b in
            let keyA = JournalPage.canonical(a.compoundId), keyB = JournalPage.canonical(b.compoundId)
            if keyA != keyB {
                return (compoundOrder[keyA] ?? (a.label, a.id)) < (compoundOrder[keyB] ?? (b.label, b.id))
            }
            return (openRank[a.id] ?? .max) < (openRank[b.id] ?? .max)
        }
        let rest = vials.lots.filter { openRank[$0.id] == nil }
        func items(_ lots: [InventoryLot]) -> [Item] { lots.map { .vial(line($0, vials)) } }
        return [GooseLibraryGroup("In use", count: open.isEmpty ? nil : open.count, items: items(open), note: {
            if open.isEmpty { GooseText("No vial can give a dose now.", role: .detail) }
        })] + (rest.isEmpty ? [] : [GooseLibraryGroup("Not in use", count: rest.count, items: items(rest))])
    }

    private func line(_ lot: InventoryLot, _ vials: VialsRead) -> VialLine {
        let id = JournalPage.canonical(lot.compoundId)
        return VialLine(lot, in: vials, compound: bundle?.compounds.spec(id)?.name ?? GooseAppModel.compoundName(id),
                        mark: bundle.map { RecoveryBoard.mark(id, $0) } ?? .neverLogged, zone: zone)
    }

    @ViewBuilder private func row(_ item: Item) -> some View {
        switch item {
        case .loading: GooseListRow(title: "Vial", kind: .reading(.loading))
        case .notLoaded: GooseListRow(title: "Vials", kind: .reading(.missing(.notLoaded)))
        case .vial(let line):
            VialListedRow(line: line) { open(line.id) }
                .accessibilityIdentifier("vialBench.vial.\(line.id)")
        }
    }

    private func open(_ id: String) {
        if let lot = read.answer?.lots.first(where: { $0.id == id }) { opened = .vial(lot) }
    }

    // MARK: Related

    private var related: GooseSection {
        GooseSection("Related") {
            GooseListRow(title: "Recipes", kind: .link(read.answer.map { $0.recipes == 0 ? "None" : GooseFormatter.count($0.recipes) })) {
                if isInSheet { dismiss() }
                navigator?.open(.stackRecipes)
            }
            .accessibilityIdentifier("vialBench.recipes")
            GooseListRow(title: "All compounds", kind: .link(read.answer.flatMap { read in
                bundle.map { GooseFormatter.count($0.compounds.allSpecs.filter { !read.deleted.contains($0.id) }.count) }
            })) {
                if isInSheet { dismiss() }
                navigator?.path.append(CompoundsRoute())
            }
            .accessibilityIdentifier("vialBench.compounds")
            GooseListRow(title: "Sites", kind: .link(sites.suggested.flatMap { GooseFormatter.siteNext($0.rawValue) })) { opened = .sites }
                .accessibilityIdentifier("vialBench.sites")
        }
    }

    private var doses: [GooseDoseRecord] { bundle.map(JournalPage.allDoses) ?? [] }

    /// The one the core suggests for an injection under the skin, and when each was used, whatever was in the needle. Nothing is suggested
    /// while no injection has a site.
    private var sites: SiteRotationSheet.Pane {
        SiteRotationSheet.pane(route: .subcutaneous, doses: doses, nowEpochSec: model.sessionSnapshot().epochSeconds, zone: zone)
    }

    @ViewBuilder private func sheet(_ opened: Opened) -> some View {
        switch opened {
        case .new:
            VialForm(lot: nil, compoundId: nil, deleted: read.answer?.deleted ?? []) { self.opened = nil }
        case .vial(let lot):
            VialForm(lot: lot, compoundId: lot.compoundId, deleted: read.answer?.deleted ?? []) { self.opened = nil }
        case .sites:
            let sites = self.sites
            SiteRotationPanel(hasHistory: sites.suggested != nil, dismiss: { self.opened = nil }) {
                ForEach(sites.rows) { row in
                    GooseListRow(title: GooseFormatter.site(row.site.rawValue) ?? row.site.label, detail: row.detail, kind: .fact(), inSheet: true)
                        .accessibilityIdentifier("siteRotation.site.\(row.site.rawValue)")
                }
            }
        }
    }
}

/// A vial row on the Vials page (`26-vials.png`): line 1 holds the vial name and left readout, line 2 spans full width with the
/// compound mark before the compound/mixing detail so long names fit on one line, followed by the full-width bar and draw/limit lines.
private struct VialListedRow: View {
    let line: VialLine
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            VStack(alignment: .leading, spacing: 0) {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .center, spacing: GooseSpacing.s12) {
                        GooseText(line.name, role: .rowTitle)
                        Spacer(minLength: 0)
                        HStack(alignment: .center, spacing: GooseSpacing.s4) {
                            shownValue
                            GooseReadingChevron(opens: true)
                        }
                    }
                    HStack(alignment: .center, spacing: GooseSpacing.s12) {
                        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                            GooseText(line.name, role: .rowTitle)
                            shownValue
                        }
                        Spacer(minLength: 0)
                        GooseReadingChevron(opens: true)
                    }
                }
                HStack(alignment: .center, spacing: GooseSpacing.s8) {
                    if line.mark.isDrawn { GooseCompoundMark(mark: line.mark) }
                    GooseText(line.detail, role: .detail)
                }
                .padding(.top, GooseSpacing.s4)
                if case .missing(let reason) = line.shown {
                    GooseText(reason.text, role: .detail)
                }
                VStack(alignment: .leading, spacing: GooseSpacing.s12) {
                    GooseAmountBar(part: line.left, whole: line.full, wholeName: "the full vial", width: .full)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                        ForEach(line.draws, id: \.self) { GooseText($0, role: .body, color: .textPrimary) }
                        if let problem = line.problem { SupplyDotLine(text: problem, tone: .middle) }
                        if let limit = line.limit { SupplyDotLine(text: limit, tone: line.tone) }
                        if let doubt = line.doubt { SupplyDotLine(text: doubt, tone: .middle).accessibilityIdentifier("vialBench.countNote") }
                    }
                }
                .padding(.top, GooseSpacing.s12)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, GooseSpacing.s12)
            .padding(.bottom, GooseSpacing.s16)
            .contentShape(Rectangle())
        }
        .buttonStyle(GooseRowPressStyle(inSheet: false))
    }

    @ViewBuilder private var shownValue: some View {
        switch line.shown {
        case .value(let readout): GooseText(readout, role: .value)
        case .missing: GooseText(GooseFormatter.noValue, role: .value, color: .textTertiary).accessibilityHidden(true)
        case .loading: GoosePlaceholder(width: 56)
        }
    }
}
