import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 23: Food Week (`DC-P3FBW-112`, `DC-P3FBW-126`, `DC-P3FBW-128`, `DC-OWN-140`, `DC-OWN-141`)

/// Renders the Design B Food Week analysis page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func foodWeekPage(_ state: FoodWeekState, send: @escaping (FoodWeekIntent) -> Void) -> some View {
    FoodWeekPageView(state: state, send: send)
}

/// Intake may be logged on fewer days than the strap was worn. Only pair like dates.
struct FoodWeekComparison {
    let count: Int
    let intake: Double?
    let burn: Double?
    let net: Double?

    init(intake: [Double?], burn: [Double?]) {
        var n = 0, totalIntake = 0.0, totalBurn = 0.0, balance = 0.0
        for (eaten, spent) in zip(intake, burn) {
            guard let eaten, let spent else { continue }
            n += 1
            totalIntake += eaten
            totalBurn += spent
            balance += eaten - spent
        }
        count = n
        self.intake = n > 0 ? totalIntake / Double(n) : nil
        self.burn = n > 0 ? totalBurn / Double(n) : nil
        net = n > 0 ? balance / Double(n) : nil
    }
}

extension FoodWeekState {
    /// Energy opens the highlighted day, even when it has no matching intake.
    var energyLinkValue: String {
        guard let index = days.firstIndex(of: dayISO), burnKcal.indices.contains(index),
              let burn = burnKcal[index], burn.isFinite, burn >= 0 else { return "Open" }
        return "\(FoodTextFormat.wholeNumber(burn)) kcal est. burned"
    }
}

private struct FoodWeekPageView: View {
    let state: FoodWeekState
    let send: (FoodWeekIntent) -> Void

