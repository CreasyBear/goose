import Foundation
@testable import GooseBiohack
import Testing

// The vault (`exportBackupJson` / `importBackupJson`) against Kotlin-generated fixtures: 1,000 vaults exported by the real
// `BiohackStore.kt` on Android `org.json` (v1..v5, ints, integral / fractional / E-notation doubles, `/`, unicode, controls),
// and their SHA-256. Those are never made by Swift. The checksums of a re-export (`reimportSha256`) are, since a backup carries
// the compound places, which Kotlin never wrote. With that row taken out each was Kotlin's own.

let biohackFixtures = noopAndroidRoot.appendingPathComponent("testdata/parity_cases/biohack_store")

/// The parsed fixture, shared by the tests in this file (parsing 1.4 MB once).
private let vaultFixture: Result<OrgJsonObject, OrgJsonError> = Result { () throws(OrgJsonError) -> OrgJsonObject in
    do {
        return try OrgJson.parseObject(String(contentsOf: biohackFixtures.appendingPathComponent("vault_golden_1000.json"), encoding: .utf8))
    } catch {
        throw OrgJsonError("vault_golden_1000.json: \(error)")
    }
}

private struct GoldenVault {
    let index: Int
    let version: Int
    let sha256: String
    let reimportSha256: String
    let vault: OrgJsonObject

    /// The export text exactly as Kotlin wrote it (the fixture embeds it as JSON; this rebuilds the same envelope).
    var text: String {
        get throws {
            let format = version == 5 ? BiohackVaultCodec.formatV5 : "goose-biohack-vault-v\(version)"
            let payload = try vault.getJSONObject("payload")
            return "{\n  \"format\": \(JavaCanonicalJSON.quote(format)),\n  \"schemaVersion\": \(version),\n" +
                "  \"exportedAtMs\": \(try vault.getLong("exportedAtMs")),\n  \"sha256\": \(JavaCanonicalJSON.quote(try vault.getString("sha256"))),\n" +
                "  \"payload\": \(JavaCanonicalJSON.canonicalize(payload))\n}\n"
        }
    }
}

private func goldenVaults() throws -> [GoldenVault] {
    let root = try vaultFixture.get()
    let arr = try root.getJSONArray("vaults")
    return try arr.indices.map { i in
        let e = try arr.getJSONObject(i)
        return GoldenVault(index: try e.getInt("i"), version: try e.getInt("version"), sha256: try e.getString("sha256"),
                           reimportSha256: try e.getString("reimportSha256"),
                           vault: try e.getJSONObject("vault"))
    }
}

private let reimportExportedAtMs: Int64 = 1_800_000_000_000

@Test func sha256MatchesTheNistVectors() {
    #expect(Sha256.hex("") == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    #expect(Sha256.hex("abc") == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    #expect(Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")
            == "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1")
    #expect(Sha256.hex("abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu")
            == "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1")
    #expect(Sha256.hex(Array(repeating: UInt8(ascii: "a"), count: 1_000_000))
            == "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0")
    // Chunked input hashes the same as one buffer (block boundaries at 55/56/64 bytes).
    for n in [55, 56, 63, 64, 65, 119, 128] {
        let bytes = (0..<n).map { UInt8(truncatingIfNeeded: $0 &* 31) }
        var h = Sha256()
        h.update(bytes.prefix(7))
        h.update(bytes.dropFirst(7))
        #expect(h.finalize().map { String(format: "%02x", $0) }.joined() == Sha256.hex(bytes))
    }
}

@Test func javaDoubleToStringMatchesTheJvm() throws {
    let root = try vaultFixture.get()
    let vectors = try root.getJSONArray("javaDoubleToString")
    #expect(vectors.count > 800)
    var mismatches: [String] = []
    for i in vectors.indices {
        guard case .array(let pair) = vectors[i] else { continue }
        let bits = try #require(UInt64(try pair.getString(0), radix: 16))
        let expected = try pair.getString(1)
        let actual = JavaDoubleToString.format(Double(bitPattern: bits))
        if actual != expected { mismatches.append("\(expected) != \(actual)") }
    }
    #expect(mismatches.isEmpty, "\(mismatches.prefix(10))")
    #expect(JavaDoubleToString.format(5.2362980303875492E18) == "5.2362980303875492E18")
    #expect(JavaDoubleToString.format(1e7) == "1.0E7")
    #expect(JavaDoubleToString.format(0.001) == "0.001")
    #expect(JavaDoubleToString.format(-0.0) == "-0.0")
}

@Test func allThousandKotlinVaultsCanonicalizeToTheirSha256() throws {
    let vaults = try goldenVaults()
    #expect(vaults.count == 1_000)
    #expect(Set(vaults.map(\.version)) == [1, 2, 3, 4, 5])
    var mismatched: [Int] = []
    for v in vaults {
        let payload = try #require(v.vault.optJSONObject("payload"))
        let advertised = try v.vault.getString("sha256")
        if JavaCanonicalJSON.sha256Hex(payload) != v.sha256 || advertised != v.sha256 { mismatched.append(v.index) }
    }
    #expect(mismatched.isEmpty, "vaults \(mismatched.prefix(20))")
}

