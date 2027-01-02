import Foundation
import GooseDesignSystem
import GooseScreenInterfaces
import SwiftUI

// MARK: - Public Renderer Entry (`DC-P3FBW-186`, `DC-P3FBW-268`, `DC-P3FBW-270`)

/// Pure Design B N-of-1 Trials library, active day-stack, and frozen protocol setup renderer (`DC-P3FBW-186`).
/// Preserves negative verdicts in Finished history, enforces explicit supersession confirmation when a trial is already running,
/// and surfaces stale-revision conflicts without fake placeholder grids.
@MainActor
public func trialsPage(
    _ state: TrialsState,
    send: @escaping (TrialsIntent) -> Void
) -> some View {
    TrialsPageContent(state: state, send: send)
}

private struct TrialListItem: Identifiable, Equatable {
    enum Bucket: Equatable {
        case running
        case startingLater
        case finished
    }

    let id: String
    let phase: String
    let title: String
    let subtitle: String
    let bucket: Bucket
}

private struct TrialsPageContent: View {
    let state: TrialsState
    let send: (TrialsIntent) -> Void

    @State private var isCreatingTrial = false
    @State private var compoundDraft = ""
    @State private var hypothesisDraft = ""
    @State private var doseMgDraft: Int = 200
    @State private var selectedMetricKey = "HRV"
    @State private var selectedDirection = "Increase"
    @State private var confirmedSupersede = false
    @State private var formError: String?
    @State private var expandedTrialId: String?

    private static let endpointOptions = ["HRV", "Resting HR", "Recovery", "Deep sleep"]

    private var chrome: ScreenSurfaceChrome {
        BehavioursDesign.resolveChrome(
            missingReasons: state.missingReasons.filter { $0 != "night_observation_unavailable" && $0 != "setup" },
            isEmpty: state.trialIds.isEmpty
        )
    }

    private var items: [TrialListItem] {
        state.trialIds.enumerated().map { idx, trialId in
            let phase = idx < state.phases.count ? state.phases[idx] : "BASELINE"
            let rawProto = idx < state.protocolIds.count ? state.protocolIds[idx] : trialId
            let parts = rawProto.components(separatedBy: " · ")
            let baseName = parts.first?.trimmingCharacters(in: .whitespacesAndNewlines) ?? trialId
            let title = baseName.lowercased().hasSuffix("trial") ? baseName : "\(baseName) trial"
            let detailTail = parts.dropFirst().joined(separator: " · ")
            let bucket = Self.classifyBucket(for: phase)
            let subtitle: String = {
                switch bucket {
                case .running:
                    return detailTail.isEmpty ? phase.capitalized : "\(detailTail) · \(phase.capitalized)"
                case .startingLater:
                    return detailTail.isEmpty ? "Protocol ready to start" : detailTail
                case .finished:
                    let verdictWords = Self.humanVerdictLabel(for: phase)
                    return detailTail.isEmpty ? verdictWords : "\(verdictWords) · \(detailTail)"
                }
            }()
            return TrialListItem(id: trialId, phase: phase, title: title, subtitle: subtitle, bucket: bucket)
        }
    }

    private var runningTrials: [TrialListItem] { items.filter { $0.bucket == .running } }
    private var startingLaterTrials: [TrialListItem] { items.filter { $0.bucket == .startingLater } }
    private var finishedTrials: [TrialListItem] { items.filter { $0.bucket == .finished } }

    private var showsSetupPane: Bool {
        isCreatingTrial || state.missingReasons.contains("setup") || (state.source != nil && !(state.source?.isEmpty ?? true) && isCreatingTrial)
    }

