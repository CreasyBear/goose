import GooseAppState
import GooseBiohack
import SwiftUI

/// Bloodwork × Exposure: each biomarker across its last two draws, with the exact draw dates, the reference band,
/// the signed change, and the compound and program exposure that ran between the two draws (Core's
/// `BiomarkerBridge` interval pairing plus every program whose window overlaps the interval). Read-only; the vault owns
/// the panels. Observational wording unless an N-of-1 trial says otherwise.
struct BloodworkReading: Sendable, Identifiable {
    /// Display values carry two decimals through the Int64 scale engine.
    static let scaleFactor = 100.0

    let summary: BiomarkerIntervalSummary
    let programs: [ProgramRollupSnapshot]
    /// Qualitative draw text (e.g., `"Negative"` for `hla_b27`) when `value` is `nil` / non-finite.
    let qualitativeValueText: String?
    let bandV4: BiomarkerBandV4
    var id: String { "\(summary.markerKey)|\(summary.latestDate)" }

    init(summary: BiomarkerIntervalSummary, history: TrendsHistory) {
        self.summary = summary
        programs = history.programs(overlapping: summary.previousDate, summary.latestDate)
        let lower = summary.latestBand.lowercased()
        if lower == "qualitative" || !summary.latestValue.isFinite {
            qualitativeValueText = summary.latestValue.isFinite ? nil : "Qualitative"
            bandV4 = .qualitative
        } else {
            qualitativeValueText = nil
            bandV4 = BiomarkerBand(rawValue: summary.latestBand).map(BiomarkerBandV4.init) ?? .standard
        }
    }

    init(draw: BiomarkerDrawPointV4, programs: [ProgramRollupSnapshot] = []) {
        let isQualitative = draw.band == .qualitative || draw.value == nil
        self.summary = BiomarkerIntervalSummary(
            markerKey: draw.markerKey,
            displayName: draw.displayName,
            unit: draw.unit,
            latestDate: draw.date,
            latestValue: draw.value ?? .nan,
            latestBand: draw.band.rawValue,
            previousDate: draw.previousDate,
            previousValue: nil,
            absoluteDelta: draw.absoluteDelta,
            percentDelta: draw.percentDelta,
            provenanceNote: draw.previousDate == nil ? "Single draw · no prior interval" : "Changed over interval — observational"
        )
        self.programs = programs
        self.qualitativeValueText = isQualitative ? (draw.valueText ?? "Qualitative") : nil
        self.bandV4 = draw.band
    }

    var isQualitative: Bool { bandV4 == .qualitative || !summary.latestValue.isFinite }
    var hasInterval: Bool { !isQualitative && summary.previousDate != nil && summary.absoluteDelta != nil }
    var spec: BiomarkerSpec? { BiomarkerVault.specFor(summary.markerKey) }
    var reference: ReferenceRange? { spec?.standardBand }

    static func value(_ v: Double?) -> String? {
        guard let v, v.isFinite else { return nil }
        return GooseFormat.number(v, digits: abs(v) >= 100 ? 0 : (abs(v) >= 10 ? 1 : 2))
    }

    /// `1 Dec 2025 → 1 Mar 2026`, or the one date of a single baseline panel.
    var datesText: String {
        let latest = GooseFormat.isoDay(summary.latestDate)
        return summary.previousDate.map { "\(GooseFormat.isoDay($0)) → \(latest)" } ?? latest
    }

    var valuesText: String {
        if isQualitative { return qualitativeValueText ?? "Qualitative" }
        let latest = Self.value(summary.latestValue) ?? GooseFormat.missing
        guard let prev = Self.value(summary.previousValue) else {
            return summary.unit.isEmpty ? latest : "\(latest) \(summary.unit)"
        }
        return "\(prev) → \(latest) \(summary.unit)"
    }

    var latestReadoutText: String {
        if isQualitative { return qualitativeValueText ?? "Qualitative" }
        let latest = Self.value(summary.latestValue) ?? GooseFormat.missing
        return summary.unit.isEmpty ? latest : "\(latest) \(summary.unit)"
    }