    private var selectedWindow: String { state.source == "calendar" ? "calendar" : "rolling" }
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .caption) private var columnWidth: CGFloat = 32
    private var enlarged: Bool { typeSize.isAccessibilitySize }

    private var paired: FoodWeekComparison { FoodWeekComparison(intake: state.kcal, burn: state.burnKcal) }
    private var meanBurnKcal: Double? { paired.burn }
    private var meanNetKcal: Double? { paired.net }

    private var meanTargetKcal: Double? {
        let targets = state.targetsKcal.compactMap { $0 }
        guard !targets.isEmpty else { return nil }
        return targets.reduce(0, +) / Double(targets.count)
    }

    var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 40) {
                controlsAndPlotSection
                averagesSection
                daysSection
                relatedSection
            }
            .padding(.top, 16)
            .padding(.bottom, 58)
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityIdentifier("screen.foodWeek")
    }

    private func choices(_ options: [(id: String, label: String)]) -> some View {
        FoodChoiceBar(options: options, selectedId: selectedWindow, accessibilityPrefix: "food.week.mode") { choice in
            if choice != selectedWindow { emit(.selectWindow, entityId: choice) }
        }
    }

    private var controlsAndPlotSection: some View {
        let modes = [(id: "rolling", label: "7 days"), (id: "calendar", label: "Calendar week")]
        let controls = enlarged
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
            : AnyLayout(HStackLayout())
        let legend = enlarged
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
            : AnyLayout(HStackLayout(spacing: 16))
        return VStack(alignment: .leading, spacing: 16) {
            controls {
                if enlarged {
                    ForEach(modes, id: \.id) { mode in choices([mode]) }
                } else {
                    choices(modes)
                }
                HStack(spacing: 8) {
                    Button {
                        emit(.selectDay, entityId: "previous_week")
                    } label: {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Previous week")

                    Button {
                        emit(.selectDay, entityId: "next_week")
                    } label: {
                        Image(systemName: "chevron.right")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(state.openDayISO != nil)
                    .opacity(state.openDayISO == nil ? 1 : 0.4)
                    .accessibilityLabel("Next week")
                }
            }
            .padding(.horizontal, 20)

            weekColumnsPlot
            if let openDay = state.openDayISO, let cutoff = state.cutoffSec {
                Text("\(FoodTextFormat.shortDate(openDay)) through \(FoodTextFormat.clock24(epochSec: cutoff, zoneID: state.zoneID))")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .padding(.horizontal, 20)
            }

            legend {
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
                Text("\(state.measuredDays) of \(max(state.days.count, 7)) days logged")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            .padding(.horizontal, 20)
        }
    }

    private func columnLabel(day: String, eaten: Double?, burned: Double?) -> String {
        let date = FoodTextFormat.shortDate(day)
        if let today = state.openDayISO, day > today { return "\(date), Upcoming" }
        let intake = eaten.map { "\(FoodTextFormat.wholeNumber($0)) kcal eaten" } ?? "Not logged"
        let burn = burned.map { "Estimated burn of \(FoodTextFormat.wholeNumber($0)) kcal" } ?? "No burn estimate"
        return "\(date), \(intake), \(burn)"
    }

    private var weekColumnsPlot: some View {
        let dayCount = max(state.days.count, 1)
        let peakEaten = state.kcal.compactMap { $0 }.max() ?? 0
        let peakBurn = state.burnKcal.compactMap { $0 }.max() ?? 0
        let scale = FoodKcalScale(peak: max(peakEaten, peakBurn))
        let plotHeight: CGFloat = 172

        return VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("kcal")
                Spacer()
                if let first = state.days.first, let last = state.days.last {
                    Text("\(FoodTextFormat.shortDate(first)) – \(FoodTextFormat.shortDate(last))")
                        .accessibilityIdentifier("food.week.range")
                }
            }
            .font(FoodType.axis)
            .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
            .padding(.horizontal, 20)

            ZStack(alignment: .top) {
                ZStack(alignment: .topTrailing) {
                    ForEach(scale.ticks, id: \.self) { tick in
                        FoodHairline().offset(y: scale.y(tick, in: plotHeight))
                    }
                    FoodHairline().offset(y: plotHeight)
                    if !enlarged { scaleLabels(scale, height: plotHeight) }
                }
                .frame(height: plotHeight, alignment: .top)

                if enlarged {
                    // Scroll the dates and bars as one strip. Reserve the scale's measured
                    // width outside the strip so a bar can never cover a tick label.
                    HStack(alignment: .top, spacing: 8) {
                        ScrollViewReader { reader in
                            ScrollView(.horizontal) {
                                columns(count: dayCount, scale: scale, plotHeight: plotHeight)
                                    .padding(.bottom, 8)
                            }
                            .accessibilityIdentifier("food.week.plot")
                            // Start each week at its selection. A refresh of the same
                            // dates must leave the user's scroll position alone.
                            .onAppear { reader.scrollTo(state.dayISO, anchor: .center) }
                            .id(state.days)
                        }
                        scaleLabels(scale, height: plotHeight)
                            .fixedSize(horizontal: true, vertical: false)
                    }
                } else {
                    columns(count: dayCount, scale: scale, plotHeight: plotHeight)
                        .padding(.leading, 20)
                        .padding(.trailing, 56)
                }
            }
        }
    }

    private func scaleLabels(_ scale: FoodKcalScale, height: CGFloat) -> some View {
        ZStack(alignment: .topTrailing) {
            ForEach(scale.ticks, id: \.self) { tick in
                Text(FoodTextFormat.wholeNumber(tick))
                    .font(FoodType.axis)
                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                    .padding(.trailing, 12)
                    .offset(y: scale.y(tick, in: height) - 16)
            }
        }
        .frame(height: height, alignment: .top)
    }

    private func columns(count dayCount: Int, scale: FoodKcalScale, plotHeight: CGFloat) -> some View {
        HStack(alignment: .bottom, spacing: 0) {
            ForEach(0..<dayCount, id: \.self) { index in
                let dayIso = index < state.days.count ? state.days[index] : state.dayISO
                let eaten = index < state.kcal.count ? state.kcal[index] : nil
                let burned = index < state.burnKcal.count ? state.burnKcal[index] : nil
                let isSelected = dayIso == state.dayISO
                let colLabels = FoodTextFormat.columnWeekdayAndDay(dayIso)

                Button {
                    emit(.selectDay, entityId: "highlight_day", dayISO: dayIso)
                } label: {
                    VStack(spacing: 8) {
                        HStack(alignment: .bottom, spacing: 4) {
                            if let eaten {
                                RoundedRectangle(cornerRadius: 2, style: .continuous)
                                    .fill(
                                        LinearGradient(
                                            colors: [FoodTokens.nowBeam, FoodTokens.nowBeam.opacity(isSelected ? 0.55 : 0.30)],
                                            startPoint: .top,
                                            endPoint: .bottom
                                        )
                                    )
                                    .frame(width: 12, height: scale.height(eaten, in: plotHeight))
                            } else {
                                Text(FoodTextFormat.missingDash)
                                    .font(FoodType.axis)
                                    .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                                    .frame(width: 12, alignment: .center)
                            }

                            if let burned {
                                RoundedRectangle(cornerRadius: 2, style: .continuous)
                                    .fill(
                                        LinearGradient(
                                            colors: [FoodTokens.strain, FoodTokens.strain.opacity(isSelected ? 0.55 : 0.30)],
                                            startPoint: .top,
                                            endPoint: .bottom
                                        )
                                    )
                                    .frame(width: 12, height: scale.height(burned, in: plotHeight))
                            }
                        }
                        .frame(height: plotHeight, alignment: .bottom)

                        VStack(spacing: 2) {
                            Text(colLabels.weekday)
                                .font(FoodType.axis)
                                .foregroundStyle(isSelected
                                    ? FoodTokens.textPrimary
                                    : FoodTokens.textTertiary(highContrast: contrast == .increased))
                            Text(colLabels.day)
                                .font(FoodType.axis)
                                .foregroundStyle(isSelected
                                    ? FoodTokens.textPrimary
                                    : FoodTokens.textTertiary(highContrast: contrast == .increased))
                        }
                        .fixedSize(horizontal: enlarged, vertical: true)
                    }
                    .frame(minWidth: enlarged ? max(44, columnWidth) : nil, maxWidth: .infinity)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .disabled(state.openDayISO.map { dayIso > $0 } ?? false)
                .accessibilityIdentifier("food.week.column.\(dayIso)")
                .accessibilityLabel(Text(columnLabel(day: dayIso, eaten: eaten, burned: burned)))
                .accessibilityAddTraits(isSelected ? .isSelected : [])
                .id(dayIso)
            }
        }
    }

    private var averagesSection: some View {
        let pairedDays = paired.count == 1 ? "1 day with both" : "\(paired.count) days with both"
        let dayWord = state.measuredDays == 1 ? "1 day" : "\(state.measuredDays) days"
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Average of the days logged")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Eaten",
                    detail: state.measuredDays > 0 ? dayWord : "Not logged",
                    valueText: state.meanKcal.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: state.meanKcal == nil ? nil : "kcal"
                )
                FoodHairline()
                FoodListRow(
                    title: "Burned",
                    detail: meanBurnKcal == nil ? "No matching days" : pairedDays,
                    valueText: meanBurnKcal.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: meanBurnKcal == nil ? nil : "kcal est."
                )
                FoodHairline()
                FoodListRow(
                    title: "Net",
                    detail: meanNetKcal == nil ? "Needs both eaten and burned" : pairedDays,
                    valueText: meanNetKcal.map(FoodTextFormat.signedWhole) ?? FoodTextFormat.missingDash,
                    unitText: meanNetKcal == nil ? nil : "kcal est."
                )
                if let target = meanTargetKcal {
                    FoodHairline()
                    FoodListRow(
                        title: "Average daily target",
                        valueText: FoodTextFormat.wholeNumber(target),
                        unitText: "kcal"
                    )
                }
                FoodHairline()
                FoodListRow(
                    title: "Diet quality",
                    detail: state.measuredDays >= 5 ? "\(state.measuredDays) of 7 days logged" : "Too few days, \(state.measuredDays) of 5",
                    valueText: FoodTextFormat.missingDash,
                    accessibilityId: "food.week.diet_quality",
                    onTap: { emit(.selectItem, entityId: "diet_quality") }
                )
            }
        }
        .padding(.horizontal, 20)
    }

    private var daysSection: some View {
        let reversedIndices = Array(state.days.indices.reversed())
        return VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Days", count: state.days.count)
            VStack(spacing: 0) {
                ForEach(Array(reversedIndices.enumerated()), id: \.element) { offset, idx in
                    if offset > 0 { FoodHairline() }
                    let dayIso = state.days[idx]
                    let dayKcal = idx < state.kcal.count ? state.kcal[idx] : nil
                    let isComplete = idx < state.complete.count ? state.complete[idx] : false
                    let isFuture = state.openDayISO.map { dayIso > $0 } ?? false
                    FoodListRow(
                        title: FoodTextFormat.shortDate(dayIso),
                        detail: isFuture ? "Upcoming" : (dayKcal == nil ? "Not logged" : (isComplete ? "Logged, day complete" : "Logged")),
                        valueText: dayKcal.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                        unitText: dayKcal == nil ? nil : "kcal",
                        disabled: isFuture,
                        accessibilityId: "food.week.day.\(dayIso)",
                        onTap: { emit(.selectDay, entityId: dayIso, dayISO: dayIso) }
                    )
                }
            }
        }
        .padding(.horizontal, 20)
    }

    private var relatedSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Related")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Energy",
                    wordValue: state.energyLinkValue,
                    accessibilityId: "food.week.food_energy",
                    onTap: { emit(.selectItem, entityId: "food_energy") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Diet plan",
                    wordValue: "Open",
                    accessibilityId: "food.week.diet_plan",
                    onTap: { emit(.selectItem, entityId: "diet_plan") }
                )
            }
        }
        .padding(.horizontal, 20)
    }

    private func emit(_ action: PageAction, entityId: String, dayISO: String? = nil) {
        send(
            FoodWeekIntent(
                action: action,
                generation: state.generation,
                dayISO: dayISO ?? state.dayISO,
                entityId: entityId,
                selectedEpochSec: nil,
                draftId: nil,
                operationId: nil
            )
        )
    }
}
