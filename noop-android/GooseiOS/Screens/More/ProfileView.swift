import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// Profile: what the user told Goose about their body. Every score reads it from the core's one record, and nothing stands in
/// here for a detail nobody entered. The twin of `SettingsProfile.kt`.
///
/// Each detail has a sheet of its own and is kept on Save. A detail that this phone never had, because a backup brought it, is
/// shown as the core has it.
struct ProfileView: View {
    /// The details that open a sheet.
    private enum Detail: String, Identifiable {
        case name, birth, height, weight, heartRate
        var id: Self { self }
    }

    /// What the core has, and the highest heart rate it scores with.
    private enum Core: Sendable {
        case loading, notLoaded
        case loaded(BodyDetails, MaxHeartRate.Resolved)
    }

    /// The same words and codes as `PROFILE_SEX_OPTIONS`.
    private static let sexes = [("female", "Female"), ("male", "Male"), ("nonbinary", "Other")]

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme
    @Environment(\.dismiss) private var dismiss

    // The view's own store, so the sample can have one of its own. `GooseBody` hands these to the core.
    @AppStorage("profile.displayName") private var name = ""
    /// A restore takes its key out of the app group's settings, and this one stands in the phone's own. Only where the app group cannot
    /// be opened are the two one store (`WidgetSnapshot.sharedDefaults`), and then a restore takes it away.
    @GooseKeptBirth private var birth
    @AppStorage("profile.sex") private var sex = ""
    @GooseKeptMeasure(.height, "profile.heightCm", typed: "profile.heightTyped") private var ownHeight
    @GooseKeptMeasure(.weight, "profile.weightKg", typed: "profile.weightTyped") private var ownWeight
    @AppStorage("profile.maxHrBpm") private var maxHrBpm = 0
    @AppStorage(UnitPrefs.systemKey) private var storedSystem = ""

    @State private var core = Core.loading
    /// How often "Try again" was tapped. It starts the page's one read again, which ends an older one.
    @State private var tries = 0
    @State private var editing: Detail?
    @State private var choosesSex = false
    @State private var sexRow = CGRect.zero

    var body: some View {
        GooseSettingsPage(header: GooseHeader(title: "Profile", back: GooseAction(label: "Back") { dismiss() }), sections: [
            GooseSettingsSection("About you") { details } note: {
                GooseText("Used for heart rate zones and energy burned. Stays on this phone", role: .detail)
            },
            GooseSettingsSection("Your day") { yourDay },
            GooseSettingsSection("Related") {
                GooseListRow(title: "Settings", kind: .link("Units, display, privacy")) { navigator?.open(.dayReviewAndSettings) }
            },
        ])
        .overlay {
            if choosesSex {
                GooseMenu(rows: Self.sexes.map { GooseMenuRow(id: $0.0, title: $0.1, chosen: $0.0 == shownSex) },
                          anchor: sexRow, select: { sex = $0; changed() }, dismiss: { choosesSex = false })
            }
        }
        .sheet(item: $editing) { detail in
            editor(detail)
                .environment(\.gooseTheme, theme)
                .preferredColorScheme(.dark)
        }
        .task(id: [maxHrBpm, birth.years(on: today) ?? 0, tries]) { await readCore() }
        .accessibilityIdentifier("screen.profile")
    }

    // MARK: - The rows

    @ViewBuilder private var details: some View {
        GooseListRow(title: "Name", kind: .link(name.isEmpty ? "None" : name)) { editing = .name }
        birthRow
        row("Sex", Self.sexes.first { $0.0 == shownSex }?.1) { choosesSex = true }
            .gooseMenuAnchor($sexRow)
        row("Height", readout: shownHeight.map { GooseFormatter.body($0, units: units) }) { editing = .height }
        row("Weight", readout: shownWeight.map { GooseFormatter.body($0, units: units) }) { editing = .weight }
        heartRateRow
    }

