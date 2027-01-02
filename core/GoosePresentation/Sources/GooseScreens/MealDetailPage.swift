import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 22: Meal Detail (`DC-P3FBW-014`, `DC-P3FBW-099`)

/// Renders the Design B Meal Detail page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func mealDetailPage(_ state: MealDetailState, send: @escaping (MealDetailIntent) -> Void) -> some View {
    MealDetailPageView(state: state, send: send)
}

private struct MealDetailPageView: View {
    let state: MealDetailState
    let send: (MealDetailIntent) -> Void

    @State private var askingPermanentDelete: Bool = false
    @Environment(\.colorSchemeContrast) private var contrast

    private var carbsG: Double? { state.channels.count > 0 ? state.channels[0] : nil }
    private var fatG: Double? { state.channels.count > 1 ? state.channels[1] : nil }
    private var fibreG: Double? { state.channels.count > 2 ? state.channels[2] : nil }
    private var alcoholG: Double? { state.channels.count > 3 ? state.channels[3] : nil }

    private var requiresDeleteConfirmation: Bool {
        state.capabilities.contains("confirmDeleteWithoutUndo") || !state.capabilities.contains("undoAvailable")
    }

    private var sourceDescription: String {
        switch state.source {
        case "apple_health", "healthkit":
            return "From Apple Health"
        case "health_connect":
            return "From Health Connect"
        case "whoop":
            return "Imported from WHOOP"
        default:
            return "Logged by you"
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 40) {
                    figureSection
                    nutrientsSection
                    entriesSection

                    if !state.historyIds.isEmpty {
                        historySection
                    }

                    actionsSection
                    deleteSection
                }
                .padding(.horizontal, 20)
                .padding(.top, 24)
                .padding(.bottom, 58)
            }
            .opacity(askingPermanentDelete ? 0.35 : 1.0)

