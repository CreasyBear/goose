import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Design B Tokens, Formatter & Shared Food Primitives

enum FoodTokens {
    static let page = Color(.sRGB, red: 0.0, green: 0.0, blue: 0.0, opacity: 1.0)
    static let sheet = Color(.sRGB, red: 16.0 / 255.0, green: 20.0 / 255.0, blue: 27.0 / 255.0, opacity: 1.0)
    static let raised = Color(.sRGB, red: 23.0 / 255.0, green: 28.0 / 255.0, blue: 37.0 / 255.0, opacity: 1.0)
    static let pressed = Color(.sRGB, red: 38.0 / 255.0, green: 45.0 / 255.0, blue: 57.0 / 255.0, opacity: 1.0)

    static func line(highContrast: Bool = false) -> Color {
        highContrast
            ? Color(.sRGB, red: 1.0, green: 1.0, blue: 1.0, opacity: 0.40)
            : Color(.sRGB, red: 196.0 / 255.0, green: 208.0 / 255.0, blue: 226.0 / 255.0, opacity: 0.16)
    }

    static func faintLine(highContrast: Bool = false) -> Color {
        highContrast
            ? Color(.sRGB, red: 1.0, green: 1.0, blue: 1.0, opacity: 0.40)
            : Color(.sRGB, red: 196.0 / 255.0, green: 208.0 / 255.0, blue: 226.0 / 255.0, opacity: 0.09)
    }

    static let textPrimary = Color(.sRGB, red: 236.0 / 255.0, green: 239.0 / 255.0, blue: 243.0 / 255.0, opacity: 1.0)

    static func textSecondary(highContrast: Bool = false) -> Color {
        highContrast
            ? Color(.sRGB, red: 211.0 / 255.0, green: 220.0 / 255.0, blue: 232.0 / 255.0, opacity: 1.0)
            : Color(.sRGB, red: 166.0 / 255.0, green: 176.0 / 255.0, blue: 193.0 / 255.0, opacity: 1.0)
    }

    static func textTertiary(highContrast: Bool = false) -> Color {
        highContrast
            ? Color(.sRGB, red: 192.0 / 255.0, green: 196.0 / 255.0, blue: 203.0 / 255.0, opacity: 1.0)
            : Color(.sRGB, red: 139.0 / 255.0, green: 149.0 / 255.0, blue: 166.0 / 255.0, opacity: 1.0)
    }

    static let textOnMain = Color(.sRGB, red: 6.0 / 255.0, green: 8.0 / 255.0, blue: 11.0 / 255.0, opacity: 1.0)
    static let good = Color(.sRGB, red: 104.0 / 255.0, green: 215.0 / 255.0, blue: 161.0 / 255.0, opacity: 1.0)
    static let middle = Color(.sRGB, red: 235.0 / 255.0, green: 198.0 / 255.0, blue: 105.0 / 255.0, opacity: 1.0)
    static let low = Color(.sRGB, red: 244.0 / 255.0, green: 119.0 / 255.0, blue: 107.0 / 255.0, opacity: 1.0)
    static let lowFill = Color(.sRGB, red: 244.0 / 255.0, green: 119.0 / 255.0, blue: 107.0 / 255.0, opacity: 0.16)
    static let strain = Color(.sRGB, red: 100.0 / 255.0, green: 188.0 / 255.0, blue: 237.0 / 255.0, opacity: 1.0)
    static let nowBeam = Color(.sRGB, red: 1.0, green: 1.0, blue: 1.0, opacity: 1.0)
    static let bedBeam = Color(.sRGB, red: 158.0 / 255.0, green: 164.0 / 255.0, blue: 233.0 / 255.0, opacity: 1.0)
    static let bedWord = Color(.sRGB, red: 185.0 / 255.0, green: 189.0 / 255.0, blue: 242.0 / 255.0, opacity: 1.0)
    static let compoundAmber = Color(.sRGB, red: 255.0 / 255.0, green: 176.0 / 255.0, blue: 87.0 / 255.0, opacity: 1.0)
    static let compoundPink = Color(.sRGB, red: 239.0 / 255.0, green: 79.0 / 255.0, blue: 156.0 / 255.0, opacity: 1.0)
    static let compoundCyan = Color(.sRGB, red: 76.0 / 255.0, green: 211.0 / 255.0, blue: 224.0 / 255.0, opacity: 1.0)
    static let compoundBlue = Color(.sRGB, red: 79.0 / 255.0, green: 125.0 / 255.0, blue: 255.0, opacity: 1.0)
}

enum FoodType {
    static let pageTitle = Font.custom("SpaceGrotesk-Regular", size: 28, relativeTo: .title)
    static let figureUnit56 = Font.custom("SpaceGrotesk-Regular", size: 20, relativeTo: .title3)
    static let figureUnit72 = Font.custom("SpaceGrotesk-Regular", size: 28, relativeTo: .title2)
    static let figureUnitCapture = Font.custom("SpaceGrotesk-Regular", size: 24, relativeTo: .title2)
    static let missingFigure56 = Font.custom("SpaceGrotesk-Regular", size: 56, relativeTo: .largeTitle)
    static let missingFigure72 = Font.custom("SpaceGrotesk-Regular", size: 72, relativeTo: .largeTitle)
    static let sectionTitle = Font.custom("Inter", size: 20, relativeTo: .title3).weight(.semibold)
    static let sectionCount = Font.custom("Inter", size: 20, relativeTo: .title3).weight(.regular)
    static let value = Font.custom("Inter", size: 22, relativeTo: .title3).weight(.semibold).monospacedDigit()
    static let rowTitle = Font.custom("Inter", size: 17, relativeTo: .headline).weight(.medium)
    static let button = Font.custom("Inter", size: 17, relativeTo: .headline).weight(.semibold)
    static let choice = Font.custom("Inter", size: 15, relativeTo: .subheadline).weight(.medium)
    static let body = Font.custom("Inter", size: 15, relativeTo: .body).weight(.regular)
    static let detail = Font.custom("Inter", size: 13, relativeTo: .footnote).weight(.regular)
    static let axis = Font.custom("Inter", size: 12, relativeTo: .caption).weight(.medium).monospacedDigit()
    static let raw = Font.custom("Roboto Mono", size: 13, relativeTo: .footnote)
}

