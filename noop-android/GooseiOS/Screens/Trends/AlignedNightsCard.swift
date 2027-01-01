import GooseAppState
import GooseBiohack
import SwiftUI

/// Aligned Nights on Trends: pick any compound from the wearer's history and see the nights around its dose nights
/// (`Night -2 … 0 … +2`, `04:00` biological nights), with `n = …` always printed and an honest `Insufficient events`
/// state below Core's threshold. Opens the full page.
struct AlignedNightsCard: View {
    let history: TrendsHistory
    @Binding var compoundId: String?
    let onOpenDetail: () -> Void
    var alignment: AlignedNightsSnapshot? = nil

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let selected = compoundId ?? history.compounds.first
        GooseSurface(tier: .slab, wash: .active(.signalSleep), cornerMark: false) {
            VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                Button(action: onOpenDetail) {
                    VStack(alignment: .leading, spacing: GooseSpacing.s8) {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(AlignedNightsMath.title).gooseType(.labelMedium, color: .contentPrimary)
                                Text("Dose-aligned nights").gooseType(.coordinate, color: .contentSecondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right").font(.caption2).foregroundStyle(theme.color(.contentTertiary))
                        }
                        .frame(minHeight: AlignedNightsMath.entryRowHeight)
                        if !history.compounds.isEmpty, let alignment {
                            Text(alignment.leftOut == nil ? "Nights not loaded" : "\(alignment.eventCount) dose nights · \(alignment.requiredEvents) needed")
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(Rectangle())
                }
                .buttonStyle(GoosePressButtonStyle())
                .accessibilityIdentifier("trends.phaseLock.open")

                if history.compounds.isEmpty {
                    GooseState(model: StateSpec(kind: .empty, message: "No doses logged",
                                                compact: true, emptyHint: "No doses logged")) { _ in }
                        .accessibilityIdentifier("trends.alignedNights.empty")
                } else if alignment == nil, let selected {
                    AlignedNightsCompoundBody(reading: AlignedNightsCompoundReading(history: history, compoundId: selected),
                                              role: TrendsCompoundColors.role(selected, in: history.roles), plotHeight: 150)
                }
            }
            .padding(.horizontal, GooseSpacing.s16)
            .padding(.vertical, GooseSpacing.s8)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("trends.phaseLock")
    }
}

/// Every compound in the history as a single-choice chip with its legend colour and its dose-night count.
struct AlignedNightsCompoundPicker: View {
    let history: TrendsHistory
    @Binding var selected: String?

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        TrendsFlowLayout(spacing: 6) {
            ForEach(history.compounds, id: \.self) { id in
                let chosen = selected.map(TrendsCompoundColors.key) == id
                let events = history.aligned(id).eventCount
                Button { selected = id } label: {
                    HStack(spacing: 6) {
                        Circle().fill(theme.color(TrendsCompoundColors.role(id, in: history.roles)))
                            .frame(width: 8, height: 8).accessibilityHidden(true)
                        Text(TrendsCompoundColors.name(id)).font(.caption.weight(chosen ? .semibold : .regular)).fixedSize()
                        Text("n=\(events)").font(.caption2.monospacedDigit()).foregroundStyle(theme.color(.contentTertiary))
                            .fixedSize()
                    }
                    .foregroundStyle(theme.color(chosen ? .contentPrimary : .contentSecondary))
                    .padding(.horizontal, 10)
                    .frame(minHeight: 36)
                    .background(Capsule().fill(theme.color(chosen ? .surfaceDockActive : .surfaceSlab)))
                    .overlay(Capsule().strokeBorder(theme.color(chosen ? .signalSleep : .surfaceHairlineRim),
                                                    lineWidth: GooseSpacing.surfaceHairlineWidth))
                    .contentShape(Capsule())
                }
                .buttonStyle(GoosePressButtonStyle(scale: 0.97))
                .accessibilityLabel("\(TrendsCompoundColors.name(id)), \(events) dose nights")
                .accessibilityAddTraits(chosen ? .isSelected : [])
                .accessibilityIdentifier("alignedNights.compound.\(id)")
            }
        }
    }
}

/// The selected compound's count, status, curves (only when Core reports enough nights) and the offset table.
struct AlignedNightsCompoundBody: View {
    let reading: AlignedNightsCompoundReading
    let role: GooseSeriesTint
    let plotHeight: CGFloat

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            HStack(alignment: .firstTextBaseline) {
                // The compound's exact palette tint, inner-most so it wins over the type style's default colour.
                Text(reading.name).foregroundStyle(theme.color(role)).gooseType(.labelMedium)
                Spacer(minLength: GooseSpacing.s8)
                Text(reading.countText).gooseType(.tabularSmall, color: .contentSecondary)
                    .accessibilityIdentifier("alignedNights.count")
            }
            if let leftOut = reading.leftOutText {
                Text(leftOut).gooseType(.coordinate, color: .contentTertiary).accessibilityIdentifier("alignedNights.leftOut")
            }
            // Not loaded has no count to build towards: the line above says it.
            if reading.status != .ready && reading.status != .notLoaded {
                let (currentCount, requiredCount, isCalibrating): (Int, Int, Bool) = switch reading.status {
                case let .calibrating(nights, required):
                    (nights, required, true)
                case let .insufficient(events, required):
                    (events, required, false)
                case .ready, .notLoaded:
                    (reading.snapshot.eventCount, reading.snapshot.requiredEvents, false)
                }
                GooseState(model: StateSpec(
                    kind: .statusBanner(.calibration),
                    message: isCalibrating ? "Calibrating" : "Aligned nights",
                    compact: true,
                    calibration: CoreCalibrationProgress(
                        current: currentCount,
                        required: requiredCount,
                        isMet: false,
                        labelKind: isCalibrating ? .baselineNights : .alignedEvents
                    )
                )) { _ in }
                .accessibilityIdentifier("alignedNights.status")
            }
            if let zero = reading.nightZeroText {
                Text(zero).gooseType(.coordinate, color: .contentTertiary).monospacedDigit()
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let spec = reading.plotSpec(role: role) {
                GooseCompositePlot(spec: spec, send: { _ in })
                    .frame(height: plotHeight)
                    .accessibilityIdentifier("alignedNights.compoundPlot")
                table
            }
        }
    }

    private var table: some View {
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                Text("Night").frame(maxWidth: .infinity, alignment: .leading)
                ForEach(AlignedNightsCompoundReading.offsets, id: \.self) { offset in
                    Text(AlignedNightsCompoundReading.offsetLabel(offset)).frame(width: 40, alignment: .trailing)
                }
                Text("Δ").frame(width: 50, alignment: .trailing)
            }
            .gooseType(.coordinate, color: .contentTertiary)
            .padding(.vertical, 4)
            ForEach(reading.rows) { row in
                HStack(spacing: 0) {
                    Text(row.title).gooseType(.coordinate, color: .contentSecondary).frame(maxWidth: .infinity, alignment: .leading)
                    ForEach(Array(row.values.enumerated()), id: \.offset) { _, value in
                        Text(AlignedNightsCompoundReading.cell(value, row.lane))
                            .frame(width: 40, alignment: .trailing)
                    }
                    Text(row.deltaText).frame(width: 50, alignment: .trailing)
                }
                .gooseType(.tabularSmall)
                .lineLimit(1)
                .minimumScaleFactor(0.75)
                .frame(minHeight: 26)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("\(row.title), change at night 0 \(row.deltaText)")
            }
            Text(reading.scoredText).gooseType(.coordinate, color: .contentTertiary).monospacedDigit()
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 4)
        }
        .accessibilityIdentifier("alignedNights.table")
    }
}
