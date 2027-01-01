import GooseAppState
import GooseBiohack
import SwiftUI
import UIKit

/// When something was taken, eaten or done.
enum GooseTimeChoice: Hashable, Sendable {
    /// The moment of saving. Read the clock at the tap that saves, never before.
    case now
    /// A time the user set.
    case at(Int64)
    /// The user is setting a time, and there is not one moment yet. Nothing can be saved, and `asks` is what the button says while it is off.
    case unset(asks: String)

    /// No time yet: `Choose a time`. A missed dose that is logged later starts here.
    static let empty = GooseTimeChoice.unset(asks: "Choose a time")
}

/// The pane "Taken": "Now", or a time set by hand. The twin of `GooseTimePicker.kt`.
///
/// - `day`: the day the sheet is open for, and `today` the day that began at 04:00. On another day than today there is no
///   "Now", and a time falls on the day of the sheet.
/// - `listedUnder`: the day a moment is listed under, from the core.
/// - `offersNow`: false when the dose cannot be from now, as one already taken from an expired vial. Then there are no tabs.
/// - `savesWith`: only for a dose: the button of its sheet that saves it, `Log`. "Now" then says "The moment you tap Log", and that
///   the dose gets the right time however long the sheet stays open. Without it "Now" says "Now".
/// - `problem`: why the caller cannot use the time that is set: `Vial A was mixed Fri 18 Dec, after this dose`.
/// - `change`: every new choice. The button that uses it belongs to the caller: `Use Wed 23 Dec, 01:00`, from the formatter.
///
/// **The wheel sets nothing until the user turns it,** so no time is saved that nobody chose. Until the user picks a date,
/// the date follows the time: the last time that hour happened, so 01:00 set at 02:00 is an hour ago.
///
/// It keeps what is on the wheel itself. `choice` is where it starts.
struct GooseTimePicker: View {
    private static let tapTarget: CGFloat = 44

    private let choice: GooseTimeChoice
    private let day: PkLocalDate
    private let today: PkLocalDate
    private let zone: PkZone
    private let now: Int64
    private let listedUnder: (Int64) -> PkLocalDate
    private let problem: String?
    private let offersNow: Bool
    private let savesWith: String?
    private let formatMoment: ((Int64) -> String)?
    private let change: (GooseTimeChoice) -> Void

    @State private var setsTime: Bool
    @State private var date: PkLocalDate
    @State private var minute: Int
    /// The user turned the wheel.
    @State private var isSet: Bool
    /// The user picked the date, so it no longer follows the time.
    @State private var dateIsSet: Bool
    /// Which of the two, when the time happened twice.
    @State private var which: Int64?
    /// The moment it opened with, down to the second, until the user changes something. Looking changes no record.
    @State private var untouched: Int64?

