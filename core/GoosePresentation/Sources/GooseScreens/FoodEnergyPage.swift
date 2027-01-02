import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 24: Energy (`DC-P3FBW-115`, `DC-P3FBW-135`, `DC-P3FBW-139`)

/// Renders the Design B Energy analysis page directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func foodEnergyPage(_ state: FoodEnergyState, period: FoodEnergyPeriod = .day,
                           history: FoodWeekState? = nil, unavailable: Bool = false,
                           send: @escaping (FoodEnergyIntent) -> Void) -> some View {
    FoodEnergyPageView(state: state, period: period, history: history, unavailable: unavailable, send: send)
}

private struct FoodEnergyPageView: View {
    let state: FoodEnergyState
    let period: FoodEnergyPeriod
    let history: FoodWeekState?
    let unavailable: Bool
    let send: (FoodEnergyIntent) -> Void

    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize

    private var isPastDay: Bool {
        state.window.map { $0.cutoffSec == $0.endSec } ?? (state.missingReasons.contains("past_day") || state.source == "past_day")
    }

    private var usesEstimatedBurn: Bool {
        state.source != "appleSplit" && state.source != "measured"
    }

    private var burnUnit: String {
        usesEstimatedBurn ? "kcal est." : "kcal"
    }

    private var elapsedHours: String {
        guard let window = state.window, window.cutoffSec >= window.startSec else { return "Time unavailable" }
        let start = FoodTextFormat.clock24(epochSec: window.startSec, zoneID: state.zoneID)
        let end = FoodTextFormat.clock24(epochSec: window.cutoffSec, zoneID: state.zoneID)
        return isPastDay ? "\(start) to \(end) next day" : "\(start) to \(end)"
    }

