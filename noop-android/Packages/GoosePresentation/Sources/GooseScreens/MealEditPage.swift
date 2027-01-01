import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 21: Meal Edit (`DC-P3FBW-011`, `DC-P3FBW-100`)

/// Renders the Design B Meal Edit sheet directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
/// Uses the Capture Sheet form without kind tabs, recent items, or preview plot (`goose-ui` page-types).
@MainActor
public func mealEditPage(_ state: MealEditState, send: @escaping (MealEditIntent) -> Void) -> some View {
    MealEditPageView<EmptyView>(state: state, saveProblem: nil, send: send)
}

/// A refused write belongs beside the existing Save action. Only validation
/// codes from the meal projection belong above the fields.
@MainActor
public func mealEditPage<Problem: View>(_ state: MealEditState, saveProblem: Problem?,
                                        send: @escaping (MealEditIntent) -> Void) -> some View {
    MealEditPageView(state: state, saveProblem: saveProblem, send: send)
}

private struct MealEditPageView<Problem: View>: View {
    let state: MealEditState
    let saveProblem: Problem?
    let send: (MealEditIntent) -> Void

    @State private var titleText: String = ""
    @State private var kcalText: String = ""
    @State private var gramsText: String = ""
    @State private var proteinText: String = ""
    @State private var carbsText: String = ""
    @State private var fatText: String = ""
    @State private var askingDiscard: Bool = false
    @State private var selectedEpochSec: Int64?

    @Environment(\.colorSchemeContrast) private var contrast

    private var usesGramPortionBasis: Bool {
        state.missingReasons.contains("portion_basis:grams") || state.source == "catalogue"
    }

    private var initialKcalString: String {
        state.kcal.map { "\(FoodTextFormat.roundHalfAwayFromZero($0))" } ?? ""
    }

    private var isDirty: Bool {
        selectedEpochSec != nil ||
        titleText != state.title ||
        kcalText != initialKcalString ||
        !gramsText.isEmpty ||
        !proteinText.isEmpty ||
        !carbsText.isEmpty ||
        !fatText.isEmpty
    }

    private var trimmedKcalText: String {
        kcalText.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    }

    private var parsedKcal: Double? {
        guard !trimmedKcalText.isEmpty, let val = Double(trimmedKcalText), val.isFinite else { return nil }
        return val
    }

