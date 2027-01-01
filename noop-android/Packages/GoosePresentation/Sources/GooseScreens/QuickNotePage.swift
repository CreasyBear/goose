import SwiftUI
import GooseDesignSystem
import GooseScreenInterfaces

// MARK: - Screen 20: Quick Note Composer (`DC-P3FBW-008`, `DC-P3FBW-067`)

/// Renders the Design B Quick Note sheet directly over `GooseDesignSystem` and `GooseScreenInterfaces`.
@MainActor
public func quickNotePage(_ state: QuickNoteState, send: @escaping (QuickNoteIntent) -> Void) -> some View {
    QuickNotePageView(state: state, send: send)
}

private struct QuickNotePageView: View {
    let state: QuickNoteState
    let send: (QuickNoteIntent) -> Void

    @State private var draftNote: String = ""
    @Environment(\.colorSchemeContrast) private var contrast

    private var unusedFragments: [String] {
        state.missingReasons.compactMap { reason in
            reason.hasPrefix("unused:") ? String(reason.dropFirst("unused:".count)) : nil
        }
    }

    private var guidanceReasons: [String] {
        state.missingReasons.compactMap { reason in
            switch reason {
            case "ambiguous_dose_amount":
                return "Include the dose amount and unit before logging."
            case "unrecognized_note":
                return "Nothing recognised yet. Name a food with kcal or a dose with mg or µg."
            case "attachment_requires_review":
                return "Check the items read from your attachment before logging."
            default:
                return nil
            }
        }
    }

    private var parsedCount: Int {
        state.itemIds.count
    }

    private var isPastDay: Bool {
        state.missingReasons.contains("past_day") || state.source == "past_day"
    }

    private var commitLabel: String {
        guard state.canSubmit && parsedCount > 0 else {
            return "Enter what you took or ate"
        }
        let doseCount = state.itemKinds.filter { $0 == "dose" }.count
        let mealCount = state.itemKinds.filter { $0 == "meal" }.count
        if doseCount == parsedCount {
            return parsedCount == 1 ? "Log 1 dose" : "Log \(parsedCount) doses"
        }
        if mealCount == parsedCount {
            return parsedCount == 1 ? "Log 1 meal" : "Log \(parsedCount) meals"
        }
        return "Log \(parsedCount) entries"
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("Quick note")
                    .font(FoodType.pageTitle)
                    .tracking(-0.56)
                    .foregroundStyle(FoodTokens.textPrimary)
                Spacer()
                Button {
                    emit(.cancel)
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Close")
                .accessibilityIdentifier("composer.cancel")
            }
            .padding(.horizontal, 20)
            .padding(.top, 12)
            .padding(.bottom, 8)

            ScrollView(.vertical, showsIndicators: false) {
                VStack(alignment: .leading, spacing: 32) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("What you took, ate or did")
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))