    /// `-0.30 % (-5.3%)`, or `—` with a single draw: a change needs two (never collapsed to `0`).
    var deltaText: String {
        if isQualitative { return qualitativeValueText ?? "Qualitative" }
        guard let abs = summary.absoluteDelta, abs.isFinite, let text = GooseFormat.signed(abs, digits: 2) else {
            return GooseFormat.missing
        }
        let pct = GooseFormat.signed(summary.percentDelta, digits: 1).map { " (\($0)%)" } ?? ""
        return "\(text) \(summary.unit)\(pct)"
    }

    var bandText: String {
        switch bandV4 {
        case .optimal: "Optimal"
        case .standard: "In reference range"
        case .outOfRange: "Out of range"
        case .qualitative: "Qualitative"
        }
    }

    var bulletStatus: GooseBloodworkBulletSpec.Status {
        switch bandV4 {
        case .optimal: .optimal
        case .standard: .standard
        case .outOfRange: .outOfRange
        case .qualitative: .qualitative
        }
    }

    /// Core-21 reference-band bullet gauge (`nil` track fraction for qualitative markers).
    var bulletSpec: GooseBloodworkBulletSpec {
        if isQualitative {
            return GooseBloodworkBulletSpec(
                label: summary.displayName,
                valueText: qualitativeValueText ?? "Qualitative",
                status: .qualitative,
                fraction: nil
            )
        }
        var frac: Double?
        var optRange: ClosedRange<Double> = 0.32...0.72
        if let ref = reference,
           let lo = ref.min ?? ref.max.map({ $0 * 0.5 }),
           let hi = ref.max ?? ref.min.map({ $0 * 1.5 }),
           hi > lo, summary.latestValue.isFinite {
            let pad = (hi - lo) * 0.25
            let dMin = lo - pad
            let dSpan = (hi + pad) - dMin
            if dSpan > 0 {
                frac = (summary.latestValue - dMin) / dSpan
                if let opt = spec?.optimalBand {
                    let oLo = max(dMin, opt.min ?? lo)
                    let oHi = min(hi + pad, opt.max ?? hi)
                    if oHi > oLo {
                        optRange = ((oLo - dMin) / dSpan)...((oHi - dMin) / dSpan)
                    }
                }
            }
        }
        return GooseBloodworkBulletSpec(
            label: summary.displayName,
            valueText: latestReadoutText,
            status: bulletStatus,
            fraction: frac,
            optimalRange: optRange
        )
    }

    var referenceText: String? { reference.map { "Reference \($0.format(summary.unit))" } }

    /// Exposure between the two draws: the linked compound with its mean dose and adherence, then every program that
    /// overlapped the interval. Empty when nothing was logged in it.
    var exposureBadges: [String] {
        var out: [String] = []
        if let cid = summary.linkedCompoundId {
            var parts = [GooseAppModel.compoundShortName(cid)]
            // In the compound's own unit, as the formatter writes an amount. Nothing when no dose could be added up.
            if let dose = summary.meanDailyDoseCanonical, let unit = summary.meanDailyDoseUnit {
                parts.append("\(GooseFormatter.level(dose, unit: unit, estimated: false).text)/day avg")
            }
            if let left = summary.dosesLeftOut { parts.append(left.text) }
            if let adh = summary.intervalAdherencePct.flatMap({ GooseFormat.number($0) }) { parts.append("\(adh)% adherence") }
            out.append(parts.joined(separator: " · "))
        }
        for program in programs { out.append("\(program.title) · from \(GooseFormat.isoDay(program.startDayIso))") }
        for id in summary.activeProgramIds where !programs.contains(where: { $0.programId == id }) { out.append(id) }
        return out
    }

