import Foundation
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseAppState

@Suite struct GooseCore14TokenTests {
    @Test func colorsAndHighContrastMatchCore14() {
        let tokens = GooseColorRoles.dark
        let palette: [(GoosePrimitive, GooseColorRole, String)] = [
            (.coreRimTop, .coreRimTop, "#FFFFFF2A"),
            (.coreRimBottom, .coreRimBottom, "#FFFFFF14"),
            (.coreRimStrong, .coreRimStrong, "#FFFFFF66"),
            (.coreRimOrb, .coreRimOrb, "#FFFFFF28"),
            (.coreGlass, .coreGlass, "#141923"),
            (.coreField, .coreField, "#0C1017"),
            (.coreRecess, .coreRecess, "#040507"),
            (.coreTitleTail, .coreTitleTail, "#8C96A8"),
            (.coreMeta, .coreMeta, "#A6B0C1"),
            (.coreMark, .coreMark, "#8591A4"),
            (.coreNeedle, .coreNeedle, "#FF453A"),
            (.coreVeil, .coreVeil, "#03040666"),
            (.coreScrim, .coreScrim, "#0304069E"),
            (.coreSwitchWell, .coreSwitchWell, "#252D3B"),
            (.coreBadge, .coreBadge, "#193531"),
        ]
        for (primitive, role, hex) in palette {
            #expect(primitive.color.hex == hex)
            #expect(tokens[role].hex == hex)
        }
        #expect(tokens.coreIndex.hex == "#FFDA69")
        #expect(tokens.coreFocus.hex == "#6CCBE0")
        #expect(tokens.coreDanger.hex == "#F27FA3")
        #expect(tokens.coreDivider.hex == "#FFFFFF19")
        #expect(tokens.coreDivider == tokens.borderGraticuleFaint)

        for pureOled in [false, true] {
            let base = tokens.resolved(pureOled: pureOled, highContrast: false)
            let contrast = tokens.resolved(pureOled: pureOled, highContrast: true)
            #expect(contrast.coreRimTop.hex == "#FFFFFF66")
            #expect(contrast.coreRimBottom.hex == "#FFFFFF66")
            #expect(contrast.coreRimOrb.hex == "#FFFFFF66")
            #expect(contrast.coreTitleTail.hex == "#C0C4CB")
            #expect(contrast.coreMeta.hex == "#D3DCE8")
            #expect(contrast.coreMark.hex == "#D9DEE9")
            #expect(contrast.surfaceCanvas == base.surfaceCanvas)
            #expect(contrast.coreScrim == base.coreScrim)
        }
    }

    @MainActor
    @Test func savedDoseSentenceWrapsAtNarrowWidth() throws {
        // Measure just the saved line. A field's minimum height can hide a second line on macOS.
        // GooseHeroCaptureUITests exercises Dynamic Type and the actual pinned footer on iOS.
        func render(_ compound: String, width: CGFloat) throws -> CGImage {
            let dose = GooseSavedDose(amount: GooseFormatter.amount(400, unit: .mg), compound: compound, route: .oral)
            let lines = GooseFormatter.savedSentence([dose], takenAt: nil, zone: .utc, today: PkLocalDate(epochSec: 0, zone: .utc))
            let line = try #require(lines.first)
            #expect(line.contains(compound))
            let text = Text(verbatim: line)
                .font(.system(size: CGFloat(GooseTypeRole.detail.spec.size)))
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, CGFloat(GooseSpacing.pageMargin))
                .frame(width: width)
            return try #require(ImageRenderer(content: text).cgImage)
        }