enum FoodTextFormat {
    static let missingDash = "—"
    private static let weekdays = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"]
    private static let months = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]

    static func roundHalfAwayFromZero(_ value: Double) -> Int {
        guard value.isFinite else { return 0 }
        return value >= 0 ? Int((value + 0.5).rounded(.down)) : -Int(((-value) + 0.5).rounded(.down))
    }

    static func wholeNumber(_ value: Double) -> String {
        let rounded = roundHalfAwayFromZero(value)
        return groupedInt(rounded)
    }

    static func groupedInt(_ value: Int) -> String {
        let negative = value < 0
        let digits = Array(String(abs(value)))
        var out = ""
        for (idx, ch) in digits.enumerated() {
            if idx > 0 && (digits.count - idx).isMultiple(of: 3) {
                out.append(",")
            }
            out.append(ch)
        }
        return negative ? "−\(out)" : out
    }

    static func signedWhole(_ value: Double) -> String {
        let rounded = roundHalfAwayFromZero(value)
        if rounded == 0 { return "0" }
        if rounded > 0 { return "+\(groupedInt(rounded))" }
        return "−\(groupedInt(abs(rounded)))"
    }

    static func decimal(_ value: Double, maxFractionDigits: Int = 1) -> String {
        guard value.isFinite else { return missingDash }
        let factor = pow(10.0, Double(maxFractionDigits))
        let scaled = Double(roundHalfAwayFromZero(value * factor)) / factor
        if abs(scaled - scaled.rounded()) < 0.0001 {
            return groupedInt(Int(scaled.rounded()))
        }
        let negative = scaled < 0
        let formatted = String(format: "%.\(maxFractionDigits)f", abs(scaled))
            .replacingOccurrences(of: #"0+$"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\.$"#, with: "", options: .regularExpression)
        return negative ? "−\(formatted)" : formatted
    }

    static func shortDate(_ iso: String) -> String {
        guard let parts = parseISO(iso) else { return iso }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0) ?? .gmt
        guard let date = cal.date(from: DateComponents(year: parts.year, month: parts.month, day: parts.day)) else {
            return "\(parts.day) \(months[max(0, min(11, parts.month - 1))])"
        }
        let weekdayIndex = max(1, min(7, cal.component(.weekday, from: date))) - 1
        return "\(weekdays[weekdayIndex]) \(parts.day) \(months[max(0, min(11, parts.month - 1))])"
    }

    static func columnWeekdayAndDay(_ iso: String) -> (weekday: String, day: String) {
        guard let parts = parseISO(iso) else { return ("Day", iso) }
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: 0) ?? .gmt
        guard let date = cal.date(from: DateComponents(year: parts.year, month: parts.month, day: parts.day)) else {
            return ("Day", "\(parts.day)")
        }
        let weekdayIndex = max(1, min(7, cal.component(.weekday, from: date))) - 1
        return (weekdays[weekdayIndex], "\(parts.day)")
    }

    static func clock24(epochSec: Int64, zoneID: String) -> String {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(identifier: zoneID) ?? TimeZone(secondsFromGMT: 0) ?? .gmt
        let date = Date(timeIntervalSince1970: TimeInterval(epochSec))
        let comps = cal.dateComponents([.hour, .minute], from: date)
        return String(format: "%02d:%02d", comps.hour ?? 0, comps.minute ?? 0)
    }

    static func humanReason(_ code: String, daysMeasured: Int32? = nil) -> String {
        if code.hasPrefix("too_few_days:") {
            let parts = code.split(separator: ":")
            if parts.count >= 3 {
                return "Too few days, \(parts[1]) of \(parts[2])"
            }
        }
        if let daysMeasured, code == "insufficient_days" || code == "too_few_days" {
            return "Too few days, \(daysMeasured) of 5"
        }
        switch code {
        case "no_meals", "not_logged", "no_intake":
            return "Not logged"
        case "no_strap", "no_strap_paired":
            return "No strap paired"
        case "not_worn":
            return "Not worn"
        case "not_enough_hr", "insufficient_hr":
            return "Not enough heart rate"
        case "settling":
            return "Settling"
        case "loading":
            return "Loading"
        case "no_plan", "no_target":
            return "No target set"
        case "assumed_body", "assumed_weight_70kg":
            return "Assumes 70 kg"
        case "sample_mode_isolated":
            return "Not in sample data"
        case "numbers_hidden":
            return "Numbers hidden"
        default:
            if code.hasPrefix("error:") || code == "store_error" || code == "not_loaded" {
                return "Not loaded"
            }
            return "Not logged"
        }
    }

    static func parseISO(_ iso: String) -> (year: Int, month: Int, day: Int)? {
        let parts = iso.split(separator: "-")
        guard parts.count == 3,
              let year = Int(parts[0]),
              let month = Int(parts[1]),
              let day = Int(parts[2]),
              (1...12).contains(month),
              (1...31).contains(day) else {
            return nil
        }
        return (year, month, day)
    }
}

// MARK: - 5x7 Dot-Matrix Figure

struct FoodDotMatrixFigure: View {
    let text: String?
    let unit: String
    let heightPt: CGFloat
    var captureStyle: Bool = false
    var suffixWord: String? = nil
    var allowsUnitBelow = false

    @Environment(\.colorSchemeContrast) private var contrast
    @ScaledMetric(relativeTo: .largeTitle) private var scaleFactor: CGFloat = 1.0

    private var clampedHeight: CGFloat {
        heightPt * min(max(scaleFactor, 1.0), 1.2)
    }

    var body: some View {
        if let text, !text.isEmpty {
            let digits = FoodDotMatrixCanvas(text: text, height: clampedHeight)
            let units = HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(unit)
                    .font(captureStyle ? FoodType.figureUnitCapture : (heightPt >= 72 ? FoodType.figureUnit72 : FoodType.figureUnit56))
                    .monospacedDigit()
                    .foregroundStyle(captureStyle ? FoodTokens.textPrimary : FoodTokens.textSecondary(highContrast: contrast == .increased))
                if let suffixWord {
                    Text(suffixWord)
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            }
            let inline = HStack(alignment: .lastTextBaseline, spacing: 8) {
                digits
                units
            }
            Group {
                if allowsUnitBelow {
                    ViewThatFits(in: .horizontal) {
                        inline.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 4) {
                            digits
                            units.fixedSize()
                        }
                    }
                } else {
                    inline
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("\(text) \(unit)\(suffixWord.map { " \($0)" } ?? "")")
        } else {
            Text(FoodTextFormat.missingDash)
                .font(heightPt >= 72 ? FoodType.missingFigure72 : FoodType.missingFigure56)
                .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                .frame(minHeight: clampedHeight, alignment: .leading)
                .accessibilityLabel("Missing value")
        }
    }
}

struct FoodDotMatrixCanvas: View {
    let text: String
    let height: CGFloat

