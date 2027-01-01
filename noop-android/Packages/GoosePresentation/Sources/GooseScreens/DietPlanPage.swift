import SwiftUI
#if os(iOS)
import UIKit
#endif
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 25: Diet Plan (`DC-P3FBW-118`, `DC-P3FBW-136`, `DC-P3FBW-138`, `DC-P3FBW-140`)

/// Renders the Design B Diet Plan page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func dietPlanPage(_ state: DietPlanState, saving: Bool = false, confirmed: String? = nil,
                         weightFailure: (id: String, reason: String)? = nil,
                         pageScroll: ScrollViewProxy? = nil,
                         send: @escaping (DietPlanIntent) -> Void) -> some View {
    DietPlanPageView(state: state, saving: saving, confirmed: confirmed, weightFailure: weightFailure,
                     pageScroll: pageScroll, send: send)
}

private struct DietPlanPageView: View {
    let state: DietPlanState
    let saving: Bool
    let confirmed: String?
    let weightFailure: (id: String, reason: String)?
    let pageScroll: ScrollViewProxy?
    let send: (DietPlanIntent) -> Void

    @State private var isEditingPlan: Bool = false
    @State private var selectedGoal: String = "maintain"
    @State private var selectedStyle: String = "balanced"
    @State private var weighInText: String = ""
    @State private var weightOperation = UUID().uuidString
    @FocusState private var weightFocused: Bool
    @State private var planOperation: String?
    @State private var askingEndPlan: Bool = false

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize

