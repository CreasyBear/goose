package com.noop.biohack.twin

import java.util.Locale
import kotlin.math.roundToInt

/**
 * `0 ms`, `0`-network deterministic TARS-calibrated telemetry quip compiler.
 *
 * Grounds every readout in live tabular (`tnum`, `Locale.US`) numbers and maps directly to a
 * native drill-down [QuipPortal]. Zero preachy wellness imperatives, 100% compliant with `C16`.
 */
object GooseQuipCompiler {

    fun compile(snap: GooseTwinSignalSnapshot, plan: TwinRenderPlan): TwinQuip {
        val hm = String.format(Locale.US, "%02d:%02d", snap.localMinuteOfDay / 60, snap.localMinuteOfDay % 60)
        val chargeInt = snap.chargePct?.takeIf { it.isFinite() }?.roundToInt()
        val activeTrial = snap.activeTrial?.takeIf { it.isInActiveInterventionPhase }

        if (snap.voiceRegister == TwinVoiceRegister.COBRA_CHICKEN_100) {
            val tag = chargeInt?.let { "$it%" } ?: snap.wearStatus.name
            val portal = if (plan.state == TwinStateId.OFF_WRIST) QuipPortal.NONE else QuipPortal.RECOVERY_DETAIL
            val badge = if (plan.state == TwinStateId.OFF_WRIST) null else "CHARGE ›"
            return TwinQuip("HONK. [$tag · $hm]", portal, badge)
        }

        return when {
            plan.state == TwinStateId.OFF_WRIST -> TwinQuip(
                text = selectVoice(
                    snap.voiceRegister,
                    tars = "Optical lock absent at $hm. Pond bank unattended; zero metrics fabricated.",
                    commander = "Optical contact open at $hm. Charge unscored.",
                    guardian = "Wrist contact open at $hm. Speciation state paused cleanly.",
                    braun = "OFF-WRIST · $hm · UNSCORED",
                ),
                portal = QuipPortal.NONE,
                portalBadgeLabel = null,
            )

            plan.hasConfounderStack && activeTrial != null -> {
                val confName = plan.detectedConfounderToFlag?.label ?: "Circadian excursion"
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "Trial ${activeTrial.trialId} goggles + $confName at $hm. Your 95% CI sends its regards.",
                        commander = "${activeTrial.trialId} confounder detected ($confName). Covariance flag ready.",
                        guardian = "${activeTrial.trialId} Day ${activeTrial.activeDayNumber}: $confName noted for bootstrap exclusion.",
                        braun = "${activeTrial.trialId} · CONFOUNDER: ${confName.uppercase(Locale.US)}",
                    ),
                    portal = if (plan.detectedConfounderToFlag != null) {
                        QuipPortal.FLAG_TRIAL_CONFOUNDER
                    } else {
                        QuipPortal.NOF1_LAB
                    },
                    portalBadgeLabel = if (plan.detectedConfounderToFlag != null) {
                        "FLAG CONFOUNDER ›"
                    } else {
                        "LAB ${activeTrial.trialId} ›"
                    },
                    actionableConfounder = plan.detectedConfounderToFlag,
                )
            }