    /// A read-only reference gauge: the reference band padded by a quarter of its width each side, latest value lit.
    var scale: ScaleSpec? {
        guard let ref = reference, let lo = ref.min ?? ref.max.map({ $0 * 0.5 }), let hi = ref.max ?? ref.min.map({ $0 * 1.5 }),
              hi > lo, summary.latestValue.isFinite else { return nil }
        let pad = (hi - lo) * 0.25
        let f = Self.scaleFactor
        let unit = summary.unit
        return ScaleSpec(mode: .vernierBar, min: Int64(((lo - pad) * f).rounded()), max: Int64(((hi + pad) * f).rounded()),
                         value: Int64((summary.latestValue * f).rounded()), step: 1, showsFine: false, unit: unit,
                         enabled: false, action: CoreAction("bloodwork.\(summary.markerKey)", "\(summary.displayName) reference band",
                                                            enabled: false),
                         feedback: false, format: { BloodworkReading.value(Double($0) / BloodworkReading.scaleFactor) ?? "" })
    }
}

struct BloodworkExposureCard: View {
    let readings: [BloodworkReading]
    var onOpenVault: (() -> Void)?

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            HStack {
                GooseNumeral(value: "Bloodwork", unit: nil,
                             type: .cardTitle(primary: "Bloodwork",
                                              secondary: readings.first.map { GooseFormat.isoDay($0.summary.latestDate) } ?? ""),
                             spoken: "Bloodwork")
                Spacer()
                if let onOpenVault {
                    Button("Vault", action: onOpenVault)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(theme.color(.signalLabActive))
                        .frame(minWidth: GooseSpacing.touchTarget, minHeight: GooseSpacing.touchTarget)
                        .buttonStyle(GoosePressButtonStyle())
                        .accessibilityIdentifier("trends.bloodwork.vault")
                }
            }
            if readings.isEmpty {
                GooseState(model: StateSpec(
                    kind: .statusBanner(.calibration),
                    message: "Lab draws",
                    compact: true,
                    calibration: CoreCalibrationProgress(current: 0, required: 2, isMet: false, labelKind: .labDraws)
                )) { _ in }
            }
            ForEach(readings) { reading in
                GooseSurface(tier: .slab, wash: .none, cornerMark: false) {
                    row(reading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(GooseSpacing.s16)
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("bloodwork.\(reading.summary.markerKey)")
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("trends.bloodwork")
    }

    private func row(_ reading: BloodworkReading) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            GooseBloodworkBulletView(spec: reading.bulletSpec)
            HStack(alignment: .firstTextBaseline) {
                Text(reading.datesText).gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                Spacer(minLength: GooseSpacing.s8)
                if reading.hasInterval {
                    Text(reading.deltaText).gooseType(.tabularSmall, color: .contentPrimary).lineLimit(1).minimumScaleFactor(0.75)
                } else if !reading.isQualitative {
                    Text("First draw")
                        .font(.caption2.weight(.medium))
                        .foregroundStyle(theme.color(.contentTertiary))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Capsule().fill(theme.color(.surfaceDockActive)))
                }
            }
            if !reading.isQualitative {
                Text("\(reading.valuesText) · \(reading.bandText)").gooseType(.coordinate, color: .contentSecondary).monospacedDigit()
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let ref = reading.referenceText {
                Text(ref).gooseType(.coordinate, color: .contentTertiary).monospacedDigit()
            }
            let badges = reading.exposureBadges
            if badges.isEmpty {
                Text("No logged exposure").gooseType(.coordinate, color: .contentTertiary)
            } else {
                TrendsFlowLayout(spacing: 6) {
                    ForEach(badges, id: \.self) { badge in
                        Text(badge).font(.caption2.weight(.semibold).monospacedDigit())
                            .foregroundStyle(theme.color(.contentPrimary))
                            .padding(.horizontal, 8).padding(.vertical, 4)
                            .background(Capsule().fill(theme.color(.surfaceDockActive)))
                            .fixedSize()
                    }
                }
            }
            Text(reading.summary.provenanceNote).gooseType(.coordinate, color: .contentTertiary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}
