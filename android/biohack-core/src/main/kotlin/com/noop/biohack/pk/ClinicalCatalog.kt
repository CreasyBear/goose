// Generated from Tools/compounds.json by tools/gen_compounds_swift.py. Do not edit.
package com.noop.biohack.pk

object ClinicalCatalog : ClinicalProfiles() {
    const val RESOURCE_PATH = "com/noop/biohack/pk/compounds.json"
    const val CATALOG_FORMAT = 1

    val CAFFEINE = PkCompoundSpec(
        id = "caffeine",
        name = "Caffeine",
        category = PkCompoundCategory.NUTRITION_TIMING,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(100.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 5.5,
            timeToPeakHours = 0.75,
            bioavailability = 0.99,
            fedEffect = FedEffectSpec(
                tmaxMultiplier = 2.0,
                lagHours = 0.25,
                note = "Recent meal slows gastric emptying, delaying peak concentration while conserving total exposure.",
            ),
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Nehlig A. Pharmacol Rev. 2018;70(2):384-411; Blanchard & Sawers. Eur J Clin Pharmacol. 1983;24:93-98; PubChem CID 2519",
            halfLifeRangeHours = 2.5..10.0,
            tmaxRangeHours = 0.25..2.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "CYP1A2 substrate (~95%): tobacco smoking induces clearance; oral estrogens, pregnancy, and fluvoxamine slow clearance. Bedtime caution 50 mg, high risk 100 mg; elevates sleep latency and suppresses slow-wave sleep.",
        aliases = setOf(),
        titrationCadence = listOf(),
        bedtimeCautionCanonicalMg = 50.0,
        bedtimeHighRiskCanonicalMg = 100.0,
        clearanceThresholdCanonical = 50.0,
    )

    val ETHANOL = PkCompoundSpec(
        id = "ethanol",
        name = "Ethanol (Alcohol)",
        category = PkCompoundCategory.NUTRITION_TIMING,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(14.0, DoseUnit.G),
        model = KineticModel.SaturableEthanol(
            zeroOrderBetaGdLPerHour = 0.015,
            holfordVmaxGramsPerHourAt70Kg = 8.5,
            michaelisKmGdL = 0.009,
            clearThresholdGdL = 0.005,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Holford NHG. Clin Pharmacokinet. 1987;13(5):273-292; Jones AW. Forensic Sci Rev. 2011;23(2):91-136",
            tmaxRangeHours = 0.3..1.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "No half-life. Hepatic ADH saturates at low BAC (Km ~0.009 g/dL); zero-order beta ~0.015 g/dL/h and Vmax ~8.5 g/h/70 kg. Elevates nocturnal RHR, delays RHR nadir, and suppresses REM and HRV. Population estimate — not a sobriety or driving test.",
        aliases = setOf("alcohol"),
        titrationCadence = listOf(),
    )

    val ELECTROLYTES_SODIUM = PkCompoundSpec(
        id = "electrolytes_sodium",
        name = "Electrolytes (Na+)",
        category = PkCompoundCategory.NUTRITION_TIMING,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(500.0, DoseUnit.MG),
        model = KineticModel.HomeostaticIntake(
            linkedTelemetry = "SailingTelemetryEngine.estimatedSodiumLossMg",
            refusalReason = "Serum sodium is tightly clamped by renal excretion and sweat balance; no acute plasma exponential decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Sawka MN et al. Med Sci Sports Exerc (ACSM). 2007;39(2):377-390",
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Homeostatically clamped by renal excretion and sweat loss. Tracked as cumulative daily intake alongside sweat sodium telemetry.",
        aliases = setOf("electrolytes", "sodium"),
        titrationCadence = listOf(),
    )

    val SEMAGLUTIDE_SC = PkCompoundSpec(
        id = "semaglutide_sc",
        name = "Semaglutide (SC Weekly)",
        category = PkCompoundCategory.GLP1_INCRETIN,
        defaultRoute = Route.SUBCUTANEOUS,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(0.5, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 168.0,
            timeToPeakHours = 48.0,
            bioavailability = 0.89,
            typicalIntervalHours = 168.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.FDA_DAILYMED,
            citation = "FDA DailyMed — Ozempic & Wegovy (semaglutide injection) Prescribing Information §12.2, §12.3",
            halfLifeRangeHours = 156.0..180.0,
            tmaxRangeHours = 24.0..72.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Steady state in 4–5 weeks (accumulation ~2.0x); washout ~5 weeks (37 d). Label mean RHR +1–4 bpm (individual titration shifts commonly +3–8 bpm). Delays gastric emptying during peak window (0–72 h post-injection).",
        aliases = setOf("ozempic", "semaglutide", "wegovy"),
        titrationCadence = listOf(TitrationStep(
                stepIndex = 0,
                doseQuantity = DoseQuantity(0.25, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "0.25 mg weekly",
            ), TitrationStep(
                stepIndex = 1,
                doseQuantity = DoseQuantity(0.5, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "0.5 mg weekly",
            ), TitrationStep(
                stepIndex = 2,
                doseQuantity = DoseQuantity(1.0, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "1.0 mg weekly",
            ), TitrationStep(
                stepIndex = 3,
                doseQuantity = DoseQuantity(1.7, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "1.7 mg weekly",
            ), TitrationStep(
                stepIndex = 4,
                doseQuantity = DoseQuantity(2.4, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "2.4 mg weekly",
            )),
    )

    val SEMAGLUTIDE_ORAL = PkCompoundSpec(
        id = "semaglutide_oral",
        name = "Semaglutide (Oral Daily)",
        category = PkCompoundCategory.GLP1_INCRETIN,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(3.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 168.0,
            timeToPeakHours = 1.0,
            bioavailability = 0.008,
            typicalIntervalHours = 24.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.FDA_DAILYMED,
            citation = "FDA DailyMed — Rybelsus (semaglutide tablets) Prescribing Information §2.1, §12.3",
            halfLifeRangeHours = 156.0..180.0,
            tmaxRangeHours = 0.5..1.5,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Steady state in 4–5 weeks; washout ~5 weeks. Food or beverages within 30 minutes markedly reduce oral SNAC absorption (flag meal proximity qualitatively). Label mean RHR +1–4 bpm; delays gastric emptying.",
        aliases = setOf("rybelsus"),
        titrationCadence = listOf(TitrationStep(
                stepIndex = 0,
                doseQuantity = DoseQuantity(3.0, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 30,
                label = "3 mg daily",
            ), TitrationStep(
                stepIndex = 1,
                doseQuantity = DoseQuantity(7.0, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 30,
                label = "7 mg daily",
            ), TitrationStep(
                stepIndex = 2,
                doseQuantity = DoseQuantity(14.0, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 30,
                label = "14 mg daily",
            )),
    )

    val TIRZEPATIDE_SC = PkCompoundSpec(
        id = "tirzepatide_sc",
        name = "Tirzepatide (SC Weekly)",
        category = PkCompoundCategory.GLP1_INCRETIN,
        defaultRoute = Route.SUBCUTANEOUS,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(2.5, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 120.0,
            timeToPeakHours = 24.0,
            bioavailability = 0.8,
            typicalIntervalHours = 168.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.FDA_DAILYMED,
            citation = "FDA DailyMed — Mounjaro & Zepbound (tirzepatide injection) Prescribing Information §12.2, §12.3",
            halfLifeRangeHours = 110.0..130.0,
            tmaxRangeHours = 8.0..72.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Dual GIP/GLP-1 agonist. Steady state in ~4 weeks (accumulation ~1.61x); washout ~26 d. Label mean RHR +1–4 bpm with dose-dependent transient elevations after titration steps. Delays gastric emptying most strongly after initial and step-up doses.",
        aliases = setOf("mounjaro", "tirzepatide", "zepbound"),
        titrationCadence = listOf(TitrationStep(
                stepIndex = 0,
                doseQuantity = DoseQuantity(2.5, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "2.5 mg weekly",
            ), TitrationStep(
                stepIndex = 1,
                doseQuantity = DoseQuantity(5.0, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "5.0 mg weekly",
            ), TitrationStep(
                stepIndex = 2,
                doseQuantity = DoseQuantity(7.5, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "7.5 mg weekly",
            ), TitrationStep(
                stepIndex = 3,
                doseQuantity = DoseQuantity(10.0, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "10.0 mg weekly",
            ), TitrationStep(
                stepIndex = 4,
                doseQuantity = DoseQuantity(12.5, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "12.5 mg weekly",
            ), TitrationStep(
                stepIndex = 5,
                doseQuantity = DoseQuantity(15.0, DoseUnit.MG),
                intervalHours = 168.0,
                durationDays = 28,
                label = "15.0 mg weekly",
            )),
    )

    val LIRAGLUTIDE_SC = PkCompoundSpec(
        id = "liraglutide_sc",
        name = "Liraglutide (SC Daily)",
        category = PkCompoundCategory.GLP1_INCRETIN,
        defaultRoute = Route.SUBCUTANEOUS,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(1.8, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 13.0,
            timeToPeakHours = 10.0,
            bioavailability = 0.55,
            typicalIntervalHours = 24.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.FDA_DAILYMED,
            citation = "FDA DailyMed — Victoza & Saxenda (liraglutide injection) Prescribing Information §12.2, §12.3",
            halfLifeRangeHours = 11.0..15.0,
            tmaxRangeHours = 8.0..12.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Steady state in ~3–4 days (accumulation ~1.39x); washout ~4 d. Label mean RHR +2–3 bpm; delays gastric emptying.",
        aliases = setOf("liraglutide", "saxenda", "victoza"),
        titrationCadence = listOf(TitrationStep(
                stepIndex = 0,
                doseQuantity = DoseQuantity(0.6, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 7,
                label = "0.6 mg daily",
            ), TitrationStep(
                stepIndex = 1,
                doseQuantity = DoseQuantity(1.2, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 7,
                label = "1.2 mg daily",
            ), TitrationStep(
                stepIndex = 2,
                doseQuantity = DoseQuantity(1.8, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 7,
                label = "1.8 mg daily",
            ), TitrationStep(
                stepIndex = 3,
                doseQuantity = DoseQuantity(3.0, DoseUnit.MG),
                intervalHours = 24.0,
                durationDays = 7,
                label = "3.0 mg daily",
            )),
    )

    val L_THEANINE = PkCompoundSpec(
        id = "l_theanine",
        name = "L-Theanine",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(200.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 1.1,
            timeToPeakHours = 0.75,
            bioavailability = 1.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "van der Pijl PC et al. Nutr Res. 2010;30(12):811-815; Scheid L et al. J Nutr. 2012;142(12):2091-2096",
            halfLifeRangeHours = 0.9..1.25,
            tmaxRangeHours = 0.5..0.85,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Rapidly absorbed and hydrolyzed to glutamic acid and ethylamine; short ~1 h systemic half-life window.",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val MAGNESIUM_GLYCINATE = PkCompoundSpec(
        id = "magnesium_glycinate",
        name = "Magnesium Bisglycinate",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(200.0, DoseUnit.MG),
        model = KineticModel.HomeostaticIntake(
            absorptionWindowHours = 1.5..3.0,
            refusalReason = "Serum magnesium is clamped by 95–99% renal reabsorption; fractional GI uptake declines with large boluses. Shown as intake and 1.5–3 h GI absorption window rather than plasma decay.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Schuchardt JP, Hahn A. Curr Nutr Food Sci. 2017;13(4):260-278; Blancquaert L et al. Nutrients. 2019;11(7):1663",
            tmaxRangeHours = 1.5..3.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "No plasma exponential decay curve. Tracked as elemental intake plus 1.5–3 h GI absorption window.",
        aliases = setOf("magnesium_bisglycinate"),
        titrationCadence = listOf(),
    )

    val MAGNESIUM_L_THREONATE = PkCompoundSpec(
        id = "magnesium_l_threonate",
        name = "Magnesium L-Threonate",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(144.0, DoseUnit.MG),
        model = KineticModel.HomeostaticIntake(
            absorptionWindowHours = 1.5..3.0,
            refusalReason = "Serum magnesium is clamped by renal homeostasis; no acute plasma exponential decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Schuchardt JP, Hahn A. Curr Nutr Food Sci. 2017;13(4):260-278",
            tmaxRangeHours = 1.5..3.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "No plasma exponential decay curve. Shares renal homeostasis boundary with magnesium bisglycinate; preserves legacy stack ID.",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val MELATONIN_IR = PkCompoundSpec(
        id = "melatonin_ir",
        name = "Melatonin (IR)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(0.3, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 0.75,
            timeToPeakHours = 0.5,
            bioavailability = 0.15,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Harpsoe NG et al. Eur J Clin Pharmacol. 2015;71(8):901-909; PubChem CID 896",
            halfLifeRangeHours = 0.65..1.0,
            tmaxRangeHours = 0.33..1.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Extensive hepatic first-pass metabolism (CYP1A2); rapid clearance (<5% remaining by ~3.5 h). Low physiological quantities clear cleanly before morning waking.",
        aliases = setOf("melatonin"),
        titrationCadence = listOf(),
    )

    val MELATONIN_ER = PkCompoundSpec(
        id = "melatonin_er",
        name = "Melatonin (ER / Bimodal)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.EXTENDED_BIMODAL,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(2.0, DoseUnit.MG),
        model = KineticModel.BimodalRelease(
            halfLifeHours = 0.75,
            irTimeToPeakHours = 0.5,
            bioavailability = 0.15,
            immediateFraction = 0.25,
            erLagHours = 0.5,
            erDurationHours = 4.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "EMA Circadin 2 mg Prolonged-Release Tablets EPAR §5.2; Harpsoe NG et al. Eur J Clin Pharmacol. 2015;71(8):901-909",
            halfLifeRangeHours = 0.65..1.0,
            tmaxRangeHours = 2.0..3.0,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Dual-phase sustained-release matrix sustains an overnight plateau over 4–5 h despite 45 min intrinsic plasma half-life; meals delay time to plateau peak.",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val CREATINE_MONOHYDRATE = PkCompoundSpec(
        id = "creatine_monohydrate",
        name = "Creatine Monohydrate",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(5.0, DoseUnit.G),
        model = KineticModel.TissueSaturation(
            maintenanceDaysToSaturation = 28,
            loadingDoseGramsPerDay = 20.0,
            loadingDaysToSaturation = 7,
            washoutDays = 30,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Hultman E et al. J Appl Physiol. 1996;81(1):232-237; Kreider RB et al. J Int Soc Sports Nutr. 2017;14:18",
            isProxyKinetic = false,
        ),
        qualitativeNotes = "Intramuscular phosphocreatine saturation model (~28 d at 3–5 g/d or ~7 d loading; 30–42 d depletion washout). Never modeled as an acute plasma decay curve.",
        aliases = setOf("creatine"),
        titrationCadence = listOf(),
    )

    val ALPHA_GPC = PkCompoundSpec(
        id = "alpha_gpc",
        name = "Alpha-GPC",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(300.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 5.0,
            timeToPeakHours = 1.5,
            bioavailability = 1.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Gatti G et al. Int J Clin Pharmacol Ther Toxicol. 1992;30(9):331-335; PubChem CID 305",
            halfLifeRangeHours = 4.0..6.0,
            tmaxRangeHours = 1.0..2.0,
            isProxyKinetic = true,
        ),
        qualitativeNotes = "Modeled on plasma free-choline kinetic proxy; endogenous choline homeostasis introduces wide inter-individual variability.",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val L_TYROSINE = PkCompoundSpec(
        id = "l_tyrosine",
        name = "L-Tyrosine",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(1000.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 2.5,
            timeToPeakHours = 1.75,
            bioavailability = 1.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Glaeser BS et al. Life Sci. 1979;25(3):265-271; PubChem CID 6057",
            halfLifeRangeHours = 2.0..3.5,
            tmaxRangeHours = 1.5..2.0,
            isProxyKinetic = true,
        ),
        qualitativeNotes = "Plasma amino acid excursion above endogenous baseline. Dietary protein large neutral amino acids compete at blood-brain barrier transport (qualitative note only).",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val RHODIOLA_ROSEA = PkCompoundSpec(
        id = "rhodiola_rosea",
        name = "Rhodiola rosea (Salidroside)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(300.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 4.0,
            timeToPeakHours = 2.0,
            bioavailability = 1.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Panossian A et al. Phytomedicine. 2010;17(7):481-493",
            halfLifeRangeHours = 3.0..5.0,
            tmaxRangeHours = 1.5..2.5,
            isProxyKinetic = true,
        ),
        qualitativeNotes = "Grounded on human salidroside plasma kinetics from standardized SHR-5 root extract; actual exposure depends on extract standardization.",
        aliases = setOf("rhodiola"),
        titrationCadence = listOf(),
    )

    val ASHWAGANDHA = PkCompoundSpec(
        id = "ashwagandha",
        name = "Ashwagandha (Withanolides)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(300.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 6.5,
            timeToPeakHours = 2.5,
            bioavailability = 1.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Modi MB et al. J Ethnopharmacol; Verma N et al. Front Pharmacol (human LC-MS/MS total withanolide glycoside PK)",
            halfLifeRangeHours = 5.0..7.3,
            tmaxRangeHours = 2.0..3.0,
            isProxyKinetic = true,
        ),
        qualitativeNotes = "Grounded on human total withanolide glycoside marker kinetics for standardized root extracts; non-standardized powders vary substantially.",
        aliases = setOf(),
        titrationCadence = listOf(),
    )

    val NICOTINE_BUCCAL = PkCompoundSpec(
        id = "nicotine_buccal",
        name = "Nicotine (Gum / Pouch)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.BUCCAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(4.0, DoseUnit.MG),
        model = KineticModel.Bateman1Comp(
            halfLifeHours = 2.0,
            timeToPeakHours = 0.5,
            bioavailability = 0.5,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Hukkanen J, Jacob P, Benowitz NL. Pharmacol Rev. 2005;57(1):79-115; Lunell E et al. Nicotine Tob Res. 2020;22(10):1757-1763",
            halfLifeRangeHours = 2.0..3.0,
            tmaxRangeHours = 0.25..0.6,
            isProxyKinetic = false,
        ),
        qualitativeNotes = "CYP2A6 substrate (inter-individual NMR phenotype variation); pH-dependent buccal uptake. Acute sympathetic stimulator that transiently elevates daytime HR and lowers HRV.",
        aliases = setOf("nicotine", "nicotine_pouch"),
        titrationCadence = listOf(),
    )

    val VITAMIN_D3 = PkCompoundSpec(
        id = "vitamin_d3",
        name = "Vitamin D3 (Cholecalciferol)",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.ACTIVITY,
        defaultDose = DoseQuantity(2000.0, DoseUnit.IU),
        model = KineticModel.TissueStore(
            linkedBiomarkerKey = "Vitamin D",
            steadyStateWeeks = 8..12,
            washoutDays = 60,
            refusalReason = "Hepatic 25-hydroxylation and adipose partitioning govern 25(OH)D status over weeks; no acute plasma exponential decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Jones G. Am J Clin Nutr. 2008;88(2):582S-586S; NIH ODS Vitamin D Fact Sheet",
            isProxyKinetic = false,
        ),
        qualitativeNotes = "No acute plasma decay curve. Linked to BiomarkerVault Vitamin D 25(OH)D serum panel readings.",
        aliases = setOf("cholecalciferol", "vitamin_d"),
        titrationCadence = listOf(),
    )

    val OMEGA_3 = PkCompoundSpec(
        id = "omega_3",
        name = "Omega-3 EPA/DHA",
        category = PkCompoundCategory.SUPPLEMENT_NOOTROPIC,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(2000.0, DoseUnit.MG),
        model = KineticModel.TissueStore(
            linkedBiomarkerKey = "Omega-3 Index",
            steadyStateWeeks = 8..16,
            washoutDays = 60,
            refusalReason = "EPA/DHA incorporate into erythrocyte membranes over 8–16 weeks; no acute plasma exponential decay curve.",
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.PEER_REVIEWED_CLINICAL,
            citation = "Flock MR et al. J Am Heart Assoc. 2013;2(6):e000513; Harris WS et al. Am J Clin Nutr. 2013",
            isProxyKinetic = false,
        ),
        qualitativeNotes = "No acute plasma decay curve. Erythrocyte membrane equilibration spans 8–16 weeks; linked to BiomarkerVault Omega-3 Index.",
        aliases = setOf("epa_dha", "fish_oil"),
        titrationCadence = listOf(),
    )

    override val ALL: List<PkCompoundSpec> = listOf(
        CAFFEINE,
        ETHANOL,
        ELECTROLYTES_SODIUM,
        SEMAGLUTIDE_SC,
        SEMAGLUTIDE_ORAL,
        TIRZEPATIDE_SC,
        LIRAGLUTIDE_SC,
        L_THEANINE,
        MAGNESIUM_GLYCINATE,
        MAGNESIUM_L_THREONATE,
        MELATONIN_IR,
        MELATONIN_ER,
        CREATINE_MONOHYDRATE,
        ALPHA_GPC,
        L_TYROSINE,
        RHODIOLA_ROSEA,
        ASHWAGANDHA,
        NICOTINE_BUCCAL,
        VITAMIN_D3,
        OMEGA_3,
    )
}
