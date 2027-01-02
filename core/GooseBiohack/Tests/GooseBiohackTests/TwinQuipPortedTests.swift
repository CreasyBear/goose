import Foundation
@testable import GooseBiohack
import Testing

// Port of `biohack-core/src/test/.../twin/GooseQuipCompilerTest.kt`. The Kotlin "German default locale" case has no
// Swift analogue (no ambient locale is read); it is kept as a fixed-format check.

let c16BannedCopy = [#"\btap\s+to\b"#, #"stage\s+totals\s+stored\s+without"#, #"stored\s+locally\s+only"#, #"zero\s+cloud\s+upload"#,
                     #"prioritize\s+rest\s+and\s+monitor\s+next\s+overnight\s+reading"#, #"\bscrub\s+trace\b"#, #"sync\s+your\s+strap"#,
                     #"wear\s+and\s+sync"#].map { JavaRegex($0, ignoreCase: true) }
private let preachyCopy = c16BannedCopy + [#"\byou\s+should\b"#, #"\bmake\s+sure\b"#, #"\bprioritize\b"#, #"\brecommended\b"#,
                                           #"\bdon't\s+forget\b"#].map { JavaRegex($0, ignoreCase: true) }

private func plan(_ state: TwinStateId, backdrop: TwinBackdropId = .dayCove, sockets: [SocketSlot: TwinPropId] = [:],
                  confounder: ConfounderType? = nil, stack: Bool = false) -> TwinRenderPlan {
    TwinRenderPlan(state: state, species: .starterGoose, loop: .idlePerch, backdrop: backdrop, framePeriodMs: 0, sockets: sockets,
                   signalAccent: .noneCopperOnly, detectedConfounderToFlag: confounder, hasConfounderStack: stack, piezoCueOnTransition: nil)
}

@Test func cartesianSweepAcrossAll9StatesAnd5VoiceRegistersPassesC16ZeroPreachyCopyGuard() throws {
    let trial = TwinTrialContext(trialId: "T-104", compoundName: "Mg L-Threonate", state: .activeStack, activeDayNumber: 8)
    var compiled = 0
    var offenders: [String] = []
    for state in TwinStateId.allCases {
        for voice in TwinVoiceRegister.allCases {
            for trialMode in 0...2 {
                for caffMg in [0.0, 140.0] {
                    for sockets in [[:], [SocketSlot.head: TwinPropId.miningHeadlamp0142]] {
                        let snap = try GooseTwinSignalSnapshot(
                            monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-01",
                            localMinuteOfDay: sockets[.head] == .miningHeadlamp0142 ? 102 : (state == .batemanWiredEye ? 1350 : 720),
                            wearStatus: state == .offWrist ? .offWrist : .scored, chargePct: state == .sleepLoaf ? 28.0 : 84.2,
                            hrvRmssdMs: 74, hrvBaseline7dMs: 68, liveBpm: state == .z4Z5Sprint ? 168 : 64, caffeineActiveNowMg: caffMg,
                            caffeineAtBedtimeMg: caffMg > 0 ? 42 : 0, lastMealEpochSec: 1_799_999_000, lastMealKcal: 640,
                            sailingTackCountToday: 14, sailingAcwr: 1.14, activeTrial: trialMode == 0 ? nil : trial,
                            hasUnseenCoachCue: trialMode == 1, voiceRegister: voice)
                        let quip = GooseQuipCompiler.compile(snap, plan(state, backdrop: state == .sailingRegatta ? .openWaterRegatta : .dayCove,
                                                                         sockets: sockets, confounder: trialMode == 2 ? .alcohol : nil,
                                                                         stack: trialMode == 2))
                        compiled += 1
                        if quip.text.isKotlinBlankUTF16 || preachyCopy.contains(where: { $0.containsMatch(in: quip.text) }) {
                            offenders.append("\(state)/\(voice): \(quip.text)")
                        }
                    }
                }
            }
        }
    }
    #expect(compiled == 540)
    #expect(offenders.isEmpty, "\(offenders)")
}

@Test func quipsUseLocaleUsTabularFormatting() throws {
    let snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-01", localMinuteOfDay: 855,
                                           chargePct: 84.2, hrvRmssdMs: 74, hrvBaseline7dMs: 68, caffeineActiveNowMg: 184.6,
                                           caffeineAtBedtimeMg: 38.4, sailingAcwr: 1.14)
    let sail = GooseQuipCompiler.compile(snap, plan(.sailingRegatta, backdrop: .openWaterRegatta))
    #expect(sail.text.contains("ACWR 1.14") && sail.portal == .sailingTelemetry)
    let caff = GooseQuipCompiler.compile(snap, plan(.caffeinePeak))
    #expect(caff.text.contains("185 mg") && caff.portal == .pkBodyLoad)
    var idleSnap = snap
    idleSnap.caffeineActiveNowMg = 0
    let idle = GooseQuipCompiler.compile(idleSnap, plan(.idlePerch))
    #expect(idle.text.contains("Charge 84%") && idle.text.contains("+6 vs 7d"), "\(idle.text)")
}

@Test func confounderQuipRoutesToOneTapFlagTrialConfounderPortalAndOffWristRefusesMetrics() throws {
    var snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-01", localMinuteOfDay: 1350,
                                           ethanolActiveDuringSleep: true,
                                           activeTrial: TwinTrialContext(trialId: "T-104", compoundName: "Mg L-Threonate", state: .activeStack,
                                                                         activeDayNumber: 10))
    let quip = GooseQuipCompiler.compile(snap, GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan)
    #expect(quip.portal == .flagTrialConfounder && quip.actionableConfounder == .alcohol)
    #expect(quip.text.contains("T-104") && quip.text.contains("Alcohol"))
    snap.wearStatus = .offWrist
    snap.chargePct = nil
    let off = GooseQuipCompiler.compile(snap, GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan)
    #expect(off.portal == QuipPortal.none && off.portalBadgeLabel == nil && off.text.contains("zero metrics fabricated"))
}

