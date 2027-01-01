import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 26: Diet Quality (`DC-P3FBW-121`, `DC-P3FBW-127`)

/// Renders the Design B Diet Quality (AHEI-2010 + NOVA-4 + EFSA reference nutrients) page
/// directly over `GooseDesignSystem` and `GooseScreenInterfaces`. Opens independently of plan enrolment.
@MainActor
public func dietQualityPage(_ state: DietQualityState, send: @escaping (DietQualityIntent) -> Void) -> some View {
    DietQualityPageView(state: state, send: send)
}

private struct DietQualityPageView: View {
    let state: DietQualityState
    let send: (DietQualityIntent) -> Void

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var type
    private var secondary: Color { FoodTokens.textSecondary(highContrast: contrast == .increased) }
    private var singleDay: Bool { state.nutrientDays == 1 }
    private var sparse: Bool { !singleDay && state.loggedDays < state.neededDays }
    private var tooFew: String { "Too few days, \(state.daysMeasured) of 5" }

    var body: some View {
        VStack(alignment: .leading, spacing: 40) {
            figureSection
            componentsSection
            processedFoodSection
            nutrientsSection
        }
        .padding(.horizontal, 20)
        .padding(.top, 24)
        .padding(.bottom, 58)
        .background(FoodTokens.page.ignoresSafeArea())
    }

    private var figureSection: some View {
        let day = FoodTextFormat.shortDate(state.dayISO)
        let layout = type.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
            : AnyLayout(HStackLayout(alignment: .bottom, spacing: 16))
        return VStack(alignment: .leading, spacing: 8) {
            Text("Diet quality, 7 days").font(FoodType.body)
            if let start = state.start {
                Text("Food log · \(FoodTextFormat.shortDate(start)) – \(day)")
            }
            if let cutoff = state.cutoff {
                Text("\(day) is unfinished. Through \(FoodTextFormat.clock24(epochSec: cutoff, zoneID: state.zoneID)).")
            }
            layout {
                FoodDotMatrixFigure(text: state.ahei.map(FoodTextFormat.wholeNumber),
                                    unit: "of 100", heightPt: 72, allowsUnitBelow: true)
                VStack(alignment: .leading, spacing: 4) {
                    Text("Days logged")
                    Text("\(state.daysMeasured) of 7")
                        .font(FoodType.value)
                        .foregroundStyle(FoodTokens.textPrimary)
                }
            }
            Text("Harvard AHEI-2010, without trans fat")
            if state.daysMeasured < 5 {
                Text("\(tooFew). Diet quality needs at least 5 logged days in the last 7.")
                    .font(FoodType.body)
            } else if state.ahei == nil {
                Text("The food log lacks the details needed to judge the score.")
            } else if state.usesDefaults {
                if state.parts.contains(where: { $0.points == nil || $0.partial }) {
                    Text("The score counts missing amounts as zero. Partial totals include only recorded amounts.")
                }
                if state.missingReasons.contains("sex_unspecified") {
                    Text("Sex is unspecified. The score uses default thresholds for whole grains and alcohol.")
                }
            }
        }
        .font(FoodType.detail)
        .foregroundStyle(secondary)
        .fixedSize(horizontal: false, vertical: true)
    }