    /// A detail, as a word or as a whole `readout`, or a dash that says it was never entered. `about` only where there is more to say
    /// than what the user typed.
    private func row(_ title: String, _ word: String? = nil, readout: GooseReadout? = nil, about: String? = nil, problem: String? = nil,
                     open: @escaping () -> Void) -> GooseListRow {
        GooseListRow(title: title, detail: about, kind: word == nil && readout == nil ? .value(missingDetail) : .link(word, readout: readout),
                     problem: problem, retry: GooseAction(label: "Try again") {
                         core = .loading
                         tries += 1
                     }, open: open)
    }

    /// Until the core was read, nobody knows whether a detail is missing.
    private var missingDetail: GooseShown {
        switch core {
        case .loading: .loading
        case .notLoaded: .missing(.notLoaded)
        case .loaded: .missing(.notLogged)
        }
    }

    private var birthRow: GooseListRow {
        let open = { editing = .birth }
        if let day = birth.day { return row("Date of birth", GooseFormatter.shortDate(day, today: today), open: open) }
        // An older build of this page asked for the year alone, and Healthspan works one out from an age. The row does not say which.
        if let year = birth.year {
            return row("Date of birth", GooseFormatter.year(year), about: "From your year or your age. Day and month not recorded", open: open)
        }
        // A backup brings an age and no date. The year is not the user's word either, and the row says so.
        if let age = birth.age ?? known?.ageYears {
            return row("Date of birth", GooseFormatter.year(today.components.year - age),
                       about: "Worked out from your age. Day and month not recorded", open: open)
        }
        return row("Date of birth", nil, open: open)
    }

    /// The last of the rows that the core answers for, so what could not be read stands under it.
    private var heartRateRow: GooseListRow {
        let own = ownHeartRate.map(Double.init)
        var worked: MaxHeartRate.Resolved?, problem: String?
        switch core {
        case .loading: break
        case .notLoaded: problem = "Goose could not read what your scores use."
        case .loaded(_, let resolved): worked = resolved
        }
        // Not the user's own number, so the row says where it is from.
        let about = own != nil ? nil : worked.map {
            $0.bpm == nil ? "Enter your date of birth to get heart rate zones and strain"
                : $0.source == .measured ? "Measured in workouts" : "Worked out from your age"
        }
        return row("Highest heart rate", readout: (own ?? worked?.bpm).map { GooseFormatter.heartRate(bpm: $0) }, about: about,
                   problem: problem) { editing = .heartRate }
    }

    @ViewBuilder private var yourDay: some View {
        GooseDayStartsRow()
        if let place = GooseFormatter.place(zone: (model.selectedRead.bundle?.timeZone ?? .autoupdatingCurrent).identifier) {
            GooseListRow(title: "Time zone", detail: "Set by this phone", kind: .fact(place))
        }
    }

    // MARK: - What is shown

    private var units: GooseBodyUnits { UnitSystem(rawValue: storedSystem) == .imperial ? .imperial : .metric }

    private var known: BodyDetails? {
        guard case .loaded(let body, _) = core else { return nil }
        return body
    }

    private var shownSex: String? { sex.isEmpty ? known?.sex : sex }
    private var shownHeight: GooseBodyValue? { ownHeight ?? known?.heightCm.map { GooseBodyValue(.height, value: $0) } }
    private var shownWeight: GooseBodyValue? { ownWeight ?? known?.weightKg.map { GooseBodyValue(.weight, value: $0) } }
    private var ownHeartRate: Int? { maxHrBpm > 0 ? maxHrBpm : known?.maxHeartRate }

    private var today: PkLocalDate {
        guard let bundle = model.selectedRead.bundle else {
            return model.sessionSnapshot().calendarDate
        }
        return PkLocalDate(epochSec: Int64(bundle.today.nowEpochSec), zone: .timeZone(bundle.timeZone))
    }

    // MARK: - What is kept

    /// The core gets the details and scores with them.
    private func changed() { model.sources.requestDirtyScores(for: .bodyDetails) }

    private func readCore() async {
        let own = maxHrBpm, age = birth.years(on: today)
        do {
            let loaded: Core = try await model.readStrapStore { whoop in
                let body = try CoreAnalysis.bodyDetailsChecked(from: whoop)
                let resolved = await CoreAnalysis.passHRmax(overrideBpm: own > 0 ? own : body.maxHeartRate ?? 0,
                                                            age: age ?? body.ageYears ?? 0, store: whoop)
                return Core.loaded(body, resolved)
            }
            try Task.checkCancellation()
            core = loaded
        } catch {
            if !Task.isCancelled { core = .notLoaded }
        }
    }