    private static let glyphs: [Character: [[UInt8]]] = [
        "0": [[0,1,1,1,0],[1,0,0,0,1],[1,0,0,1,1],[1,0,1,0,1],[1,1,0,0,1],[1,0,0,0,1],[0,1,1,1,0]],
        "1": [[0,0,1,0,0],[0,1,1,0,0],[0,0,1,0,0],[0,0,1,0,0],[0,0,1,0,0],[0,0,1,0,0],[0,1,1,1,0]],
        "2": [[0,1,1,1,0],[1,0,0,0,1],[0,0,0,0,1],[0,0,1,1,0],[0,1,0,0,0],[1,0,0,0,0],[1,1,1,1,1]],
        "3": [[0,1,1,1,0],[1,0,0,0,1],[0,0,0,0,1],[0,0,1,1,0],[0,0,0,0,1],[1,0,0,0,1],[0,1,1,1,0]],
        "4": [[0,0,0,1,0],[0,0,1,1,0],[0,1,0,1,0],[1,0,0,1,0],[1,1,1,1,1],[0,0,0,1,0],[0,0,0,1,0]],
        "5": [[1,1,1,1,1],[1,0,0,0,0],[1,1,1,1,0],[0,0,0,0,1],[0,0,0,0,1],[1,0,0,0,1],[0,1,1,1,0]],
        "6": [[0,0,1,1,0],[0,1,0,0,0],[1,0,0,0,0],[1,1,1,1,0],[1,0,0,0,1],[1,0,0,0,1],[0,1,1,1,0]],
        "7": [[1,1,1,1,1],[0,0,0,0,1],[0,0,0,1,0],[0,0,1,0,0],[0,1,0,0,0],[0,1,0,0,0],[0,1,0,0,0]],
        "8": [[0,1,1,1,0],[1,0,0,0,1],[1,0,0,0,1],[0,1,1,1,0],[1,0,0,0,1],[1,0,0,0,1],[0,1,1,1,0]],
        "9": [[0,1,1,1,0],[1,0,0,0,1],[1,0,0,0,1],[0,1,1,1,1],[0,0,0,0,1],[0,0,0,1,0],[0,1,1,0,0]],
        ",": [[0,0],[0,0],[0,0],[0,0],[0,0],[0,1],[1,0]],
        ":": [[0,0],[0,1],[0,0],[0,0],[0,0],[0,1],[0,0]],
    ]

    var body: some View {
        let pitch = height / 7.0
        let dotDiameter = pitch * 0.72
        let totalCols = columnCount(for: text)
        let width = max(pitch, CGFloat(totalCols) * pitch)

        Canvas { context, _ in
            var colOffset = 0
            for ch in text {
                if ch == "." {
                    let rect = CGRect(
                        x: CGFloat(colOffset) * pitch,
                        y: 6.0 * pitch + (pitch - dotDiameter) * 0.5,
                        width: dotDiameter * 2.0,
                        height: dotDiameter
                    )
                    context.fill(Path(roundedRect: rect, cornerRadius: dotDiameter * 0.5), with: .color(FoodTokens.textPrimary))
                    colOffset += 3
                } else if let grid = Self.glyphs[ch] {
                    let cols = grid.first?.count ?? 5
                    for row in 0..<grid.count {
                        for col in 0..<cols where grid[row][col] == 1 {
                            let rect = CGRect(
                                x: CGFloat(colOffset + col) * pitch + (pitch - dotDiameter) * 0.5,
                                y: CGFloat(row) * pitch + (pitch - dotDiameter) * 0.5,
                                width: dotDiameter,
                                height: dotDiameter
                            )
                            context.fill(Path(ellipseIn: rect), with: .color(FoodTokens.textPrimary))
                        }
                    }
                    colOffset += cols + 1
                }
            }
        }
        .frame(width: width, height: height)
        .accessibilityHidden(true)
    }

    private func columnCount(for value: String) -> Int {
        var cols = 0
        for ch in value {
            if ch == "." {
                cols += 3
            } else if let grid = Self.glyphs[ch] {
                cols += (grid.first?.count ?? 5) + 1
            }
        }
        return max(1, cols - 1)
    }
}

// MARK: - Shared Section Header, Rows, State, Cards & Controls

struct FoodSectionHeader: View {
    let title: String
    var count: Int? = nil
    var trailingActionTitle: String? = nil
    var trailingActionId: String? = nil
    var onTrailingTap: (() -> Void)? = nil

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                Text(title)
                    .font(FoodType.sectionTitle)
                    .tracking(-0.2)
                    .foregroundStyle(FoodTokens.textPrimary)
                if let count {
                    Text("\(count)")
                        .font(FoodType.sectionCount)
                        .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                }
            }
            Spacer(minLength: 8)
            if let trailingActionTitle, let onTrailingTap {
                Button(action: onTrailingTap) {
                    HStack(spacing: 4) {
                        Text(trailingActionTitle)
                            .font(FoodType.choice)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        Image(systemName: "chevron.right")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    }
                    .frame(minWidth: 44, minHeight: 44, alignment: .trailing)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(OptionalAccessibilityId(id: trailingActionId))
            }
        }
    }
}

struct FoodHairline: View {
    var onSheet: Bool = false
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        Rectangle()
            .fill(onSheet ? FoodTokens.line(highContrast: contrast == .increased) : FoodTokens.faintLine(highContrast: contrast == .increased))
            .frame(height: 0.5)
    }
}

struct FoodAmountBar: View {
    let fraction: Double
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        GeometryReader { proxy in
            let clamped = min(max(fraction, 0.0), 1.0)
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(FoodTokens.line(highContrast: contrast == .increased))
                if clamped > 0 {
                    Capsule()
                        .fill(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .frame(width: max(6, proxy.size.width * clamped))
                }
            }
        }
        .frame(width: 88, height: 6)
        .accessibilityHidden(true)
    }
}

struct FoodListRow: View {
    let title: String
    var detail: String? = nil
    var leadingDot: Color? = nil
    var barFraction: Double? = nil
    var valueText: String? = nil
    var unitText: String? = nil
    var wordValue: String? = nil
    var disabled: Bool = false
    var onSheet: Bool = false
    var accessibilityId: String? = nil
    var onTap: (() -> Void)? = nil

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let stacked = typeSize.isAccessibilitySize && valueText != nil && !disabled
        let layout = stacked ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                             : AnyLayout(HStackLayout(spacing: 12))
        let content = layout {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    if let leadingDot {
                        Circle()
                            .fill(leadingDot)
                            .frame(width: 8, height: 8)
                    }
                    Text(title)
                        .font(FoodType.rowTitle)
                        .foregroundStyle(disabled ? FoodTokens.textSecondary(highContrast: contrast == .increased) : FoodTokens.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let detail, !detail.isEmpty {
                    Text(detail)
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .padding(.leading, leadingDot == nil ? 0 : 16)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if stacked {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) {
                        if let barFraction { FoodAmountBar(fraction: barFraction) }
                        reading
                    }
                    VStack(alignment: .trailing, spacing: 8) {
                        if let barFraction { FoodAmountBar(fraction: barFraction) }
                        reading
                    }
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
            } else {
                Spacer(minLength: 8)
                if let barFraction { FoodAmountBar(fraction: barFraction) }
                if !disabled { reading }
            }
        }
        .padding(.vertical, stacked ? 8 : 0)
        .frame(minHeight: detail == nil ? (onSheet ? 52 : 56) : (onSheet ? 64 : 68))
        .contentShape(Rectangle())

        if let onTap, !disabled {
            Button(action: onTap) { content }
                .buttonStyle(.plain)
                .modifier(OptionalAccessibilityId(id: accessibilityId))
        } else {
            content
                .modifier(OptionalAccessibilityId(id: accessibilityId))
        }
    }

