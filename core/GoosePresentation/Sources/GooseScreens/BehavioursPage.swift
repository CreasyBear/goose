import Foundation
import GooseDesignSystem
import GooseScreenInterfaces
import SwiftUI

// MARK: - Public Renderer Entry (`DC-P3FBW-180`)

/// Pure Design B Journal Behaviours page renderer (`DC-P3FBW-180`).
/// Consumes only value-only `BehavioursState` and `GooseDesignSystem` chrome with zero store, core, or transport imports.
/// Journal owns the scroll view and resolves the app theme. Standalone pages supply their own scroll view.
@MainActor
@ViewBuilder
public func behavioursPage(
    _ state: BehavioursState,
    journalColors: BehavioursColors? = nil,
    send: @escaping (BehavioursIntent) -> Void
) -> some View {
    if let journalColors {
        BehavioursPageContent(state: state, send: send)
            .environment(\.behavioursColors, journalColors)
    } else {
        ScrollView(showsIndicators: false) {
            BehavioursPageContent(state: state, send: send)
        }
        .background(BehavioursDesign.page)
    }
}

/// Resolved values only. Shared primitives outside Journal retain their original Design B colours.
public struct BehavioursColors: Sendable {
    public var sheet = BehavioursDesign.sheet
    public var raised = BehavioursDesign.raised
    public var pressed = BehavioursDesign.pressed
    public var faintLine = BehavioursDesign.faintLine
    public var line = BehavioursDesign.line
    public var textPrimary = BehavioursDesign.textPrimary
    public var textSecondary = BehavioursDesign.textSecondary
    public var textTertiary = BehavioursDesign.textTertiary
    public var low = BehavioursDesign.low
    public var compoundAmber = BehavioursDesign.compoundAmber
    public var compoundRose = BehavioursDesign.compoundRose
    public var compoundCyan = BehavioursDesign.compoundCyan
    public var compoundBlue = BehavioursDesign.compoundBlue
    public var compoundLavender = BehavioursDesign.compoundLavender
    var selectedRim: Color { textPrimary.opacity(0.82) }

    public init() {}

    func compoundAccent(for id: String) -> Color {
        let lower = id.lowercased()
        if lower.contains("caffeine") { return compoundAmber }
        if lower.contains("alcohol") || lower.contains("ethanol") { return compoundRose }
        if lower.contains("magnesium") || lower.contains("rhodiola") { return compoundBlue }
        if lower.contains("melatonin") || lower.contains("glp") || lower.contains("semaglutide") || lower.contains("tirzepatide") {
            return compoundLavender
        }
        return compoundCyan
    }
}

private enum BehavioursColorsKey: EnvironmentKey {
    static let defaultValue = BehavioursColors()
}

private extension EnvironmentValues {
    var behavioursColors: BehavioursColors {
        get { self[BehavioursColorsKey.self] }
        set { self[BehavioursColorsKey.self] = newValue }
    }
}

// MARK: - Shared Design B Tokens & Primitives (`GooseScreens` internal)

enum BehavioursDesign {
    // Palette tokens (`noop-android/spec/design-tokens.json`)
    static let page = Color(red: 0.0, green: 0.0, blue: 0.0)
    static let sheet = Color(red: 0x10 / 255.0, green: 0x14 / 255.0, blue: 0x1B / 255.0)
    static let raised = Color(red: 0x17 / 255.0, green: 0x1C / 255.0, blue: 0x25 / 255.0)
    static let pressed = Color(red: 0x26 / 255.0, green: 0x2D / 255.0, blue: 0x39 / 255.0)
    static let faintLine = Color(red: 0xC4 / 255.0, green: 0xD0 / 255.0, blue: 0xE2 / 255.0, opacity: 0x17 / 255.0)
    static let line = Color(red: 0xC4 / 255.0, green: 0xD0 / 255.0, blue: 0xE2 / 255.0, opacity: 0x29 / 255.0)
    static let selectedRim = Color(red: 0xEC / 255.0, green: 0xEF / 255.0, blue: 0xF3 / 255.0, opacity: 0.82)

    static let textPrimary = Color(red: 0xEC / 255.0, green: 0xEF / 255.0, blue: 0xF3 / 255.0)
    static let textSecondary = Color(red: 0xA6 / 255.0, green: 0xB0 / 255.0, blue: 0xC1 / 255.0)
    static let textTertiary = Color(red: 0x8B / 255.0, green: 0x95 / 255.0, blue: 0xA6 / 255.0)

