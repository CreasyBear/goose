// `twin/GooseQuipCompiler.kt`: the deterministic, offline telemetry quip. Every number is a live reading formatted as
// Kotlin `Locale.US` does, and every quip maps to a drill-down `QuipPortal`.

enum GooseQuipCompiler {
    static func compile(_ snap: GooseTwinSignalSnapshot, _ plan: TwinRenderPlan) -> TwinQuip {
        let m = snap.localMinuteOfDay
        let hm = "\(pad2(m / 60)):\(pad2(m % 60))"
        let chargeInt = snap.chargePct.flatMap { $0.isFinite ? $0.kotlinRoundToInt : nil }
        let activeTrial = snap.activeTrial.flatMap { $0.isInActiveInterventionPhase ? $0 : nil }
        let voice = snap.voiceRegister

        if voice == .cobraChicken100 {
            let tag = chargeInt.map { "\($0)%" } ?? snap.wearStatus.rawValue
            let offWrist = plan.state == .offWrist
            return TwinQuip("HONK. [\(tag) · \(hm)]", offWrist ? .none : .recoveryDetail, offWrist ? nil : "CHARGE ›")
        }

        if plan.state == .offWrist {
            return TwinQuip(select(voice,
                                   tars: "Optical lock absent at \(hm). Pond bank unattended; zero metrics fabricated.",
                                   commander: "Optical contact open at \(hm). Charge unscored.",
                                   guardian: "Wrist contact open at \(hm). Speciation state paused cleanly.",
                                   braun: "OFF-WRIST · \(hm) · UNSCORED"), .none, nil)
        }

        if plan.hasConfounderStack, let trial = activeTrial {
            let flag = plan.detectedConfounderToFlag
            let confName = flag?.label ?? "Circadian excursion"
            let id = trial.trialId
            return TwinQuip(select(voice,
                                   tars: "Trial \(id) goggles + \(confName) at \(hm). Your 95% CI sends its regards.",
                                   commander: "\(id) confounder detected (\(confName)). Covariance flag ready.",
                                   guardian: "\(id) Day \(trial.activeDayNumber): \(confName) noted for bootstrap exclusion.",
                                   braun: "\(id) · CONFOUNDER: \(confName.uppercasedUS)"),
                            flag != nil ? .flagTrialConfounder : .nof1Lab, flag != nil ? "FLAG CONFOUNDER ›" : "LAB \(id) ›",
                            actionableConfounder: flag)
        }

        if plan.state == .batemanWiredEye {
            let mg = kotlinMax(snap.caffeineActiveNowMg, snap.caffeineAtBedtimeMg).kotlinRoundToInt
            return TwinQuip(select(voice,
                                   tars: "\(mg) mg caffeine active at \(hm). Loaf deployed; left eye refuses to close.",
                                   commander: "\(mg) mg systemic caffeine at \(hm). Adenosine blockade active.",
                                   guardian: "\(mg) mg caffeine residual at \(hm). Slow-wave onset likely delayed.",
                                   braun: "BATEMAN PK · \(mg) MG ACTIVE · \(hm)"), .pkBodyLoad, "PK CURVE ›")
        }

        if plan.state == .z4Z5Sprint {
            // Quote only a streamed heart rate, and claim Zone 4+ only at or above the threshold.
            let text: String
            if let bpm = snap.liveBpm, let z4 = snap.z4ThresholdBpm, bpm >= z4 {
                text = select(voice, tars: "\(bpm) bpm sustained (>= Z4 \(z4) bpm). Aerodynamic neck posture engaged.",
                              commander: "\(bpm) bpm in Zone 4+. Holding threshold output.",
                              guardian: "\(bpm) bpm high-output bout. Threshold \(z4) bpm exceeded.",
                              braun: "LIVE HR · \(bpm) BPM · Z4+")
            } else if let bpm = snap.liveBpm {
                text = select(voice, tars: "\(bpm) bpm · easing off. Aerodynamic neck posture relaxing.",
                              commander: "\(bpm) bpm · easing off.",
                              guardian: "\(bpm) bpm · easing off after a high-output bout.",
                              braun: "LIVE HR · \(bpm) BPM")
            } else {
                text = select(voice, tars: "Sprint state active at \(hm); live HR feed offline.",
                              commander: "Zone 4+ effort at \(hm). Live heart rate offline.",
                              guardian: "High-output bout at \(hm). Live heart rate not streaming.",
                              braun: "Z4+ · \(hm) · NO LIVE HR")
            }
            return TwinQuip(text, .strainDetail, "STRAIN ›")
        }

        if plan.state == .breathworkFloat {
            return TwinQuip(select(voice,
                                   tars: "0.1 Hz respiratory sinus arrhythmia engaged. Gravitational coupling optional.",
                                   commander: "Resonance pacing active. Vagal tone stabilizing.",
                                   guardian: "Long-exhale cadence active. Autonomic load settling.",
                                   braun: "BREATHWORK · 0.1 HZ RESONANCE"), .recoveryDetail, "HRV ›")
        }

        if plan.sockets[.head] == .miningHeadlamp0142 {
            return TwinQuip(select(voice,
                                   tars: "\(hm) local. Headlamp lit; habitual midsleep anchor has filed an incident report.",
                                   commander: "\(hm) local wake excursion. Circadian phase delayed.",
                                   guardian: "\(hm) awake excursion logged. Circadian phase shifted.",
                                   braun: "CIRCADIAN · \(hm) AWAKE EXCURSION"), .sleepDetail, "SLEEP ›")
        }

        if plan.state == .sleepLoaf {
            let label = chargeInt.map { "Charge \($0)%" } ?? "Rest window"
            return TwinQuip(select(voice,
                                   tars: "\(label). Landing gear retracted into tactical loaf configuration.",
                                   commander: "\(label). Parasympathetic conservation active; strain ceiling low.",
                                   guardian: "\(label). Rest Mode loaf engaged; recovery protected.",
                                   braun: "\(label.uppercasedUS) · REST LOAF"), .recoveryDetail, "RECOVERY ›")
        }

        if plan.state == .postMealPeckGulp {
            let kcal = snap.lastMealKcal ?? 0
            let kcalPrefix = kcal > 0 ? "+\(kcal) kcal logged · " : ""
            return TwinQuip(select(voice,
                                   tars: "\(kcalPrefix)visible sourdough bolus clearing esophagus at \(hm).",
                                   commander: "\(kcalPrefix)post-prandial thermic window active at \(hm).",
                                   guardian: "\(kcalPrefix)digestion window underway ahead of nocturnal RHR nadir.",
                                   braun: "NUTRITION · \(kcal > 0 ? "\(kcal) KCAL · " : "")\(hm)"), .foodEnergy, "FOOD ›")
        }

        if plan.state == .sailingRegatta || plan.backdrop == .openWaterRegatta {
            let acwrTxt = snap.sailingAcwr.flatMap { $0.isFinite ? "ACWR \(javaFormatFixed($0, 2))" : nil }
                ?? "\(snap.sailingTackCountToday) tacks"
            return TwinQuip(select(voice,
                                   tars: "\(acwrTxt) on open water. Skipper visor privileges retained.",
                                   commander: "Maritime telemetry logged (\(acwrTxt)). Isometric + tack load banked.",
                                   guardian: "On-water session complete (\(acwrTxt)). Wind-sweat fluid load logged.",
                                   braun: "SAILING · \(acwrTxt.uppercasedUS)"), .sailingTelemetry, "SAILING ›")
        }

        if plan.state == .caffeinePeak || snap.caffeineActiveNowMg >= SchmittHysteresisResolver.peakCaffEnterMg {
            let mg = snap.caffeineActiveNowMg.kotlinRoundToInt
            let bedMg = snap.caffeineAtBedtimeMg.kotlinRoundToInt
            return TwinQuip(select(voice,
                                   tars: "\(mg) mg caffeine circulating now (~\(bedMg) mg projected at bedtime). Bold kinetics.",
                                   commander: "\(mg) mg systemic caffeine (\(bedMg) mg at bedtime).",
                                   guardian: "\(mg) mg active caffeine; projects to \(bedMg) mg by lights-out.",
                                   braun: "PK CAFFEINE · \(mg) MG NOW · \(bedMg) MG BED"), .pkBodyLoad, "PK CURVE ›")
        }

        if let trial = activeTrial {
            let id = trial.trialId, day = trial.activeDayNumber
            return TwinQuip(select(voice,
                                   tars: "\(id) (\(trial.compoundName)) Day \(day). Polycarbonate goggles calibrated.",
                                   commander: "\(id) \(trial.state.label) · Day \(day).",
                                   guardian: "\(id) protocol steady on Day \(day).",
                                   braun: "\(id) · \(trial.state.label) D\(day)"), .nof1Lab, "LAB \(id) ›")
        }

        let cStr = chargeInt.map { "\($0)%" } ?? "—"
        let finiteHrv = snap.hrvRmssdMs.flatMap { $0.isFinite ? $0 : nil }
        let finiteBase = snap.hrvBaseline7dMs.flatMap { $0.isFinite ? $0 : nil }
        let hrvDelta: String
        if let finiteHrv, let finiteBase {
            let d = (finiteHrv - finiteBase).kotlinRoundToInt
            hrvDelta = "HRV \(finiteHrv.kotlinRoundToInt) ms (\(d >= 0 ? "+" : "")\(d) vs 7d)"
        } else {
            hrvDelta = "HRV \(finiteHrv.map { "\($0.kotlinRoundToInt) ms" } ?? "—")"
        }
        return TwinQuip(select(voice,
                               tars: "Charge \(cStr), \(hrvDelta). Standing by for measured chaos.",
                               commander: "Charge \(cStr) · \(hrvDelta). Systems nominal.",
                               guardian: "Charge \(cStr) · \(hrvDelta). Autonomic baseline steady.",
                               braun: "CHARGE \(cStr) · \(hrvDelta.uppercasedUS)"),
                        snap.hasUnseenCoachCue ? .privateCoach : .recoveryDetail, snap.hasUnseenCoachCue ? "COACH ›" : "RECOVERY ›")
    }

    /// Kotlin `%02d` for a non-negative value; a negative one keeps Java's sign-then-pad (`-5` -> `-5`).
    private static func pad2(_ v: Int) -> String { v >= 0 && v < 10 ? "0\(v)" : "\(v)" }

    private static func select(_ register: TwinVoiceRegister, tars: String, commander: String, guardian: String, braun: String) -> String {
        switch register {
        case .tars70Default, .cobraChicken100: tars
        case .commander: commander
        case .guardian: guardian
        case .braunInstrument0: braun
        }
    }
}