    private func actionLayout(spacing: CGFloat = 16) -> AnyLayout {
        typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(spacing: 12))
            : AnyLayout(HStackLayout(spacing: spacing))
    }

    private var hasPlan: Bool {
        state.goal != nil || state.targetKcal != nil
    }

    private func beginEditing() {
        selectedGoal = state.goal ?? "maintain"
        selectedStyle = state.style ?? "balanced"
        isEditingPlan = true
    }

    private var numbersHidden: Bool {
        state.missingReasons.contains("numbers_hidden")
    }

    private var usesAssumedBody: Bool {
        state.missingReasons.contains { $0.contains("assumed") }
    }

    private var isSampleMode: Bool {
        state.source == "demo" || state.missingReasons.contains("sample_mode_isolated")
    }

    private var trimmedWeighIn: String {
        weighInText.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    }

    private var parsedWeighInKg: Double? {
        guard !trimmedWeighIn.isEmpty, let kg = Double(trimmedWeighIn), kg.isFinite, kg >= 30.0, kg <= 250.0 else {
            return nil
        }
        return kg
    }

    private var weighInErrorText: String? {
        guard !trimmedWeighIn.isEmpty, parsedWeighInKg == nil else { return nil }
        return "Enter a weight between 30 and 250 kg."
    }

    var body: some View {
        VStack(spacing: 0) {
            // GooseDetailPage already scrolls the entire figure. A second scroll
            // view would measure the full form as its viewport, even over the pad.
            Group {
                if let pageScroll {
                    form(scroll: pageScroll)
                } else {
                    ScrollViewReader { scroll in
                        ScrollView(.vertical, showsIndicators: false) { form(scroll: scroll) }
                    }
                }
            }
            .opacity(askingEndPlan ? 0.35 : 1.0)

            if askingEndPlan {
                endPlanConfirmation
            }
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.dietPlan")
        .onChange(of: confirmed) { id in
            guard let id else { return }
            if id == weightOperation {
                weighInText = ""
                weightOperation = UUID().uuidString
            } else if id == planOperation {
                isEditingPlan = false
                planOperation = nil
            }
        }
    }

    private func form(scroll: ScrollViewProxy) -> some View {
        VStack(alignment: .leading, spacing: 40) {
            if isSampleMode {
                Text("Changes here stay inside Sample data and do not alter your own plan.")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }

            if !hasPlan && !isEditingPlan {
                GooseState(
                    title: "No plan yet",
                    message: "A plan sets a target for each day, worked out from what you burn, and shows what is left of it.",
                    buttonTitle: "Set up a plan",
                    action: beginEditing
                )
            } else if isEditingPlan {
                planEditorSection
            } else {
                activePlanOverview
            }

            if hasPlan {
                if state.changePending || !state.advice.isEmpty {
                    adviceSection
                }

                if !numbersHidden && !state.trainingGoals.compactMap({ $0 }).isEmpty {
                    trainingGoalsSection
                }

                weighInsSection(scroll: scroll)
                relatedAndEndSection
            }
        }
        .padding(.horizontal, 20)
        .padding(.top, 24)
        .padding(.bottom, 58)
    }

    private var activePlanOverview: some View {
        VStack(alignment: .leading, spacing: 12) {
            if numbersHidden {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Daily target")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    Text("Numbers hidden")
                        .font(FoodType.pageTitle)
                        .foregroundStyle(FoodTokens.textPrimary)
                    Text("Focus mode hides calorie and macro targets while keeping your plan active.")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            } else {
                Text("Daily target")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))

                let target = FoodDotMatrixFigure(
                    text: state.targetKcal.map(FoodTextFormat.wholeNumber),
                    unit: "kcal",
                    heightPt: 56,
                    suffixWord: usesAssumedBody ? "est." : nil,
                    allowsUnitBelow: true
                )
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .bottom, spacing: 16) {
                        target.fixedSize(horizontal: true, vertical: false)
                        Spacer(minLength: 12)
                        weeklyChange(.trailing).fixedSize()
                    }
                    VStack(alignment: .leading, spacing: 12) {
                        target
                        weeklyChange(.leading)
                    }
                }
            }

            if usesAssumedBody {
                Button {
                    emit(.edit, entityId: "profile")
                } label: {
                    HStack(spacing: 6) {
                        Text("Assumes 70 kg.")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        Text("Set your weight")
                            .font(FoodType.choice)
                            .foregroundStyle(FoodTokens.textPrimary)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    }
                    .frame(minHeight: 44, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("food.assumedBody.set")
            }

            FoodCapsuleButton(title: "Edit plan", kind: .secondary) {
                beginEditing()
            }
        }
    }

    private func weeklyChange(_ alignment: HorizontalAlignment) -> some View {
        VStack(alignment: alignment, spacing: 4) {
            Text("Weekly change")
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            if let change = state.weeklyChangeKg {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(FoodTextFormat.decimal(change, maxFractionDigits: 2))
                        .font(FoodType.value)
                        .foregroundStyle(FoodTokens.textPrimary)
                    Text("kg")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            } else {
                Text(FoodTextFormat.missingDash)
                    .font(FoodType.value)
                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                Text("Too few weigh-ins")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
        }
    }

    private var planEditorSection: some View {
        VStack(alignment: .leading, spacing: 24) {
            VStack(alignment: .leading, spacing: 8) {
                FoodSectionHeader(title: "Goal")
                VStack(spacing: 0) {
                    pickerRow(title: "Keep weight steady", id: "maintain", current: selectedGoal) { selectedGoal = $0 }
                    FoodHairline()
                    pickerRow(title: "Lose gradually", id: "lose", current: selectedGoal) { selectedGoal = $0 }
                    FoodHairline()
                    pickerRow(title: "Gain gradually", id: "gain", current: selectedGoal) { selectedGoal = $0 }
                }
            }

            VStack(alignment: .leading, spacing: 8) {
                FoodSectionHeader(title: "Macros")
                VStack(spacing: 0) {
                    pickerRow(title: "Balanced", id: "balanced", current: selectedStyle) { selectedStyle = $0 }
                    FoodHairline()
                    pickerRow(title: "Higher protein", id: "high_protein", current: selectedStyle) { selectedStyle = $0 }
                    FoodHairline()
                    pickerRow(title: "Lower carbohydrate", id: "low_carb", current: selectedStyle) { selectedStyle = $0 }
                }
            }

            let actions = actionLayout()
            actions {
                if hasPlan {
                    FoodCapsuleButton(title: "Close", kind: .secondary) {
                        isEditingPlan = false
                    }
                }
                FoodCapsuleButton(
                    title: "Save plan",
                    kind: .main,
                    enabled: !saving && ["maintain", "lose", "gain"].contains(selectedGoal)
                        && ["balanced", "high_protein", "low_carb"].contains(selectedStyle),
                    accessibilityId: "food.plan.save"
                ) {
                    let id = UUID().uuidString
                    planOperation = id
                    emit(
                        .save,
                        entityId: "save_plan",
                        draftId: "goal=\(selectedGoal)|style=\(selectedStyle)|rev=\(state.revision)",
                        operationId: id
                    )
                }
            }
        }
        .disabled(saving)
    }

    private func pickerRow(title: String, id: String, current: String, onPick: @escaping (String) -> Void) -> some View {
        let chosen = id == current
        return Button {
            onPick(id)
        } label: {
            HStack {
                Text(title)
                    .font(FoodType.rowTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Spacer()
                if chosen {
                    Image(systemName: "checkmark")
                        .accessibilityHidden(true)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(FoodTokens.textPrimary)
                }
            }
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(chosen ? .isSelected : [])
    }

    private var adviceSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodSectionHeader(title: "Weekly check-in")
            ForEach(state.advice, id: \.self) { line in
                Text(line)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .fixedSize(horizontal: false, vertical: true)
            }
            if state.changePending {
                let actions = actionLayout()
                actions {
                    FoodCapsuleButton(title: "Keep target", kind: .secondary) {
                        emit(.cancel, entityId: "weekly_advice", draftId: "weekly_advice:cancel")
                    }
                    FoodCapsuleButton(title: "Update target", kind: .main) {
                        emit(.confirm, entityId: "weekly_advice", draftId: "weekly_advice:confirm")
                    }
                }
            }
        }
    }

    private var trainingGoalsSection: some View {
        let protein = state.trainingGoals.count > 0 ? state.trainingGoals[0] : nil
        let carbs = state.trainingGoals.count > 1 ? state.trainingGoals[1] : nil
        let fat = state.trainingGoals.count > 2 ? state.trainingGoals[2] : nil
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Macro targets")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Protein",
                    valueText: protein.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: protein == nil ? nil : "g"
                )
                FoodHairline()
                FoodListRow(
                    title: "Carbs",
                    valueText: carbs.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: carbs == nil ? nil : "g"
                )
                FoodHairline()
                FoodListRow(
                    title: "Fat",
                    valueText: fat.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: fat == nil ? nil : "g"
                )
            }
        }
    }

    private func weighInsSection(scroll: ScrollViewProxy) -> some View {
        let entryID = "food.plan.weightEntry"
        return VStack(alignment: .leading, spacing: 12) {
            FoodSectionHeader(title: "Weigh-ins", count: state.weighInsKg.isEmpty ? nil : state.weighInsKg.count)

            if let latest = state.weighInsKg.last {
                FoodListRow(
                    title: "Latest weight",
                    valueText: FoodTextFormat.decimal(latest, maxFractionDigits: 2),
                    unitText: "kg"
                )
            } else {
                Text("No weigh-ins recorded yet.")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }

            weightEntry
                .padding(.bottom, 8)
                .id(entryID)
                // With no anchor, scroll only enough to expose the whole entry.
                // Keyboard presentation can finish well after the first keystroke.
                .onChange(of: weightFocused) { focused in
                    if focused { scroll.scrollTo(entryID) }
                }
                #if os(iOS)
                .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardDidShowNotification)) { _ in
                    if weightFocused { scroll.scrollTo(entryID) }
                }
                #endif
                // Wait for the reason to occupy space. A manual scroll changes
                // the position, never the height, so it cannot trigger a reveal.
                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { _ in
                    if weightProblem != nil { scroll.scrollTo(entryID) }
                }
        }
    }

    private var weightProblem: String? {
        weighInErrorText ?? (weightFailure?.id == weightOperation ? weightFailure?.reason : nil)
    }

    private var weightEntry: some View {
        VStack(alignment: .leading, spacing: 12) {
            let actions = actionLayout(spacing: 12)
            actions {
                HStack(spacing: 6) {
                    TextField("Weight", text: Binding(get: { weighInText }, set: { text in
                        guard text != weighInText else { return }
                        weighInText = text
                        weightOperation = UUID().uuidString
                    }))
                        .focused($weightFocused)
                        .font(FoodType.body)
                        .monospacedDigit()
                        .foregroundStyle(FoodTokens.textPrimary)
                        #if os(iOS)
                        .keyboardType(.decimalPad)
                        #endif
                    Text("kg")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.raised))

                FoodCapsuleButton(
                    title: "Log weight",
                    kind: .secondary,
                    enabled: !saving && parsedWeighInKg != nil
                ) {
                    guard !saving, parsedWeighInKg != nil else { return }
                    emit(.save, entityId: "weigh_in", draftId: "weight_kg=\(trimmedWeighIn)", operationId: weightOperation)
                }
            }

            if let weightProblem {
                FoodProblemLine(message: weightProblem)
            }
        }
    }

    private var relatedAndEndSection: some View {
        VStack(alignment: .leading, spacing: 40) {
            VStack(alignment: .leading, spacing: 8) {
                FoodSectionHeader(title: "Related")
                VStack(spacing: 0) {
                    FoodListRow(
                        title: "Energy",
                        wordValue: "Open",
                        onTap: { emit(.selectItem, entityId: "food_energy") }
                    )
                    FoodHairline()
                    FoodListRow(
                        title: "Food settings",
                        wordValue: "Open",
                        onTap: { emit(.selectItem, entityId: "food_settings") }
                    )
                }
            }

            FoodCapsuleButton(
                title: "End diet plan",
                kind: .secondary
            ) {
                askingEndPlan = true
            }
        }
    }

    private var endPlanConfirmation: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text("End this diet plan?")
                    .font(FoodType.sectionTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                Text("Daily targets stop. Logged meals and weigh-ins stay on this phone.")
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            let actions = actionLayout()
            actions {
                FoodCapsuleButton(title: "End plan", kind: .destructive) {
                    askingEndPlan = false
                    emit(.delete, entityId: "end_plan", draftId: "end_plan")
                }
                FoodCapsuleButton(title: "Keep plan", kind: .main) {
                    askingEndPlan = false
                }
            }
        }
        .padding(20)
        .background(RoundedRectangle(cornerRadius: 28, style: .continuous).fill(FoodTokens.raised))
    }

    private func emit(_ action: PageAction, entityId: String? = nil, draftId: String? = nil, operationId: String? = nil) {
        send(
            DietPlanIntent(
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
}
