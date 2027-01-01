import Foundation
import GooseDesignSystem
import GooseScreenInterfaces
import SwiftUI

// MARK: - Public Renderer Entry (`DC-P3FBW-183`, `DC-P3FBW-255`)

/// Pure Design B Behaviour Impact analysis page renderer (`DC-P3FBW-183`, `DC-P3FBW-255`).
/// Withholds effect deltas and intervals strictly below 10/10 (`9/10` stays building), distinguishes unavailable reads
/// from building calibration, and promotes eligible findings into N-of-1 trial setup (preserving a plain Trials link when unavailable).
@MainActor
public func behaviourImpactPage(
    _ state: BehaviourImpactState,
    send: @escaping (BehaviourImpactIntent) -> Void
) -> some View {
    BehaviourImpactPageContent(state: state, send: send)
}

private struct BehaviourImpactPageContent: View {
    let state: BehaviourImpactState
    let send: (BehaviourImpactIntent) -> Void

    private static let outcomeTabs: [(key: String, label: String, unit: String, supportsTrial: Bool)] = [
        ("HRV", "HRV", "ms", true),
        ("Resting HR", "Resting heart rate", "bpm", true),
        ("Recovery", "Recovery", "%", true),
        ("Sleep", "Sleep", "min", false),
    ]

    private var chrome: ScreenSurfaceChrome {
        BehavioursDesign.resolveChrome(
            missingReasons: state.missingReasons,
            isEmpty: state.exposed == 0 && state.comparison == 0 && state.effect == nil
        )
    }

    private var activeTab: (key: String, label: String, unit: String, supportsTrial: Bool) {
        let raw = (state.source ?? "HRV").lowercased()
        if raw.contains("resting") || raw == "rhr" {
            return Self.outcomeTabs[1]
        }
        if raw.contains("recovery") || raw.contains("charge") {
            return Self.outcomeTabs[2]
        }
        if raw.contains("sleep") {
            return Self.outcomeTabs[3]
        }
        return Self.outcomeTabs[0]
    }

    private var subjectPhrase: String {
        BehavioursDesign.humanSubjectPhrase(for: state.questionId)
    }

    private var minSideCount: Int32 {
        Swift.min(state.exposed, state.comparison)
    }

