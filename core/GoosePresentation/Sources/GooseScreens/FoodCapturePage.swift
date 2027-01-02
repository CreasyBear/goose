import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 18: Log Food (`DC-P3FBW-005`, `DC-P3FBW-052`)

/// Renders the Design B Log Food capture sheet directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func foodCapturePage(_ state: FoodCaptureState, send: @escaping (FoodCaptureIntent) -> Void) -> some View {
    FoodCapturePageView(state: state, pastTime: nil, send: send)
}

/// A missed meal uses the host's civil-time fields. Only a resolved instant has a confirmation.
@MainActor
public struct FoodCapturePastTime {
    let fields: AnyView
    let confirmation: String?

    public init(confirmation: String?, @ViewBuilder fields: () -> some View) {
        self.fields = AnyView(fields())
        self.confirmation = confirmation
    }
}

@MainActor
public func foodCapturePage(_ state: FoodCaptureState, pastTime: FoodCapturePastTime?,
                            send: @escaping (FoodCaptureIntent) -> Void) -> some View {
    FoodCapturePageView(state: state, pastTime: pastTime, send: send)
}

private struct FoodStarterOption: Equatable, Sendable {
    let id: String
    let name: String
    let kcal: Int
    let proteinG: Int
    let carbsG: Int
    let fatG: Int
}

private enum FoodCapturePane: String, CaseIterable {
    case main
    case all
    case barcode
    case labelOcr
    case quickMacros
}

/// A time before 04:00 is on the next civil date of the selected food day.
struct FoodTimePicker: View {
    let dayISO: String
    let zoneID: String
    let originalLabel: String
    let selectedEpochSec: Int64?
    let onSelect: (Int64) -> Void
    @State private var expanded = false

    var body: some View {
        FoodListRow(
            title: "Eaten",
            wordValue: selectedEpochSec.map { FoodTextFormat.clock24(epochSec: $0, zoneID: zoneID) } ?? originalLabel,
            onSheet: true,
            onTap: { expanded.toggle() }
        )
        if expanded, let zone = TimeZone(identifier: zoneID), let parts = FoodTextFormat.parseISO(dayISO) {
            let calendar = calendar(in: zone)
            if let noon = calendar.date(from: DateComponents(year: parts.year, month: parts.month, day: parts.day, hour: 12)) {
                DatePicker("Meal time", selection: Binding(
                    get: { selectedEpochSec.map { Date(timeIntervalSince1970: TimeInterval($0)) } ?? noon },
                    set: { value in
                        let time = calendar.dateComponents([.hour, .minute], from: value)
                        guard let hour = time.hour, let minute = time.minute,
                              let day = calendar.date(byAdding: .day, value: hour < 4 ? 1 : 0, to: noon),
                              let date = calendar.date(bySettingHour: hour, minute: minute, second: 0, of: day,
                                                       matchingPolicy: .strict),
                              calendar.isDate(date, inSameDayAs: day) else { return }
                        onSelect(Int64(date.timeIntervalSince1970))
                    }
                ), displayedComponents: .hourAndMinute)
                .environment(\.timeZone, zone)
                .padding(.horizontal, 16)
            }
        }
    }

    private func calendar(in zone: TimeZone) -> Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar
    }
}

private struct FoodCapturePageView: View {
    let state: FoodCaptureState
    let pastTime: FoodCapturePastTime?
    let send: (FoodCaptureIntent) -> Void

    private static let starterPresets: [FoodStarterOption] = [
        FoodStarterOption(id: "preset:oat_porridge", name: "Oat porridge", kcal: 350, proteinG: 12, carbsG: 55, fatG: 8),
        FoodStarterOption(id: "preset:chicken_rice_bowl", name: "Chicken rice bowl", kcal: 620, proteinG: 42, carbsG: 70, fatG: 16),
        FoodStarterOption(id: "preset:greek_yoghurt", name: "Greek yoghurt", kcal: 180, proteinG: 17, carbsG: 9, fatG: 8),
        FoodStarterOption(id: "preset:salad_with_eggs", name: "Salad with eggs", kcal: 410, proteinG: 22, carbsG: 14, fatG: 29),
    ]