            if askingPermanentDelete {
                permanentDeletePrompt
            }
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityIdentifier("screen.mealDetail")
    }

    private var figureSection: some View {
        let energy = FoodDotMatrixFigure(
            text: state.kcal.map(FoodTextFormat.wholeNumber),
            unit: "kcal",
            heightPt: (state.kcal ?? 0) >= 1_000 ? 56 : 72,
            allowsUnitBelow: true
        )
        return VStack(alignment: .leading, spacing: 8) {
            Text(state.title)
                .font(FoodType.body)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))

            ViewThatFits(in: .horizontal) {
                HStack(alignment: .bottom, spacing: 0) {
                    energy.fixedSize()
                    Spacer(minLength: 12)
                    proteinSummary.fixedSize()
                }
                VStack(alignment: .leading, spacing: 8) {
                    energy
                    proteinSummary.frame(maxWidth: .infinity, alignment: .trailing)
                }
            }
        }
    }

    private var proteinSummary: some View {
        VStack(alignment: .trailing, spacing: 4) {
            Text("Protein")
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(state.proteinG.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash)
                    .font(FoodType.value)
                    .foregroundStyle(state.proteinG == nil
                        ? FoodTokens.textTertiary(highContrast: contrast == .increased)
                        : FoodTokens.textPrimary)
                if state.proteinG != nil {
                    Text("g")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            }
            .fixedSize()
            Text(FoodTextFormat.shortDate(state.dayISO))
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
        }
    }

    private var nutrientsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Nutrients")
            VStack(spacing: 0) {
                nutrientRow(title: "Protein", grams: state.proteinG)
                FoodHairline()
                nutrientRow(title: "Carbs", grams: carbsG)
                FoodHairline()
                nutrientRow(title: "Fat", grams: fatG)
                FoodHairline()
                nutrientRow(title: "Fibre", grams: fibreG)
                if let alcoholG, alcoholG > 0 {
                    FoodHairline()
                    nutrientRow(title: "Alcohol", grams: alcoholG)
                }
                FoodHairline()
                FoodListRow(
                    title: "Where this came from",
                    detail: sourceDescription,
                    wordValue: nil
                )
            }
        }
    }

    private func nutrientRow(title: String, grams: Double?) -> some View {
        FoodListRow(
            title: title,
            detail: grams == nil ? "Not recorded" : nil,
            valueText: grams.map { FoodTextFormat.decimal($0, maxFractionDigits: 1) } ?? FoodTextFormat.missingDash,
            unitText: grams == nil ? nil : "g"
        )
    }

    private var entriesSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(
                title: "Items",
                count: state.entryIds.isEmpty ? nil : state.entryIds.count,
                trailingActionTitle: state.capabilities.contains("add") ? "Add food" : nil,
                onTrailingTap: state.capabilities.contains("add")
                    ? { emit(.start, operationId: "add_to_meal") }
                    : nil
            )
            if state.entryIds.isEmpty {
                Text("No items recorded.")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            } else {
                VStack(spacing: 0) {
                    ForEach(Array(state.entryIds.enumerated()), id: \.element) { index, entryId in
                        if index > 0 { FoodHairline() }
                        FoodListRow(
                            title: index == 0 && state.entryIds.count == 1 ? state.title : "Entry \(index + 1)",
                            detail: "Edit amount or time",
                            wordValue: "Edit",
                            onTap: state.capabilities.contains("edit")
                                ? { emit(.edit, entityId: entryId) }
                                : nil
                        )
                    }
                }
            }
        }
    }

    private var historySection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Earlier entries", count: state.historyIds.count)
            VStack(spacing: 0) {
                ForEach(Array(state.historyIds.prefix(3).enumerated()), id: \.element) { index, historyId in
                    if index > 0 { FoodHairline() }
                    FoodListRow(
                        title: state.title,
                        detail: "Logged earlier",
                        wordValue: "Open",
                        onTap: { emit(.selectItem, entityId: historyId) }
                    )
                }
            }
        }
    }

    private var actionsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Actions")
            VStack(spacing: 0) {
                if state.capabilities.contains("edit") || state.capabilities.isEmpty {
                    FoodListRow(
                        title: "Edit meal",
                        wordValue: "Change",
                        onTap: { emit(.edit, entityId: state.entryIds.first ?? state.mealId) }
                    )
                }
                if state.capabilities.contains("repeat") {
                    FoodHairline()
                    FoodListRow(
                        title: "Log \(state.title) again",
                        detail: "Saves a copy now",
                        wordValue: "Now",
                        onTap: { emit(.confirm, operationId: "repeat") }
                    )
                }
                if state.capabilities.contains("copy") {
                    FoodHairline()
                    FoodListRow(
                        title: "Copy to another day",
                        wordValue: "Choose day",
                        onTap: { emit(.selectDay, operationId: "copy") }
                    )
                }
                if state.capabilities.contains("recipe") {
                    FoodHairline()
                    FoodListRow(
                        title: "Save as recipe",
                        detail: state.entryIds.count == 1 ? "1 item" : "\(state.entryIds.count) items grouped together",
                        wordValue: "Save",
                        onTap: { emit(.save, operationId: "recipe") }
                    )
                }
            }
        }
    }

    private var deleteSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            if requiresDeleteConfirmation {
                Text("Undo is not available right now. Deleting asks first.")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            FoodCapsuleButton(
                title: "Delete \(state.title), \(FoodTextFormat.shortDate(state.dayISO))",
                kind: requiresDeleteConfirmation ? .secondary : .destructive,
                accessibilityId: "food.meal.delete"
            ) {
                if requiresDeleteConfirmation {
                    askingPermanentDelete = true
                } else {
                    emit(.delete, operationId: "delete")
                }
            }
        }
    }

    private var permanentDeletePrompt: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Delete \(state.title)?")
                    .font(FoodType.sectionTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Text("Its energy and nutrients leave \(FoodTextFormat.shortDate(state.dayISO)). Undo is unavailable right now. This cannot be undone.")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            HStack(spacing: 16) {
                FoodCapsuleButton(title: "Delete meal", kind: .destructive) {
                    askingPermanentDelete = false
                    emit(.delete, operationId: "delete_confirmed")
                }
                FoodCapsuleButton(title: "Keep meal", kind: .main) {
                    askingPermanentDelete = false
                }
            }
        }
        .padding(20)
        .background(RoundedRectangle(cornerRadius: 28, style: .continuous).fill(FoodTokens.raised))
    }

    private func emit(_ action: PageAction, entityId: String? = nil, operationId: String? = nil) {
        send(
            MealDetailIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId ?? state.mealId,
                selectedEpochSec: nil,
                draftId: nil,
                operationId: operationId
            )
        )
    }
}