    // MARK: - The sheets

    @ViewBuilder private func editor(_ detail: Detail) -> some View {
        let close = { editing = nil }
        switch detail {
        case .name:
            ProfileNameSheet(stored: name, save: { name = $0 }, close: close)
        case .birth:
            ProfileBirthSheet(stored: birth.day, today: today, save: { birth = GooseBirth(day: $0); changed() }, close: close)
        case .height:
            ProfileNumberSheet(number: .height, units: units, stored: shownHeight, save: { ownHeight = $0; changed() }, close: close)
        case .weight:
            ProfileNumberSheet(number: .weight, units: units, stored: shownWeight, save: { ownWeight = $0; changed() }, close: close)
        case .heartRate:
            ProfileNumberSheet(number: .heartRate, units: units, stored: ownHeartRate.map { GooseBodyValue(.heartRate, value: Double($0)) },
                               save: { maxHrBpm = Int($0.value); changed() }, close: close)
        }
    }
}

// MARK: - One detail on a sheet. Nothing is kept before Save

/// What the three sheets share: closing one with a change on it asks first.
private struct ProfileSheet<Fields: View>: View {
    let title: String
    let hasChange: Bool
    var lines: [String] = []
    var problem: String?
    let save: GooseAction
    let close: () -> Void
    @ViewBuilder let fields: () -> Fields

    @State private var asks = false

    var body: some View {
        GooseSheet(title: title, question: asks ? question : nil, dismiss: { if hasChange { asks = true } else { close() } }) {
            fields()
        } footer: {
            GooseSheetFooter(lines: lines, problem: problem, buttons: [GooseSheetButton(action: save, kind: .main)])
        }
    }

    private var question: GooseSheetQuestion {
        GooseSheetQuestion(title: "Discard this change?", sentences: ["Your profile stays as it was."], buttons: [
            GooseSheetButton(action: GooseAction(label: "Discard change") { close() }, kind: .destructive),
            GooseSheetButton(action: GooseAction(label: "Keep editing") { asks = false }, kind: .main),
        ])
    }
}

private struct ProfileNameSheet: View {
    let stored: String
    let save: (String) -> Void
    let close: () -> Void

    @State private var text: String

    init(stored: String, save: @escaping (String) -> Void, close: @escaping () -> Void) {
        self.stored = stored
        self.save = save
        self.close = close
        _text = State(initialValue: stored)
    }

    private var typed: String { text.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        // An empty name takes the stored one away.
        let canSave = !typed.isEmpty || !stored.isEmpty
        ProfileSheet(title: "Name", hasChange: typed != stored,
                     save: GooseAction(label: canSave ? "Save name" : "Enter a name", enabled: canSave) { save(typed); close() },
                     close: close) {
            GooseField(label: "Name", text: text, opensKeyboard: true, id: "name", change: { text = $0 })
        }
    }
}

/// A number of the body. What it may be, how it is read and what a refusal says belong to `GooseBodyNumber`.
private struct ProfileNumberSheet: View {
    /// `ask` is on the button while there is nothing to save.
    private struct Words {
        let title: String
        let ask: String
        let action: String
        let fields: [String]
    }

    let number: GooseBodyNumber
    let units: GooseBodyUnits
    let save: (GooseBodyValue) -> Void
    let close: () -> Void
    private let words: Words
    private let opened: [String]

    @State private var texts: [String]
    /// Why Save was refused. It stands until the user types.
    @State private var refusal: String?

    init(number: GooseBodyNumber, units: GooseBodyUnits, stored: GooseBodyValue?, save: @escaping (GooseBodyValue) -> Void,
         close: @escaping () -> Void) {
        self.number = number
        self.units = units
        self.save = save
        self.close = close
        let words = Self.words(number, units)
        self.words = words
        opened = stored.map { $0.digits(units) } ?? words.fields.map { _ in "" }
        _texts = State(initialValue: opened)
    }

