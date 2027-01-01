import GooseAppState
import SwiftUI

/// A Hero numeral sized by a hero type role (`heroTile`, `heroNight`, …): it draws through `GooseNumeral(type: .focal)`,
/// the one 5×7 glyph engine (`CoreMatrix`), so it shrinks to fit and falls back to its tabular sans exactly as
/// `GooseNumeral` does (Tabular numerals chosen, Dynamic Type past xxLarge, a glyph the matrix lacks, or too little width
/// even at 0.65 of its size). A value the matrix draws whole (`7h 47m`, `84%`) is all dots here too; a value with
/// letters the matrix lacks (`2.4 mg`) goes through `GooseHeroNumeral` instead, which keeps its digits in the matrix.
///
/// Kept as it is for screens not rebuilt yet. New code calls `GooseFigure`.
struct GooseDotMatrixNumeralView: View {
    let text: String
    var role: GooseTypeRole = .heroTile
    var colorRole: GooseColorRole? = nil
    var colorOverride: Color? = nil
    var numeralStyleOverride: GooseNumeralStyle? = nil
    var semanticText: String? = nil
    var unitForSemantics: String? = nil
    var maxWidthPt: CGFloat? = nil
    var identifier: String? = nil

    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseNumeralStyle) private var envNumeralStyle

    init(
        _ text: String,
        role: GooseTypeRole = .heroTile,
        colorRole: GooseColorRole? = nil,
        colorOverride: Color? = nil,
        numeralStyleOverride: GooseNumeralStyle? = nil,
        semanticText: String? = nil,
        unitForSemantics: String? = nil,
        maxWidthPt: CGFloat? = nil,
        identifier: String? = nil
    ) {
        self.text = text
        self.role = role
        self.colorRole = colorRole
        self.colorOverride = colorOverride
        self.numeralStyleOverride = numeralStyleOverride
        self.semanticText = semanticText
        self.unitForSemantics = unitForSemantics
        self.maxWidthPt = maxWidthPt
        self.identifier = identifier
    }

    var body: some View {
        GooseNumeral(value: text, unit: nil, type: .focal(role.spec.size),
                     spoken: Self.spokenText(text: text, semanticText: semanticText, unitForSemantics: unitForSemantics),
                     numericColor: colorOverride ?? theme.color(colorRole ?? role.spec.colorRole),
                     maxWidth: maxWidthPt)
            .environment(\.gooseNumeralStyle, numeralStyleOverride ?? envNumeralStyle)
            .modifier(OptionalAccessibilityId(id: identifier))
    }

    /// What VoiceOver reads: the caller's words, else the value and its unit, else the value.
    nonisolated static func spokenText(text: String, semanticText: String?, unitForSemantics: String?) -> String {
        if let semanticText, !semanticText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return semanticText
        }
        if let unitForSemantics, !unitForSemantics.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return "\(text) \(unitForSemantics)"
        }
        return text
    }
}

private struct OptionalAccessibilityId: ViewModifier {
    let id: String?

    func body(content: Content) -> some View {
        if let id {
            content.accessibilityIdentifier(id)
        } else {
            content
        }
    }
}