    /// Keep the number and its unit on one baseline. The label and the bar can
    /// move above the reading without dividing a number between two lines.
    private var reading: some View {
        HStack(alignment: .firstTextBaseline, spacing: 4) {
            if let valueText {
                Text(valueText)
                    .font(FoodType.value)
                    .tracking(-0.22)
                    .foregroundStyle(valueText == FoodTextFormat.missingDash
                        ? FoodTokens.textTertiary(highContrast: contrast == .increased)
                        : FoodTokens.textPrimary)
                if let unitText, valueText != FoodTextFormat.missingDash {
                    Text(unitText)
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            } else if let wordValue {
                Text(wordValue)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            if onTap != nil {
                Image(systemName: "chevron.right")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    .padding(.leading, 4)
            }
        }
        .fixedSize(horizontal: valueText != nil, vertical: true)
    }
}

struct FoodSwitchRow: View {
    let title: String
    var detail: String? = nil
    let isOn: Bool
    var disabled: Bool = false
    var accessibilityId: String? = nil
    let onToggle: (Bool) -> Void

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Button {
            guard !disabled else { return }
            onToggle(!isOn)
        } label: {
            HStack(alignment: .center, spacing: 16) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(title)
                        .font(FoodType.rowTitle)
                        .foregroundStyle(disabled ? FoodTokens.textSecondary(highContrast: contrast == .increased) : FoodTokens.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                    if let detail, !detail.isEmpty {
                        Text(detail)
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                Spacer(minLength: 12)
                ZStack(alignment: isOn ? .trailing : .leading) {
                    Capsule()
                        .fill(isOn ? FoodTokens.good : FoodTokens.pressed)
                        .frame(width: 52, height: 32)
                    Circle()
                        .fill(FoodTokens.textPrimary)
                        .frame(width: 26, height: 26)
                        .padding(3)
                }
                .opacity(disabled ? 0.45 : 1.0)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.16), value: isOn)
            }
            .frame(minHeight: 72)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .accessibilityValue(isOn ? "On" : "Off")
        .modifier(OptionalAccessibilityId(id: accessibilityId))
    }
}

enum FoodButtonKind {
    case main
    case secondary
    case destructive
}

struct FoodCapsuleButton: View {
    let title: String
    let kind: FoodButtonKind
    var enabled: Bool = true
    var accessibilityId: String? = nil
    let action: () -> Void

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(FoodType.button)
                .foregroundStyle(foregroundColor)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 20)
                .frame(maxWidth: .infinity, minHeight: 52)
                .background(Capsule().fill(backgroundColor))
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .disabled(!enabled)
        .modifier(OptionalAccessibilityId(id: accessibilityId))
    }

    private var backgroundColor: Color {
        guard enabled else { return FoodTokens.raised }
        switch kind {
        case .main:
            return FoodTokens.textPrimary
        case .secondary:
            return FoodTokens.pressed
        case .destructive:
            return FoodTokens.lowFill
        }
    }

    private var foregroundColor: Color {
        guard enabled else { return FoodTokens.textTertiary(highContrast: contrast == .increased) }
        switch kind {
        case .main:
            return FoodTokens.textOnMain
        case .secondary:
            return FoodTokens.textPrimary
        case .destructive:
            return FoodTokens.low
        }
    }
}

struct FoodChoiceBar: View {
    let options: [(id: String, label: String)]
    let selectedId: String
    var accessibilityPrefix: String? = nil
    let onSelect: (String) -> Void

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        HStack(spacing: 24) {
            ForEach(options, id: \.id) { item in
                let isSelected = item.id == selectedId
                Button {
                    onSelect(item.id)
                } label: {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(item.label)
                            .font(FoodType.choice)
                            .foregroundStyle(isSelected ? FoodTokens.textPrimary : FoodTokens.textSecondary(highContrast: contrast == .increased))
                        Rectangle()
                            .fill(isSelected ? FoodTokens.nowBeam : Color.clear)
                            .frame(height: 2)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .fixedSize(horizontal: true, vertical: false)
                    .frame(minWidth: 44, minHeight: 44, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .modifier(OptionalAccessibilityId(id: accessibilityPrefix.map { "\($0).\(item.id)" }))
            }
            Spacer(minLength: 0)
        }
    }
}

struct FoodOptionPill: View {
    let title: String
    let isSelected: Bool
    var accessibilityId: String? = nil
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(FoodType.choice)
                .foregroundStyle(FoodTokens.textPrimary)
                .padding(.horizontal, 16)
                .frame(minWidth: 44, minHeight: 44)
                .background(Capsule().fill(FoodTokens.pressed))
                .overlay(
                    Capsule()
                        .strokeBorder(isSelected ? FoodTokens.nowBeam : Color.clear, lineWidth: 1.5)
                )
                .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .modifier(OptionalAccessibilityId(id: accessibilityId))
    }
}

struct GooseState: View {
    let title: String
    let message: String
    var buttonTitle: String? = nil
    var buttonId: String? = nil
    var accessibilityId: String? = nil
    var action: (() -> Void)? = nil

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title)
                    .font(FoodType.rowTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Text(message)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let buttonTitle, let action {
                FoodCapsuleButton(title: buttonTitle, kind: .secondary, accessibilityId: buttonId, action: action)
            }
        }
        .modifier(OptionalAccessibilityId(id: accessibilityId))
    }
}

struct FoodActionCard: View {
    let title: String
    let bodyText: String
    var secondaryTitle: String? = nil
    var onSecondary: (() -> Void)? = nil
    let primaryTitle: String
    let onPrimary: () -> Void

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title)
                    .font(FoodType.rowTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Text(bodyText)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            HStack(spacing: 16) {
                if let secondaryTitle, let onSecondary {
                    FoodCapsuleButton(title: secondaryTitle, kind: .secondary, action: onSecondary)
                }
                FoodCapsuleButton(title: primaryTitle, kind: .main, action: onPrimary)
            }
        }
        .padding(16)
        .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(FoodTokens.raised))
    }
}

struct FoodProblemLine: View {
    let message: String
    var retryTitle: String? = nil
    var accessibilityId: String? = nil
    var onRetry: (() -> Void)? = nil

    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        HStack(alignment: .center, spacing: 8) {
            Circle()
                .fill(FoodTokens.low)
                .frame(width: 8, height: 8)
            Text(message)
                .font(FoodType.body)
                .foregroundStyle(FoodTokens.low)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 8)
            if let retryTitle, let onRetry {
                Button(retryTitle, action: onRetry)
                    .font(FoodType.choice)
                    .foregroundStyle(FoodTokens.textPrimary)
                    .frame(minWidth: 44, minHeight: 44)
                    .buttonStyle(.plain)
            }
        }
        .modifier(OptionalAccessibilityId(id: accessibilityId))
    }
}