    private var isDisclosedRanked: Bool {
        minSideCount >= BehavioursDesign.requiredNightsPerSide
            && state.effect != nil
            && !chrome.showsRetryAffordance
    }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s32) {
                outcomeTabStrip

                if chrome.showsPlaceholderSkeleton {
                    loadingWell
                } else if chrome.showsRetryAffordance {
                    unavailableWell
                } else {
                    comparisonPlotWell
                    nightsSoFarSection
                    methodologySection
                    trialActionSection
                    relatedSection
                }
            }
            .padding(.horizontal, BehavioursDesign.pageMargin)
            .padding(.top, BehavioursDesign.s12)
            .padding(.bottom, BehavioursDesign.s32)
        }
        .background(BehavioursDesign.page)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.behaviourImpact")
    }

    // MARK: Outcome Underline Tabs (`HRV | Resting heart rate | Recovery | Sleep`)

    private var outcomeTabStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: BehavioursDesign.s20) {
                ForEach(Self.outcomeTabs, id: \.key) { tab in
                    let isSelected = tab.key == activeTab.key
                    Button {
                        emit(.selectWindow, entityId: tab.key, draftId: state.questionId, operationId: nil)
                    } label: {
                        VStack(spacing: BehavioursDesign.s8) {
                            Text(tab.label)
                                .font(.system(size: 15, weight: isSelected ? .semibold : .regular))
                                .foregroundStyle(isSelected ? BehavioursDesign.textPrimary : BehavioursDesign.textSecondary)
                            Rectangle()
                                .fill(isSelected ? BehavioursDesign.textPrimary : Color.clear)
                                .frame(height: 2)
                        }
                        .frame(minHeight: BehavioursDesign.minTapTarget)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .accessibilityAddTraits(isSelected ? .isSelected : [])
                }
            }
        }
    }

    // MARK: Comparison / Calibration Well

    private var loadingWell: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
            BehavioursSkeletonBlock(width: nil, height: 148)
            BehavioursSkeletonBlock(width: 140, height: 22)
            BehavioursSkeletonBlock(width: nil, height: 56)
            BehavioursSkeletonBlock(width: nil, height: 56)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Loading behaviour impact")
    }

    private var unavailableWell: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursRowHairline()
            VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
                Text("Not loaded")
                    .font(.system(size: 20, weight: .semibold))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                Text("The comparison could not be read, so no effect is estimated.")
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                Button {
                    emit(.retry, entityId: state.questionId, draftId: activeTab.key, operationId: "retry")
                } label: {
                    Text("Try again")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .padding(.horizontal, BehavioursDesign.s16)
                        .frame(minHeight: BehavioursDesign.minTapTarget)
                        .background(BehavioursDesign.pressed, in: Capsule(style: .continuous))
                }
                .buttonStyle(BehavioursPressButtonStyle())
            }
            .padding(.vertical, BehavioursDesign.s24)
            BehavioursRowHairline()
        }
        .accessibilityIdentifier("behaviourImpact.unavailable")
    }

    private var comparisonPlotWell: some View {
        VStack(spacing: 0) {
            BehavioursRowHairline()
            if isDisclosedRanked, let effect = state.effect {
                rankedEffectWell(effect: effect)
            } else {
                buildingWell
            }
            BehavioursRowHairline()
        }
        .accessibilityIdentifier("behaviourImpact.well")
    }

    private var buildingWell: some View {
        let copy: String = {
            if let disclosure = state.disclosure, !disclosure.isEmpty {
                return disclosure
            }
            if state.exposed == 0 && state.comparison == 0 {
                return "No nights yet"
            }
            return "Too few nights, \(minSideCount) of \(BehavioursDesign.requiredNightsPerSide)"
        }()

        return VStack(spacing: BehavioursDesign.s8) {
            Text(copy)
                .font(.system(size: 13, weight: .regular).monospacedDigit())
                .foregroundStyle(BehavioursDesign.textSecondary)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity, minHeight: 148)
    }

    private func rankedEffectWell(effect: Double) -> some View {
        let sign = effect >= 0 ? "+" : ""
        let formattedDelta = String(format: "%@%.1f %@", sign, effect, activeTab.unit)
        let disclosureWords = state.disclosure ?? "No clear difference"
        let lowBound = state.lower ?? effect
        let highBound = state.upper ?? effect

        return VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
            HStack(alignment: .firstTextBaseline) {
                Text(disclosureWords)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                Spacer()
                if let adjustedP = state.adjustedP {
                    Text(String(format: "BY q %.2f", adjustedP))
                        .font(.system(size: 13, weight: .regular).monospacedDigit())
                        .foregroundStyle(BehavioursDesign.textTertiary)
                }
            }

            Text(formattedDelta)
                .font(.system(size: 38, weight: .regular).monospacedDigit())
                .foregroundStyle(BehavioursDesign.textPrimary)

            intervalTrack(lower: lowBound, point: effect, upper: highBound, unit: activeTab.unit)

            Text(String(format: "95%% range %+.1f to %+.1f %@ across %d vs %d nights",
                        lowBound, highBound, activeTab.unit, state.exposed, state.comparison))
                .font(.system(size: 13, weight: .regular).monospacedDigit())
                .foregroundStyle(BehavioursDesign.textSecondary)
        }
        .padding(.vertical, BehavioursDesign.s24)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func intervalTrack(lower: Double, point: Double, upper: Double, unit: String) -> some View {
        let maxAbs = Swift.max(1.0, Swift.abs(lower), Swift.abs(upper), Swift.abs(point)) * 1.2
        func norm(_ val: Double) -> CGFloat {
            CGFloat(((val / maxAbs) + 1.0) * 0.5).clamped(to: 0.0...1.0)
        }
        let loPos = norm(lower)
        let hiPos = norm(upper)
        let ptPos = norm(point)

        return GeometryReader { geo in
            let w = Swift.max(1, geo.size.width)
            ZStack(alignment: .leading) {
                Capsule(style: .continuous)
                    .fill(BehavioursDesign.raised)
                    .frame(height: 6)
                Rectangle()
                    .fill(BehavioursDesign.line)
                    .frame(width: 1, height: 18)
                    .offset(x: w * 0.5)
                Capsule(style: .continuous)
                    .fill(BehavioursDesign.textSecondary)
                    .frame(width: Swift.max(6, (hiPos - loPos) * w), height: 6)
                    .offset(x: loPos * w)
                Circle()
                    .fill(BehavioursDesign.textPrimary)
                    .frame(width: 10, height: 10)
                    .offset(x: Swift.max(0, ptPos * w - 5))
            }
        }
        .frame(height: 20)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(String(format: "Difference %+.1f %@, range %+.1f to %+.1f %@", point, unit, lower, upper, unit))
    }

    // MARK: Nights So Far Section

    private var nightsSoFarSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
            BehavioursSectionHeading(title: "Nights so far")

            VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
                cohortProgressRow(
                    title: "With \(subjectPhrase)",
                    count: state.exposed,
                    target: BehavioursDesign.requiredNightsPerSide
                )
                BehavioursRowHairline()
                cohortProgressRow(
                    title: "Without",
                    count: state.comparison,
                    target: BehavioursDesign.requiredNightsPerSide
                )
                if state.excluded > 0 {
                    BehavioursRowHairline()
                    HStack(spacing: BehavioursDesign.s12) {
                        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                            Text("Left out")
                                .font(.system(size: 17, weight: .medium))
                                .foregroundStyle(BehavioursDesign.textPrimary)
                                .fixedSize(horizontal: false, vertical: true)
                            Text("Rest or illness nights excluded from both sides")
                                .font(.system(size: 13, weight: .regular))
                                .foregroundStyle(BehavioursDesign.textSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer(minLength: BehavioursDesign.s8)
                        Text("\(state.excluded)")
                            .font(.system(size: 22, weight: .semibold).monospacedDigit())
                            .foregroundStyle(BehavioursDesign.textPrimary)
                    }
                    .padding(.vertical, BehavioursDesign.s4)
                }
            }
        }
    }

    private func cohortProgressRow(title: String, count: Int32, target: Int32) -> some View {
        let remaining = Swift.max(0, target - count)
        let subtitle = remaining == 0 ? "Enough" : "\(remaining) more \(remaining == 1 ? "is" : "are") needed"
        let fraction = CGFloat(Swift.min(1.0, Double(Swift.max(0, count)) / Double(Swift.max(1, target))))

        return VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s12) {
                VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                    Text(title)
                        .font(.system(size: 17, weight: .medium))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                    Text(subtitle)
                        .font(.system(size: 13, weight: .regular))
                        .foregroundStyle(BehavioursDesign.textSecondary)
                }
                Spacer(minLength: BehavioursDesign.s8)
                HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s4) {
                    Text("\(count)")
                        .font(.system(size: 22, weight: .semibold).monospacedDigit())
                        .foregroundStyle(BehavioursDesign.textPrimary)
                    Text("of \(target) nights")
                        .font(.system(size: 15, weight: .regular).monospacedDigit())
                        .foregroundStyle(BehavioursDesign.textSecondary)
                }
            }

            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule(style: .continuous)
                        .fill(BehavioursDesign.raised)
                        .frame(height: 6)
                    if fraction > 0 {
                        Capsule(style: .continuous)
                            .fill(BehavioursDesign.textSecondary)
                            .frame(width: Swift.max(6, geo.size.width * fraction), height: 6)
                    }
                }
            }
            .frame(height: 6)
            .accessibilityHidden(true)
        }
        .accessibilityElement(children: .combine)
    }

    // MARK: Methodology & Observed Day Navigation (`When there are enough`)

    private var comparisonDay: String {
        let interval: String
        switch state.lagDays {
        case 0: interval = "The day of the answer"
        case 1: interval = "The day after the answer"
        default: interval = "\(state.lagDays) days after the answer"
        }
        return "\(interval) (through \(state.dayISO))"
    }

    private var leftOutDetail: String {
        let nights: String
        switch state.excluded {
        case 1:
            nights = "1 night was left out for rest or illness. Nights without a reading are also excluded."
        case let count where count > 1:
            nights = "\(count) nights were left out for rest or illness. Nights without a reading are also excluded."
        default:
            nights = "Nights without a reading and days marked for rest or illness are left out."
        }
        return "\(nights) Imported answers without a known behaviour date stay in Journal and do not count in this comparison."
    }

    private var methodologySection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: isDisclosedRanked ? "How this is read" : "When there are enough")

            VStack(alignment: .leading, spacing: 0) {
                infoRow(
                    title: "What you see",
                    detail: "The difference in \(activeTab.unit), its likely range and the nights behind it"
                )
                BehavioursRowHairline()
                Button {
                    emit(.selectDay, entityId: state.questionId, draftId: nil, operationId: nil)
                } label: {
                    HStack(spacing: BehavioursDesign.s12) {
                        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                            Text("Which day counts")
                                .font(.system(size: 17, weight: .medium))
                                .foregroundStyle(BehavioursDesign.textPrimary)
                                .fixedSize(horizontal: false, vertical: true)
                            Text(comparisonDay)
                                .font(.system(size: 13, weight: .regular))
                                .foregroundStyle(BehavioursDesign.textSecondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(BehavioursDesign.textTertiary)
                            .accessibilityHidden(true)
                    }
                    .frame(minHeight: 64)
                    .contentShape(Rectangle())
                }
                .buttonStyle(BehavioursPressButtonStyle())
                BehavioursRowHairline()
                infoRow(
                    title: "Left out",
                    detail: leftOutDetail
                )
                BehavioursRowHairline()
                infoRow(
                    title: "No clear difference",
                    detail: "Said in those words when it could be chance"
                )
            }
        }
    }

    private func infoRow(title: String, detail: String) -> some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
            Text(title)
                .font(.system(size: 17, weight: .medium))
                .foregroundStyle(BehavioursDesign.textPrimary)
                .fixedSize(horizontal: false, vertical: true)
            Text(detail)
                .font(.system(size: 13, weight: .regular))
                .foregroundStyle(BehavioursDesign.textSecondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, minHeight: 60, alignment: .leading)
        .padding(.vertical, BehavioursDesign.s8)
    }

    // MARK: Trial Promotion / Setup (`DC-P3FBW-255`)

    @ViewBuilder
    private var trialActionSection: some View {
        if activeTab.supportsTrial {
            VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
                BehavioursSectionHeading(title: state.trialEligible ? "Test this finding" : "Find out sooner")
                Text(state.trialEligible
                     ? "Promote this ranked association into a scheduled N-of-1 trial with baseline, active and washout phases."
                     : "A trial plans the nights with and without, so that both sides fill up.")
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)

                Button {
                    if state.trialEligible {
                        emit(.start, entityId: state.questionId, draftId: state.questionId, operationId: "promote")
                    } else {
                        emit(.openQuickNote, entityId: state.questionId, draftId: state.questionId, operationId: "prefill")
                    }
                } label: {
                    Text("Start a trial of this")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.ctaHeight)
                        .background(BehavioursDesign.pressed, in: RoundedRectangle(cornerRadius: 26, style: .continuous))
                }
                .buttonStyle(BehavioursPressButtonStyle())
                .padding(.top, BehavioursDesign.s4)
                .accessibilityIdentifier("behaviourImpact.startTrial")
            }
        }
    }

    // MARK: Related Section

    private var relatedSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Related")

            VStack(alignment: .leading, spacing: 0) {
                relatedRow(title: "Behaviours", trailing: "\(state.exposed + state.comparison) nights") {
                    emit(.selectItem, entityId: "behaviours", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedRow(title: "Change the behaviour", trailing: subjectPhrase) {
                    emit(.compare, entityId: state.questionId, draftId: nil, operationId: nil)
                }
                if !activeTab.supportsTrial || !state.trialEligible {
                    BehavioursRowHairline()
                    relatedRow(title: "Trials", trailing: "Open") {
                        emit(.selectItem, entityId: "trials", draftId: nil, operationId: nil)
                    }
                }
            }
        }
    }

    private func relatedRow(title: String, trailing: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: BehavioursDesign.s12) {
                Text(title)
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                Spacer(minLength: BehavioursDesign.s8)
                HStack(spacing: BehavioursDesign.s8) {
                    Text(trailing)
                        .font(.system(size: 15, weight: .regular))
                        .foregroundStyle(BehavioursDesign.textSecondary)
                        .lineLimit(1)
                    Image(systemName: "chevron.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(BehavioursDesign.textTertiary)
                        .accessibilityHidden(true)
                }
            }
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(BehavioursPressButtonStyle())
    }

    private func emit(_ action: PageAction, entityId: String?, draftId: String?, operationId: String?) {
        send(
            BehaviourImpactIntent(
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

private extension Comparable {
    func clamped(to range: ClosedRange<Self>) -> Self {
        Swift.min(Swift.max(self, range.lowerBound), range.upperBound)
    }
}
