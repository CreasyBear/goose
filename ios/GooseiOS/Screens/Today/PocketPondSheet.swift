import GooseAppState
import GooseBiohack
import SwiftUI

/// The full-screen Pocket Pond: the living `GoosePondSceneView` stepped by `GoosePondWorldEngine` every 200 ms (once a
/// second under Low Power Mode) while it is on screen, the app is active and Reduce Motion is off, with landmark, cameo
/// and goose taps routed through the engine.
struct PocketPondSheet: View {
    @Environment(GooseAppModel.self) private var model
    @Environment(\.gooseTheme) private var theme
    @Environment(\.gooseSampleData) private var openSampleData
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.gooseLowPowerMode) private var lowPowerMode

    var body: some View {
        let twin = model.twin
        let tickPeriodMs = GoosePondTickRate.periodMs(running: scenePhase == .active && !reduceMotion, lowPower: lowPowerMode)
        // The HUD has its own band above the scene on a solid void, so at any text size it never overlaps the horizon, a
        // landmark or a sky sprite (D55-R2 A2/B9); the scene takes the height that is left.
        VStack(spacing: 0) {
            // It covers the shell and its mark, so it has one of its own.
            if let openSampleData {
                GooseChip(state: .sample) {
                    dismiss()
                    openSampleData()
                }
                .padding(.horizontal, GooseSpacing.pageEdge)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(theme.void)
            }
            // The heart rate is asked for at every draw, so an old one never stands. Sample data has no strap and shows none.
            TimelineView(.periodic(from: .now, by: 1)) { tick in
                PocketPondHud(state: twin.plan?.state, metrics: model.bundle?.today.metrics, isNight: twin.pond.isNight,
                              liveBpm: model.mode == .live ? model.strap?.live.heartRate(at: tick.date) : nil,
                              rebuildWords: model.bundle.flatMap { $0.rebuildWords(for: $0.today.dayIso) },
                              recoverySource: model.bundle.flatMap {
                                  $0.today.metrics.recoveryPct == nil ? $0.waitingWords($0.today.dayIso)
                                      : $0.scoreSourceWords(.recovery, on: $0.today.dayIso)
                              }) {
                    dismiss()
                }
            }
            .padding(.horizontal, GooseSpacing.pageEdge)
            .padding(.bottom, GooseSpacing.s8)
            .background(theme.void)
            GoosePondSceneView(model: twin.pond, sprites: model.sprites(theme), tiles: model.tiles(theme),
                               onGoosePoke: { twin.tapPondGoose().map(model.play) },
                               onLandmarkTap: { id in twin.tapPondLandmark(id).map(model.play) },
                               onCameoTap: { twin.tapPondCameo().map(model.play) })
                .accessibilityIdentifier("pond.scene")
        }
        .background(theme.void.ignoresSafeArea())
        .environment(\.gooseTheme, theme)
        .task(id: tickPeriodMs) {
            twin.pond.mono = model.prefs.monoTint
            if twin.pond.world == nil { twin.enterPond() }
            // Reduce Motion holds the goose where it stands: taps still work, the world does not wander.
            guard let tickPeriodMs else { return }
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(tickPeriodMs))
                guard !Task.isCancelled else { return }
                twin.pondTick()
            }
        }
    }
}

/// `GoosePondStatusBar` (GoosePondHud.kt): the goose's mood and the numbers that set it, each captioned, with Close on
/// its own trailing edge. At accessibility sizes Close takes its own row above the readout, so they never collide.
private struct PocketPondHud: View {
    let state: TwinStateId?
    let metrics: GooseDayMetrics?
    let isNight: Bool
    let liveBpm: Int?
    var rebuildWords: String? = nil
    var recoverySource: String? = nil
    let onClose: () -> Void

    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let close = GooseOrb(model: OrbSpec(kind: .action, glyph: .close, action: CoreAction("pond.close", "Close"))) { _ in onClose() }
        Group {
            if typeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: 0) {
                    HStack { Spacer(); close }
                    readout
                }
            } else {
                HStack(alignment: .top, spacing: GooseSpacing.s16) {
                    readout.padding(.top, GooseSpacing.s12)
                    Spacer(minLength: 0)
                    close
                }
            }
        }
    }

    private var readout: some View {
        GooseSurface(tier: .slab, wash: .none, cornerMark: false, cornerRadius: GooseRadius.compactCard) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                Text("\(Self.mood(state)) · \(isNight ? "Night" : "Day")").gooseType(.labelMedium, color: .contentPrimary)
                GooseFlowLayout(spacing: GooseSpacing.s16) {
                    metric(GooseGlossary.recovery, GooseFormat.number(metrics?.recoveryPct).map { "\($0)%" })
                    metric(GooseGlossary.hrv, GooseFormat.number(metrics?.hrvMs).map { "\($0) ms" })
                    metric(GooseGlossary.sleep, GooseFormat.hoursMinutes(metrics?.sleepMinutes))
                    if let liveBpm { metric("Heart rate", "\(liveBpm) bpm").accessibilityIdentifier("pond.liveHeart") }
                }
                if let recoverySource {
                    Text("\(GooseGlossary.recovery) · \(recoverySource)").gooseType(.caption, color: .contentSecondary)
                }
                GooseRebuildLine(words: rebuildWords)
            }
            .padding(.horizontal, GooseSpacing.s12)
            .padding(.vertical, GooseSpacing.s8)
        }
        // The readout sits over the scene, so it stops at AX1; Close keeps the full size for its target.
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("pond.hud")
    }

    private func metric(_ label: String, _ value: String?) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: GooseSpacing.s4) {
            Text(label).gooseType(.coordinate, color: .contentTertiary)
            Text(value ?? "—").gooseType(.tabularSmall, color: value == nil ? .contentTertiary : .contentPrimary)
        }
    }

    /// The status bar's mood words (GoosePondHud.kt `GoosePondStatusBar`).
    static func mood(_ state: TwinStateId?) -> String {
        switch state {
        case .offWrist: "Off wrist"
        case .z4Z5Sprint: "Sprinting"
        case .breathworkFloat: "Floating"
        case .sailingRegatta: "Sailing"
        case .batemanWiredEye: "Wide awake"
        case .sleepLoaf: "Sleepy"
        case .postMealPeckGulp: "Well fed"
        case .caffeinePeak: "Caffeinated"
        case .idlePerch, nil: "Perched"
        }
    }
}