        let compound = "Magnesium Bisglycinate Chelate"
        let wide = try render(compound, width: 390)
        let narrow = try render(compound, width: 320)
        let short = try render("Magnesium", width: 320)
        #expect(wide.width == 390)
        #expect(narrow.width == 320)
        #expect(short.width == 320)
        #expect(wide.height == short.height)
        #expect(narrow.height > wide.height)
    }

    @Test func validAmountWritesOnceAndBlankAmountDoesNotWrite() async throws {
        let nowSec: Int64 = 1_766_200_000
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nowSec })
        let caffeine = PkCompoundCatalog.caffeine
        func log(_ text: String, at seconds: Int64) async throws -> Bool {
            guard let quantity = DoseAmountEntry(text: text, unit: .mg).quantity else { return false }
            let draft = PendingDoseDraft(requestId: "core14-\(seconds)", compoundId: caffeine.id, compoundName: caffeine.name,
                                         amount: .known(value: quantity.amount, unit: quantity.unit),
                                         route: .oral, formulation: .immediateRelease)
            let nowMs = seconds * 1_000
            let commit = try PendingDoseCommit.make(draft, lots: [], nowMs: nowMs, zone: .utc).get()
            try await store.logDose(commit.event(tapMs: nowMs))
            return true
        }

        let committed = try await log("200", at: nowSec)
        #expect(committed)
        let saved = try await store.listAllDoses()
        #expect(saved.count == 1)
        #expect(saved.first?.compoundId == caffeine.id)
        #expect(saved.first?.doseMg == 200)
        let rejected = try await log("", at: nowSec + 60)
        #expect(!rejected)
        #expect(try await store.listAllDoses() == saved)
    }

    @Test func spacingRadiusAndMotionMatchCore14() {
        // Primary CTA, iOS close orb, and numeric input field meet the >= 44 pt interactive hit floor.
        #expect(CGFloat(GooseSpacing.coreCTA) >= 44)
        #expect(CGFloat(GooseSpacing.coreOrbIOS) >= 44)
        #expect(CGFloat(GooseSpacing.coreField) >= 44)
        #expect(GooseSpacing.corePreview == 112)
        #expect(GooseSpacing.coreBentoGap == 9)
        #expect(GooseRadius.coreSlab == 24)
        #expect(GooseRadius.coreField == 16)

        // Deterministic transition clock: standard motion eases monotonically and settles to identity,
        // while reduced motion suppresses intermediate deck scale (stays 1.0) and preserves destination/draft state.
        let draftBefore = Core14TransitionState(destination: "quickLog", compoundId: "caffeine", amountText: "200")
        for step in [0.0, 0.25, 0.5, 0.75, 1.0] {
            let standard = Core14TransitionState.scrub(draftBefore, progress: step, reduceMotion: false)
            let reduced = Core14TransitionState.scrub(draftBefore, progress: step, reduceMotion: true)
            #expect(reduced.scale == 1.0)
            #expect(reduced.translationY == 0)
            #expect(reduced.destination == draftBefore.destination)
            #expect(reduced.amountText == draftBefore.amountText)
            if step > 0 && step < 1 {
                #expect(standard.scale < 1.0 && standard.scale >= GooseMotionTokens.coreDeckScale)
                #expect(standard.translationY > 0 && standard.translationY < Double(GooseSpacing.coreShift))
            }
        }
        let settledStandard = Core14TransitionState.scrub(draftBefore, progress: 1.0, reduceMotion: false)
        let settledReduced = Core14TransitionState.scrub(draftBefore, progress: 1.0, reduceMotion: true)
        #expect(settledStandard == settledReduced)
        #expect(settledStandard.scale == 1.0 && settledStandard.translationY == 0 && settledStandard.scrimAlpha == GooseMotionTokens.coreScrimAlpha)
    }

    @Test func allEighteenContrastPairsMeetTheirFloors() {
        let tokens = GooseColorRoles.dark
        let contrast = tokens.resolved(pureOled: false, highContrast: true)
        let oled = tokens.resolved(pureOled: true, highContrast: false)
        let lavenderPeak = composite(tokens.signalSleep, over: tokens.surfaceSlab, alpha: GooseMotionTokens.coreActiveAlpha)
        let heroPeak = composite(tokens.signalRecoveryHigh, over: tokens.surfaceInstrument, alpha: GooseMotionTokens.coreHeroAlpha)
        #expect(lavenderPeak.hex == "#252A3A")
        #expect(heroPeak.hex == "#1E3931")

        let pairs: [(String, ContrastPair)] = [
            ("Primary / elevated", .init(tokens.contentPrimary, tokens.surfaceElevated, floor: 4.5)),
            ("Title tail / elevated", .init(tokens.coreTitleTail, tokens.surfaceElevated, floor: 4.5)),
            ("Title tail / lavender peak", .init(tokens.coreTitleTail, lavenderPeak, floor: 4.5)),
            ("Meta / hero peak", .init(tokens.coreMeta, heroPeak, floor: 4.5)),
            ("High contrast tail / slab", .init(contrast.coreTitleTail, tokens.surfaceSlab, floor: 4.5)),
            ("Matrix / OLED", .init(tokens.contentPrimary, oled.surfaceCanvas, floor: 4.5)),
            ("Glass ink / glass", .init(tokens.contentPrimary, tokens.coreGlass, floor: 4.5)),
            ("Primary ink / CTA", .init(tokens.surfaceInstrument, tokens.surfaceActionPrimary, floor: 4.5)),
            ("Error / elevated", .init(tokens.coreDanger, tokens.surfaceElevated, floor: 4.5)),
            ("Destructive ink", .init(tokens.surfaceInstrument, tokens.coreDanger, floor: 4.5)),
            ("Switch on", .init(tokens.surfaceInstrument, tokens.signalRecoveryHigh, floor: 8)),
            ("Switch off", .init(tokens.contentPrimary, tokens.coreSwitchWell, floor: 8)),
            ("Needle / recess", .init(tokens.coreNeedle, tokens.coreRecess, floor: 3)),
            ("Needle / elevated", .init(tokens.coreNeedle, tokens.surfaceElevated, floor: 3)),
            ("Index / slab", .init(tokens.coreIndex, tokens.surfaceSlab, floor: 3)),
            ("Selection / elevated", .init(tokens.coreMark, tokens.surfaceElevated, floor: 3)),
            ("Focus / field", .init(tokens.coreFocus, tokens.coreField, floor: 3)),
            ("LED / slab", .init(tokens.signalRecoveryHigh, tokens.surfaceSlab, floor: 3)),
        ]
        #expect(pairs.count == 18)
        for (name, pair) in pairs {
            #expect(pair.passes, "\(name): \(pair.ratio) < \(pair.floor)")
        }
    }

    @Test func contrastCheckerRejectsSyntheticLowContrastText() {
        let pair = ContrastPair(RGBA8(0x5E6673FF), GooseColorRoles.dark.surfaceElevated, floor: 4.5)
        #expect(abs(pair.ratio - 2.95) < 0.005)
        #expect(!pair.passes)
    }
}