@Test func nonFiniteMetricsFailClosedAndNonActiveTrialsDoNotEmitGoggleQuip() throws {
    var snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-01", localMinuteOfDay: 720,
                                           chargePct: .nan, hrvRmssdMs: .nan, hrvBaseline7dMs: .infinity, sailingTackCountToday: 11,
                                           sailingAcwr: .infinity,
                                           activeTrial: TwinTrialContext(trialId: "T-105", compoundName: "Glycine", state: .hypothesis, activeDayNumber: 1))
    let idlePlan = GooseTwinStateMachine.evaluate(TwinMachineMemory(), snap).plan
    let idle = GooseQuipCompiler.compile(snap, idlePlan)
    #expect(idle.text.contains("Charge —") && idle.text.contains("HRV —") && !idle.text.contains("goggles"), "\(idle.text)")
    #expect(idle.portal == .recoveryDetail)
    snap.chargePct = .infinity
    snap.sailingActiveNow = true
    var sailPlan = idlePlan
    sailPlan.state = .sailingRegatta
    sailPlan.backdrop = .openWaterRegatta
    let sail = GooseQuipCompiler.compile(snap, sailPlan)
    #expect(sail.text.contains("11 tacks") && !sail.text.contains("Infinity") && !sail.text.contains("NaN") && !sail.text.contains("2147483647"))
}

@Test func sprintQuipWithoutLiveHeartRateNeverQuotesTheZ4ThresholdAsAReading() throws {
    let bpmQuote = JavaRegex(#"\d+\s*bpm"#, ignoreCase: true)
    for voice in TwinVoiceRegister.allCases where voice != .cobraChicken100 {
        var snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-07",
                                               localMinuteOfDay: 3 * 60 + 17, z4ThresholdBpm: 150, voiceRegister: voice)
        let quip = GooseQuipCompiler.compile(snap, plan(.z4Z5Sprint))
        #expect(!bpmQuote.containsMatch(in: quip.text) && !quip.text.contains("150"), "\(voice): \(quip.text)")
        snap.liveBpm = 168
        #expect(GooseQuipCompiler.compile(snap, plan(.z4Z5Sprint)).text.contains("168"), "\(voice)")
    }
}

@Test func sprintQuipBelowTheThresholdReportsTheLiveBpmWithoutClaimingZone4() throws {
    for voice in TwinVoiceRegister.allCases where voice != .cobraChicken100 {
        let snap = try GooseTwinSignalSnapshot(monotonicElapsedMs: 0, wallEpochSec: 1_800_000_000, civilDateIso: "2026-12-07",
                                               localMinuteOfDay: 18 * 60, liveBpm: 147, z4ThresholdBpm: 152, voiceRegister: voice)
        let text = GooseQuipCompiler.compile(snap, plan(.z4Z5Sprint)).text
        #expect(text.contains("147"), "\(voice): \(text)")
        #expect(["exceeded", ">=", "Z4+", "Zone 4+", "152"].filter { text.contains($0) }.isEmpty, "\(voice): \(text)")
    }
}