    init(choice: GooseTimeChoice, day: PkLocalDate, today: PkLocalDate, zone: PkZone, now: Int64,
         listedUnder: @escaping (Int64) -> PkLocalDate, problem: String? = nil, offersNow: Bool = true, savesWith: String? = nil,
         formatMoment: ((Int64) -> String)? = nil, change: @escaping (GooseTimeChoice) -> Void) {
        self.choice = choice
        self.day = day
        self.today = today
        self.zone = zone
        self.now = now
        self.listedUnder = listedUnder
        self.problem = problem
        self.offersNow = offersNow && day == today
        self.savesWith = savesWith
        self.formatMoment = formatMoment
        self.change = change

        var set: Int64?
        if case .at(let moment) = choice { set = moment }
        let start = set ?? now
        _setsTime = State(initialValue: choice != .now || !(offersNow && day == today))
        _date = State(initialValue: set == nil && day != today ? day : PkLocalDate(epochSec: start, zone: zone))
        _minute = State(initialValue: GooseWallTime.minute(of: start, zone: zone))
        _isSet = State(initialValue: set != nil)
        _dateIsSet = State(initialValue: set != nil)
        _which = State(initialValue: set.map { $0 - $0 % 60 })
        _untouched = State(initialValue: set)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            if offersNow {
                GooseChoice(options: [GooseChoiceOption(id: "time.now", label: "Now"), GooseChoiceOption(id: "time.set", label: "Set a time")],
                            selected: setsTime ? "time.set" : "time.now", layout: .tabs) { choiceId in
                    let nextSetsTime = choiceId == "time.set"
                    guard nextSetsTime != setsTime else { return }
                    setsTime = nextSetsTime
                    change(resolvedChoice(setsTime: nextSetsTime, date: date, minute: minute, isSet: isSet, which: which, untouched: untouched))
                }
            }
            if setsTime {
                dateLine
                wheel
                if isSet { reason }
            }
            if let problem { GooseProblemLine(text: problem) }
            statement
        }
        .onAppear {
            if result != choice { change(result) }
        }
        .onChange(of: now) { oldNow, nextNow in
            let before = resolvedChoice(setsTime: setsTime, date: date, minute: minute, isSet: isSet, which: which, untouched: untouched, at: oldNow)
            let after = resolvedChoice(setsTime: setsTime, date: date, minute: minute, isSet: isSet, which: which, untouched: untouched, at: nextNow)
            if after != before { change(after) }
        }
    }

    // MARK: What it stands for

    private var reading: GooseWallTime { GooseWallTime.read(day: date, minute: minute, zone: zone, now: now) }

    private var result: GooseTimeChoice {
        resolvedChoice(setsTime: setsTime, date: date, minute: minute, isSet: isSet, which: which, untouched: untouched)
    }

    /// Where the date stands while the user has not picked one.
    private func dateFollowing(_ minute: Int) -> PkLocalDate {
        guard day != today else { return GooseWallTime.lastDate(minute: minute, zone: zone, now: now) }
        // A day runs to 04:00, so 01:00 on the sheet of Saturday is on Sunday's date.
        let next = day.plusDays(1)
        if let own = GooseWallTime.moments(day: day, minute: minute, zone: zone).first { return listedUnder(own) == day ? day : next }
        guard let later = GooseWallTime.moments(day: next, minute: minute, zone: zone).first else { return day }
        return listedUnder(later) == day ? next : day
    }

    private func pick(_ moment: Int64) {
        which = moment
        untouched = nil
        change(resolvedChoice(setsTime: setsTime, date: date, minute: minute, isSet: isSet, which: moment, untouched: nil))
    }

    // MARK: What it draws

    private var dateLine: some View {
        HStack(spacing: 0) {
            GooseText(GooseFormatter.shortDate(date, today: today), role: .choice, digits: true)
                .frame(maxWidth: .infinity, alignment: .leading)
            step(-1, icon: .back, label: "Previous day", id: "time.prevDay", enabled: true)
            step(1, icon: .forward, label: "Next day", id: "time.nextDay", enabled: date < PkLocalDate(epochSec: now, zone: zone))
        }
    }

    private func step(_ days: Int64, icon: GooseIcon, label: String, id: String, enabled: Bool) -> some View {
        Button {
            let nextDate = date.plusDays(days)
            date = nextDate
            dateIsSet = true
            which = nil
            untouched = nil
            change(resolvedChoice(setsTime: setsTime, date: nextDate, minute: minute, isSet: isSet, which: nil, untouched: nil))
        } label: {
            GooseIconView(icon: icon, color: enabled ? .textPrimary : .textTertiary)
                .frame(width: Self.tapTarget, height: Self.tapTarget)
                .contentShape(Rectangle())
        }
        .buttonStyle(GoosePressStyle())
        .disabled(!enabled)
        .accessibilityLabel(label)
        .accessibilityIdentifier(id)
    }

    /// The phone's own 2-drum 24-hour integer wheel (`00...23` and `00...59`), free of `Date` or `TimeZone` conversion, so
    /// it can show an hour that did not happen, and `reason` says so.
    private var wheel: some View {
        GooseIntegerTimeWheel(minute: minute) { next in
            turnWheel(next)
        }
        .frame(maxWidth: .infinity)
    }

    private func turnWheel(_ rawMinute: Int) {
        let nextMinute = GooseIntegerTimeWheel.clampedMinute(rawMinute)
        let nextDate = dateIsSet ? date : dateFollowing(nextMinute)
        minute = nextMinute
        isSet = true
        which = nil
        untouched = nil
        if !dateIsSet { date = nextDate }
        change(resolvedChoice(setsTime: setsTime, date: nextDate, minute: nextMinute, isSet: true, which: nil, untouched: nil))
    }

    private func resolvedChoice(setsTime: Bool, date: PkLocalDate, minute: Int, isSet: Bool,
                                which: Int64?, untouched: Int64?, at currentNow: Int64? = nil) -> GooseTimeChoice {
        guard setsTime else { return .now }
        guard isSet else { return .empty }
        if let untouched { return .at(untouched) }
        switch GooseWallTime.read(day: date, minute: minute, zone: zone, now: currentNow ?? now) {
        case .once(let moment): return .at(moment)
        case .twice(let first, let second):
            guard let which, which == first || which == second else { return .unset(asks: "Choose which one") }
            return .at(which)
        case .never, .ahead: return .unset(asks: "Choose another time")
        }
    }

    /// Why the time on the wheel is not one moment, and the choice when it is two.
    @ViewBuilder private var reason: some View {
        let time = GooseFormatter.time(minutesAfterMidnight: minute)
        switch reading {
        case .once: EmptyView()
        case .ahead: look("\(time) has not happened yet")
        case .never: look("\(time) did not happen on \(GooseFormatter.shortDate(date, today: today)). The clocks went forward")
        case .twice(let first, let second):
            VStack(alignment: .leading, spacing: 0) {
                look("\(time) happened twice on \(GooseFormatter.shortDate(date, today: today)). Choose which one")
                GooseListRow(title: "The first time", detail: "Before the clocks went back", kind: .pick(chosen: which == first),
                             inSheet: true) { pick(first) }
                GooseRowLine(inSheet: true)
                GooseListRow(title: "The second time", detail: "After the clocks went back", kind: .pick(chosen: which == second),
                             inSheet: true) { pick(second) }
            }
        }
    }

    private func look(_ words: String) -> some View {
        HStack(alignment: .top, spacing: GooseSpacing.s8) {
            GooseToneDot(tone: .middle, role: .body)
            GooseText(words, role: .body, color: .textPrimary)
        }
        .accessibilityElement(children: .combine)
    }

    /// One statement of when, and separately the day it is listed under. Nothing while there is no moment.
    @ViewBuilder private var statement: some View {
        switch result {
        case .now:
            saved(savesWith.map { "The moment you tap \($0)" } ?? "Now", under: listedUnder(now)) {
                if savesWith != nil {
                    GooseText("If this stays open for ten minutes, the dose still gets the right time.", role: .detail)
                }
            }
        case .at(let moment):
            saved(formatMoment?(moment) ?? GooseFormatter.dateTime(moment, zone: zone, today: today), under: listedUnder(moment)) {
                GooseText(GooseFormatter.ago(moment, now: now), role: .body)
            }
        case .unset: EmptyView()
        }
    }

    private func saved<Below: View>(_ when: String, under: PkLocalDate, @ViewBuilder _ below: () -> Below) -> some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s16) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText("Will be saved as", role: .detail)
                GooseText(when, role: .value)
                below()
            }
            .accessibilityElement(children: .combine)
            GooseListRow(title: "Listed under", detail: "A Goose day runs from 04:00 to 04:00",
                         kind: .fact(GooseFormatter.shortDate(under, today: today)), inSheet: true)
        }
    }
}