struct FoodPlaceholderBar: View {
    var width: CGFloat = 96
    var body: some View {
        Capsule()
            .fill(FoodTokens.raised)
            .frame(width: width, height: 14)
    }
}

struct OptionalAccessibilityId: ViewModifier {
    let id: String?

    func body(content: Content) -> some View {
        if let id, !id.isEmpty {
            content.accessibilityIdentifier(id)
        } else {
            content
        }
    }
}

// MARK: - Paired Intraday Eaten Step & Burned Line Plot

/// One baseline and one linear scale for values, ticks, bars and endpoint markers.
struct FoodKcalScale {
    let ceiling: Double
    var ticks: [Double] { [ceiling * 0.8, ceiling * 0.4] }

    init(peak: Double) {
        ceiling = max(500, ceil(peak / 500) * 500)
    }

    func height(_ kcal: Double, in plot: CGFloat) -> CGFloat { CGFloat(kcal / ceiling) * plot }
    func y(_ kcal: Double, in plot: CGFloat) -> CGFloat { plot - height(kcal, in: plot) }
}

/// Keep the quarter-day ticks over the trace. Move a clock to the next
/// line only if its measured label would run into the preceding clock.
private struct FoodClockAxis: Layout {
    private func layout(_ views: Subviews, width: CGFloat?) -> (size: CGSize, origins: [CGPoint]) {
        let sizes = views.map { $0.sizeThatFits(.unspecified) }
        let available = width ?? sizes.reduce(CGFloat.zero) { $0 + $1.width + 4 }
        let lineHeight = max(18, sizes.map(\.height).max() ?? 0)
        var ends: [CGFloat] = []
        var origins: [CGPoint] = []
        for (index, size) in sizes.enumerated() {
            let tick = available * CGFloat(index) / CGFloat(max(1, sizes.count - 1))
            let x = max(1, min(tick - size.width / 2, available - size.width - 1))
            let line = ends.firstIndex { $0 + 4 <= x } ?? ends.count
            if line == ends.count { ends.append(0) }
            ends[line] = x + size.width
            let y = CGFloat(line) * (lineHeight + 4) + (lineHeight - size.height) / 2
            origins.append(CGPoint(x: x, y: y))
        }
        return (CGSize(width: available, height: max(0, CGFloat(ends.count) * (lineHeight + 4) - 4)), origins)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        layout(subviews, width: proposal.width).size
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (view, origin) in zip(subviews, layout(subviews, width: bounds.width).origins) {
            view.place(at: CGPoint(x: bounds.minX + origin.x, y: bounds.minY + origin.y), proposal: .unspecified)
        }
    }
}

struct FoodDayLineChart: View {
    let traceEpochSec: [Int64]
    let eatenKcal: [Double?]
    let burnedKcal: [Double?]
    let window: FoodChartWindow?
    let zoneID: String
    let emptyReason: String
    let height: CGFloat

    @Environment(\.colorSchemeContrast) private var contrast

    @Environment(\.dynamicTypeSize) private var typeSize

    private var now: Int64? {
        guard let window, window.cutoffSec >= window.startSec, window.cutoffSec < window.endSec else { return nil }
        return window.cutoffSec
    }

    private func position(_ epoch: Int64, width: CGFloat) -> CGFloat? {
        guard let fraction = window?.fraction(at: epoch) else { return nil }
        return width * CGFloat(fraction)
    }

    var body: some View {
        let validEaten = eatenKcal.compactMap { $0 }
        let validBurned = burnedKcal.compactMap { $0 }
        let hasData = window != nil && !traceEpochSec.isEmpty && (!validEaten.isEmpty || !validBurned.isEmpty)
        let scale = FoodKcalScale(peak: max(validEaten.max() ?? 0, validBurned.max() ?? 0))

        VStack(alignment: .leading, spacing: 8) {
            let header = typeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 4))
                : AnyLayout(HStackLayout())
            header {
                Text(!validEaten.isEmpty || !validBurned.isEmpty ? "kcal" : "")
                    .font(FoodType.axis)
                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                if !typeSize.isAccessibilitySize { Spacer() }
                if let now {
                    Text("Now \(FoodTextFormat.clock24(epochSec: now, zoneID: zoneID))")
                        .font(FoodType.axis)
                        .foregroundStyle(FoodTokens.nowBeam)
                    if let bed = window?.bedtimeSec {
                        Text("Bed \(FoodTextFormat.clock24(epochSec: bed, zoneID: zoneID))")
                            .font(FoodType.axis)
                            .foregroundStyle(FoodTokens.bedWord)
                    }
                }
            }
            .padding(.horizontal, 20)