    static let good = Color(red: 0x68 / 255.0, green: 0xD7 / 255.0, blue: 0xA1 / 255.0)
    static let middle = Color(red: 0xEB / 255.0, green: 0xC6 / 255.0, blue: 0x69 / 255.0)
    static let low = Color(red: 0xF4 / 255.0, green: 0x77 / 255.0, blue: 0x6B / 255.0)

    static let compoundAmber = Color(red: 0xFF / 255.0, green: 0xB0 / 255.0, blue: 0x57 / 255.0)
    static let compoundRose = Color(red: 0xEF / 255.0, green: 0x4F / 255.0, blue: 0x9C / 255.0)
    static let compoundCyan = Color(red: 0x4C / 255.0, green: 0xD3 / 255.0, blue: 0xE0 / 255.0)
    static let compoundBlue = Color(red: 0x4F / 255.0, green: 0x7D / 255.0, blue: 0xFF / 255.0)
    static let compoundLavender = Color(red: 0x8F / 255.0, green: 0xA0 / 255.0, blue: 0xFF / 255.0)

    // Spacing tokens (`noop-android/spec/design-tokens.json`)
    static let s4: CGFloat = 4
    static let s8: CGFloat = 8
    static let s12: CGFloat = 12
    static let s16: CGFloat = 16
    static let s20: CGFloat = 20
    static let s24: CGFloat = 24
    static let s32: CGFloat = 32
    static let pageMargin: CGFloat = 20
    static let minTapTarget: CGFloat = 44
    static let ctaHeight: CGFloat = 52
    static let requiredNightsPerSide: Int32 = 10

    static func resolveChrome(missingReasons: [String], isEmpty: Bool) -> ScreenSurfaceChrome {
        let lower = Set(missingReasons.map { $0.lowercased() })
        let loadState: LoadState
        if lower.contains("loading") {
            loadState = .loading
        } else if lower.contains(where: {
            $0.contains("failed") || $0.contains("not_loaded") || $0.contains("error") || $0.contains("exclusions_unread") || $0.contains("stale")
        }) {
            loadState = .failed
        } else if isEmpty {
            loadState = .missing
        } else {
            loadState = .ready
        }
        return ScreenSurfaceChrome.resolve(for: loadState)
    }

    static func derivedDisplayTitle(for raw: String) -> String {
        let parts = raw.split(separator: "|", omittingEmptySubsequences: false).map(String.init)
        let key = parts.first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? raw
        switch key.lowercased() {
        case "caffeine": return "Caffeine"
        case "alcohol", "ethanol": return "Alcohol"
        case "magnesium": return "Magnesium"
        case "melatonin": return "Melatonin"
        case "nicotine": return "Nicotine"
        case "glp1": return "GLP-1"
        default:
            return key.isEmpty ? "Dose" : key.prefix(1).uppercased() + key.dropFirst()
        }
    }

    static func humanSubjectPhrase(for rawQuestion: String) -> String {
        let trimmed = rawQuestion.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "a behaviour" }
        let lower = trimmed.lowercased()
        if lower.contains("late meal") || lower.contains("close to bedtime") { return "a late meal" }
        if lower.contains("breakfast") { return "breakfast" }
        if lower.contains("protein") { return "meeting protein target" }
        if lower.contains("daylight") { return "daylight before noon" }
        if lower.contains("alcohol") { return "alcohol" }
        if lower.contains("caffeine") { return "late caffeine" }
        if lower.contains("screen") { return "screens in bed" }
        if lower.contains("stress") { return "stress" }
        if lower.contains("sauna") { return "sauna" }
        if lower.contains("share your bed") { return "sharing your bed" }
        if lower.contains("sick") || lower.contains("ill") { return "illness" }
        if lower.contains("magnesium") { return "magnesium" }
        if lower.contains("read before") { return "reading before bed" }
        let stripped = trimmed
            .replacingOccurrences(of: "Did you ", with: "", options: [.caseInsensitive, .anchored])
            .replacingOccurrences(of: "?", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return stripped.isEmpty ? trimmed : stripped.lowercased()
    }
}

struct BehavioursPressButtonStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .opacity(configuration.isPressed ? 0.84 : 1.0)
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.97 : 1.0)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.10), value: configuration.isPressed)
    }
}

struct BehavioursRowHairline: View {
    @Environment(\.behavioursColors) private var colors