            plan.state == TwinStateId.BATEMAN_WIRED_EYE -> {
                val mg = maxOf(snap.caffeineActiveNowMg, snap.caffeineAtBedtimeMg).roundToInt()
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "$mg mg caffeine active at $hm. Loaf deployed; left eye refuses to close.",
                        commander = "$mg mg systemic caffeine at $hm. Adenosine blockade active.",
                        guardian = "$mg mg caffeine residual at $hm. Slow-wave onset likely delayed.",
                        braun = "BATEMAN PK · $mg MG ACTIVE · $hm",
                    ),
                    portal = QuipPortal.PK_BODY_LOAD,
                    portalBadgeLabel = "PK CURVE ›",
                )
            }

            plan.state == TwinStateId.Z4_Z5_SPRINT -> {
                // Only quote a heart rate the strap actually streamed, and only claim Zone 4+ while it is at or above
                // the threshold (the state lingers through the exit sustain window, and a planned Z4 workout can
                // run below it).
                val bpm = snap.liveBpm
                val z4 = snap.z4ThresholdBpm
                val atZ4 = z4 != null && bpm != null && bpm >= z4
                TwinQuip(
                    text = when {
                        atZ4 -> selectVoice(
                            snap.voiceRegister,
                            tars = "$bpm bpm sustained (>= Z4 $z4 bpm). Aerodynamic neck posture engaged.",
                            commander = "$bpm bpm in Zone 4+. Holding threshold output.",
                            guardian = "$bpm bpm high-output bout. Threshold $z4 bpm exceeded.",
                            braun = "LIVE HR · $bpm BPM · Z4+",
                        )
                        bpm != null -> selectVoice(
                            snap.voiceRegister,
                            tars = "$bpm bpm · easing off. Aerodynamic neck posture relaxing.",
                            commander = "$bpm bpm · easing off.",
                            guardian = "$bpm bpm · easing off after a high-output bout.",
                            braun = "LIVE HR · $bpm BPM",
                        )
                        else -> selectVoice(
                            snap.voiceRegister,
                            tars = "Sprint state active at $hm; live HR feed offline.",
                            commander = "Zone 4+ effort at $hm. Live heart rate offline.",
                            guardian = "High-output bout at $hm. Live heart rate not streaming.",
                            braun = "Z4+ · $hm · NO LIVE HR",
                        )
                    },
                    portal = QuipPortal.STRAIN_DETAIL,
                    portalBadgeLabel = "STRAIN ›",
                )
            }

            plan.state == TwinStateId.BREATHWORK_FLOAT -> TwinQuip(
                text = selectVoice(
                    snap.voiceRegister,
                    tars = "0.1 Hz respiratory sinus arrhythmia engaged. Gravitational coupling optional.",
                    commander = "Resonance pacing active. Vagal tone stabilizing.",
                    guardian = "Long-exhale cadence active. Autonomic load settling.",
                    braun = "BREATHWORK · 0.1 HZ RESONANCE",
                ),
                portal = QuipPortal.RECOVERY_DETAIL,
                portalBadgeLabel = "HRV ›",
            )

            plan.sockets[SocketSlot.HEAD] == TwinPropId.MINING_HEADLAMP_0142 -> TwinQuip(
                text = selectVoice(
                    snap.voiceRegister,
                    tars = "$hm local. Headlamp lit; habitual midsleep anchor has filed an incident report.",
                    commander = "$hm local wake excursion. Circadian phase delayed.",
                    guardian = "$hm awake excursion logged. Circadian phase shifted.",
                    braun = "CIRCADIAN · $hm AWAKE EXCURSION",
                ),
                portal = QuipPortal.SLEEP_DETAIL,
                portalBadgeLabel = "SLEEP ›",
            )

            plan.state == TwinStateId.SLEEP_LOAF -> {
                val label = chargeInt?.let { "Charge $it%" } ?: "Rest window"
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "$label. Landing gear retracted into tactical loaf configuration.",
                        commander = "$label. Parasympathetic conservation active; strain ceiling low.",
                        guardian = "$label. Rest Mode loaf engaged; recovery protected.",
                        braun = "${label.uppercase(Locale.US)} · REST LOAF",
                    ),
                    portal = QuipPortal.RECOVERY_DETAIL,
                    portalBadgeLabel = "RECOVERY ›",
                )
            }

            plan.state == TwinStateId.POST_MEAL_PECK_GULP -> {
                val kcal = snap.lastMealKcal ?: 0
                val kcalPrefix = if (kcal > 0) "+$kcal kcal logged · " else ""
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "${kcalPrefix}visible sourdough bolus clearing esophagus at $hm.",
                        commander = "${kcalPrefix}post-prandial thermic window active at $hm.",
                        guardian = "${kcalPrefix}digestion window underway ahead of nocturnal RHR nadir.",
                        braun = "NUTRITION · ${if (kcal > 0) "$kcal KCAL · " else ""}$hm",
                    ),
                    portal = QuipPortal.FOOD_ENERGY,
                    portalBadgeLabel = "FOOD ›",
                )
            }

            plan.state == TwinStateId.SAILING_REGATTA || plan.backdrop == TwinBackdropId.OPEN_WATER_REGATTA -> {
                val acwrTxt = snap.sailingAcwr?.takeIf { it.isFinite() }?.let { String.format(Locale.US, "ACWR %.2f", it) }
                    ?: "${snap.sailingTackCountToday} tacks"
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "$acwrTxt on open water. Skipper visor privileges retained.",
                        commander = "Maritime telemetry logged ($acwrTxt). Isometric + tack load banked.",
                        guardian = "On-water session complete ($acwrTxt). Wind-sweat fluid load logged.",
                        braun = "SAILING · ${acwrTxt.uppercase(Locale.US)}",
                    ),
                    portal = QuipPortal.SAILING_TELEMETRY,
                    portalBadgeLabel = "SAILING ›",
                )
            }

            plan.state == TwinStateId.CAFFEINE_PEAK ||
                snap.caffeineActiveNowMg >= SchmittHysteresisResolver.PEAK_CAFF_ENTER_MG -> {
                val mg = snap.caffeineActiveNowMg.roundToInt()
                val bedMg = snap.caffeineAtBedtimeMg.roundToInt()
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "$mg mg caffeine circulating now (~$bedMg mg projected at bedtime). Bold kinetics.",
                        commander = "$mg mg systemic caffeine ($bedMg mg at bedtime).",
                        guardian = "$mg mg active caffeine; projects to $bedMg mg by lights-out.",
                        braun = "PK CAFFEINE · $mg MG NOW · $bedMg MG BED",
                    ),
                    portal = QuipPortal.PK_BODY_LOAD,
                    portalBadgeLabel = "PK CURVE ›",
                )
            }

            activeTrial != null -> TwinQuip(
                text = selectVoice(
                    snap.voiceRegister,
                    tars = "${activeTrial.trialId} (${activeTrial.compoundName}) Day ${activeTrial.activeDayNumber}. Polycarbonate goggles calibrated.",
                    commander = "${activeTrial.trialId} ${activeTrial.state.label} · Day ${activeTrial.activeDayNumber}.",
                    guardian = "${activeTrial.trialId} protocol steady on Day ${activeTrial.activeDayNumber}.",
                    braun = "${activeTrial.trialId} · ${activeTrial.state.label} D${activeTrial.activeDayNumber}",
                ),
                portal = QuipPortal.NOF1_LAB,
                portalBadgeLabel = "LAB ${activeTrial.trialId} ›",
            )

            else -> {
                val cStr = chargeInt?.let { "$it%" } ?: "—"
                val finiteHrv = snap.hrvRmssdMs?.takeIf { it.isFinite() }
                val finiteBase = snap.hrvBaseline7dMs?.takeIf { it.isFinite() }
                val hrvDelta = if (finiteHrv != null && finiteBase != null) {
                    val d = (finiteHrv - finiteBase).roundToInt()
                    val sign = if (d >= 0) "+" else ""
                    "HRV ${finiteHrv.roundToInt()} ms ($sign$d vs 7d)"
                } else {
                    "HRV ${finiteHrv?.roundToInt()?.let { "$it ms" } ?: "—"}"
                }
                TwinQuip(
                    text = selectVoice(
                        snap.voiceRegister,
                        tars = "Charge $cStr, $hrvDelta. Standing by for measured chaos.",
                        commander = "Charge $cStr · $hrvDelta. Systems nominal.",
                        guardian = "Charge $cStr · $hrvDelta. Autonomic baseline steady.",
                        braun = "CHARGE $cStr · ${hrvDelta.uppercase(Locale.US)}",
                    ),
                    portal = if (snap.hasUnseenCoachCue) QuipPortal.PRIVATE_COACH else QuipPortal.RECOVERY_DETAIL,
                    portalBadgeLabel = if (snap.hasUnseenCoachCue) "COACH ›" else "RECOVERY ›",
                )
            }
        }
    }

    private fun selectVoice(
        register: TwinVoiceRegister,
        tars: String,
        commander: String,
        guardian: String,
        braun: String,
    ): String = when (register) {
        TwinVoiceRegister.TARS_70_DEFAULT -> tars
        TwinVoiceRegister.COMMANDER -> commander
        TwinVoiceRegister.GUARDIAN -> guardian
        TwinVoiceRegister.BRAUN_INSTRUMENT_0 -> braun
        TwinVoiceRegister.COBRA_CHICKEN_100 -> tars
    }
}