    var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: 40) {
                rangeAndPlotSection
                if period == .day {
                    eatenAgainstBurnedSection
                    whatWasBurnedSection
                } else if let history, history.generation == state.generation, history.zoneID == state.zoneID,
                          history.sourceRevision == state.sourceRevision, history.days.count == period.historyDays,
                          history.days.last == state.dayISO, history.kcal.count == history.days.count,
                          history.burnKcal.count == history.days.count {
                    FoodEnergyHistory(series: history)
                } else if unavailable || history != nil {
                    FoodProblemLine(message: "Energy history is unavailable.")
                        .padding(.horizontal, 20)
                } else {
                    ProgressView().frame(maxWidth: .infinity)
                }
                dietPlanSection
                relatedSection
            }
            .padding(.top, 16)
            .padding(.bottom, 58)
        }
        .background(FoodTokens.page.ignoresSafeArea())
        .accessibilityIdentifier("screen.foodEnergy")
    }

    private var rangeAndPlotSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            FoodChoiceBar(
                options: [("day", "Day"), ("7d", "7 days"), ("30d", "30 days")],
                selectedId: period.rawValue
            ) { window in
                if period.rawValue != window { emit(.selectWindow, entityId: window) }
            }
            .padding(.horizontal, 20)

            if period == .day { dayPlot }
        }
    }

    private var dayPlot: some View {
        VStack(alignment: .leading, spacing: 16) {
            FoodDayLineChart(
                traceEpochSec: state.traceEpochSec ?? [],
                eatenKcal: state.eatenKcal ?? [],
                burnedKcal: state.burnedKcal ?? [],
                window: state.window,
                zoneID: state.zoneID,
                emptyReason: emptyPlotReason,
                height: 138
            )

            let legend = typeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                : AnyLayout(HStackLayout(spacing: 16))
            legend {
                HStack(spacing: 8) {
                    Circle().fill(FoodTokens.nowBeam).frame(width: 8, height: 8)
                    Text("Eaten")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                HStack(spacing: 8) {
                    Circle().fill(FoodTokens.strain).frame(width: 8, height: 8)
                    Text(usesEstimatedBurn ? "Burned, est." : "Burned")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
                if let coverage = state.coverage {
                    Text("\(FoodTextFormat.roundHalfAwayFromZero(coverage * 100))% covered")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                } else if state.missingReasons.contains("not_worn") {
                    Text("Not worn")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textTertiary(highContrast: contrast == .increased))
                }
            }
            .padding(.horizontal, 20)
        }
    }

    private var emptyPlotReason: String {
        if state.consumedKcal != nil || state.expendedKcal != nil { return "No timed readings" }
        return "No meals or burn recorded"
    }

    private var eatenAgainstBurnedSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            FoodSectionHeader(title: "Eaten against burned")
            VStack(spacing: 0) {
                FoodListRow(
                    title: "Eaten",
                    detail: state.consumedKcal == nil ? "Not logged" : (isPastDay ? FoodTextFormat.shortDate(state.dayISO) : "So far today"),
                    valueText: state.consumedKcal.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: state.consumedKcal == nil ? nil : "kcal"
                )
                FoodHairline()
                FoodListRow(
                    title: "Burned",
                    detail: state.expendedKcal == nil ? "No burn available" : elapsedHours,
                    valueText: state.expendedKcal.map(FoodTextFormat.wholeNumber) ?? FoodTextFormat.missingDash,
                    unitText: state.expendedKcal == nil ? nil : burnUnit
                )
                FoodHairline()
                FoodListRow(
                    title: "Net",
                    detail: state.balanceKcal == nil ? "Needs both eaten and burned" : "Eaten less burned, over the same hours",
                    valueText: state.balanceKcal.map(FoodTextFormat.signedWhole) ?? FoodTextFormat.missingDash,
                    unitText: state.balanceKcal == nil ? nil : burnUnit
                )
            }
        }
        .padding(.horizontal, 20)
    }

    private var whatWasBurnedSection: some View {
        let coverageText = state.coverage.map { "\(FoodTextFormat.roundHalfAwayFromZero($0 * 100))% of elapsed time" }
        return VStack(alignment: .leading, spacing: 12) {
            FoodSectionHeader(title: "What was burned")
            VStack(spacing: 0) {
                if let covered = state.measuredKcal {
                    FoodListRow(title: "During strap coverage", detail: coverageText,
                                valueText: FoodTextFormat.wholeNumber(covered), unitText: "kcal est.")
                    FoodHairline()
                }
                if let gap = state.uncoveredBasalKcal {
                    FoodListRow(title: "Resting burn in gaps", detail: elapsedHours,
                                valueText: FoodTextFormat.wholeNumber(gap), unitText: "kcal est.")
                    FoodHairline()
                }
                if let rate = state.rate {
                    FoodListRow(title: "Average burn rate", detail: "During strap coverage",
                                valueText: FoodTextFormat.decimal(rate), unitText: "kcal/h est.")
                    FoodHairline()
                }
                if let projected = state.predictedKcal {
                    FoodListRow(title: "Full-day forecast", detail: "Projected total for this day",
                                valueText: FoodTextFormat.wholeNumber(projected), unitText: "kcal est.")
                    FoodHairline()
                }
                if let formula = state.formulaTdeeKcal {
                    FoodListRow(title: "Daily formula estimate", detail: "Resting burn × activity factor",
                                valueText: FoodTextFormat.wholeNumber(formula), unitText: "kcal/day")
                    FoodHairline()
                }
                ForEach(Array(state.bands.enumerated()), id: \.offset) { _, band in
                    FoodHairline()
                    FoodListRow(
                        title: "Session",
                        detail: band,
                        wordValue: nil
                    )
                }
                FoodListRow(
                    title: "Worked out from",
                    detail: workedOutFromDetail,
                    onTap: { emit(.edit, entityId: "profile") }
                )
            }

            if !state.assumptions.isEmpty {
                Button {
                    emit(.edit, entityId: "profile")
                } label: {
                    HStack(spacing: 6) {
                        Text(assumptionLineText)
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        Text("Set in Profile")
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
        }
        .padding(.horizontal, 20)
    }

    private var workedOutFromDetail: String {
        guard let label = state.sourceLabel else { return "Source unavailable" }
        return state.confidenceLabel.map { "\(label) · \($0) confidence" } ?? label
    }

    private var assumptionLineText: String {
        "Assumes " + state.assumptions.joined(separator: ", ") + "."
    }

    private var dietPlanSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodSectionHeader(title: "Diet plan")
            if state.hasPlan == false {
                GooseState(
                    title: "No plan yet",
                    message: "A plan sets a target for each day, worked out from what you burn, and shows what is left of it.",
                    buttonTitle: "Set up a plan",
                    action: { emit(.selectItem, entityId: "diet_plan") }
                )
            } else {
                FoodCapsuleButton(title: state.hasPlan == true ? "View plan" : "Open plan", kind: .secondary) {
                    emit(.selectItem, entityId: "diet_plan")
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
                    title: "Food week",
                    wordValue: "7 days",
                    onTap: { emit(.selectItem, entityId: "food_week") }
                )
                FoodHairline()
                FoodListRow(
                    title: "Diet quality",
                    wordValue: "7-day score",
                    onTap: { emit(.selectItem, entityId: "diet_quality") }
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
            FoodEnergyIntent(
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

/// Keep every date in the chart and list. Only the averages require both observations.
private struct FoodEnergyHistory: View {
    let series: FoodWeekState
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        let paired = FoodWeekComparison(intake: series.kcal, burn: series.burnKcal)
        let total = series.days.count
        let burns = series.burnKcal.compactMap { $0 }.count
        VStack(alignment: .leading, spacing: 40) {
            VStack(alignment: .leading, spacing: 8) {
                if let first = series.days.first, let last = series.days.last {
                    Text("\(FoodTextFormat.shortDate(first)) – \(FoodTextFormat.shortDate(last))")
                        .font(FoodType.rowTitle)
                        .foregroundStyle(FoodTokens.textPrimary)
                }
                if let open = series.openDayISO, let cutoff = series.cutoffSec {
                    Text("\(FoodTextFormat.shortDate(open)) through \(FoodTextFormat.clock24(epochSec: cutoff, zoneID: series.zoneID))")
                }
                if series.measuredDays > 0 || burns > 0 {
                    chart
                } else {
                    Text("No meals or burn recorded")
                }
                key("\(series.measuredDays) of \(total) days logged", color: FoodTokens.nowBeam)
                key("\(burns) of \(total) days with burn estimates", color: FoodTokens.strain)
            }
            .font(FoodType.detail)
            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))

            VStack(alignment: .leading, spacing: 8) {
                FoodSectionHeader(title: "Daily averages")
                Text(paired.count == 0 ? "No day has both intake and burn." :
                        "\(paired.count) of \(total) days with both intake and burn")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                if let food = paired.intake, let burn = paired.burn, let net = paired.net {
                    VStack(spacing: 0) {
                        FoodListRow(title: "Eaten", valueText: FoodTextFormat.wholeNumber(food), unitText: "kcal")
                        FoodHairline()
                        FoodListRow(title: "Burned", valueText: FoodTextFormat.wholeNumber(burn), unitText: "kcal est.")
                        FoodHairline()
                        FoodListRow(title: "Net", valueText: FoodTextFormat.signedWhole(net), unitText: "kcal est.")
                    }
                }
            }
            VStack(alignment: .leading, spacing: 0) {
                FoodSectionHeader(title: "By day")
                ForEach(series.days.indices.reversed(), id: \.self) { index in
                    let date = FoodTextFormat.shortDate(series.days[index])
                    let intake = series.kcal[index].map { "\(FoodTextFormat.wholeNumber($0)) kcal eaten" } ?? "Not logged"
                    let burn = series.burnKcal[index].map { "Estimated burn of \(FoodTextFormat.wholeNumber($0)) kcal" } ?? "No burn estimate"
                    FoodHairline()
                    FoodListRow(title: date, detail: "\(intake) · \(burn)")
                        .accessibilityElement(children: .ignore)
                        .accessibilityLabel("\(date), \(intake), \(burn)")
                        .accessibilityIdentifier("food.energy.date.\(series.days[index])")
                }
            }
        }
        .padding(.horizontal, 20)
    }

    private func key(_ text: String, color: Color) -> some View {
        HStack(spacing: 8) {
            Circle().fill(color).frame(width: 8, height: 8)
            Text(text)
        }
    }

    private var chart: some View {
        let peak = (series.kcal + series.burnKcal).compactMap { $0 }.max() ?? 0
        let scale = FoodKcalScale(peak: peak)
        return VStack(spacing: 4) {
            HStack(alignment: .bottom, spacing: 2) {
                ForEach(series.days.indices, id: \.self) { index in
                    HStack(alignment: .bottom, spacing: 1) {
                        bar(series.kcal[index], color: FoodTokens.nowBeam, scale: scale)
                        bar(series.burnKcal[index], color: FoodTokens.strain, scale: scale)
                    }
                    .frame(maxWidth: .infinity)
                }
            }
            .frame(height: 138, alignment: .bottom)
            FoodHairline()
            HStack {
                if let first = series.days.first { Text(FoodTextFormat.shortDate(first)) }
                Spacer()
                if let last = series.days.last { Text(FoodTextFormat.shortDate(last)) }
            }
            .font(FoodType.axis)
        }
        .accessibilityHidden(true)
    }

    private func bar(_ kcal: Double?, color: Color, scale: FoodKcalScale) -> some View {
        RoundedRectangle(cornerRadius: 2)
            .fill(kcal == nil ? Color.clear : color)
            .frame(maxWidth: 12)
            .frame(height: kcal.map { max(1, scale.height($0, in: 138)) } ?? 0)
    }
}