    private var latestNightReading: (dayKey: String, value: Double)? {
        guard let dayKey = state.recordableDoseDay,
              let index = state.dayKeys.firstIndex(of: dayKey),
              state.observations.indices.contains(index),
              let value = state.observations[index],
              value.isFinite else {
            return nil
        }
        return (dayKey, value)
    }

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s32) {
                if chrome.showsPlaceholderSkeleton {
                    loadingSection
                } else {
                    if chrome.showsRetryAffordance {
                        conflictOrErrorBanner
                    }

                    if showsSetupPane {
                        trialSetupPane
                    } else if let findingPrefill = state.source, !findingPrefill.isEmpty {
                        prefillPromptCard(finding: findingPrefill)
                    }

                    runningSection
                    if !startingLaterTrials.isEmpty {
                        startingLaterSection
                    }
                    finishedSection
                    relatedSection
                }
            }
            .padding(.horizontal, BehavioursDesign.pageMargin)
            .padding(.top, BehavioursDesign.s16)
            .padding(.bottom, BehavioursDesign.s32)
        }
        .background(BehavioursDesign.page)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("screen.trials")
    }

    // MARK: Loading & Stale/Failure Banner

    private var loadingSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s24) {
            BehavioursSkeletonBlock(width: 110, height: 22)
            BehavioursSkeletonBlock(width: nil, height: 64)
            BehavioursSkeletonBlock(width: 120, height: 22)
            BehavioursSkeletonBlock(width: nil, height: 64)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Loading trials")
    }

    private var conflictOrErrorBanner: some View {
        let isStale = state.missingReasons.contains { $0.lowercased().contains("stale") }
        return VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            Text(isStale ? "Trial changed elsewhere" : "Trials could not update")
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(BehavioursDesign.textPrimary)
            Text(isStale
                 ? "The active protocol revision changed after an override. Reload to view the latest frozen state."
                 : "Rest or illness exclusions could not be read yet.")
                .font(.system(size: 15, weight: .regular))
                .foregroundStyle(BehavioursDesign.textSecondary)
            Button {
                emit(.retry, entityId: runningTrials.first?.id, draftId: nil, operationId: "retry")
            } label: {
                Text("Reload trials")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s16)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(BehavioursDesign.pressed, in: Capsule(style: .continuous))
            }
            .buttonStyle(BehavioursPressButtonStyle())
            .accessibilityIdentifier("trials.retry")
        }
        .padding(BehavioursDesign.s16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(BehavioursDesign.sheet, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(BehavioursDesign.line, lineWidth: 1)
        )
    }

    private func prefillPromptCard(finding: String) -> some View {
        HStack(spacing: BehavioursDesign.s12) {
            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                Text("Ready to test \(BehavioursDesign.humanSubjectPhrase(for: finding))")
                    .font(.system(size: 17, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                Text("Freeze a baseline, active and washout protocol.")
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
            }
            Spacer(minLength: BehavioursDesign.s8)
            Button {
                compoundDraft = finding
                hypothesisDraft = "Does \(BehavioursDesign.humanSubjectPhrase(for: finding)) shift my \(selectedMetricKey)?"
                doseMgDraft = 0
                confirmedSupersede = false
                formError = nil
                isCreatingTrial = true
            } label: {
                Text("Set up")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s16)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(BehavioursDesign.pressed, in: Capsule(style: .continuous))
            }
            .buttonStyle(BehavioursPressButtonStyle())
        }
        .padding(BehavioursDesign.s16)
        .background(BehavioursDesign.sheet, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    // MARK: Running Section

    private var runningSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            HStack(alignment: .firstTextBaseline) {
                Text("Running")
                    .font(.system(size: 20, weight: .semibold))
                    .tracking(-0.2)
                    .foregroundStyle(BehavioursDesign.textPrimary)
                Spacer()
                if !showsSetupPane {
                    Button {
                        compoundDraft = state.source ?? ""
                        hypothesisDraft = ""
                        confirmedSupersede = false
                        formError = nil
                        isCreatingTrial = true
                    } label: {
                        HStack(spacing: BehavioursDesign.s4) {
                            Image(systemName: "plus")
                                .font(.system(size: 14, weight: .semibold))
                            Text("New trial")
                                .font(.system(size: 15, weight: .medium))
                        }
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .frame(minHeight: BehavioursDesign.minTapTarget)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .accessibilityIdentifier("trials.newTrial")
                }
            }

            if let active = runningTrials.first {
                activeTrialCard(active)
            } else {
                Text("None now. One trial runs at a time, so that each night answers one question.")
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private func activeTrialCard(_ item: TrialListItem) -> some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
            HStack(alignment: .firstTextBaseline, spacing: BehavioursDesign.s12) {
                VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                    Text(item.title)
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                    Text(item.subtitle)
                        .font(.system(size: 13, weight: .regular))
                        .foregroundStyle(BehavioursDesign.textSecondary)
                }
                Spacer()
                Text("v\(state.sourceRevision)")
                    .font(.system(size: 12, weight: .medium).monospacedDigit())
                    .foregroundStyle(BehavioursDesign.textTertiary)
                    .padding(.horizontal, BehavioursDesign.s8)
                    .padding(.vertical, BehavioursDesign.s4)
                    .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
            }

            BehavioursRowHairline()

            if let progress = state.phaseProgress {
                Text(progress)
                    .font(.body.monospacedDigit())
                    .foregroundStyle(BehavioursDesign.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                statColumn(label: "Phase", value: item.phase.capitalized)
            }

            if !state.confounders.isEmpty {
                Text("Confounders noted: \(state.confounders.joined(separator: ", "))")
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(BehavioursDesign.middle)
            }

            if let reading = latestNightReading {
                HStack(spacing: BehavioursDesign.s8) {
                    Button {
                        emit(
                            .save,
                            entityId: item.id,
                            draftId: "observe:\(reading.value):taken",
                            operationId: "observe.taken"
                        )
                    } label: {
                        Text("Log \(reading.dayKey) taken")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(BehavioursDesign.textPrimary)
                            .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                            .background(BehavioursDesign.pressed, in: Capsule(style: .continuous))
                    }
                    .buttonStyle(BehavioursPressButtonStyle())

                    Button {
                        emit(
                            .save,
                            entityId: item.id,
                            draftId: "observe:\(reading.value):clean",
                            operationId: "observe.clean"
                        )
                    } label: {
                        Text("Log \(reading.dayKey) clean")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(BehavioursDesign.textPrimary)
                            .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                            .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                }
            } else if state.missingReasons.contains("night_observation_unavailable") {
                Text("Observation logging unlocks once last night's wearable reading settles.")
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
            }

            HStack(spacing: BehavioursDesign.s8) {
                Button {
                    emit(.restore, entityId: item.id, draftId: "autoObserve", operationId: "autoObserve")
                } label: {
                    Text("Auto-sync")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                }
                .buttonStyle(BehavioursPressButtonStyle())

                Button {
                    emit(.confirm, entityId: item.id, draftId: "advance:\(item.id)", operationId: "advance")
                } label: {
                    Text("Advance phase")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                        .overlay(Capsule(style: .continuous).strokeBorder(BehavioursDesign.selectedRim, lineWidth: 1))
                }
                .buttonStyle(BehavioursPressButtonStyle())
            }

            Button {
                emit(.delete, entityId: item.id, draftId: "end", operationId: "end")
            } label: {
                Text("End trial")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .contentShape(Rectangle())
            }
            .buttonStyle(BehavioursPressButtonStyle())
        }
        .padding(BehavioursDesign.s16)
        .background(BehavioursDesign.sheet, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(BehavioursDesign.line, lineWidth: 1)
        )
        .accessibilityIdentifier("trials.active.\(item.id)")
    }

    private func statColumn(label: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
            Text(label)
                .font(.system(size: 12, weight: .regular))
                .foregroundStyle(BehavioursDesign.textTertiary)
            Text(value)
                .font(.system(size: 17, weight: .semibold).monospacedDigit())
                .foregroundStyle(BehavioursDesign.textPrimary)
        }
    }

    // MARK: Starting Later Section

    private var startingLaterSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Starting later", count: startingLaterTrials.count)

            VStack(alignment: .leading, spacing: 0) {
                ForEach(Array(startingLaterTrials.enumerated()), id: \.element.id) { idx, item in
                    Button {
                        emit(.selectItem, entityId: item.id, draftId: nil, operationId: nil)
                    } label: {
                        HStack(spacing: BehavioursDesign.s12) {
                            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                                Text(item.title)
                                    .font(.system(size: 17, weight: .medium))
                                    .foregroundStyle(BehavioursDesign.textPrimary)
                                Text(item.subtitle)
                                    .font(.system(size: 13, weight: .regular))
                                    .foregroundStyle(BehavioursDesign.textSecondary)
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
                    if idx + 1 < startingLaterTrials.count {
                        BehavioursRowHairline()
                    }
                }
            }
        }
    }

    // MARK: Finished Section (Evidence Ledger, Preserving Negative Verdicts)

    private var finishedSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(
                title: "Finished",
                count: finishedTrials.isEmpty ? nil : finishedTrials.count
            )

            if finishedTrials.isEmpty {
                VStack(alignment: .leading, spacing: BehavioursDesign.s8) {
                    Text("No finished trials")
                        .font(.system(size: 17, weight: .medium))
                        .foregroundStyle(BehavioursDesign.textPrimary)
                    Text("Each one is kept here with its result, also when it found no difference.")
                        .font(.system(size: 15, weight: .regular))
                        .foregroundStyle(BehavioursDesign.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            } else {
                VStack(alignment: .leading, spacing: 0) {
                    ForEach(Array(finishedTrials.enumerated()), id: \.element.id) { idx, item in
                        finishedRow(item)
                        if idx + 1 < finishedTrials.count {
                            BehavioursRowHairline()
                        }
                    }
                }
            }
        }
    }

    private func finishedRow(_ item: TrialListItem) -> some View {
        let result = state.resultsByTrialId[item.id]
        let summary = result?.summary ?? ""
        let expanded = expandedTrialId == item.id
        let label = [item.title, item.subtitle, summary].filter { !$0.isEmpty }.joined(separator: ", ")
        return VStack(alignment: .leading, spacing: BehavioursDesign.s8) {
            // Disclosure is local. Changing the host's focus would also change the running trial's night.
            Button {
                expandedTrialId = expanded ? nil : item.id
            } label: {
                HStack(spacing: BehavioursDesign.s12) {
                    VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                        Text(item.title)
                            .font(.headline)
                            .foregroundStyle(BehavioursDesign.textPrimary)
                        Text(item.subtitle)
                            .font(.subheadline)
                            .foregroundStyle(BehavioursDesign.textSecondary)
                        if !summary.isEmpty {
                            Text(summary)
                                .font(.body.monospacedDigit())
                                .foregroundStyle(BehavioursDesign.textPrimary)
                        }
                    }
                    .multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    if result != nil {
                        Image(systemName: expanded ? "chevron.down" : "chevron.right")
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundStyle(BehavioursDesign.textTertiary)
                            .accessibilityHidden(true)
                    }
                }
                .frame(minHeight: 64)
                .contentShape(Rectangle())
            }
            .disabled(result == nil)
            .buttonStyle(BehavioursPressButtonStyle())
            .accessibilityLabel(Text(label))
            .accessibilityValue(expanded ? "Expanded" : "Collapsed")
            .accessibilityIdentifier("trials.result.\(item.id)")
            if expanded, let result {
                Text(result.detail)
                    .font(.body)
                    .foregroundStyle(BehavioursDesign.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("trials.detail.\(item.id)")
            }
        }
        .padding(.vertical, BehavioursDesign.s8)
    }

    // MARK: Frozen Protocol Setup Pane (`DC-P3FBW-268`)

    private var trialSetupPane: some View {
        let cleanCompound = compoundDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanHypothesis = hypothesisDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasActiveTrial = !runningTrials.isEmpty
        let canSubmit = !cleanCompound.isEmpty && !cleanHypothesis.isEmpty && (!hasActiveTrial || confirmedSupersede)

        return VStack(alignment: .leading, spacing: BehavioursDesign.s16) {
            Text("Freeze new protocol")
                .font(.system(size: 20, weight: .semibold))
                .foregroundStyle(BehavioursDesign.textPrimary)

            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                Text("Compound or behaviour")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                TextField("e.g. Magnesium Glycinate", text: $compoundDraft)
                    .font(.system(size: 16, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s12)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(BehavioursDesign.raised, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .accessibilityLabel("Compound or behaviour")
            }

            VStack(alignment: .leading, spacing: BehavioursDesign.s4) {
                Text("Hypothesis")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                TextField("e.g. Evening magnesium increases next-night HRV", text: $hypothesisDraft)
                    .font(.system(size: 16, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textPrimary)
                    .padding(.horizontal, BehavioursDesign.s12)
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .background(BehavioursDesign.raised, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .accessibilityLabel("Hypothesis")
            }

            HStack {
                Text("Daily amount")
                    .font(.system(size: 15, weight: .regular))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                Spacer()
                HStack(spacing: BehavioursDesign.s8) {
                    Button {
                        doseMgDraft = Swift.max(0, doseMgDraft - 25)
                    } label: {
                        Image(systemName: "minus")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(doseMgDraft > 0 ? BehavioursDesign.textPrimary : BehavioursDesign.textTertiary)
                            .frame(width: BehavioursDesign.minTapTarget, height: BehavioursDesign.minTapTarget)
                            .background(BehavioursDesign.raised, in: Circle())
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .disabled(doseMgDraft == 0)
                    .accessibilityLabel("Decrease daily amount")

                    Text(doseMgDraft == 0 ? "None" : "\(doseMgDraft) mg")
                        .font(.system(size: 17, weight: .semibold).monospacedDigit())
                        .foregroundStyle(BehavioursDesign.textPrimary)
                        .frame(minWidth: 72)
                        .multilineTextAlignment(.center)

                    Button {
                        doseMgDraft = Swift.min(2_000, doseMgDraft + 25)
                    } label: {
                        Image(systemName: "plus")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundStyle(BehavioursDesign.textPrimary)
                            .frame(width: BehavioursDesign.minTapTarget, height: BehavioursDesign.minTapTarget)
                            .background(BehavioursDesign.raised, in: Circle())
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .accessibilityLabel("Increase daily amount")
                }
            }

            VStack(alignment: .leading, spacing: BehavioursDesign.s8) {
                Text("Primary outcome")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(BehavioursDesign.textSecondary)
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: BehavioursDesign.s8) {
                        ForEach(Self.endpointOptions, id: \.self) { option in
                            let chosen = selectedMetricKey == option
                            Button {
                                selectedMetricKey = option
                            } label: {
                                Text(option)
                                    .font(.system(size: 14, weight: .medium))
                                    .foregroundStyle(BehavioursDesign.textPrimary)
                                    .padding(.horizontal, BehavioursDesign.s12)
                                    .frame(minHeight: BehavioursDesign.minTapTarget)
                                    .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                                    .overlay {
                                        if chosen {
                                            Capsule(style: .continuous).strokeBorder(BehavioursDesign.selectedRim, lineWidth: 1.25)
                                        }
                                    }
                            }
                            .buttonStyle(BehavioursPressButtonStyle())
                            .accessibilityAddTraits(chosen ? .isSelected : [])
                        }
                    }
                }
            }

            HStack(spacing: BehavioursDesign.s8) {
                ForEach(["Increase", "Decrease"], id: \.self) { dir in
                    let chosen = selectedDirection == dir
                    Button {
                        selectedDirection = dir
                    } label: {
                        Text(dir)
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(BehavioursDesign.textPrimary)
                            .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                            .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                            .overlay {
                                if chosen {
                                    Capsule(style: .continuous).strokeBorder(BehavioursDesign.selectedRim, lineWidth: 1.25)
                                }
                            }
                    }
                    .buttonStyle(BehavioursPressButtonStyle())
                    .accessibilityAddTraits(chosen ? .isSelected : [])
                }
            }

            if let currentRunning = runningTrials.first {
                Button {
                    confirmedSupersede.toggle()
                } label: {
                    HStack(spacing: BehavioursDesign.s12) {
                        Image(systemName: confirmedSupersede ? "checkmark.circle.fill" : "circle")
                            .font(.system(size: 18, weight: .medium))
                            .foregroundStyle(confirmedSupersede ? BehavioursDesign.good : BehavioursDesign.textSecondary)
                        Text("Close \(currentRunning.title) as inconclusive to start this trial")
                            .font(.system(size: 14, weight: .regular))
                            .foregroundStyle(BehavioursDesign.textSecondary)
                            .multilineTextAlignment(.leading)
                        Spacer()
                    }
                    .frame(minHeight: BehavioursDesign.minTapTarget)
                    .contentShape(Rectangle())
                }
                .buttonStyle(BehavioursPressButtonStyle())
            }

            if let formError {
                Text(formError)
                    .font(.system(size: 13, weight: .regular))
                    .foregroundStyle(BehavioursDesign.low)
            }

            HStack(spacing: BehavioursDesign.s8) {
                Button {
                    isCreatingTrial = false
                    formError = nil
                    emit(.cancel, entityId: nil, draftId: nil, operationId: "cancelSetup")
                } label: {
                    Text("Cancel")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(BehavioursDesign.textSecondary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(BehavioursDesign.raised, in: Capsule(style: .continuous))
                }
                .buttonStyle(BehavioursPressButtonStyle())

                Button {
                    guard canSubmit else {
                        formError = hasActiveTrial && !confirmedSupersede
                            ? "Confirm closing the running trial first."
                            : "Enter both a compound and a hypothesis."
                        return
                    }
                    let payload = "create:\(cleanCompound)|\(cleanHypothesis)|\(doseMgDraft)|\(selectedMetricKey)|\(selectedDirection)"
                    emit(.save, entityId: nil, draftId: payload, operationId: "create")
                    isCreatingTrial = false
                    formError = nil
                } label: {
                    Text("Freeze protocol")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundStyle(canSubmit ? BehavioursDesign.textPrimary : BehavioursDesign.textTertiary)
                        .frame(maxWidth: .infinity, minHeight: BehavioursDesign.minTapTarget)
                        .background(BehavioursDesign.pressed, in: Capsule(style: .continuous))
                        .overlay {
                            if canSubmit {
                                Capsule(style: .continuous).strokeBorder(BehavioursDesign.selectedRim, lineWidth: 1)
                            }
                        }
                }
                .buttonStyle(BehavioursPressButtonStyle())
                .accessibilityIdentifier("trials.freezeProtocol")
            }
        }
        .padding(BehavioursDesign.s16)
        .background(BehavioursDesign.sheet, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(BehavioursDesign.line, lineWidth: 1)
        )
        .accessibilityIdentifier("sheet.newNof1Trial")
    }

    // MARK: Related Section (`Programs`, `Behaviours`, `Doses`, `Food`, `Bloodwork`)

    private var relatedSection: some View {
        VStack(alignment: .leading, spacing: BehavioursDesign.s12) {
            BehavioursSectionHeading(title: "Related")

            VStack(alignment: .leading, spacing: 0) {
                relatedRow(title: "Programs", trailing: "Doses") {
                    emit(.selectItem, entityId: "programs", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedRow(title: "Behaviours", trailing: "Effect on nights") {
                    emit(.selectItem, entityId: "behaviourImpact", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedRow(title: "Food", trailing: "Journal") {
                    emit(.selectItem, entityId: "food", draftId: nil, operationId: nil)
                }
                BehavioursRowHairline()
                relatedRow(title: "Bloodwork", trailing: "Lab draws") {
                    emit(.selectItem, entityId: "bloodwork", draftId: nil, operationId: nil)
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

    // MARK: Helpers

    private func emit(_ action: PageAction, entityId: String?, draftId: String?, operationId: String?) {
        send(
            TrialsIntent(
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

    private static func classifyBucket(for rawPhase: String) -> TrialListItem.Bucket {
        let upper = rawPhase.trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        if upper == "HYPOTHESIS" {
            return .startingLater
        }
        if upper == "CONFIRMED" || upper == "NEGATIVE" || upper == "INCONCLUSIVE" || upper == "CONFOUNDED" {
            return .finished
        }
        return .running
    }

    private static func humanVerdictLabel(for rawPhase: String) -> String {
        switch rawPhase.trimmingCharacters(in: .whitespacesAndNewlines).uppercased() {
        case "CONFIRMED":
            return "Confirmed difference"
        case "NEGATIVE":
            return "Did not support the hypothesis"
        case "CONFOUNDED":
            return "No reliable conclusion"
        default:
            return "Inconclusive"
        }
    }
}
