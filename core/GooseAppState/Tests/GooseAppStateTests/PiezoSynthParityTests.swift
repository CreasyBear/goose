import Foundation
import GooseBiohack
@testable import GooseAppState
import Testing

// Swift half of the piezo PCM contract: the 160 waveforms in `testdata/parity_cases/audio/piezo_pcm_160.json`, written by
// Kotlin `PiezoSynthParityGenTest.kt` from the live Android synth, must come out of `GoosePiezoSynth.swift` Int16-exact.

private struct Case: Sendable {
    let patch: GoosePiezoPatch
    let paramSet: Int
    let params: PiezoSynthParams?
    let sampleCount: Int
    let sha256: String
    let pcm: [Int16]?
}

private struct Fixture: Sendable {
    let sampleRateHz: Int
    let patches: [(name: String, minIntervalMs: Int64)]
    let paramSetCount: Int
    let cases: [Case]
}

private struct FixtureError: Error { let what: String }

private func req<T>(_ value: T?, _ what: String) throws -> T {
    guard let value else { throw FixtureError(what: what) }
    return value
}

private func float(_ any: Any?) throws -> Float {
    if let s = any as? String { return try req(Float(s), "float \(s)") } // "Infinity" / "-Infinity"
    return Float(try req(any as? NSNumber, "number").doubleValue)
}

private func load() throws -> Fixture {
    let url = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("testdata/parity_cases/audio/piezo_pcm_160.json")
    let root = try req(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any], "root")
    #expect(root["format"] as? Int == 1)
    let sets: [PiezoSynthParams?] = try req(root["paramSets"] as? [Any], "paramSets").map { any in
        guard let p = any as? [String: Any] else { return nil }
        return PiezoSynthParams(
            durationMs: Int32(try req(p["durationMs"] as? Int, "durationMs")), fStartHz: try float(p["fStartHz"]),
            fPeakHz: try float(p["fPeakHz"]), fEndHz: try float(p["fEndHz"]), peakFrac: try float(p["peakFrac"]),
            dutyCycle: try float(p["dutyCycle"]), formantMix: try float(p["formantMix"]), peakGain: try float(p["peakGain"]))
    }
    let cases = try req(root["cases"] as? [[String: Any]], "cases").map { c in
        let set = try req(c["paramSet"] as? Int, "paramSet")
        return Case(
            patch: try req(GoosePiezoPatch(rawValue: try req(c["patch"] as? String, "patch")), "patch name"),
            paramSet: set, params: sets[set], sampleCount: try req(c["sampleCount"] as? Int, "sampleCount"),
            sha256: try req(c["sha256"] as? String, "sha256"), pcm: (c["pcm"] as? [Int])?.map { Int16($0) })
    }
    let patches = try req(root["patches"] as? [[String: Any]], "patches").map {
        (name: try req($0["name"] as? String, "name"), minIntervalMs: Int64(try req($0["minIntervalMs"] as? Int, "minIntervalMs")))
    }
    return Fixture(sampleRateHz: try req(root["sampleRateHz"] as? Int, "sampleRateHz"), patches: patches,
                   paramSetCount: sets.count, cases: cases)
}

private func sha256(_ pcm: [Int16]) -> String {
    Sha256.hex(pcm.flatMap { s -> [UInt8] in let u = UInt16(bitPattern: s); return [UInt8(u & 0xFF), UInt8(u >> 8)] })
}

@Test func patchesAndSampleRateMatchKotlin() throws {
    let fixture = try load()
    #expect(fixture.sampleRateHz == Int(GoosePiezoSynth.sampleRateHz))
    #expect(fixture.patches.map(\.name) == GoosePiezoPatch.allCases.map(\.rawValue))
    #expect(fixture.patches.map(\.minIntervalMs) == GoosePiezoPatch.allCases.map(\.minIntervalMs))
    #expect(fixture.paramSetCount == 20)
}

@Test func all160WaveformsAreInt16ExactWithKotlin() throws {
    let fixture = try load()
    #expect(fixture.cases.count == 160)
    var exact = 0
    var storedSamples = 0
    var sampleDiffs = 0
    for c in fixture.cases {
        let pcm = GoosePiezoSynth.synthesizePcm16(c.patch, custom: c.params)
        let label = "\(c.patch.rawValue) paramSet \(c.paramSet)"
        #expect(pcm.count == c.sampleCount, "\(label)")
        let hashMatches = sha256(pcm) == c.sha256
        #expect(hashMatches, "\(label)")
        if let golden = c.pcm {
            #expect(golden.count == pcm.count, "\(label)")
            let diffs = zip(golden, pcm).filter { $0 != $1 }.count
            #expect(diffs == 0, "\(label): \(diffs) samples differ")
            sampleDiffs += diffs
            storedSamples += golden.count
        }
        if hashMatches && pcm.count == c.sampleCount { exact += 1 }
    }
    #expect(exact == 160)
    #expect(sampleDiffs == 0)
    #expect(storedSamples > 0)
}

@Test func synthIsSendableAcrossConcurrentTasks() async throws {
    let fixture = try load()
    // Every case rendered on the cooperative pool, off this task, must equal the fixture hash: value types in and out.
    let hashes = try await withThrowingTaskGroup(of: (Int, String).self) { group in
        for (i, c) in fixture.cases.enumerated() {
            let patch = c.patch, params = c.params
            group.addTask { (i, sha256(GoosePiezoSynth.synthesizePcm16(patch, custom: params))) }
        }
        var out = [String](repeating: "", count: fixture.cases.count)
        for try await (i, h) in group { out[i] = h }
        return out
    }
    #expect(hashes == fixture.cases.map(\.sha256))
}

@Test func refractoryMatchesKotlinPredicate() {
    #expect(GoosePiezoSynth.isRefractoryReady(lastFiredMs: -1, nowMs: 0, minIntervalMs: 160))
    #expect(!GoosePiezoSynth.isRefractoryReady(lastFiredMs: 1_000, nowMs: 1_159, minIntervalMs: 160))
    #expect(GoosePiezoSynth.isRefractoryReady(lastFiredMs: 1_000, nowMs: 1_160, minIntervalMs: 160))
    #expect(GoosePiezoSynth.isRefractoryReady(lastFiredMs: 1_000, nowMs: 999, minIntervalMs: 160)) // clock went back
}