            ZStack {
                Canvas { context, size in
                    let gridColor = FoodTokens.faintLine(highContrast: contrast == .increased)
                    let baseLineColor = FoodTokens.line(highContrast: contrast == .increased)
                    for tick in scale.ticks {
                        let y = scale.y(tick, in: size.height)
                        var line = Path()
                        line.move(to: CGPoint(x: 0, y: y))
                        line.addLine(to: CGPoint(x: size.width, y: y))
                        context.stroke(line, with: .color(gridColor), lineWidth: 0.5)
                    }

                    var baseRule = Path()
                    baseRule.move(to: CGPoint(x: 0, y: size.height - 1))
                    baseRule.addLine(to: CGPoint(x: size.width, y: size.height - 1))
                    context.stroke(baseRule, with: .color(baseLineColor), lineWidth: 0.5)

                    if let now, let x = position(now, width: size.width) {
                        if let bed = window?.bedtimeSec, let bedX = position(bed, width: size.width) {
                            drawBeam(in: &context, x: bedX, height: size.height, color: FoodTokens.bedBeam)
                        }
                        drawBeam(in: &context, x: x, height: size.height, color: FoodTokens.nowBeam)
                    }

                    guard hasData else { return }
                    let count = traceEpochSec.count
                    var covered = Path(), gaps = Path()
                    var previous: CGPoint?
                    for idx in 0..<min(count, burnedKcal.count) {
                        guard let val = burnedKcal[idx], let x = position(traceEpochSec[idx], width: size.width) else {
                            previous = nil
                            continue
                        }
                        let point = CGPoint(x: x, y: scale.y(val, in: size.height))
                        if let previous {
                            if let flags = window?.estimatedGap, flags.indices.contains(idx), flags[idx] {
                                gaps.move(to: previous)
                                gaps.addLine(to: point)
                            } else {
                                covered.move(to: previous)
                                covered.addLine(to: point)
                            }
                        }
                        previous = point
                    }
                    context.stroke(covered, with: .color(FoodTokens.strain.opacity(0.32)), lineWidth: 5)
                    context.stroke(covered, with: .color(FoodTokens.strain), lineWidth: 1.75)
                    context.stroke(gaps, with: .color(FoodTokens.strain), style: StrokeStyle(lineWidth: 1.75, dash: [4, 3]))

                    // Eaten step line in white
                    var eatenPath = Path()
                    var lastPoint: CGPoint?
                    for idx in 0..<min(count, eatenKcal.count) {
                        guard let val = eatenKcal[idx], let x = position(traceEpochSec[idx], width: size.width) else {
                            lastPoint = nil
                            continue
                        }
                        let y = scale.y(val, in: size.height)
                        let pt = CGPoint(x: x, y: y)
                        if let prev = lastPoint {
                            eatenPath.addLine(to: CGPoint(x: pt.x, y: prev.y))
                            eatenPath.addLine(to: pt)
                        } else {
                            eatenPath.move(to: pt)
                        }
                        lastPoint = pt
                    }
                    context.stroke(eatenPath, with: .color(FoodTokens.nowBeam.opacity(0.28)), lineWidth: 5)
                    context.stroke(eatenPath, with: .color(FoodTokens.nowBeam), lineWidth: 2)

                    if let lastPoint, now != nil {
                        let dotRect = CGRect(x: lastPoint.x - 3.5, y: lastPoint.y - 3.5, width: 7, height: 7)
                        context.fill(Path(ellipseIn: dotRect), with: .color(FoodTokens.page))
                        context.stroke(Path(ellipseIn: dotRect), with: .color(FoodTokens.nowBeam), lineWidth: 2)
                    }
                }
                .frame(height: height)

                if hasData {
                    ForEach(scale.ticks, id: \.self) { tick in
                        Text(FoodTextFormat.wholeNumber(tick))
                            .font(FoodType.axis)
                            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                            .frame(maxWidth: .infinity, maxHeight: height, alignment: .topLeading)
                            .offset(x: 20, y: scale.y(tick, in: height) - 16)
                    }
                } else {
                    Text(emptyReason)
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            }

            if let window {
                FoodClockAxis {
                    ForEach(0...4, id: \.self) { tick in
                        let epoch = window.startSec + (window.endSec - window.startSec) * Int64(tick) / 4
                        Text(FoodTextFormat.clock24(epochSec: epoch, zoneID: zoneID))
                            .font(FoodType.axis)
                            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    }
                }
                if window.estimatedGap.contains(true) {
                    Text("Dashed line shows estimated resting burn in gaps.")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .padding(.horizontal, 20)
                }
            }
        }
    }

    private func drawBeam(in context: inout GraphicsContext, x: CGFloat, height: CGFloat, color: Color) {
        let haloRect = CGRect(x: x - 14, y: 0, width: 28, height: height)
        context.fill(
            Path(haloRect),
            with: .linearGradient(
                Gradient(colors: [color.opacity(0.0), color.opacity(0.14), color.opacity(0.0)]),
                startPoint: CGPoint(x: haloRect.minX, y: 0),
                endPoint: CGPoint(x: haloRect.maxX, y: 0)
            )
        )
        var core = Path()
        core.move(to: CGPoint(x: x, y: 0))
        core.addLine(to: CGPoint(x: x, y: height))
        context.stroke(core, with: .color(color), lineWidth: 1.5)
    }
}

// MARK: - Screen 3: Journal, Food (`DC-P3FBW-002`, `DC-P3FBW-060`)

/// Renders the Design B Journal -> Food day page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func foodDayPage(_ state: FoodDayState, send: @escaping (FoodDayIntent) -> Void) -> some View {
    FoodDayPageView<EmptyView>(state: state, repeatProblem: nil, send: send)
}

/// The Journal host supplies its existing reason and refresh action. Keep the
/// standalone screen independent of the app's notice and navigation types.
@MainActor
public func foodDayPage<Problem: View>(_ state: FoodDayState, repeatProblem: Problem?,
                                       send: @escaping (FoodDayIntent) -> Void) -> some View {
    FoodDayPageView(state: state, repeatProblem: repeatProblem, send: send)
}

/// Values and labels for the selected day's logged nutrients. The chart has its own rate samples.
@MainActor
struct FoodDayNutrientRows {
    let protein, carbs, fat, fibre, caffeine, alcohol: FoodListRow

    init(_ state: FoodDayState, openCaffeine: @escaping () -> Void) {
        func macro(_ name: String, grams: Double?, kcalPerGram: Double) -> FoodListRow {
            let share: Double?
            if let grams, let energy = state.energyKcal, energy > 0 {
                share = min(max(grams * kcalPerGram / energy, 0), 1)
            } else {
                share = nil
            }
            return FoodListRow(
                title: name,
                detail: share.map { "\(FoodTextFormat.roundHalfAwayFromZero($0 * 100))% of energy" }
                    ?? (grams == nil ? "Not logged" : "Logged"),
                barFraction: share,
                valueText: grams.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                unitText: grams == nil ? nil : "g"
            )
        }
        protein = macro("Protein", grams: state.proteinG, kcalPerGram: 4)
        carbs = macro("Carbs", grams: state.carbsG, kcalPerGram: 4)
        fat = macro("Fat", grams: state.fatG, kcalPerGram: 9)

        let fibreDetail: String
        if let grams = state.fiberG, let energy = state.energyKcal, energy > 0 {
            fibreDetail = "\(FoodTextFormat.wholeNumber(grams * 1_000 / energy)) g per 1,000 kcal"
        } else {
            fibreDetail = state.fiberG == nil ? "Not logged" : "Logged"
        }
        fibre = FoodListRow(
            title: "Fibre", detail: fibreDetail,
            valueText: state.fiberG.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
            unitText: state.fiberG == nil ? nil : "g"
        )
        let excluded = state.missingReasons.first { $0.hasPrefix("caffeine_excluded:") }
        let doseDetail = excluded.map { String($0.dropFirst("caffeine_excluded:".count)) }
            ?? (state.missingReasons.contains("journal_store_unattached") ? "Journal unavailable" : nil)
        caffeine = FoodListRow(
            title: "Caffeine",
            detail: doseDetail ?? (state.caffeineMg == nil ? "Not logged" : "From doses"),
            leadingDot: (state.caffeineMg ?? 0) > 0 ? FoodTokens.compoundAmber : nil,
            valueText: state.caffeineMg.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
            unitText: state.caffeineMg == nil ? nil : "mg",
            onTap: (state.caffeineMg ?? 0) > 0 ? openCaffeine : nil
        )
        alcohol = FoodListRow(
            title: "Alcohol", detail: state.alcoholG == nil ? "Not logged" : "Logged",
            valueText: state.alcoholG.map { FoodTextFormat.decimal($0, maxFractionDigits: 1) } ?? FoodTextFormat.missingDash,
            unitText: state.alcoholG == nil ? nil : "g"
        )
    }
}