                        TextField(
                            "120 mg caffeine and Greek yoghurt",
                            text: Binding(
                                get: { draftNote },
                                set: { updated in
                                    draftNote = updated
                                    if updated != state.note {
                                        emit(.edit, draftId: updated)
                                    }
                                }
                            ),
                            axis: .vertical
                        )
                        .font(FoodType.rowTitle)
                        .foregroundStyle(FoodTokens.textPrimary)
                        .lineLimit(3...6)
                        .padding(16)
                        .frame(minHeight: 88, maxHeight: 160, alignment: .topLeading)
                        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(FoodTokens.page))
                        .accessibilityIdentifier("composer.input")
                    }

                    if parsedCount > 0 {
                        VStack(alignment: .leading, spacing: 8) {
                            FoodSectionHeader(title: "Goose read", count: parsedCount)
                            VStack(spacing: 0) {
                                ForEach(0..<parsedCount, id: \.self) { index in
                                    if index > 0 { FoodHairline(onSheet: true) }
                                    parsedRow(at: index)
                                }
                            }
                        }
                        .accessibilityIdentifier("composer.previewWell")
                    } else if !guidanceReasons.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(guidanceReasons, id: \.self) { line in
                                Text(line)
                                    .font(FoodType.body)
                                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            }
                        }
                        .accessibilityIdentifier("composer.previewWell")
                    }

                    if !unusedFragments.isEmpty {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Not used")
                                .font(FoodType.rowTitle)
                                .foregroundStyle(FoodTokens.textPrimary)
                            ForEach(unusedFragments, id: \.self) { fragment in
                                Text("“\(fragment)”")
                                    .font(FoodType.body)
                                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                            }
                        }
                    }

                    VStack(spacing: 0) {
                        FoodListRow(
                            title: "Speak instead",
                            onSheet: true,
                            onTap: { emit(.start, entityId: "voice") }
                        )
                        FoodHairline(onSheet: true)
                        FoodListRow(
                            title: "Photo of a meal or a label",
                            onSheet: true,
                            onTap: { emit(.start, entityId: "photo") }
                        )
                    }
                }
                .padding(.horizontal, 20)
                .padding(.top, 12)
                .padding(.bottom, 32)
            }

            footerSection
        }
        .background(FoodTokens.sheet.ignoresSafeArea())
        .accessibilityIdentifier("sheet.conciergeComposer")
        .onAppear {
            draftNote = state.note
        }
    }

    private func parsedRow(at index: Int) -> some View {
        let itemId = state.itemIds[index]
        let kind = index < state.itemKinds.count ? state.itemKinds[index] : "meal"
        let evidence = index < state.evidenceLabels.count ? state.evidenceLabels[index] : itemId
        let dotColor = kind == "dose" ? FoodTokens.compoundAmber : FoodTokens.nowBeam

        return HStack(alignment: .center, spacing: 12) {
            Circle()
                .fill(dotColor)
                .frame(width: 8, height: 8)
            VStack(alignment: .leading, spacing: 4) {
                Text(evidence)
                    .font(FoodType.rowTitle)
                    .foregroundStyle(FoodTokens.textPrimary)
                    .fixedSize(horizontal: false, vertical: true)
                Text(kind == "dose" ? "Oral, tap to adjust route, site or vial" : "Meal, tap to adjust portion")
                    .font(FoodType.detail)
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
            }
            Spacer(minLength: 8)
            Button {
                emit(.delete, entityId: itemId)
            } label: {
                Image(systemName: "xmark")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    .frame(width: 44, height: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Remove \(evidence)")
        }
        .frame(minHeight: 64)
        .contentShape(Rectangle())
        .onTapGesture {
            emit(.selectItem, entityId: itemId)
        }
    }

    private var footerSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            FoodHairline(onSheet: true)

            if !state.evidenceLabels.isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(state.evidenceLabels, id: \.self) { label in
                        Text(label)
                            .font(FoodType.detail)
                            .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                    }
                    Text(isPastDay ? "Saved on \(FoodTextFormat.shortDate(state.dayISO))" : "Taken now")
                        .font(FoodType.detail)
                        .foregroundStyle(FoodTokens.textSecondary(highContrast: contrast == .increased))
                }
            }

            HStack(spacing: 16) {
                FoodCapsuleButton(
                    title: "Change",
                    kind: .secondary
                ) {
                    emit(.edit, entityId: "focus_input")
                }
                FoodCapsuleButton(
                    title: commitLabel,
                    kind: .main,
                    enabled: state.canSubmit && parsedCount > 0,
                    accessibilityId: "composer.commit"
                ) {
                    emit(.confirm, draftId: state.draftId ?? draftNote)
                }
            }
        }
        .padding(.horizontal, 20)
        .padding(.top, 8)
        .padding(.bottom, 16)
        .background(FoodTokens.sheet)
    }

    private func emit(_ action: PageAction, entityId: String? = nil, draftId: String? = nil) {
        send(
            QuickNoteIntent(
                action: action,
                generation: state.generation,
                dayISO: state.dayISO,
                entityId: entityId,
                selectedEpochSec: nil,
                draftId: draftId ?? state.draftId,
                operationId: nil
            )
        )
    }
}
