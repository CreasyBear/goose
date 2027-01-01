import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 27: Food Settings (`DC-P3FBW-124`, `DC-P3FBW-137`)

/// Renders the Design B Food Settings page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func foodSettingsPage(_ state: FoodSettingsState, send: @escaping (FoodSettingsIntent) -> Void) -> some View {
    FoodSettingsPageView(state: state, send: send)
}

private struct FoodSettingsPageView: View {
    let state: FoodSettingsState
    let send: (FoodSettingsIntent) -> Void

    @Environment(\.colorSchemeContrast) private var contrast

    private var isSampleIsolated: Bool {
        state.source == "demo" || state.missingReasons.contains("sample_mode_isolated")
    }

    private var isLoading: Bool {
        state.missingReasons.contains("loading")
    }

    private var activeDaysEnabled: Bool {
        state.missingReasons.contains("active_days_on")
    }

    private var totalOfflineFoods: Int {
        state.packCounts.reduce(0) { $0 + max(0, Int($1)) }
    }

    private var foodsOnPhoneDetail: String {
        if state.countries.isEmpty {
            return "Searched without a network"
        }
        return "Searched without a network (\(state.countries.joined(separator: ", ")))"
    }

    var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 40) {
                targetsSection
                findingFoodSection
                bringingFoodInSection
            }
            .padding(.horizontal, 20)
            .padding(.top, 24)
            .padding(.bottom, 58)
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityIdentifier("food.settings.card")
    }

    private var targetsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Targets")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Diet plan",
                    detail: "A target for each day",
                    wordValue: state.missingReasons.contains("has_plan") ? "Active" : "None",
                    onTap: { emit(.selectItem, entityId: "diet_plan") }
                )
                FoodHairline()
                FoodSwitchRow(
                    title: "More on active days",
                    detail: "Adds the energy of your sessions to the target",
                    isOn: activeDaysEnabled,
                    disabled: isLoading
                ) { nextValue in
                    emit(
                        .save,
                        entityId: "active_day_energy",
                        draftId: "active_day_energy=\(nextValue ? "true" : "false")"
                    )
                }
                FoodHairline()
                FoodListRow(
                    title: "Pinned nutrients",
                    detail: "Shown in Diet quality",
                    wordValue: state.pinnedNutrients.isEmpty ? "Default" : "\(state.pinnedNutrients.count)",
                    onTap: { emit(.edit, entityId: "pinned_nutrients") }
                )
            }
        }
    }

    private var findingFoodSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Finding food")
            VStack(spacing: 0) {
                FoodSwitchRow(
                    title: "Look up unknown barcodes online",
                    detail: "Sends the barcode to Open Food Facts",
                    isOn: state.online && state.consent,
                    disabled: isLoading
                ) { nextValue in
                    if nextValue && !state.consent {
                        emit(
                            .requestPermission,
                            entityId: "online_barcode_consent",
                            draftId: "online_barcode_consent=true"
                        )
                    } else {
                        emit(
                            .save,
                            entityId: "online_barcode",
                            draftId: "online_barcode=\(nextValue ? "true" : "false")"
                        )
                    }
                }
                FoodHairline()
                FoodSwitchRow(
                    title: "Include estimated nutrients",
                    detail: "Fills missing catalogue gaps with marked estimates",
                    isOn: state.estimates,
                    disabled: isLoading
                ) { nextValue in
                    emit(
                        .save,
                        entityId: "estimates",
                        draftId: "estimates=\(nextValue ? "true" : "false")"
                    )
                }
                FoodHairline()
                FoodListRow(
                    title: "Foods on this phone",
                    detail: foodsOnPhoneDetail,
                    wordValue: totalOfflineFoods > 0 ? FoodTextFormat.groupedInt(totalOfflineFoods) : "None"
                )
            }
        }
    }

    private var bringingFoodInSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Bringing food in")
            VStack(spacing: 0) {
                if isSampleIsolated {
                    FoodListRow(
                        title: "Import a nutrition file",
                        detail: "Not in sample data",
                        disabled: true
                    )
                    FoodHairline()
                    FoodListRow(
                        title: "Apple Health",
                        detail: "Not in sample data",
                        disabled: true
                    )
                } else {
                    FoodListRow(
                        title: "Import a nutrition file",
                        detail: "Shows what is in it, then asks",
                        onTap: { emit(.start, entityId: "import_nutrition_file") }
                    )
                    FoodHairline()
                    FoodListRow(
                        title: "Apple Health",
                        detail: "Opens Data sources",
                        wordValue: state.writeBack ? "On" : "Off",
                        onTap: { emit(.selectItem, entityId: "apple_health") }
                    )
                }
            }
        }
    }

    private func emit(_ action: PageAction, entityId: String? = nil, draftId: String? = nil) {
        send(
            FoodSettingsIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId,
                selectedEpochSec: nil,
                draftId: draftId,
                operationId: nil
            )
        )
    }
}