    /// The same words as `words` in `SettingsProfile.kt`.
    private static func words(_ number: GooseBodyNumber, _ units: GooseBodyUnits) -> Words {
        switch number {
        case .weight: Words(title: "Weight", ask: "Enter your weight", action: "Save weight", fields: ["Weight"])
        case .height: Words(title: "Height", ask: "Enter your height", action: "Save height",
                            fields: units == .metric ? ["Height"] : ["Feet", "Inches"])
        case .heartRate: Words(title: "Highest heart rate", ask: "Enter your highest heart rate", action: "Save heart rate",
                               fields: ["Highest heart rate"])
        }
    }

    var body: some View {
        let canSave = !texts[0].isEmpty && refusal == nil
        ProfileSheet(title: words.title, hasChange: texts != opened,
                     save: GooseAction(label: canSave ? words.action : words.ask, enabled: canSave) { finish() }, close: close) {
            if words.fields.count > 1 {
                GooseFieldPair { field(0) } second: { field(1) }
            } else {
                field(0)
            }
        }
    }

    private func field(_ index: Int) -> GooseField {
        GooseField(label: words.fields[index], text: texts[index], unit: number.fields(units)[index],
                   error: number.wrongField(texts, units: units) == index ? refusal : nil, kind: .number,
                   opensKeyboard: index == 0, id: "\(number.rawValue) \(index)",
                   change: { texts[index] = $0; refusal = nil }, submit: { finish() })
    }

    private func finish() {
        guard texts != opened else { return close() }
        switch number.read(texts, units: units) {
        case .refused(let sentence): refusal = sentence
        case .typed(let body):
            save(body)
            close()
        }
    }
}

private struct ProfileBirthSheet: View {
    /// Where the wheel stands while no date was entered. It is not a date before the user turns it.
    private static let yearsBack = 30

    let stored: PkLocalDate?
    let today: PkLocalDate
    let save: (PkLocalDate) -> Void
    let close: () -> Void

    @State private var chosen: PkLocalDate?

    init(stored: PkLocalDate?, today: PkLocalDate, save: @escaping (PkLocalDate) -> Void, close: @escaping () -> Void) {
        self.stored = stored
        self.today = today
        self.save = save
        self.close = close
        _chosen = State(initialValue: stored)
    }

    /// The chosen day, when it can be somebody's who uses this app.
    private var allowed: PkLocalDate? {
        chosen.flatMap { GooseAge.allowed.contains(GooseAge.years(from: $0, to: today)) ? $0 : nil }
    }

    private var refusal: String {
        let ages = GooseFormatter.range(low: Double(GooseAge.allowed.lowerBound), high: Double(GooseAge.allowed.upperBound), unit: "years")
        return "Choose a date \(ages.text) ago"
    }

    var body: some View {
        ProfileSheet(
            title: "Date of birth", hasChange: chosen != stored,
            lines: allowed.map { [GooseFormatter.shortDate($0, today: today)] } ?? [],
            problem: chosen != nil && allowed == nil ? refusal : nil,
            save: GooseAction(label: allowed == nil ? "Choose your date of birth" : "Save date of birth", enabled: allowed != nil) {
                if let allowed, allowed != stored { save(allowed) }
                close()
            },
            close: close
        ) { wheel }
    }

    /// The phone's own wheel, day before month. It turns on a calendar with no time zone, so a date stays the date it shows.
    private var wheel: some View {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        let start = PkLocalDate(year: today.components.year - Self.yearsBack, month: 1, day: 1) ?? today
        return DatePicker("Date of birth", selection: Binding(get: {
            Date(timeIntervalSince1970: TimeInterval((chosen ?? start).epochDay * 86_400))
        }, set: { turned in
            chosen = PkLocalDate(epochSec: Int64(turned.timeIntervalSince1970), zone: .utc)
        }), in: ...Date(timeIntervalSince1970: TimeInterval(today.epochDay * 86_400)), displayedComponents: .date)
            .datePickerStyle(.wheel)
            .labelsHidden()
            .environment(\.calendar, calendar)
            .environment(\.timeZone, .gmt)
            .environment(\.locale, Locale(identifier: "en_GB"))
            .frame(maxWidth: .infinity)
    }
}