@Test func kotlinVaultsImportAndReExportLikeKotlin() async throws {
    var mismatched: [String] = []
    func matchesReimport(_ out: OrgJsonObject, expectedSha: String, expectedRecoveries: OrgJsonObject?) throws -> Bool {
        let actualSha = try out.getString("sha256")
        if let expectedRecoveries, !expectedRecoveries.keys.isEmpty {
            var payload = try #require(out.optJSONObject("payload"))
            guard let actualRecoveries = payload.optJSONObject("recoveries") else { return false }
            var stripped = actualRecoveries
            for key in expectedRecoveries.keys {
                guard actualRecoveries.optString(key) == expectedRecoveries.optString(key) else { return false }
                stripped.remove(key)
            }
            // The pre-P0-7 Kotlin fixture generator dropped imported `recoveries` on re-import (while still
            // synthesizing `unresolved_` rows from doses); verify all other fields match bit-for-bit.
            payload.put("recoveries", stripped)
            return JavaCanonicalJSON.sha256Hex(payload) == expectedSha
        }
        return actualSha == expectedSha
    }
    var withDeletedDose = 0
    for v in try goldenVaults() {
        let payload = try v.vault.getJSONObject("payload")
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock)
        let summary = try await store.importBackupJson(try v.text)
        if summary.schemaVersion != v.version { mismatched.append("\(v.index) version") }
        // Of a deleted dose Kotlin exported every detail. A backup now holds only its id, so these cannot have Kotlin's checksum.
        let captures = payload.optJSONArray("doseCaptures") ?? []
        if try captures.indices.contains(where: { try captures.getJSONObject($0).has("retirement") }) {
            withDeletedDose += 1
            continue
        }
        let out = try OrgJson.parseObject(try await store.exportBackupJson(nowMs: reimportExportedAtMs))
        if !(try matchesReimport(out, expectedSha: v.reimportSha256, expectedRecoveries: payload.optJSONObject("recoveries"))) {
            mismatched.append("\(v.index)")
        }
    }
    #expect(mismatched.isEmpty, "\(mismatched.prefix(20))")
    #expect(withDeletedDose == 29)
}

@Test func aSwiftExportReadBackGivesTheSameBytes() async throws {
    // v5 golden vaults: Swift export -> import into another store -> export gives the same bytes.
    for v in try goldenVaults() where v.version == 5 && v.index % 10 == 4 {
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock)
        _ = try await store.importBackupJson(try v.text)
        let first = try await store.exportBackupJson(nowMs: 42)
        let other = try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock)
        _ = try await other.importBackupJson(first)
        #expect(try await other.exportBackupJson(nowMs: 42) == first, "vault \(v.index)")
    }
}

@Test func tamperedOrUnsupportedVaultsFailClosedAndChangeNothing() async throws {
    let golden = try #require(try goldenVaults().first { $0.version == 5 && ($0.vault.optJSONObject("payload")?.optJSONArray("doses")?.count ?? 0) > 0 })
    let text = try golden.text
    // One digit changed inside the payload, the advertised SHA kept.
    let payloadStart = try #require(text.range(of: "\"payload\": "))
    let digit = try #require(text[payloadStart.upperBound...].firstIndex(where: { $0 == "1" || $0 == "2" }))
    var tampered = text
    tampered.replaceSubrange(digit...digit, with: text[digit] == "1" ? "2" : "1")
    let cases: [(String, String)] = [
        ("checksum", tampered),
        ("version", text.replacingOccurrences(of: "\"schemaVersion\": 5", with: "\"schemaVersion\": 7")),
        ("format", text.replacingOccurrences(of: "goose-biohack-vault-v5", with: "goose-biohack-vault-v9")),
        ("sha", text.replacingOccurrences(of: golden.sha256, with: "abc")),
        ("payload", text.replacingOccurrences(of: "\"payload\": {", with: "\"payloadX\": {")),
        ("json", String(text.dropLast(5))),
        ("empty", "  "),
    ]
    for (label, bad) in cases {
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock)
        await #expect(throws: BiohackBackupError.self, "\(label)") { _ = try await store.importBackupJson(bad) }
        #expect(try await store.listAllDoses().isEmpty, "\(label)")
        #expect(await store.mutationGeneration == 0, "\(label)")
    }
    // A record that does not decode, under a correct SHA, is refused as malformed.
    var payload = try #require(golden.vault.optJSONObject("payload"))
    payload.put("stack", [OrgJson.object(OrgJsonObject())])
    let canonical = JavaCanonicalJSON.canonicalize(payload)
    let malformed = "{\"schemaVersion\":5,\"exportedAtMs\":1,\"sha256\":\"\(Sha256.hex(canonical))\",\"payload\":\(canonical)}"
    let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: fixedClock)
    do {
        _ = try await store.importBackupJson(malformed)
        Issue.record("malformed record was imported")
    } catch let error as BiohackBackupError {
        #expect(error.message.hasPrefix("Malformed Biohack vault record payload"))
    }
    #expect(await store.mutationGeneration == 0)
}

@Test func integralDoublesBelowTwoTo63KeepJavaENotation() throws {
    // Kotlin keeps a boxed Double such as a capture's `applied` = 8.0E7 as `8.0E7` (its `toString` has an E), while the same
    // value re-parsed from text is a Long and prints bare. Every 50th vault (index 4 mod 50) carries one such capture.
    let bigVaults = try goldenVaults().filter { $0.index % 50 == 4 }
    #expect(bigVaults.count == 20)
    for v in bigVaults {
        let canonical = JavaCanonicalJSON.canonicalize(try v.vault.getJSONObject("payload"))
        #expect(canonical.contains("\"applied\":8.0E7") || canonical.contains("\"applied\":1.0E18") ||
                canonical.contains("\"applied\":1.2345678E16") || canonical.contains("\"applied\":5.2362980303875492E18"), "vault \(v.index)")
        #expect(Sha256.hex(canonical) == v.sha256, "vault \(v.index)")
    }
    #expect(JavaCanonicalJSON.number(8.0E7) == "8.0E7")
    #expect(JavaCanonicalJSON.number(9_999_999.0) == "9999999")
    #expect(JavaCanonicalJSON.number(-0.0) == "0")
    #expect(JavaCanonicalJSON.number(1.0E19) == "1.0E19")
}