    @State private var pane: FoodCapturePane = .main
    @State private var selectedOptionId: String?
    @State private var selectedMeal: FoodMealSummary?
    @State private var selectedEpochSec: Int64?
    @State private var presetGrams: Double = 100
    @State private var nameText: String = ""
    @State private var kcalText: String = ""
    @State private var gramsText: String = ""
    @State private var proteinText: String = ""
    @State private var carbsText: String = ""
    @State private var fatText: String = ""
    @State private var caffeineText: String = ""
    @State private var barcodeText: String = ""
    @State private var searchQuery: String = ""
    @State private var optionsExpanded: Bool = false

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize

    private var isSaving: Bool {
        state.warnings.contains("saving") || state.missingReasons.contains("saving")
    }

    private var retryCaffeineAmount: String? {
        for warning in state.warnings {
            if warning.hasPrefix("retry_caffeine:") {
                return String(warning.dropFirst("retry_caffeine:".count))
            }
        }
        return nil
    }

    private var isFrozen: Bool {
        isSaving || retryCaffeineAmount != nil
    }

    private var isStale: Bool {
        state.missingReasons.contains("stale_generation") || state.warnings.contains("stale_generation")
    }

    private var isPastDay: Bool {
        state.missingReasons.contains("past_day") || state.source == "past_day"
    }

    private var trimmedKcalText: String {
        kcalText.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    }

    private var parsedKcal: Double? {
        guard !trimmedKcalText.isEmpty, let value = Double(trimmedKcalText), value.isFinite else { return nil }
        return value
    }

    private var trimmedGramsText: String {
        gramsText.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    }

    private var parsedGrams: Double? {
        guard !trimmedGramsText.isEmpty, let value = Double(trimmedGramsText), value.isFinite, value > 0, value <= 10_000 else {
            return nil
        }
        return value
    }