private struct FoodDayPageView<Problem: View>: View {
    let state: FoodDayState
    let repeatProblem: Problem?
    let send: (FoodDayIntent) -> Void

    @Environment(\.colorSchemeContrast) private var contrast

    private var loadState: LoadState {
        if state.missingReasons.contains("loading") { return .loading }
        if state.missingReasons.contains(where: { $0.hasPrefix("error:") || $0 == "store_error" || $0 == "not_loaded" }) {
            return .failed
        }
        return .ready
    }

    private var chrome: ScreenSurfaceChrome {
        ScreenSurfaceChrome.resolve(for: loadState)
    }

    private var isPastDay: Bool {
        state.window.map { $0.cutoffSec == $0.endSec } ?? (state.missingReasons.contains("past_day") || state.source == "past_day")
    }

    private var resolvedMeals: [FoodMealSummary] {
        if !state.meals.isEmpty {
            return state.meals.sorted { $0.epochSec > $1.epochSec }
        }
        guard !state.mealIds.isEmpty else { return [] }
        let perMealKcal = (state.energyKcal ?? 0) / Double(max(state.mealIds.count, 1))
        return state.mealIds.enumerated().map { idx, id in
            let sec = idx < state.mealTimesSec.count ? (state.mealTimesSec[idx] ?? 0) : 0
            return FoodMealSummary(
                id: id,
                title: "Meal \(idx + 1)",
                epochSec: sec,
                kcal: perMealKcal,
                proteinG: nil,
                carbsG: nil,
                fatG: nil,
                slot: nil
            )
        }.sorted { $0.epochSec > $1.epochSec }
    }