    private static func validRange(_ raw: String, min: Double, max: Double) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
        guard !trimmed.isEmpty else { return true }
        guard let v = Double(trimmed), v.isFinite else { return false }
        return v >= min && v <= max
    }

    private var canSave: Bool {
        let trimmedTitle = titleText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isDirty, !trimmedTitle.isEmpty else { return false }
        guard Self.validRange(gramsText, min: 0.1, max: 10_000),
              Self.validRange(proteinText, min: 0, max: 2_000),
              Self.validRange(carbsText, min: 0, max: 2_000),
              Self.validRange(fatText, min: 0, max: 2_000) else {
            return false
        }
        if !trimmedKcalText.isEmpty {
            guard let kcal = parsedKcal else { return false }
            return kcal > 0 && kcal <= 20_000
        }
        return (state.kcal ?? 0) > 0
    }

    private var saveButtonLabel: String {
        if titleText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return "Enter a food name"
        }
        if !kcalText.isEmpty && parsedKcal == nil {
            return "Enter a number"
        }
        return "Save meal"
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("Edit meal")
                    .font(FoodType.pageTitle)
                    .tracking(-0.56)
                    .foregroundStyle(FoodTokens.textPrimary)
                Spacer()
                Button {
                    if isDirty {
                        askingDiscard = true
                    } else {
                        emit(.dismiss)
                    }
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Close")
            }
            .padding(.horizontal, 20)
            .padding(.top, 12)
            .padding(.bottom, 8)

            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 24) {
                    FoodDotMatrixFigure(
                        text: (parsedKcal ?? state.kcal).map(FoodTextFormat.wholeNumber),
                        unit: "kcal",
                        heightPt: 56,
                        captureStyle: true,
                        allowsUnitBelow: true
                    )

                    if !state.fieldErrors.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(state.fieldErrors, id: \.self) { code in
                                FoodProblemLine(message: errorDescription(for: code))
                            }
                        }
                    }

                    VStack(alignment: .leading, spacing: 16) {
                        fieldBox(
                            label: "Food",
                            text: editBinding(get: { titleText }, set: { titleText = $0 }),
                            unit: nil,
                            id: "food.edit.name",
                            numeric: false
                        )
                        fieldBox(
                            label: "Energy",
                            text: editBinding(get: { kcalText }, set: { kcalText = $0 }),
                            unit: "kcal",
                            id: "food.edit.kcal",
                            numeric: true
                        )

                        if usesGramPortionBasis {
                            fieldBox(
                                label: "Portion weight",
                                text: editBinding(get: { gramsText }, set: { gramsText = $0 }),
                                unit: "g",
                                id: "food.edit.grams",
                                numeric: true
                            )
                        }

                        VStack(alignment: .leading, spacing: 16) {
                            fieldBox(
                                label: "Protein",
                                text: editBinding(get: { proteinText }, set: { proteinText = $0 }),
                                unit: "g",
                                id: "food.edit.protein",
                                numeric: true
                            )
                            fieldBox(
                                label: "Carbs",
                                text: editBinding(get: { carbsText }, set: { carbsText = $0 }),
                                unit: "g",
                                id: "food.edit.carbs",
                                numeric: true
                            )
                            fieldBox(
                                label: "Fat",
                                text: editBinding(get: { fatText }, set: { fatText = $0 }),
                                unit: "g",
                                id: "food.edit.fat",
                                numeric: true
                            )
                        }
                    }

                    VStack(spacing: 0) {
                        FoodTimePicker(dayISO: state.dayISO, zoneID: state.zoneID,
                                       originalLabel: FoodTextFormat.shortDate(state.dayISO),
                                       selectedEpochSec: selectedEpochSec) { seconds in
                            selectedEpochSec = seconds
                            emit(.selectHour, entityId: state.mealId, draftId: encodedEditDraft)
                        }
                        FoodHairline(onSheet: true)
                        FoodListRow(
                            title: "Log a copy",
                            detail: "Opens Log food prefilled with this meal",
                            wordValue: "Capture",
                            onSheet: true,
                            onTap: { emit(.start, entityId: "duplicate:\(state.mealId)", draftId: encodedEditDraft) }
                        )
                    }
                }
                .padding(.horizontal, 20)
                .padding(.top, 16)
                .padding(.bottom, 32)
            }
            .opacity(askingDiscard ? 0.35 : 1.0)

            if askingDiscard {
                discardConfirmationFooter
            } else {
                saveFooter
            }
        }
        .background(FoodTokens.sheet.ignoresSafeArea())
        .accessibilityIdentifier("screen.mealEdit")
        .onAppear {
            titleText = state.title
            kcalText = initialKcalString
        }
    }

    private func fieldBox(label: String, text: Binding<String>, unit: String?, id: String, numeric: Bool) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label)
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            HStack(spacing: 6) {
                TextField(unit == nil ? "Name" : "Unchanged", text: text, axis: numeric ? .horizontal : .vertical)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textPrimary)
                    #if os(iOS)
                    .keyboardType(numeric ? .decimalPad : .default)
                    #endif
                    .accessibilityIdentifier(id)
                if let unit {
                    Text(unit)
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .fixedSize()
                }
            }
            .padding(.horizontal, 14)
            .frame(minHeight: 52)
            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
        }
    }

    private var saveFooter: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodHairline(onSheet: true)
            if let saveProblem {
                saveProblem
            } else {
                Text("\(titleText.isEmpty ? state.title : titleText), \((parsedKcal ?? state.kcal).map { "\(FoodTextFormat.wholeNumber($0)) kcal" } ?? "energy not recorded"), unedited nutrients preserved")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .fixedSize(horizontal: false, vertical: true)
            }

            FoodCapsuleButton(
                title: saveButtonLabel,
                kind: .main,
                enabled: canSave,
                accessibilityId: "food.edit.save"
            ) {
                emit(.save, entityId: state.mealId, draftId: encodedEditDraft)
            }
        }
        .padding(.horizontal, 20)
        .padding(.top, 8)
        .padding(.bottom, 16)
        .background(FoodTokens.sheet)
    }

    private var discardConfirmationFooter: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Discard changes?")
                    .font(FoodType.sectionTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Text("What you typed will go. The stored meal stays as it was.")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            HStack(spacing: 16) {
                FoodCapsuleButton(title: "Discard", kind: .destructive) {
                    askingDiscard = false
                    emit(.dismiss)
                }
                FoodCapsuleButton(title: "Keep editing", kind: .main) {
                    askingDiscard = false
                }
            }
        }
        .padding(20)
        .background(
            RoundedRectangle(cornerRadius: 28, style: .continuous)
                .fill(FoodTokens.raised)
        )
    }

    private func errorDescription(for code: String) -> String {
        switch code {
        case "version_conflict":
            return "Not saved. This meal was updated elsewhere. Close and reopen it."
        case "empty_name":
            return "Enter a name for this meal."
        case "invalid_grams":
            return "Enter a portion weight from 1 to 10,000 g."
        case "invalid_kcal":
            return "Enter energy from 1 to 20,000 kcal."
        case "invalid_protein", "invalid_carbs", "invalid_fat":
            return "Enter macro amounts from 0 to 2,000 g."
        default:
            return "Not saved. Check your meal changes and try again."
        }
    }

    private var encodedEditDraft: String {
        let cleanMeal = Self.cleanPipe(state.mealId)
        let cleanTitle = Self.cleanPipe(titleText)
        let grams = gramsText.trimmingCharacters(in: .whitespacesAndNewlines)
        let rawKcal = kcalText.trimmingCharacters(in: .whitespacesAndNewlines)
        let kcal = rawKcal == initialKcalString ? "" : rawKcal
        let p = proteinText.trimmingCharacters(in: .whitespacesAndNewlines)
        let c = carbsText.trimmingCharacters(in: .whitespacesAndNewlines)
        let f = fatText.trimmingCharacters(in: .whitespacesAndNewlines)
        let time = selectedEpochSec.map { "|at=\($0)" } ?? ""
        return "mealId=\(cleanMeal)|rev=\(state.revision)|title=\(cleanTitle)|kcal=\(kcal)|g=\(grams)|p=\(p)|c=\(c)|f=\(f)\(time)"
    }

    private func editBinding(
        get: @escaping () -> String,
        set: @escaping (String) -> Void
    ) -> Binding<String> {
        Binding(
            get: get,
            set: { updated in
                set(updated)
                emit(.edit, entityId: state.mealId, draftId: encodedEditDraft)
            }
        )
    }

    private static func cleanPipe(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "|", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func emit(_ action: PageAction, entityId: String? = nil, draftId: String? = nil) {
        send(
            MealEditIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId ?? state.mealId,
                selectedEpochSec: selectedEpochSec,
                draftId: draftId,
                operationId: nil
            )
        )
    }
}
