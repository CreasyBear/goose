@testable import GooseBiohack
import Testing

// H1 / H2: `KotlinXorWow` and `SplitMix64` against streams the Kotlin stdlib and `twin/ActivityUnlockLedger.kt` wrote.

@Test func xorWowBoundedDrawsMatchKotlinForFiftySeedsAndTwentyBounds() throws {
    let f = try statsFixture("xorwow_golden.json")
    let seeds = try f.arr("seeds").map { try $0.long() }
    let bounds = try f.arr("bounds").map { Int32(try $0.long()) }
    let bounded = try f.arr("nextIntBounded")
    #expect(seeds.count == 50 && bounds.count == 20)
    var compared = 0
    for (si, seed) in seeds.enumerated() {
        let perBound = try bounded[si].array()
        for (bi, bound) in bounds.enumerated() {
            let expected = try perBound[bi].array().map { Int32(try $0.long()) }
            var rng = KotlinXorWow(seed: seed)
            let actual = try expected.map { _ in try rng.nextInt(until: bound) }
            #expect(actual == expected, "seed \(seed) bound \(bound)")
            compared += expected.count
        }
    }
    #expect(compared == 10_000)
}

@Test func xorWowRawStreamsMatchKotlinForLongAndIntSeeds() throws {
    let f = try statsFixture("xorwow_golden.json")
    let bounds = try f.arr("bounds").map { Int32(try $0.long()) }

    func check(_ s: OrgJsonObject, _ make: () -> KotlinXorWow, _ label: String) throws {
        var r = make()
        #expect(try s.arr("nextInt").map { Int32(try $0.long()) } == (0..<8).map { _ in r.nextInt() }, "\(label) nextInt")
        r = make()
        #expect(try s.arr("nextDoubleBits").map { UInt64(bitPattern: try $0.long()) } == (0..<8).map { _ in r.nextDouble().bitPattern },
                "\(label) nextDouble")
        r = make()
        #expect(try s.arr("nextBoolean").map { try $0.bool() } == (0..<8).map { _ in r.nextBoolean() }, "\(label) nextBoolean")
        r = make()
        let mixed = try (0..<40).map { try r.nextInt(until: bounds[$0 % bounds.count]) }
        #expect(try s.arr("mixedBounded").map { Int32(try $0.long()) } == mixed, "\(label) mixed bounds")
    }

    for s in try f.arr("streams").map({ try $0.object() }) {
        let seed = try s.long("seed")
        try check(s, { KotlinXorWow(seed: seed) }, "seed \(seed)")
        var r = KotlinXorWow(seed: seed)
        #expect(try s.arr("nextLong").map { try $0.long() } == (0..<8).map { _ in r.nextLong() }, "seed \(seed) nextLong")
    }
    let intSeeds = try f.arr("intSeeds").map { try $0.object() }
    #expect(intSeeds.count == 8)
    for s in intSeeds {
        let seed = Int32(try s.long("seed"))
        try check(s, { KotlinXorWow(intSeed: seed) }, "int seed \(seed)")
    }
}

@Test func xorWowRejectsAnEmptyRangeWithoutAdvancing() throws {
    var r = KotlinXorWow(seed: 42)
    let before = r
    #expect(throws: PkInvalidArgument.self) { try r.nextInt(until: Int32(0)) }
    #expect(throws: PkInvalidArgument.self) { try r.nextInt(until: -5) }
    #expect(throws: PkInvalidArgument.self) { try r.nextInt(until: Int(Int32.max) + 1) }
    #expect(r == before)
}

@Test func splitMix64MatchesKotlinForSignedSeedsAndIndices() throws {
    let cases = try statsFixture("splitmix64_golden.json").arr("cases").map { try $0.object() }
    #expect(cases.count == 100)
    for c in cases {
        let seed = try c.long("seed"), index = try c.long("index")
        let mix = SplitMix64.mix(seed: seed, index: index)
        #expect(mix == (try c.long("mix")), "mix(\(seed), \(index))")
        #expect(SplitMix64.mixInt(seed: seed, index: index) == Int32(try c.long("mixInt")))
        #expect(Int(UInt64(bitPattern: mix) >> 16 & 0x7) - 3 == (try c.int("laneShift")))
        #expect(SplitMix64.unitDouble(seed: seed, index: index).bitPattern == UInt64(bitPattern: try c.long("unitDoubleBits")))
    }
}