/// Direct UIKit 2-component integer 24-hour wheel (`0...23` and `0...59`) with zero `Date` or `TimeZone` conversion.
struct GooseIntegerTimeWheel: UIViewRepresentable {
    static let hourCount = 24
    static let minuteCount = 60
    private static let componentWidth: CGFloat = 104
    private static let rowHeight: CGFloat = 36
    private static let wheelHeight: CGFloat = 216

    let minute: Int
    let onTurn: (Int) -> Void

    static func clampedMinute(_ minute: Int) -> Int {
        ((minute % 1_440) + 1_440) % 1_440
    }

    static func components(forMinute minute: Int) -> (hour: Int, minute: Int) {
        let clamped = clampedMinute(minute)
        return (clamped / 60, clamped % 60)
    }

    static func title(forRow row: Int) -> String {
        String(format: "%02d", row)
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(onTurn: onTurn)
    }

    func makeUIView(context: Context) -> UIPickerView {
        let picker = UIPickerView()
        picker.overrideUserInterfaceStyle = .dark
        picker.dataSource = context.coordinator
        picker.delegate = context.coordinator
        context.coordinator.syncSelection(on: picker, minute: minute)
        return picker
    }

    func updateUIView(_ picker: UIPickerView, context: Context) {
        context.coordinator.onTurn = onTurn
        if picker.overrideUserInterfaceStyle != .dark {
            picker.overrideUserInterfaceStyle = .dark
        }
        context.coordinator.syncSelection(on: picker, minute: minute)
    }