    var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 40) {
                if chrome.showsPlaceholderSkeleton {
                    loadingBody
                } else {
                    if chrome.showsRetryAffordance {
                        FoodActionCard(
                            title: "Food did not load",
                            bodyText: "Stored meals could not be read right now.",
                            secondaryTitle: isPastDay ? "Go to today" : nil,
                            onSecondary: isPastDay ? { emit(.selectDay, entityId: "today") } : nil,
                            primaryTitle: "Try again",
                            onPrimary: { emit(.retry) }
                        )
                        .padding(.horizontal, 20)
                    }

                    figureAndPlotSection
                    nutrientsSection
                    mealsSection

                    if !state.undoTokens.isEmpty {
                        undoSection
                    }

                    relatedSection
                }
            }
            .padding(.top, 24)
            .padding(.bottom, 88)
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityIdentifier("screen.food")
    }

    private var loadingBody: some View {
        VStack(alignment: .leading, spacing: 24) {
            Text("Loading…")
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            FoodPlaceholderBar(width: 148)
            FoodPlaceholderBar(width: 220)
            FoodPlaceholderBar(width: 180)
        }
        .padding(.horizontal, 20)
    }

    private var figureAndPlotSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .firstTextBaseline) {
                    Text(isPastDay ? "Eaten" : "Eaten so far")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    Spacer()
                    Text(targetHeadline)
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .accessibilityIdentifier("food.targetHeadline")
                }

                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .bottom, spacing: 16) {
                        FoodDotMatrixFigure(
                            text: state.energyKcal.map(FoodTextFormat.wholeNumber),
                            unit: "kcal",
                            heightPt: 56
                        )
                        Spacer(minLength: 12)
                        burnedSupportingBlock
                    }
                    VStack(alignment: .leading, spacing: 12) {
                        FoodDotMatrixFigure(
                            text: state.energyKcal.map(FoodTextFormat.wholeNumber),
                            unit: "kcal",
                            heightPt: 56,
                            allowsUnitBelow: true
                        )
                        HStack {
                            Spacer()
                            burnedSupportingBlock
                        }
                    }
                }
            }
            .padding(.horizontal, 20)

            FoodDayLineChart(
                traceEpochSec: state.traceEpochSec,
                eatenKcal: state.eatenKcal,
                burnedKcal: state.burnedKcal,
                window: state.window,
                zoneID: state.zoneID,
                emptyReason: isPastDay ? "Not logged" : "Drawn from your first meal",
                height: 226
            )
            .accessibilityIdentifier("food.flux")

            VStack(alignment: .leading, spacing: 12) {
                FoodChoiceBar(
                    options: [("day", "Day"), ("week", "7 days")],
                    selectedId: "day",
                    accessibilityPrefix: "food.window"
                ) { choice in
                    if choice == "week" {
                        emit(.selectWindow, entityId: "food_week")
                    }
                }

                HStack(spacing: 16) {
                    HStack(spacing: 8) {
                        Circle().fill(FoodTokens.nowBeam).frame(width: 8, height: 8)
                        Text("Eaten")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    }
                    HStack(spacing: 8) {
                        Circle().fill(FoodTokens.strain).frame(width: 8, height: 8)
                        Text("Burned, est.")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    }
                    if state.missingReasons.contains("not_worn") {
                        Text("Not worn")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    }
                }
            }
            .padding(.horizontal, 20)
        }
    }

    private var targetHeadline: String {
        if state.missingReasons.contains("numbers_hidden") { return "Target hidden" }
        if let goal = state.goalKcal, goal > 0 {
            return "Target \(FoodTextFormat.wholeNumber(goal)) kcal"
        }
        return state.energyKcal == nil && resolvedMeals.isEmpty ? "Not logged" : "No target set"
    }

    private var burnedSupportingBlock: some View {
        VStack(alignment: .trailing, spacing: 4) {
            Text(state.burnedThroughNowKcal == nil ? "Burned" : (isPastDay ? "Burned" : "Burned so far"))
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            if let burned = state.burnedThroughNowKcal {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(FoodTextFormat.wholeNumber(burned))
                        .font(FoodType.value)
                        .foregroundStyle(FoodTokens.textPrimary)
                    Text("kcal est.")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                if let eaten = state.energyKcal {
                    Text("Net \(FoodTextFormat.signedWhole(eaten - burned)) kcal est.")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            } else {
                Text(FoodTextFormat.missingDash)
                    .font(FoodType.value)
                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                Text(burnedMissingReason)
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
        }
    }

    private var burnedMissingReason: String {
        if state.missingReasons.contains("no_strap") || state.missingReasons.contains("no_strap_paired") {
            return "No strap paired"
        }
        if state.missingReasons.contains("not_enough_hr") || state.missingReasons.contains("insufficient_hr") {
            return "Not enough heart rate"
        }
        return "Not measured"
    }

    private var nutrientsSection: some View {
        let rows = FoodDayNutrientRows(state) { emit(.selectItem, entityId: "caffeine") }
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(
                title: "Nutrients",
                trailingActionTitle: "Set targets",
                trailingActionId: "food.setTargets",
                onTrailingTap: { emit(.edit, entityId: "diet_plan") }
            )

            VStack(spacing: 0) {
                rows.protein
                FoodHairline()
                rows.carbs
                FoodHairline()
                rows.fat
                FoodHairline()
                rows.fibre
                FoodHairline()
                rows.caffeine
                FoodHairline()
                rows.alcohol
                FoodHairline()
                FoodListRow(
                    title: "Diet quality",
                    detail: dietQualityDetail,
                    valueText: FoodTextFormat.missingDash,
                    accessibilityId: "food.ahei",
                    onTap: { emit(.selectItem, entityId: "diet_quality") }
                )
            }
        }
        .padding(.horizontal, 20)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("food.totals")
    }

    private var dietQualityDetail: String {
        if let reason = state.missingReasons.first(where: { $0.hasPrefix("too_few_days:") }) {
            return FoodTextFormat.humanReason(reason)
        }
        return resolvedMeals.isEmpty ? "Too few days, 0 of 5" : "Open 7-day breakdown"
    }

    private var mealsSection: some View {
        let meals = resolvedMeals
        return VStack(alignment: .leading, spacing: 16) {
            FoodSectionHeader(title: "Meals", count: meals.isEmpty ? nil : meals.count)

            if meals.isEmpty {
                let shortDay = FoodTextFormat.shortDate(state.dayISO)
                GooseState(
                    title: isPastDay ? "No meals on this day" : "No meals yet",
                    message: isPastDay
                        ? "You can still log one. It is stored on \(shortDay), at the time you choose."
                        : "Log one, and its energy, protein, carbs and fat are added up here.",
                    buttonTitle: isPastDay ? "Log food for \(shortDay)" : "Log food",
                    accessibilityId: "food.empty",
                    action: { emit(.start, entityId: "capture") }
                )
            } else {
                VStack(spacing: 0) {
                    ForEach(Array(meals.enumerated()), id: \.element.id) { index, meal in
                        if index > 0 { FoodHairline() }
                        FoodListRow(
                            title: meal.title,
                            detail: mealDetailLine(meal),
                            valueText: FoodTextFormat.wholeNumber(meal.kcal),
                            unitText: "kcal",
                            accessibilityId: "food.meal.\(meal.id)",
                            onTap: {
                                send(
                                    FoodDayIntent(
                                        action: .openMealDetail,
                                        generation: state.generation,
                                        dayISO: state.dayISO,
                                        entityId: meal.id,
                                        selectedEpochSec: meal.epochSec,
                                        draftId: nil,
                                        operationId: nil
                                    )
                                )
                            }
                        )
                    }
                }

                if let repeatProblem {
                    // Replace the one-tap action at its current position. Recovery
                    // refreshes the page without submitting another meal.
                    repeatProblem
                } else if !isPastDay, let latest = meals.first {
                    VStack(spacing: 8) {
                        FoodCapsuleButton(
                            title: "Log \(FoodTextFormat.wholeNumber(latest.kcal)) kcal \(latest.title) again",
                            kind: .secondary,
                            accessibilityId: "food.repeat"
                        ) {
                            send(
                                FoodDayIntent(
                                    action: .confirm,
                                    generation: state.generation,
                                    dayISO: state.dayISO,
                                    entityId: latest.id,
                                    selectedEpochSec: nil,
                                    draftId: nil,
                                    operationId: "repeat:\(latest.id)"
                                )
                            )
                        }
                        Text("Now")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    }
                }
            }
        }
        .padding(.horizontal, 20)
    }

    private func mealDetailLine(_ meal: FoodMealSummary) -> String {
        var parts: [String] = []
        if meal.epochSec > 0 {
            parts.append(FoodTextFormat.clock24(epochSec: meal.epochSec, zoneID: state.zoneID))
        }
        if let p = meal.proteinG {
            parts.append("protein \(FoodTextFormat.wholeNumber(p))")
        }
        if let c = meal.carbsG {
            parts.append("carbs \(FoodTextFormat.wholeNumber(c))")
        }
        if let f = meal.fatG {
            parts.append("fat \(FoodTextFormat.wholeNumber(f)) g")
        } else if !parts.isEmpty && (meal.proteinG != nil || meal.carbsG != nil) {
            parts[parts.count - 1] += " g"
        }
        return parts.isEmpty ? "Logged" : parts.joined(separator: ", ")
    }

    private var undoSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Can be undone", count: state.undoTokens.count)
            VStack(spacing: 0) {
                ForEach(Array(state.undoTokens.enumerated()), id: \.element) { index, token in
                    if index > 0 { FoodHairline() }
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Logged food entry")
                                .font(FoodType.rowTitle)
                                .foregroundStyle(FoodTokens.textPrimary)
                            Text("For 15 minutes")
                                .font(FoodType.detail)
                                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        }
                        Spacer(minLength: 8)
                        Button("Undo") {
                            send(
                                FoodDayIntent(
                                    action: .undo,
                                    generation: state.generation,
                                    dayISO: state.dayISO,
                                    entityId: token,
                                    selectedEpochSec: nil,
                                    draftId: nil,
                                    operationId: token
                                )
                            )
                        }
                        .font(FoodType.choice)
                        .foregroundStyle(FoodTokens.textPrimary)
                        .frame(minWidth: 44, minHeight: 44)
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("undo.\(token)")
                    }
                    .frame(minHeight: 68)
                }
            }
        }
        .padding(.horizontal, 20)
    }

    private var relatedSection: some View {
        let shortDay = FoodTextFormat.shortDate(state.dayISO)
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Plans and records")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Log food",
                    detail: isPastDay ? "For \(shortDay)" : nil,
                    wordValue: isPastDay ? shortDay : "Now",
                    onTap: { emit(.start, entityId: "capture") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Quick note",
                    detail: "Type or speak a meal or dose for \(isPastDay ? shortDay : "today")",
                    wordValue: isPastDay ? shortDay : "Open",
                    onTap: { emit(.openQuickNote, entityId: "quick_note") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Diet plan",
                    wordValue: "Open",
                    onTap: { emit(.selectItem, entityId: "diet_plan") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Energy burned",
                    detail: state.burnedThroughNowKcal == nil ? burnedMissingReason : nil,
                    wordValue: state.burnedThroughNowKcal.map { "\(FoodTextFormat.wholeNumber($0)) kcal est." } ?? FoodTextFormat.missingDash,
                    onTap: { emit(.selectItem, entityId: "food_energy") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Food week",
                    wordValue: "7 days",
                    onTap: { emit(.selectWindow, entityId: "food_week") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Food settings",
                    wordValue: "Meals by time",
                    onTap: { emit(.selectItem, entityId: "food_settings") }
                )
            }
        }
        .padding(.horizontal, 20)
    }

    private func emit(_ action: PageAction, entityId: String? = nil) {
        send(
            FoodDayIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId,
                selectedEpochSec: nil,
                draftId: nil,
                operationId: nil
            )
        )
    }
}