    private var trimmedCaffeineText: String {
        caffeineText.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: ",", with: ".")
    }

    private var parsedCaffeine: Double? {
        guard !trimmedCaffeineText.isEmpty, let value = Double(trimmedCaffeineText), value.isFinite, value >= 0, value <= 5_000 else {
            return nil
        }
        return value
    }

    private var hasInvalidTypedNumber: Bool {
        if !trimmedKcalText.isEmpty {
            guard let kcal = parsedKcal, kcal > 0, kcal <= 20_000 else { return true }
        }
        if !trimmedGramsText.isEmpty && parsedGrams == nil {
            return true
        }
        if !trimmedCaffeineText.isEmpty && parsedCaffeine == nil {
            return true
        }
        return false
    }

    private var localErrorText: String? {
        if let retryMg = retryCaffeineAmount {
            return "Meal saved. \(retryMg) mg Caffeine was not saved yet."
        }
        if !trimmedKcalText.isEmpty {
            guard let kcal = parsedKcal, kcal > 0, kcal <= 20_000 else {
                return "Enter energy between 1 and 20,000 kcal."
            }
        }
        if !trimmedGramsText.isEmpty && parsedGrams == nil {
            return "Enter a portion weight from 1 to 10,000 g."
        }
        if !trimmedCaffeineText.isEmpty && parsedCaffeine == nil {
            return "Enter a valid caffeine amount in mg."
        }
        for warning in state.warnings where warning != "saving" && !warning.hasPrefix("retry_caffeine:") {
            switch warning {
            case "invalid_kcal":
                return "Enter energy between 1 and 20,000 kcal."
            case "invalid_grams":
                return "Enter a portion weight from 1 to 10,000 g."
            case "invalid_caffeine":
                return "Enter a valid caffeine amount in mg."
            case "empty_name":
                return "Enter a food name."
            default:
                return warning
            }
        }
        return nil
    }

    private var canCommitNow: Bool {
        if isSaving || isStale { return false }
        if retryCaffeineAmount != nil { return true }
        if let pastTime, pastTime.confirmation == nil { return false }
        if hasInvalidTypedNumber { return false }
        let trimmedName = nameText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedName.isEmpty, let kcal = parsedKcal, kcal > 0, kcal <= 20_000 {
            return true
        }
        if selectedMeal == nil, let selected = selectedOptionId, !selected.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return true
        }
        return false
    }

    private var commitButtonTitle: String {
        if let retryMg = retryCaffeineAmount {
            return "Retry caffeine (\(retryMg) mg)"
        }
        let trimmedName = nameText.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedName.isEmpty && state.rankedIds.isEmpty {
            return "Log"
        }
        if let kcal = parsedKcal, kcal > 0, kcal <= 20_000 {
            return "Log \(FoodTextFormat.wholeNumber(kcal)) kcal"
        }
        return "Log"
    }

    private var validBarcodeLength: Bool {
        [8, 12, 13, 14].contains(barcodeText.count) && barcodeText.allSatisfy(\.isNumber)
    }

    var body: some View {
        VStack(spacing: 0) {
            headerBar

            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 24) {
                    optionPillsRow

                    if pane == .barcode || state.barcode != nil {
                        barcodePane
                    } else if pane == .all {
                        allSourcesPane
                    }

                    figureAndPreviewSection
                    rulerSection
                    entryFieldsSection
                    if typeSize.isAccessibilitySize && localErrorText == nil {
                        confirmation
                    }
                }
                .padding(.horizontal, 20)
                .padding(.top, 16)
                .padding(.bottom, 32)
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier("capture.zone2")
            }
            .accessibilityIdentifier("sheet.scroll")

            footerBar
        }
        .background(FoodTokens.sheet.ignoresSafeArea())
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.foodCapture")
        .onAppear {
            if let fields = state.fields {
                selectedOptionId = fields.optionId
                selectedMeal = fields.meal
                selectedEpochSec = fields.epochSec
                nameText = fields.name
                kcalText = fields.kcal
                gramsText = fields.grams
                proteinText = fields.protein
                carbsText = fields.carbs
                fatText = fields.fat
                caffeineText = fields.caffeine
                presetGrams = parsedGrams ?? 100
            }
            if let bc = state.barcode, !bc.isEmpty {
                barcodeText = bc
                pane = .barcode
            }
        }
    }

    private var headerBar: some View {
        HStack(spacing: 12) {
            if pane != .main {
                Button {
                    pane = .main
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "chevron.left")
                        Text("Back")
                    }
                    .font(FoodType.choice)
                    .foregroundStyle(FoodTokens.textPrimary)
                    .frame(minWidth: 44, minHeight: 44, alignment: .leading)
                }
                .buttonStyle(.plain)
            }
            Text(pane == .barcode ? "Barcode" : (pastTime != nil ? "Log missed meal" : "Log"))
                .font(FoodType.pageTitle)
                .tracking(-0.56)
                .foregroundStyle(FoodTokens.textPrimary)
            Spacer()
            Button {
                emit(.dismiss)
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Close")
            .accessibilityIdentifier("capture.log.close")
        }
        .padding(.horizontal, 20)
        .padding(.top, 12)
        .padding(.bottom, 8)
    }

    private func whenEaten(_ meal: FoodMealSummary) -> String {
        let zone = TimeZone(identifier: state.zoneID) ?? .gmt
        let date = Date(timeIntervalSince1970: Double(meal.epochSec))
        let iso = date.formatted(Date.ISO8601FormatStyle(timeZone: zone).year().month().day())
        return "\(FoodTextFormat.shortDate(iso)), \(FoodTextFormat.clock24(epochSec: meal.epochSec, zoneID: state.zoneID))"
    }

    private func field(_ value: Double?) -> String {
        guard let value else { return "" }
        return Int(exactly: value).map { String($0) } ?? String(value)
    }

    private func fill(_ meal: FoodMealSummary) {
        guard !isFrozen else { return }
        selectedMeal = meal
        selectedOptionId = "recent:\(meal.id)"
        nameText = meal.title
        kcalText = field(meal.kcal)
        gramsText = field(meal.grams)
        proteinText = field(meal.proteinG)
        carbsText = field(meal.carbsG)
        fatText = field(meal.fatG)
        caffeineText = ""
        pane = .main
        emit(.selectItem, entityId: selectedOptionId, draft: encodedDraft)
    }

    private var starters: [FoodStarterOption] {
        guard let meals = state.recentMeals else { return [] }
        let names = Set(meals.map { $0.title.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() })
        return Self.starterPresets.filter { !names.contains($0.name.lowercased()) }
    }

    private var optionPillsRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 12) {
                ForEach(state.recentMeals ?? [], id: \.id) { meal in
                    let duplicate = state.recentMeals?.contains { $0.id != meal.id && $0.title == meal.title } == true
                    FoodOptionPill(
                        title: duplicate ? "\(meal.title), \(whenEaten(meal))" : meal.title,
                        isSelected: selectedMeal?.id == meal.id,
                        accessibilityId: "capture.recent.\(meal.id)"
                    ) { fill(meal) }
                    .accessibilityValue(whenEaten(meal))
                }
                ForEach(starters, id: \.id) { preset in
                    FoodOptionPill(
                        title: preset.name,
                        isSelected: selectedOptionId == preset.id
                    ) {
                        guard !isFrozen else { return }
                        selectedMeal = nil
                        caffeineText = ""
                        selectedOptionId = preset.id
                        nameText = preset.name
                        kcalText = "\(preset.kcal)"
                        gramsText = ""
                        presetGrams = 100
                        proteinText = "\(preset.proteinG)"
                        carbsText = "\(preset.carbsG)"
                        fatText = "\(preset.fatG)"
                        pane = .main
                        emit(.selectItem, entityId: preset.id, draft: encodedDraft)
                    }
                }
                FoodOptionPill(
                    title: "All",
                    isSelected: pane == .all || pane == .barcode
                ) {
                    guard !isFrozen else { return }
                    pane = pane == .all ? .main : .all
                }
            }
        }
    }

    private var allSourcesPane: some View {
        VStack(alignment: .leading, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Search foods")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                TextField("Name or brand", text: $searchQuery)
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textPrimary)
                    .padding(.horizontal, 16)
                    .frame(minHeight: 52)
                    .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
                    .onSubmit {
                        emit(.edit, entityId: "query:\(searchQuery)", draft: encodedDraft)
                    }
            }

            if !state.rankedIds.isEmpty {
                VStack(spacing: 0) {
                    ForEach(Array(state.rankedIds.enumerated()), id: \.offset) { idx, itemId in
                        if idx > 0 { FoodHairline(onSheet: true) }
                        let portion = idx < state.portionsG.count ? state.portionsG[idx] : nil
                        let src = idx < state.sources.count ? state.sources[idx] : "Catalogue"
                        let starter = Self.matchingPreset(for: itemId)
                        FoodListRow(
                            title: starter?.name ?? itemId,
                            detail: starter != nil ? "Starter" :
                                (portion.map { "\(FoodTextFormat.wholeNumber($0)) g, \(src)" } ?? "1 portion, weight not recorded"),
                            wordValue: "Choose",
                            onSheet: true,
                            onTap: {
                                guard !isFrozen else { return }
                                selectedMeal = nil
                                caffeineText = ""
                                selectedOptionId = itemId
                                if let preset = starter {
                                    nameText = preset.name
                                    kcalText = "\(preset.kcal)"
                                    gramsText = field(portion)
                                    proteinText = "\(preset.proteinG)"
                                    carbsText = "\(preset.carbsG)"
                                    fatText = "\(preset.fatG)"
                                    presetGrams = 100
                                    changeGrams(gramsText)
                                } else {
                                    nameText = ""
                                    kcalText = ""
                                    gramsText = portion.map { String($0) } ?? (itemId.hasPrefix("recipe:") ? "" : "100")
                                    proteinText = ""
                                    carbsText = ""
                                    fatText = ""
                                }
                                pane = .main
                                emit(.selectItem, entityId: itemId, draft: encodedDraft)
                            }
                        )
                    }
                }
            }

            VStack(spacing: 0) {
                FoodListRow(
                    title: "Scan or type a barcode",
                    detail: state.requiresConsent ? "Camera or 8 to 14 digits" : "Offline pack and Open Food Facts",
                    onSheet: true,
                    onTap: { pane = .barcode }
                )
                FoodHairline(onSheet: true)
                FoodListRow(
                    title: "Read a nutrition label",
                    detail: "Per 100 g or per serving",
                    onSheet: true,
                    onTap: { emit(.start, entityId: "label_ocr", draft: encodedDraft) }
                )
                FoodHairline(onSheet: true)
                FoodListRow(
                    title: "Speak or photograph a meal",
                    detail: "Opens Quick note for \(FoodTextFormat.shortDate(state.dayISO))",
                    onSheet: true,
                    onTap: { emit(.openQuickNote, entityId: "voice_or_photo", draft: encodedDraft) }
                )
            }
        }
    }

    private var barcodePane: some View {
        VStack(alignment: .leading, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Barcode")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                TextField("8, 12, 13 or 14 digits", text: Binding(
                    get: { barcodeText },
                    set: { candidate in
                        let digitsOnly = candidate.filter(\.isNumber)
                        if digitsOnly.count <= 14 {
                            barcodeText = digitsOnly
                        }
                    }
                ))
                .font(FoodType.raw)
                .monospacedDigit()
                .foregroundStyle(FoodTokens.textPrimary)
                #if os(iOS)
                .keyboardType(.numberPad)
                #endif
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
            }

            HStack(spacing: 16) {
                FoodCapsuleButton(
                    title: "Use camera",
                    kind: .secondary
                ) {
                    emit(.requestPermission, entityId: "camera_barcode", draft: encodedDraft)
                }
                FoodCapsuleButton(
                    title: validBarcodeLength ? "Look up barcode" : "Enter the whole barcode",
                    kind: .secondary,
                    enabled: validBarcodeLength
                ) {
                    emit(.start, entityId: "barcode:\(barcodeText)", draft: encodedDraft)
                }
            }

            if state.requiresConsent {
                Text("Online lookup is off until you allow Open Food Facts in Food settings.")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
        }
    }

    private var figureAndPreviewSection: some View {
        let currentKcal = parsedKcal.flatMap { $0 > 0 && $0 <= 20_000 ? $0 : nil }
        let baseline = state.dayKcal.flatMap { $0 >= 0 && $0 < Double(Int.max / 2) ? $0 : nil }
        let projected = baseline.flatMap { day in currentKcal.map { day + $0 } }
        let figure = FoodDotMatrixFigure(
            text: currentKcal.map(FoodTextFormat.wholeNumber), unit: "kcal",
            heightPt: 56, captureStyle: true, allowsUnitBelow: true
        )
        let total = VStack(alignment: .trailing, spacing: 4) {
            Text(isPastDay ? FoodTextFormat.shortDate(state.dayISO) : "Today with this")
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            Text(projected.map { "\(FoodTextFormat.wholeNumber($0)) kcal" } ?? FoodTextFormat.missingDash)
                .font(FoodType.value)
                .foregroundStyle(projected == nil
                    ? FoodTokens.textTertiary(highContrast: contrast == .increased)
                    : FoodTokens.textPrimary)
        }
        return VStack(alignment: .leading, spacing: 12) {
            if let selectedMeal {
                Text("Filled from your meal on \(whenEaten(selectedMeal))")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            } else if let selectedOptionId, Self.matchingPreset(for: selectedOptionId) != nil {
                Text("Filled from a starter")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            ViewThatFits(in: .horizontal) {
                HStack(alignment: .bottom, spacing: 0) {
                    figure.fixedSize()
                    Spacer(minLength: 12)
                    total.fixedSize()
                }
                VStack(alignment: .leading, spacing: 8) {
                    figure
                    total.frame(maxWidth: .infinity, alignment: .trailing)
                }
            }

            Text(currentKcal.map { "This meal adds \(FoodTextFormat.wholeNumber($0)) kcal" +
                (baseline.map { " to \(FoodTextFormat.wholeNumber($0))" } ?? "")
            } ?? "Choose a recent food or enter energy")
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
        }
    }

    private var rulerSection: some View {
        HStack(spacing: 16) {
            Button {
                adjustKcal(by: -50)
            } label: {
                VStack(spacing: 0) {
                    Text("−50")
                        .font(FoodType.choice)
                        .foregroundStyle(FoodTokens.textPrimary)
                    Text("kcal")
                        .font(FoodType.axis)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                .frame(width: 52, height: 52)
                .background(Circle().fill(FoodTokens.pressed))
            }
            .buttonStyle(.plain)
            .disabled(isFrozen)

            ZStack {
                HStack(spacing: 10) {
                    ForEach(0..<11, id: \.self) { tick in
                        Rectangle()
                            .fill(FoodTokens.line(highContrast: contrast == .increased))
                            .frame(width: 1, height: tick.isMultiple(of: 5) ? 24 : 14)
                    }
                }
                Capsule()
                    .fill(FoodTokens.nowBeam)
                    .frame(width: 3, height: 40)
            }
            .frame(maxWidth: .infinity, minHeight: 56)

            Button {
                adjustKcal(by: 50)
            } label: {
                VStack(spacing: 0) {
                    Text("+50")
                        .font(FoodType.choice)
                        .foregroundStyle(FoodTokens.textPrimary)
                    Text("kcal")
                        .font(FoodType.axis)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                .frame(width: 52, height: 52)
                .background(Circle().fill(FoodTokens.pressed))
            }
            .buttonStyle(.plain)
            .disabled(isFrozen)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("capture.kcalRuler")
    }

    private var entryFieldsSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text("Food")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                TextField("Meal or food name", text: draftFieldBinding(
                    get: { nameText },
                    set: { nameText = $0 }
                ))
                    .font(FoodType.body)
                    .foregroundStyle(FoodTokens.textPrimary)
                    .disabled(isFrozen)
                    .padding(.horizontal, 16)
                    .frame(minHeight: 52)
                    .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
                    .accessibilityIdentifier("capture.name")
            }

            VStack(alignment: .leading, spacing: 4) {
                Text("Energy")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                HStack {
                    TextField("kcal", text: draftFieldBinding(
                        get: { kcalText },
                        set: { kcalText = $0 }
                    ))
                        .font(FoodType.body)
                        .monospacedDigit()
                        .foregroundStyle(FoodTokens.textPrimary)
                        .disabled(isFrozen)
                        #if os(iOS)
                        .keyboardType(.decimalPad)
                        #endif
                        .accessibilityIdentifier("capture.kcal")
                    Text("kcal")
                        .font(FoodType.body)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                .padding(.horizontal, 16)
                .frame(minHeight: 52)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
            }

            VStack(spacing: 0) {
                if let pastTime {
                    pastTime.fields.disabled(isFrozen)
                } else {
                    FoodTimePicker(dayISO: state.dayISO, zoneID: state.zoneID,
                                   originalLabel: isPastDay ? FoodTextFormat.shortDate(state.dayISO) : "Now",
                                   selectedEpochSec: selectedEpochSec) { seconds in
                        selectedEpochSec = seconds
                        emit(.selectHour, entityId: "time", draft: encodedDraft)
                    }
                    .disabled(isFrozen)
                }
                FoodHairline(onSheet: true)
                FoodListRow(
                    title: "Caffeine, macros, note",
                    wordValue: optionsSummary,
                    onSheet: true,
                    accessibilityId: "capture.options",
                    onTap: { optionsExpanded.toggle() }
                )
            }

            if optionsExpanded || selectedOptionId != nil {
                VStack(alignment: .leading, spacing: 12) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Portion weight")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        HStack {
                            TextField("Optional", text: draftFieldBinding(
                                get: { gramsText },
                                set: changeGrams
                            ))
                                .font(FoodType.body)
                                .monospacedDigit()
                                .foregroundStyle(FoodTokens.textPrimary)
                                .disabled(isFrozen)
                                #if os(iOS)
                                .keyboardType(.decimalPad)
                                #endif
                                .accessibilityIdentifier("capture.grams")
                            Text("g")
                                .font(FoodType.body)
                                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        }
                        .padding(.horizontal, 16)
                        .frame(minHeight: 52)
                        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
                    }

                    if optionsExpanded {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Caffeine with this meal")
                                .font(FoodType.detail)
                                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            HStack {
                                TextField("Not recorded", text: draftFieldBinding(
                                    get: { caffeineText },
                                    set: { caffeineText = $0 }
                                ))
                                    .font(FoodType.body)
                                    .monospacedDigit()
                                    .foregroundStyle(FoodTokens.textPrimary)
                                    .disabled(isFrozen)
                                    #if os(iOS)
                                    .keyboardType(.decimalPad)
                                    #endif
                                    .accessibilityIdentifier("capture.caffeine")
                                Text("mg")
                                    .font(FoodType.body)
                                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            }
                            .padding(.horizontal, 16)
                            .frame(minHeight: 52)
                            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
                        }

                        HStack(spacing: 12) {
                            macroField(
                                label: "Protein",
                                text: draftFieldBinding(get: { proteinText }, set: { proteinText = $0 })
                            )
                            macroField(
                                label: "Carbs",
                                text: draftFieldBinding(get: { carbsText }, set: { carbsText = $0 })
                            )
                            macroField(
                                label: "Fat",
                                text: draftFieldBinding(get: { fatText }, set: { fatText = $0 })
                            )
                        }
                    }
                }
            }
        }
    }

    private func macroField(label: String, text: Binding<String>) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label)
                .font(FoodType.detail)
                .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            HStack(spacing: 4) {
                TextField("—", text: text)
                    .font(FoodType.body)
                    .monospacedDigit()
                    .foregroundStyle(FoodTokens.textPrimary)
                    .disabled(isFrozen)
                    #if os(iOS)
                    .keyboardType(.decimalPad)
                    #endif
                Text("g")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            .padding(.horizontal, 12)
            .frame(minHeight: 52)
            .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
        }
    }

    private var footerBar: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodHairline(onSheet: true)

            if isStale {
                Text("Day changed while logging. Reopen to save on the current day.")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.low)
                    .accessibilityIdentifier("capture.stale")
            }

            if let retryMg = retryCaffeineAmount {
                let when = pastTime?.confirmation ?? "the same time"
                Text("Meal is already stored once. Tap below to store \(retryMg) mg caffeine at \(when).")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .accessibilityIdentifier("capture.retryInfo")
            }

            if let error = localErrorText {
                FoodProblemLine(message: error, accessibilityId: "capture.error")
            } else if !typeSize.isAccessibilitySize {
                confirmation
            }

            FoodCapsuleButton(
                title: commitButtonTitle,
                kind: .main,
                enabled: canCommitNow,
                accessibilityId: "capture.log"
            ) {
                if retryCaffeineAmount != nil {
                    emit(.retry, entityId: selectedOptionId, draft: encodedDraft)
                } else {
                    emit(.save, entityId: selectedOptionId, draft: encodedDraft)
                }
            }
        }
        .padding(.horizontal, 20)
        .padding(.top, 8)
        .padding(.bottom, 16)
        .background(FoodTokens.sheet)
    }

    private var confirmation: some View {
        Text(savedSentence)
            .font(FoodType.detail)
            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            .fixedSize(horizontal: false, vertical: true)
    }

    private var optionsSummary: String {
        let caf = caffeineText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !caf.isEmpty { return "\(caf) mg Caffeine" }
        let macros = [proteinText, carbsText, fatText].map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        if !macros.isEmpty { return macros.map { "\($0) g" }.joined(separator: ", ") }
        return "Not recorded"
    }

    private var savedSentence: String {
        let trimmedName = nameText.trimmingCharacters(in: .whitespacesAndNewlines)
        let portionWord = parsedGrams.map { "\(field($0)) g" } ?? "1 portion, weight not recorded"
        if !trimmedName.isEmpty, let kcal = parsedKcal, kcal > 0, kcal <= 20_000 {
            var parts = ["\(FoodTextFormat.wholeNumber(kcal)) kcal \(trimmedName)", portionWord]
            if !proteinText.isEmpty { parts.append("protein \(proteinText) g") }
            if !carbsText.isEmpty { parts.append("carbs \(carbsText) g") }
            if !fatText.isEmpty { parts.append("fat \(fatText) g") }
            let caf = caffeineText.trimmingCharacters(in: .whitespacesAndNewlines)
            if let meal = selectedMeal, let alcohol = meal.alcoholG {
                let scale = meal.grams.flatMap { old in old > 0 ? parsedGrams.map { $0 / old } : nil } ?? 1
                parts.append("\(field(alcohol * scale)) g alcohol")
                parts.append(caf.isEmpty ? "caffeine not recorded" : "\(caf) mg Caffeine, oral")
            } else {
                parts.append(caf.isEmpty ? "caffeine and alcohol not recorded" : "\(caf) mg Caffeine, oral")
            }
            parts.append(isPastDay ? FoodTextFormat.shortDate(state.dayISO) : "now")
            return parts.joined(separator: ", ")
        }
        if selectedMeal == nil, let selected = selectedOptionId, !selected.isEmpty {
            let caf = caffeineText.trimmingCharacters(in: .whitespacesAndNewlines)
            let cafClause = caf.isEmpty ? "caffeine and alcohol not recorded" : "\(caf) mg Caffeine, oral"
            return "\(selected), \(portionWord), \(cafClause)"
        }
        return "1 portion, weight not recorded, caffeine and alcohol not recorded"
    }

    private var encodedDraft: String {
        let base = Self.cleanPipe(state.draftId ?? "")
        // A prior log entry is not a catalogue item. Its source travels separately
        // from the editable fields so missing macros never pick up preset defaults.
        let item = selectedMeal == nil ? Self.cleanPipe(selectedOptionId ?? "") : ""
        let name = Self.cleanPipe(nameText)
        let kcal = kcalText.trimmingCharacters(in: .whitespacesAndNewlines)
        let grams = gramsText.trimmingCharacters(in: .whitespacesAndNewlines)
        let p = proteinText.trimmingCharacters(in: .whitespacesAndNewlines)
        let c = carbsText.trimmingCharacters(in: .whitespacesAndNewlines)
        let f = fatText.trimmingCharacters(in: .whitespacesAndNewlines)
        let caf = caffeineText.trimmingCharacters(in: .whitespacesAndNewlines)
        return "draft=\(base)|item=\(item)|name=\(name)|kcal=\(kcal)|g=\(grams)|p=\(p)|c=\(c)|f=\(f)|caf=\(caf)"
    }

    private func draftFieldBinding(
        get: @escaping () -> String,
        set: @escaping (String) -> Void
    ) -> Binding<String> {
        Binding(
            get: get,
            set: { updated in
                set(updated)
                emit(.edit, entityId: selectedOptionId, draft: encodedDraft)
            }
        )
    }

    private static func cleanPipe(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "|", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func matchingPreset(for itemId: String) -> FoodStarterOption? {
        let normalized = itemId
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
        return starterPresets.first { $0.id.lowercased() == normalized }
    }

    private func changeGrams(_ value: String) {
        let previous = parsedGrams
        gramsText = value
        if let meal = selectedMeal {
            guard let weight = meal.grams, weight > 0 else { return }
            let old = (previous ?? weight) / weight
            let new = (parsedGrams ?? weight) / weight
            func scaled(_ text: String, _ amount: Double?) -> String {
                guard let amount, text == field(amount * old) else { return text }
                return field(amount * new)
            }
            kcalText = scaled(kcalText, meal.kcal)
            proteinText = scaled(proteinText, meal.proteinG)
            carbsText = scaled(carbsText, meal.carbsG)
            fatText = scaled(fatText, meal.fatG)
            return
        }
        guard let id = selectedOptionId, let preset = Self.matchingPreset(for: id),
              let grams = parsedGrams else { return }
        // Keep individual user overrides while scaling the fields still supplied by the preset.
        func scaled(_ current: String, _ per100: Int) -> String {
            guard Double(current) == Double(per100) * presetGrams / 100 else { return current }
            return String(Double(per100) * grams / 100)
        }
        kcalText = scaled(kcalText, preset.kcal)
        proteinText = scaled(proteinText, preset.proteinG)
        carbsText = scaled(carbsText, preset.carbsG)
        fatText = scaled(fatText, preset.fatG)
        presetGrams = grams
    }

    private func adjustKcal(by delta: Int) {
        guard !isFrozen else { return }
        let current = Int(max(0, min(20_000, parsedKcal ?? 0)))
        let next = max(0, min(20_000, current + delta))
        kcalText = next == 0 ? "" : "\(next)"
        emit(.edit, entityId: "kcal:\(next)", draft: encodedDraft)
    }

    private func emit(_ action: PageAction, entityId: String? = nil, draft: String? = nil) {
        var fields = FoodCaptureFields()
        fields.optionId = selectedOptionId
        fields.meal = selectedMeal
        fields.epochSec = selectedEpochSec
        fields.name = nameText
        fields.kcal = kcalText
        fields.grams = gramsText
        fields.protein = proteinText
        fields.carbs = carbsText
        fields.fat = fatText
        fields.caffeine = caffeineText
        send(
            FoodCaptureIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId,
                selectedEpochSec: selectedEpochSec,
                draftId: draft ?? state.draftId,
                operationId: nil,
                fields: fields
            )
        )
    }
}