    var body: some View {
        Rectangle()
            .fill(colors.faintLine)
            .frame(height: 1)
            .accessibilityHidden(true)
    }
}

struct BehavioursSectionHeading: View {
    @Environment(\.behavioursColors) private var colors

    let title: String
    var count: Int? = nil
    var trailingActionTitle: String? = nil
    var trailingAction: (() -> Void)? = nil

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s8) {
            Text(title)
                .font(.system(size: 20, weight: .semibold))
                .tracking(-0.2)
                .foregroundStyle(colors.textPrimary)
            if let count, count > 0 {
                Text("\(count)")
                    .font(.system(size: 20, weight: .regular).monospacedDigit())
                    .foregroundStyle(colors.textTertiary)
            }
            Spacer(minLength: BehavioursDesign.s12)
            if let trailingActionTitle, let trailingAction {
                Button(action: trailingAction) {
                    HStack(spacing: BehavioursDesign.s4) {
                        Text(trailingActionTitle)
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(colors.textPrimary)
                        Image(systemName: "chevron.down")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(colors.textSecondary)
                    }
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .contentShape(Rectangle())
                }
                .buttonStyle(BehavioursPressButtonStyle())
            }
        }
    }
}

struct BehavioursSkeletonBlock: View {
    @Environment(\.behavioursColors) private var colors

    var width: CGFloat? = nil
    var height: CGFloat = 18

    var body: some View {
        RoundedRectangle(cornerRadius: 6, style: .continuous)
            .fill(colors.raised)
            .frame(width: width, height: height)
            .accessibilityHidden(true)
    }
}

/// 5x7 dot-matrix numeral matching Goose Design B `GooseFigure` (`56pt` medium journal figure).
struct BehavioursDotMatrixNumeral: View {
    @Environment(\.behavioursColors) private var colors

    let digits: String
    var height: CGFloat = 56

    private static let glyphs: [Character: [UInt8]] = [
        "0": [0b01110, 0b10001, 0b10011, 0b10101, 0b11001, 0b10001, 0b01110],
        "1": [0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110],
        "2": [0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111],
        "3": [0b01110, 0b10001, 0b00001, 0b00110, 0b00001, 0b10001, 0b01110],
        "4": [0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010],
        "5": [0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110],
        "6": [0b00110, 0b01000, 0b10000, 0b11110, 0b10001, 0b10001, 0b01110],
        "7": [0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000],
        "8": [0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110],
        "9": [0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00010, 0b01100],
    ]

    var body: some View {
        let chars = Array(digits)
        if !chars.isEmpty, chars.allSatisfy({ Self.glyphs[$0] != nil }) {
            let pitch = height / 7.0
            let totalCols = chars.count * 5 + Swift.max(0, chars.count - 1) * 2
            let width = CGFloat(totalCols) * pitch
            let ink = colors.textPrimary
            Canvas { context, _ in
                let radius = pitch * 0.34
                var colOffset = 0
                for ch in chars {
                    if let rows = Self.glyphs[ch] {
                        for (rowIdx, mask) in rows.enumerated() {
                            for bit in 0..<5 {
                                let isLit = (mask & (1 << (4 - bit))) != 0
                                if isLit {
                                    let cx = (CGFloat(colOffset + bit) + 0.5) * pitch
                                    let cy = (CGFloat(rowIdx) + 0.5) * pitch
                                    let rect = CGRect(x: cx - radius, y: cy - radius, width: radius * 2, height: radius * 2)
                                    context.fill(Path(ellipseIn: rect), with: .color(ink))
                                }
                            }
                        }
                    }
                    colOffset += 7
                }
            }
            .frame(width: width, height: height)
            .accessibilityHidden(true)
        } else {
            Text(digits)
                .font(.system(size: height, weight: .light).monospacedDigit())
                .foregroundStyle(colors.textPrimary)
                .accessibilityHidden(true)
        }
    }
}

// MARK: - Behaviours Page Implementation

private struct BehavioursPageContent: View {
    @Environment(\.behavioursColors) private var colors

    let state: BehavioursState
    let send: (BehavioursIntent) -> Void

    @State private var isAddingQuestion = false
    @State private var customQuestionDraft = ""
    @State private var customValidationMessage: String?
    @State private var selectedImpactIndex = 0

    private static let outcomeRows: [(key: String, title: String)] = [
        ("HRV", "HRV"),
        ("Resting HR", "Resting heart rate"),
        ("Recovery", "Recovery"),
        ("Sleep", "Sleep"),
    ]