    private var componentsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Score parts", count: state.parts.count)
            VStack(spacing: 0) {
                ForEach(state.parts, id: \.id) { part in
                    if part.id != state.parts.first?.id { FoodHairline() }
                    let detail = part.amount.map {
                        (part.partial ? "Partial · " : "") + "\(FoodTextFormat.decimal($0)) \(part.unit) · \(part.criterion), out of 10"
                    } ?? (state.daysMeasured < 5 ? tooFew : "Could not judge · \(part.missing)")
                    FoodListRow(
                        title: part.title, detail: detail,
                        barFraction: part.points.map { min(max($0 / 10, 0), 1) },
                        valueText: part.points.map { FoodTextFormat.decimal($0) } ?? FoodTextFormat.missingDash,
                        unitText: part.points == nil ? nil : "points"
                    )
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier("food.quality.part.\(part.id)")
                }
            }
        }
    }

    private var processedFoodSection: some View {
        let pct = state.processedShare.map { FoodTextFormat.roundHalfAwayFromZero($0 * 100) }
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Shown alongside the score")
            FoodListRow(
                title: "Highly processed food",
                detail: pct == nil ? "No NOVA classification recorded" : "Share of classified energy from NOVA group 4 foods",
                barFraction: state.processedShare,
                valueText: pct.map { "\($0)%" } ?? FoodTextFormat.missingDash
            )
        }
    }

    private var nutrientsSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodSectionHeader(title: "Nutrients")
            FoodChoiceBar(options: [("7d", "7 days"), ("1d", "Day")], selectedId: singleDay ? "1d" : "7d") { choice in
                send(DietQualityIntent(action: .selectWindow, generation: state.generation, dayISO: state.dayISO,
                                       entityId: choice))
            }
            Group {
                if singleDay {
                    Text("Totals for \(FoodTextFormat.shortDate(state.dayISO))")
                } else if sparse {
                    Text("\(state.loggedDays) of 7 days logged. A daily average needs \(state.neededDays).")
                } else {
                    Text("Daily average over \(state.loggedDays) logged days")
                }
                Text("EFSA and WHO references describe usual intake. Partial amounts include only foods that state the nutrient.")
            }
            .font(FoodType.detail)
            .foregroundStyle(secondary)
            .fixedSize(horizontal: false, vertical: true)

            VStack(spacing: 0) {
                ForEach(state.nutrients, id: \.id) { row in
                    if row.id != state.nutrients.first?.id { FoodHairline() }
                    nutrientRow(row)
                }
            }
        }
    }

    private func nutrientRow(_ row: DietQualityState.Nutrient) -> some View {
        let meta = nutrientDisplay(for: row.id)
        let reference = row.reference.map { "Reference \(FoodTextFormat.decimal($0, maxFractionDigits: 2)) \(meta.unit)" }
        let amount = row.amount.map { FoodTextFormat.decimal($0, maxFractionDigits: 2) }
        let missing = sparse && row.known ? "Too few logged days" : "Not known"
        var notes: [String] = []
        if amount == nil { notes.append(missing) }
        if row.partial, amount != nil {
            notes.append("Partial total · \(FoodTextFormat.wholeNumber(100 * row.coverage))% of logged energy covered")
        }
        if row.modelled, amount != nil { notes.append("Includes model estimates") }
        if row.estimated, amount != nil { notes.append("Includes estimates from similar foods") }
        if let reference { notes.append(reference) }
        let value = amount.map { "\($0) \(meta.unit)" }
        let spoken = ([meta.name] + [value].compactMap { $0 } + notes).joined(separator: ", ")
        if let source = row.referenceSource { notes.append(source) }
        let ratio = row.reference.flatMap { ref in
            row.comparable && ref > 0 ? row.amount.map { min(1, $0 / ref) } : nil
        }
        return FoodListRow(title: meta.name, detail: notes.isEmpty ? nil : notes.joined(separator: "\n"),
                           barFraction: ratio, valueText: amount ?? FoodTextFormat.missingDash,
                           unitText: amount == nil ? nil : meta.unit)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(spoken)
            .accessibilityHint(row.referenceSource ?? "")
            .accessibilityIdentifier("food.quality.nutrient.\(row.id)")
    }

    private func nutrientDisplay(for id: String) -> (name: String, unit: String) {
        switch id {
        case "fiber_g", "fibre_g":
            return ("Fibre", "g")
        case "protein_g":
            return ("Protein", "g")
        case "sodium_mg":
            return ("Sodium", "mg")
        case "potassium_mg":
            return ("Potassium", "mg")
        case "magnesium_mg":
            return ("Magnesium", "mg")
        case "iron_mg":
            return ("Iron", "mg")
        case "calcium_mg":
            return ("Calcium", "mg")
        case "vitamin_c_mg":
            return ("Vitamin C", "mg")
        case "vitamin_d_ug":
            return ("Vitamin D", "µg")
        case "omega3_g", "epa_dha_mg":
            return ("Omega-3", id.hasSuffix("mg") ? "mg" : "g")
        case "epa_g":
            return ("EPA and DHA", "g")
        default:
            let cleaned = id
                .replacingOccurrences(of: "_ug", with: "")
                .replacingOccurrences(of: "_mg", with: "")
                .replacingOccurrences(of: "_g", with: "")
                .replacingOccurrences(of: "_", with: " ")
            let titled = cleaned.prefix(1).uppercased() + cleaned.dropFirst()
            let unit = id.hasSuffix("_mg") ? "mg" : (id.hasSuffix("_ug") ? "µg" : "g")
            return (titled, unit)
        }
    }
}