private struct ContrastPair {
    let foreground: RGBA8
    let ground: RGBA8
    let floor: Double

    init(_ foreground: RGBA8, _ ground: RGBA8, floor: Double) {
        self.foreground = foreground
        self.ground = ground
        self.floor = floor
    }

    var ratio: Double {
        let a = luminance(foreground)
        let b = luminance(ground)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    var passes: Bool { ratio >= floor }
}

private func luminance(_ color: RGBA8) -> Double {
    func linear(_ channel: UInt8) -> Double {
        let srgb = Double(channel) / 255
        return srgb <= 0.04045 ? srgb / 12.92 : pow((srgb + 0.055) / 1.055, 2.4)
    }
    return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
}

private func composite(_ wash: RGBA8, over ground: RGBA8, alpha: Double) -> RGBA8 {
    func channel(_ foreground: UInt8, _ background: UInt8) -> UInt32 {
        UInt32((Double(foreground) * alpha + Double(background) * (1 - alpha)).rounded())
    }
    let r = channel(wash.red, ground.red)
    let g = channel(wash.green, ground.green)
    let b = channel(wash.blue, ground.blue)
    return RGBA8((r << 24) | (g << 16) | (b << 8) | 255)
}

private struct Core14TransitionState: Equatable {
    let destination: String
    let compoundId: String
    let amountText: String
    var scale: Double = 1.0
    var translationY: Double = 0.0
    var scrimAlpha: Double = GooseMotionTokens.coreScrimAlpha

    static func scrub(_ initial: Core14TransitionState, progress: Double, reduceMotion: Bool) -> Core14TransitionState {
        let clamped = min(max(progress, 0.0), 1.0)
        if reduceMotion {
            return Core14TransitionState(
                destination: initial.destination,
                compoundId: initial.compoundId,
                amountText: initial.amountText,
                scale: 1.0,
                translationY: 0.0,
                scrimAlpha: GooseMotionTokens.coreScrimAlpha
            )
        }
        let eased = evaluateBezier(GooseMotionTokens.coreDeck.easing, t: clamped)
        let minScale = GooseMotionTokens.coreDeckScale
        return Core14TransitionState(
            destination: initial.destination,
            compoundId: initial.compoundId,
            amountText: initial.amountText,
            scale: minScale + (1.0 - minScale) * eased,
            translationY: Double(GooseSpacing.coreShift) * (1.0 - eased),
            scrimAlpha: GooseMotionTokens.coreScrimAlpha * eased
        )
    }

    private static func evaluateBezier(_ bezier: GooseCubicBezier, t: Double) -> Double {
        let u = 1.0 - t
        return 3.0 * u * u * t * bezier.y1 + 3.0 * u * t * t * bezier.y2 + t * t * t
    }
}
