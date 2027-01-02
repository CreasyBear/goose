@testable import GooseBiohack
import Testing

// H4 / H6: `CausalInterferometerMath` against `biohack-core/CausalInterferometerMath.kt`. Holm order and every discrete
// field exact; `Float` outputs (bandwidth, KDE grid, Welch and adjusted intervals, rho, VIF) within 1 ULP; p-values to H7.

private func polarity(_ s: String) throws -> MetricPolarity {
    guard let p = MetricPolarity(rawValue: s) else { throw FixtureError("polarity \(s)") }
    return p
}

private func expectWelch(_ actual: WelchEffectSummary, _ e: OrgJsonObject, _ label: String) throws {
    for (name, a) in [("meanWith", actual.meanWith), ("meanWithout", actual.meanWithout), ("meanDiff", actual.meanDiff),
                      ("ciLow", actual.ciLow), ("ciHigh", actual.ciHigh)] {
        let expected = try e.flt(name)
        #expect(withinOneUlp(a, expected), "\(label) \(name) \(a) vs Kotlin \(expected)")
    }
    #expect(try actual.nWith == (try e.int("nWith")) && actual.nWithout == (try e.int("nWithout")), "\(label) n")
    #expect(actual.tone.rawValue == (try e.str("tone")), "\(label) tone")
}

@Test func holmOrderMatchesKotlinTotalOrderWithTiesSignedZeroAndNaN() throws {
    let cases = try statsFixture("interferometer_golden.json").arr("holm").map { try $0.object() }
    #expect(cases.count == 7)
    for c in cases {
        let p = try c.doubles("rawP")
        #expect(CausalInterferometerMath.holmOrder(p) == (try c.arr("order").map { try $0.int() }), "rawP \(p)")
    }
}

@Test func studentTPValueAndCriticalValueMatchKotlin() throws {
    let f = try statsFixture("interferometer_golden.json")
    for c in try f.arr("studentT").map({ try $0.object() }) {
        let t = try c.dbl("absT"), df = try c.dbl("df"), expected = try c.dbl("p")
        let p = JournalImpactEngine.studentTTwoSidedP(t, df)
        #expect(parityClose(p, expected), "p(\(t), \(df)) = \(p) vs Kotlin \(expected)")
    }
    for c in try f.arr("studentTCritical").map({ try $0.object() }) {
        let a = try c.dbl("alpha"), df = try c.dbl("df"), expected = try c.dbl("crit")
        let crit = CausalInterferometerMath.studentTCritical(a, df)
        #expect(parityClose(crit, expected), "crit(\(a), \(df)) = \(crit) vs Kotlin \(expected)")
    }
}

@Test func silvermanBandwidthAndKdeGridMatchKotlinFloatsWithinOneUlp() throws {
    let f = try statsFixture("interferometer_golden.json")
    var exact = 0, total = 0
    for c in try f.arr("silverman").map({ try $0.object() }) {
        let samples = try c.floats("samples")
        let bw = CausalInterferometerMath.silvermanBandwidth(samples)
        let expected = try c.flt("bandwidth")
        #expect(withinOneUlp(bw, expected), "bandwidth \(samples) = \(bw) vs Kotlin \(expected)")
    }
    for c in try f.arr("kde").map({ try $0.object() }) {
        let density = CausalInterferometerMath.evaluateSilvermanKde(try c.floats("samples"), grid: try c.floats("grid"))
        let expected = try c.floats("density")
        #expect(density.count == expected.count)
        for (a, e) in zip(density, expected) {
            #expect(withinOneUlp(a, e), "KDE \(a) vs Kotlin \(e)")
            total += 1
            if a.bitPattern == e.bitPattern { exact += 1 }
        }
    }
    #expect(total == 1_496)
    // Load-bearing (D37 B3): only this ratchet catches Float-vs-Double intermediate drift that stays within 1 ULP; never loosen it.
    #expect(exact * 100 >= total * 99, "KDE bit-exact \(exact)/\(total)")
}

@Test func welchEffectMatchesKotlinForBothPolarities() throws {
    let cases = try statsFixture("interferometer_golden.json").arr("welch").map { try $0.object() }
    #expect(cases.count == 36)
    for (i, c) in cases.enumerated() {
        let actual = CausalInterferometerMath.computeWelchEffect(withDose: try c.floats("with"), withoutDose: try c.floats("without"),
                                                                 polarity: try polarity(try c.str("polarity")))
        try expectWelch(actual, try c.obj("result"), "welch[\(i)]")
    }
}

@Test func adjustedInterferometerEffectsMatchKotlinAr1VifAndHolm() throws {
    let cases = try statsFixture("interferometer_golden.json").arr("adjusted").map { try $0.object() }
    #expect(cases.count == 18)
    for (i, c) in cases.enumerated() {
        let tabs = try c.arr("tabs").map { try $0.object() }.map { t in
            InterferometerTabSeries(
                metricKey: try t.str("metricKey"), withSamples: try t.floats("with"), withoutSamples: try t.floats("without"),
                polarity: try polarity(try t.str("polarity")),
                chronologicalSeries: try t.arr("chrono").map { p in
                    let pair = try p.array()
                    return ChronoSample(try pair[0].long(), try pair[1].floatBits())
                })
        }
        let out = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs, minWithNights: try c.int("minWithNights"),
                                                                                 alpha: try c.dbl("alpha"))
        let expected = try c.arr("result").map { try $0.object() }
        #expect(out.count == expected.count, "adjusted[\(i)] size")
        for e in expected {
            let key = try e.str("metricKey")
            let label = "adjusted[\(i)].\(key)"
            let a = try #require(out[key], "\(label) missing")
            try expectWelch(a.welch, try e.obj("welch"), "\(label)")
            for (name, v) in [("lag1Rho", a.lag1Rho), ("ar1Vif", a.ar1Vif), ("adjustedCiLow", a.adjustedCiLow),
                              ("adjustedCiHigh", a.adjustedCiHigh)] {
                let ev = try e.flt(name)
                #expect(withinOneUlp(v, ev), "\(label) \(name) \(v) vs Kotlin \(ev)")
            }
            #expect(parityClose(a.rawTwoSidedP, try e.dbl("rawTwoSidedP")), "\(label) raw p")
            #expect(parityClose(a.holmAdjustedP, try e.dbl("holmAdjustedP")), "\(label) Holm p")
            #expect(a.isPowered == (try e.bool("isPowered")), "\(label) powered")
            #expect(a.tone.rawValue == (try e.str("tone")), "\(label) tone")
        }
    }
}