    func sizeThatFits(_ proposal: ProposedViewSize, uiView: UIPickerView, context: Context) -> CGSize? {
        let intrinsic = uiView.intrinsicContentSize
        let height = intrinsic.height > 0 ? min(intrinsic.height, Self.wheelHeight) : Self.wheelHeight
        let fallbackWidth = intrinsic.width > 0 ? intrinsic.width : 320
        let width = proposal.width.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } ?? fallbackWidth
        return CGSize(width: width, height: height)
    }

    @MainActor final class Coordinator: NSObject, UIPickerViewDataSource, UIPickerViewDelegate, UIPickerViewAccessibilityDelegate {
        var onTurn: (Int) -> Void
        private var isSyncing = false

        init(onTurn: @escaping (Int) -> Void) {
            self.onTurn = onTurn
        }

        func syncSelection(on picker: UIPickerView, minute: Int) {
            let target = GooseIntegerTimeWheel.components(forMinute: minute)
            let currentHour = picker.selectedRow(inComponent: 0)
            let currentMinute = picker.selectedRow(inComponent: 1)
            guard currentHour != target.hour || currentMinute != target.minute else { return }
            isSyncing = true
            defer { isSyncing = false }
            if currentHour != target.hour {
                picker.selectRow(target.hour, inComponent: 0, animated: false)
            }
            if currentMinute != target.minute {
                picker.selectRow(target.minute, inComponent: 1, animated: false)
            }
        }

        func numberOfComponents(in pickerView: UIPickerView) -> Int {
            2
        }

        func pickerView(_ pickerView: UIPickerView, numberOfRowsInComponent component: Int) -> Int {
            component == 0 ? GooseIntegerTimeWheel.hourCount : GooseIntegerTimeWheel.minuteCount
        }

        func pickerView(_ pickerView: UIPickerView, widthForComponent component: Int) -> CGFloat {
            GooseIntegerTimeWheel.componentWidth
        }

        func pickerView(_ pickerView: UIPickerView, rowHeightForComponent component: Int) -> CGFloat {
            GooseIntegerTimeWheel.rowHeight
        }

        func pickerView(_ pickerView: UIPickerView, titleForRow row: Int, forComponent component: Int) -> String? {
            GooseIntegerTimeWheel.title(forRow: row)
        }

        func pickerView(_ pickerView: UIPickerView, accessibilityLabelForComponent component: Int) -> String? {
            component == 0 ? "Hour" : "Minute"
        }

        func pickerView(_ pickerView: UIPickerView, didSelectRow row: Int, inComponent component: Int) {
            guard !isSyncing else { return }
            let rawHour = component == 0 ? row : pickerView.selectedRow(inComponent: 0)
            let rawMinute = component == 1 ? row : pickerView.selectedRow(inComponent: 1)
            let hour = max(0, min(GooseIntegerTimeWheel.hourCount - 1, rawHour))
            let minute = max(0, min(GooseIntegerTimeWheel.minuteCount - 1, rawMinute))
            onTurn(hour * 60 + minute)
        }
    }
}

/// What a time on the clock is on one date. Twice a year it is not simply one moment.
enum GooseWallTime: Hashable, Sendable {
    case once(Int64)
    /// The clocks went back over it, and both have passed.
    case twice(Int64, Int64)
    /// The clocks went forward over it.
    case never
    case ahead(Int64)

    /// Every moment at which the clock showed `minute` on `day`, the earlier first: one, or none or two when it changed.
    static func moments(day: PkLocalDate, minute: Int, zone: PkZone) -> [Int64] {
        let local = day.epochDay * 86_400 + Int64(minute) * 60
        // The clocks change at most once in the two days around it, so these are all the offsets it can have. Each one counts
        // only if the clock then really showed this time.
        return Set([local - 86_400, local + 86_400].map { zone.offsetSec(atEpoch: $0) })
            .filter { zone.offsetSec(atEpoch: local - Int64($0)) == $0 }
            .map { local - Int64($0) }
            .sorted()
    }

    static func read(day: PkLocalDate, minute: Int, zone: PkZone, now: Int64) -> GooseWallTime {
        let all = moments(day: day, minute: minute, zone: zone)
        let past = all.filter { $0 <= now }
        switch past.count {
        case 0: return all.first.map { GooseWallTime.ahead($0) } ?? .never
        case 1: return .once(past[0])
        default: return .twice(past[0], past[1])
        }
    }

    /// The date of the last time the clock showed `minute`. A time that the clocks left out today stays on today, so that the
    /// picker says so and does not quietly go a day back.
    static func lastDate(minute: Int, zone: PkZone, now: Int64) -> PkLocalDate {
        let date = PkLocalDate(epochSec: now, zone: zone)
        if case .ahead = read(day: date, minute: minute, zone: zone, now: now) { return date.plusDays(-1) }
        return date
    }

    static func minute(of moment: Int64, zone: PkZone) -> Int {
        let day = PkLocalDate(epochSec: moment, zone: zone)
        return Int((zone.localSeconds(atEpoch: moment) - day.epochDay * 86_400) / 60)
    }
}