    private var chrome: ScreenSurfaceChrome {
        BehavioursDesign.resolveChrome(
            missingReasons: state.missingReasons,
            isEmpty: state.orderedIds.isEmpty && state.derivedIds.isEmpty
        )
    }

    private var remainingCount: Int32 {
        Swift.max(0, state.total - state.answered)
    }

    private var activeImpactQuestion: (id: String, label: String)? {
        guard !state.orderedIds.isEmpty else { return nil }
        let clamped = Swift.min(Swift.max(0, selectedImpactIndex), state.orderedIds.count - 1)
        let id = state.orderedIds[clamped]
        let label = clamped < state.labels.count ? state.labels[clamped] : id
        return (id, label)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s32) {
            if chrome.showsPlaceholderSkeleton {
                loadingSection
            } else if chrome.showsRetryAffordance {
                failureBanner
            } else {
                heroSummarySection
                if !state.defaultIds.isEmpty {
                    pendingDefaultsBanner
                }
                checkInSection
                dosesTodaySection
                effectPreviewSection
                relatedSection
            }
        }
        .padding(.horizontal, BehavioursDesign.pageMargin)
        .padding(.top, BehavioursDesign.s20)
        .padding(.bottom, BehavioursDesign.s32)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.behaviours")
    }

    // MARK: Loading & Error States

    private var loadingSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s24) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
                BehavioursSkeletonBlock(width: 120, height: 16)
                BehavioursSkeletonBlock(width: 140, height: 56)
            }
            VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
                BehavioursSkeletonBlock(width: 96, height: 22)
                ForEach(0..<5, id: \.self) { _ in
                    HStack {
                        BehavioursSkeletonBlock(width: 180, height: 20)
                        Spacer()
                        BehavioursSkeletonBlock(width: 120, height: 40)
                    }
                }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Loading behaviours")
    }

    private var failureBanner: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            Text("Behaviours could not be loaded")
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(colors.textPrimary)
            Text(state.missingReasons.first ?? "Check your journal store and try again.")
                .font(.system(size: 15, weight: .regular))
                .foregroundStyle(colors.textSecondary)
            Button {
                emit(.retry, entityId: nil, draftId: nil, operationId: "retry")
            } label: {
                Text("Try again")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(colors.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s16)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(colors.pressed, in: Capsule(style: .continuous))
            }
            .buttonStyle(BehavioursPressButtonStyle())
            .accessibilityIdentifier("behaviours.retry")
        }
        .padding(BehavioursDesign.s16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(colors.sheet, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(colors.line, lineWidth: 1)
        )
    }

    // MARK: Hero Summary (selected check-in and distinct answer days)

    private var heroSummarySection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            HStack(alignment: .firstTextBaseline) {
                Text("Answered today")
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(colors.textSecondary)
                Spacer(minLength: BehavioursDesign.s12)
                Text("\(remainingCount) left to answer")
                    .font(.system(size: 13, weight: .regular).monospacedDigit())
                    .foregroundStyle(colors.textSecondary)
            }

            HStack(alignment: .bottom, spacing: BehavioursDesign.s16) {
                HStack(alignment: .lastTextBaseline, spacing: BehavioursDesign.s8) {
                    BehavioursDotMatrixNumeral(digits: "\(state.answered)", height: 56)
                    Text("of \(state.total)")
                        .font(.system(size: 20, weight: .regular).monospacedDigit())
                        .foregroundStyle(colors.textSecondary)
                }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Answered today, \(state.answered) of \(state.total)")

                Spacer(minLength: BehavioursDesign.s12)

                if let count = state.answeredDays {
                    VStack(alignment: .trailing, spacing: BehavioursDesign.s4) {
                        Text("Days with answers")
                        Text("\(count)")
                            .font(.system(size: 22, weight: .semibold).monospacedDigit())
                            .foregroundStyle(colors.textPrimary)
                        Text("Last 365 days")
                    }
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(colors.textSecondary)
                    .multilineTextAlignment(.trailing)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel("\(count) \(count == 1 ? "day" : "days") with answers in the last 365 days")
                } else {
                    Text("History unavailable")
                        .font(.system(size: 13, weight: .regular))
                        .foregroundStyle(colors.textSecondary)
                }
            }
        }
        .accessibilityIdentifier("behaviours.summary")
    }

    // MARK: Pending Defaults Banner

    private var pendingDefaultsBanner: some View {
        HStack(spacing: BehavioursDesign.s12) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                Text("Usual answers ready")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(colors.textPrimary)
                Text("\(state.defaultIds.count) unanswered check-in item\(state.defaultIds.count == 1 ? "" : "s")")
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(colors.textSecondary)
            }
            Spacer(minLength: BehavioursDesign.s8)
            Button {
                emit(.confirm, entityId: "defaults", draftId: "applyDefaults", operationId: "defaults")
            } label: {
                Text("Apply")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(colors.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s16)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(colors.raised, in: Capsule(style: .continuous))
                    .overlay(Capsule(style: .continuous).strokeBorder(colors.selectedRim, lineWidth: 1))
            }
            .buttonStyle(BehavioursPressButtonStyle())
        }
        .padding(BehavioursDesign.s16)
        .background(colors.sheet, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    // MARK: Check-in Section

    private var checkInSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Check-in")

            if state.orderedIds.isEmpty {
                VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                    Text("No check-in questions")
                        .font(.system(size: 17, weight: .medium))
                        .foregroundStyle(colors.textPrimary)
                    Text("Add a daily question to compare nights with and without it.")
                        .font(.system(size: 15, weight: .regular))
                        .foregroundStyle(colors.textSecondary)
                }
                .padding(.vertical, BehavioursDesign.s8)
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(state.orderedIds.enumerated()), id: \.element) { index, id in
                        let label = index < state.labels.count ? state.labels[index] : id
                        let answer: Double? = index < state.answers.count ? state.answers[index] : nil
                        checkInRow(id: id, label: label, answer: answer)
                        if index + 1 < state.orderedIds.count {
                            BehavioursRowHairline()
                        }
                    }
                }
            }

            if isAddingQuestion {
                addQuestionComposer
            } else {
                Button {
                    customQuestionDraft = ""
                    customValidationMessage = nil
                    isAddingQuestion = true
                } label: {
                    HStack(spacing: BehavioursDesign.s8) {
                        Image(systemName: "plus")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(colors.textSecondary)
                        Text("Add question")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(colors.textPrimary)
                        Spacer()
                    }
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .contentShape(Rectangle())
                }
                .buttonStyle(BehavioursPressButtonStyle())
                .accessibilityIdentifier("behaviours.addItem")
            }
        }
    }

    @ViewBuilder
    private func checkInRow(id: String, label: String, answer: Double?) -> some View {
        let isNumeric = Self.isNumericRow(id: id, label: label, answer: answer)
        HStack(spacing: BehavioursDesign.s12) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                Text(label)
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(colors.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                if state.nextId == id && answer == nil {
                    Text("Up next")
                        .font(.system(size: 13, weight: .regular))
                        .foregroundStyle(colors.textTertiary)
                }
            }
            Spacer(minLength: BehavioursDesign.s8)
            if isNumeric {
                numericStepperControl(id: id, label: label, current: answer)
            } else {
                booleanAnswerControl(id: id, label: label, current: answer.map { $0 != 0.0 })
            }
        }
        .frame(minHeight: 56)
        .padding(.vertical, BehavioursDesign.s8)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("behaviours.row.\(id)")
    }

    private func booleanAnswerControl(id: String, label: String, current: Bool?) -> some View {
        HStack(spacing: BehavioursDesign.s8) {
            answerPill(word: "Yes", value: true, current: current, spokenQuestion: label) {
                let isChosen = current == true
                emit(
                    isChosen ? .delete : .save,
                    entityId: id,
                    draftId: isChosen ? "clear" : "yes",
                    operationId: "checkin.\(id)"
                )
            }
            answerPill(word: "No", value: false, current: current, spokenQuestion: label) {
                let isChosen = current == false
                emit(
                    isChosen ? .delete : .save,
                    entityId: id,
                    draftId: isChosen ? "clear" : "no",
                    operationId: "checkin.\(id)"
                )
            }
        }
    }

    private func answerPill(
        word: String,
        value: Bool,
        current: Bool?,
        spokenQuestion: String,
        action: @escaping () -> Void
    ) -> some View {
        let chosen = current == value
        let filled = current == nil || chosen
        return Button(action: action) {
            Text(word)
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(filled ? colors.textPrimary : colors.textTertiary)
                .padding(.horizontal, BehavioursDesign.s12)
                .padding(.vertical, BehavioursDesign.s8)
                .frame(minWidth: 56, minHeight: BehavioursDesign.minTapTarget)
                .background {
                    if filled {
                        Capsule(style: .continuous).fill(colors.raised)
                    }
                }
                .overlay {
                    if chosen {
                        Capsule(style: .continuous).strokeBorder(colors.selectedRim, lineWidth: 1.25)
                    }
                }
                .contentShape(Capsule(style: .continuous))
        }
        .buttonStyle(BehavioursPressButtonStyle())
        .accessibilityLabel("\(spokenQuestion), \(word)")
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }

    private func numericStepperControl(id: String, label: String, current: Double?) -> some View {
        let displayValue: String = {
            guard let current, current.isFinite else { return "—" }
            if current.rounded() == current {
                return "\(Int(current))"
            }
            return String(format: "%.1f", current)
        }()
        let canStepDown = current != nil

        return HStack(spacing: 0) {
            Button {
                guard let current else { return }
                if current <= 1.0 {
                    emit(.delete, entityId: id, draftId: "clear", operationId: "checkin.\(id)")
                } else {
                    let next = Swift.max(0.0, current - 1.0)
                    emit(.save, entityId: id, draftId: Self.formatNumericDraft(next), operationId: "checkin.\(id)")
                }
            } label: {
                Image(systemName: "minus")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(canStepDown ? colors.textPrimary : colors.textTertiary)
                    .frame(width: BehavioursDesign.minTapTarget, height: BehavioursDesign.minTapTarget)
                    .background(colors.raised, in: Circle())
                    .contentShape(Circle())
            }
            .buttonStyle(BehavioursPressButtonStyle())
            .disabled(!canStepDown)

            Text(displayValue)
                .font(.system(size: 22, weight: .semibold).monospacedDigit())
                .foregroundStyle(current == nil ? colors.textTertiary : colors.textPrimary)
                .frame(minWidth: 56)
                .multilineTextAlignment(.center)

            Button {
                let next = (current ?? 0.0) + 1.0
                emit(.save, entityId: id, draftId: Self.formatNumericDraft(next), operationId: "checkin.\(id)")
            } label: {
                Image(systemName: "plus")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(colors.textPrimary)
                    .frame(width: BehavioursDesign.minTapTarget, height: BehavioursDesign.minTapTarget)
                    .background(colors.raised, in: Circle())
                    .contentShape(Circle())
            }
            .buttonStyle(BehavioursPressButtonStyle())
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(label)
        .accessibilityValue(current == nil ? "not answered" : displayValue)
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment:
                let next = (current ?? 0.0) + 1.0
                emit(.save, entityId: id, draftId: Self.formatNumericDraft(next), operationId: "checkin.\(id)")
            case .decrement:
                guard let current else { return }
                if current <= 1.0 {
                    emit(.delete, entityId: id, draftId: "clear", operationId: "checkin.\(id)")
                } else {
                    emit(.save, entityId: id, draftId: Self.formatNumericDraft(current - 1.0), operationId: "checkin.\(id)")
                }
            @unknown default:
                break
            }
        }
    }

    private var addQuestionComposer: some View {
        let trimmed = customQuestionDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        return VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            Text("Daily question")
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(colors.textSecondary)
            TextField("e.g. Cold plunge before noon", text: $customQuestionDraft)
                .font(.system(size: 16, weight: .regular))
                .foregroundStyle(colors.textPrimary)
                .padding(.horizontal, BehavioursDesign.s12)
                .frame(minHeight: BehavioursDesign.minTapTarget)
                .background(colors.raised, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .strokeBorder(colors.line, lineWidth: 1)
                )
                .accessibilityLabel("Daily question")
                .accessibilityIdentifier("behaviours.add.field")

            if let customValidationMessage {
                Text(customValidationMessage)
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(colors.low)
            }

            HStack(spacing: BehavioursDesign.s8) {
                Button {
                    isAddingQuestion = false
                    customQuestionDraft = ""
                    customValidationMessage = nil
                } label: {
                    Text("Cancel")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(colors.textSecondary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(colors.raised, in: Capsule(style: .continuous))
                }
                .buttonStyle(BehavioursPressButtonStyle())

                Button {
                    guard !trimmed.isEmpty else {
                        customValidationMessage = "Enter a question to add."
                        return
                    }
                    if trimmed.caseInsensitiveCompare("Daily note") == .orderedSame {
                        customValidationMessage = "Use Day note below for free-form notes."
                        return
                    }
                    emit(.save, entityId: "custom", draftId: trimmed, operationId: "custom.add")
                    customQuestionDraft = ""
                    customValidationMessage = nil
                    isAddingQuestion = false
                } label: {
                    Text("Add")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(colors.textPrimary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(colors.pressed, in: Capsule(style: .continuous))
                        .overlay(Capsule(style: .continuous).strokeBorder(colors.selectedRim, lineWidth: trimmed.isEmpty ? 0 : 1))
                }
                .buttonStyle(BehavioursPressButtonStyle())
                .accessibilityIdentifier("behaviours.add.save")
            }
        }
        .padding(BehavioursDesign.s16)
        .background(colors.sheet, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(colors.line, lineWidth: 1)
        )
    }

    // MARK: Doses Today Section (`Auto from Doses`)

    private var dosesTodaySection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(
                title: "Doses today",
                count: state.derivedIds.isEmpty ? nil : state.derivedIds.count
            )

            if state.derivedIds.isEmpty {
                HStack(alignment: .center, spacing: BehavioursDesign.s12) {
                    VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                        Text("Doses")
                            .font(.system(size: 17, weight: .medium))
                            .foregroundStyle(colors.textPrimary)
                        Text("Not logged")
                            .font(.system(size: 13, weight: .regular))
                            .foregroundStyle(colors.textSecondary)
                    }
                    Spacer()
                    Text("—")
                        .font(.system(size: 22, weight: .semibold))
                        .foregroundStyle(colors.textTertiary)
                        .accessibilityHidden(true)
                }
                .frame(minHeight: 56)
                .accessibilityElement(children: .combine)
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(state.derivedIds.enumerated()), id: \.offset) { idx, rawDerived in
                        let parsed = Self.parseDerivedDescriptor(rawDerived)
                        Button {
                            emit(.selectItem, entityId: parsed.id, draftId: "dose", operationId: nil)
                        } label: {
                            HStack(alignment: .center, spacing: BehavioursDesign.s12) {
                                HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s8) {
                                    Circle()
                                        .fill(colors.compoundAccent(for: parsed.id))
                                        .frame(width: 8, height: 8)
                                        .accessibilityHidden(true)
                                    VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                                        Text(parsed.title)
                                            .font(.system(size: 17, weight: .medium))
                                            .foregroundStyle(colors.textPrimary)
                                            .multilineTextAlignment(.leading)
                                        Text(parsed.subtitle)
                                            .font(.system(size: 13, weight: .regular))
                                            .foregroundStyle(colors.textSecondary)
                                            .multilineTextAlignment(.leading)
                                    }
                                }
                                Spacer(minLength: BehavioursDesign.s8)
                                HStack(spacing: BehavioursDesign.s8) {
                                    if !parsed.trailingAmount.isEmpty {
                                        Text(parsed.trailingAmount)
                                            .font(.system(size: 20, weight: .semibold).monospacedDigit())
                                            .foregroundStyle(colors.textPrimary)
                                    }
                                    Image(systemName: "chevron.right")
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(colors.textTertiary)
                                        .accessibilityHidden(true)
                                }
                            }
                            .frame(minHeight: 64)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(BehavioursPressButtonStyle())
                        .accessibilityIdentifier("behaviours.dose.\(parsed.id)")
                        if idx + 1 < state.derivedIds.count {
                            BehavioursRowHairline()
                        }
                    }
                }
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("behaviours.auto")
    }

    // MARK: Effect Preview Section (`Effect of ...`)

    private var effectPreviewSection: some View {
        let subject = activeImpactQuestion.map { BehavioursDesign.humanSubjectPhrase(for: $0.label) } ?? "a behaviour"
        let questionId = activeImpactQuestion?.id ?? ""

        return VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s8) {
                Text("Effect of \(subject)")
                    .font(.system(size: 20, weight: .semibold))
                    .tracking(-0.2)
                    .foregroundStyle(colors.textPrimary)
                Spacer(minLength: BehavioursDesign.s12)
                if state.orderedIds.count > 1 {
                    Menu {
                        ForEach(Array(state.orderedIds.enumerated()), id: \.offset) { index, id in
                            let itemLabel = index < state.labels.count ? state.labels[index] : id
                            Button {
                                selectedImpactIndex = index
                                emit(.compare, entityId: id, draftId: nil, operationId: nil)
                            } label: {
                                Text(itemLabel)
                            }
                        }
                    } label: {
                        HStack(spacing: BehavioursDesign.s4) {
                            Text("Change")
                                .font(.system(size: 15, weight: .medium))
                                .foregroundStyle(colors.textPrimary)
                            Image(systemName: "chevron.down")
                                .font(.system(size: 12, weight: .semibold))
                                .foregroundStyle(colors.textSecondary)
                        }
                        .frame(minHeight: BehavioursDesign.minTapTarget)
                        .contentShape(Rectangle())
                    }
                    .accessibilityIdentifier("behaviours.preview.change")
                }
            }

            VStack(alignment: .leading, spacing: 0) {
                ForEach(Array(Self.outcomeRows.enumerated()), id: \.element.key) { index, outcome in
                    Button {
                        emit(.selectWindow, entityId: questionId, draftId: outcome.key, operationId: nil)
                    } label: {
                        HStack(alignment: .center, spacing: BehavioursDesign.s12) {
                            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                                Text(outcome.title)
                                    .font(.system(size: 17, weight: .medium))
                                    .foregroundStyle(colors.textPrimary)
                                // Today's answers do not establish the eligible nights for this outcome.
                                Text("Comparison threshold · \(BehavioursDesign.requiredNightsPerSide) yes, \(BehavioursDesign.requiredNightsPerSide) no")
                                    .font(.system(size: 13, weight: .regular))
                                    .foregroundStyle(colors.textSecondary)
                            }
                            Spacer(minLength: BehavioursDesign.s12)
                            Image(systemName: "chevron.right")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(colors.textTertiary)
                                .accessibilityHidden(true)
                        }
                        .frame(minHeight: 64)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .accessibilityIdentifier("behaviours.preview.\(outcome.key)")
                    if index + 1 < Self.outcomeRows.count {
                        BehavioursRowHairline()
                    }
                }
            }
        }
    }

    // MARK: Related Section (`Day note`, `Day clock`, `Trials`)

    private var relatedSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Related")

            VStack(alignment: .leading, spacing: 0) {
                relatedLinkRow(title: "Day note", trailing: "Open") {
                    emit(.openQuickNote, entityId: "dayNote", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedLinkRow(title: "Day clock", trailing: state.dayISO) {
                    emit(.openTimeline, entityId: "dayClock", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedLinkRow(title: "Trials", trailing: "Open") {
                    emit(.start, entityId: "trials", draftId: activeImpactQuestion?.id, operationId: nil)
                }
            }
        }
    }

    private func relatedLinkRow(title: String, trailing: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: BehavioursDesign.s12) {
                Text(title)
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(colors.textPrimary)
                Spacer(minLength: BehavioursDesign.s8)
                HStack(spacing: BehavioursDesign.s8) {
                    Text(trailing)
                        .font(.system(size: 15, weight: .regular))
                        .foregroundStyle(colors.textSecondary)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(colors.textTertiary)
                        .accessibilityHidden(true)
                }
            }
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(BehavioursPressButtonStyle())
    }

    // MARK: Helpers

    private func emit(_ action: PageAction, entityId: String?, draftId: String?, operationId: String?) {
        send(
            BehavioursIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId,
                selectedEpochSec: nil,
                draftId: draftId,
                operationId: operationId
            )
        )
    }

    private static func isNumericRow(id: String, label: String, answer: Double?) -> Bool {
        if let answer, answer.isFinite, answer != 0.0, answer != 1.0 {
            return true
        }
        let lowerId = id.lowercased()
        let lowerLabel = label.lowercased()
        let numericKeywords = ["breathwork", "distance", "walked", "how many", "minutes", "hours", "servings", "glasses", "cups"]
        return numericKeywords.contains { lowerId.contains($0) || lowerLabel.contains($0) }
    }

    private static func formatNumericDraft(_ value: Double) -> String {
        if value.rounded() == value {
            return "\(Int(value))"
        }
        return String(format: "%.1f", value)
    }

    private static func parseDerivedDescriptor(_ raw: String) -> (id: String, title: String, subtitle: String, trailingAmount: String) {
        let segments = raw.split(separator: "|", omittingEmptySubsequences: false).map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if segments.count >= 3 {
            let id = segments[0]
            let title = segments[1].isEmpty ? BehavioursDesign.derivedDisplayTitle(for: id) : segments[1]
            let subtitle = segments[2].isEmpty ? "Auto from Doses" : segments[2]
            let amount = segments.count >= 4 ? segments[3] : ""
            return (id, title, subtitle, amount)
        }
        return (
            id: raw,
            title: BehavioursDesign.derivedDisplayTitle(for: raw),
            subtitle: "Auto from Doses",
            trailingAmount: ""
        )
    }
}
