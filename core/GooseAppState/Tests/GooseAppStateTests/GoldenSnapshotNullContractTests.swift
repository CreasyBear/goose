import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

/// The proof behind golden-contract rule 2 (Gate 1 P0-6): **every** optional anywhere in the tree is an explicit JSON
/// `null` with its key present, in all seven fixtures.
///
/// A hand-written list of "the fields that must be null" is worth nothing — it is exactly the list that was wrong
/// before, because fixture 04 simply dropped `recoveryPct`, `hrvMs`, `restingHrBpm` and `spo2Pct` and no test noticed.
/// This walks the live Swift value and its own encoded JSON side by side with `Mirror`, so a field added tomorrow is
/// covered tomorrow and a dropped key fails here first.
@Suite struct GoldenSnapshotNullContractTests {
    /// The root's two named exceptions to rule 2, and the only ones in the tree: `bodyWeightKg` and `bodySex` record
    /// which body a fixture's ethanol rows were modelled on, so they are omitted rather than written as `null` where a
    /// fixture named no body. Only `06_alcohol_with_body` carries them, which is what keeps fixtures 00 to 05
    /// byte-identical to the files that existed before the two fields did. A missing *measurement* is still a visible
    /// hole everywhere else, this set included: nothing but these two names, and only at the root.
    private static let rootKeysOmittedWhenAbsent: Set<String> = ["bodyWeightKg", "bodySex"]

    /// `true` for a `nil` optional: a `Mirror` of one has the optional display style and no child.
    private func isNil(_ value: Any) -> Bool {
        let mirror = Mirror(reflecting: value)
        return mirror.displayStyle == .optional && mirror.children.isEmpty
    }

    /// Every key the Swift value declares that the JSON object does not carry, as dotted paths.
    private func missingKeys(value: Any, json: Any, path: String, into found: inout [String]) {
        let mirror = Mirror(reflecting: value)
        switch mirror.displayStyle {
        case .optional:
            // A non-nil optional: descend into what it wraps. A nil one is a leaf and must already be `NSNull` here.
            if let wrapped = mirror.children.first?.value {
                missingKeys(value: wrapped, json: json, path: path, into: &found)
            } else if !(json is NSNull) {
                found.append("\(path) is nil in Swift but \(type(of: json)) in JSON")
            }
        case .collection:
            guard let array = json as? [Any] else { return }
            for (index, child) in mirror.children.enumerated() where index < array.count {
                missingKeys(value: child.value, json: array[index], path: "\(path)[\(index)]", into: &found)
            }
        case .struct, .class:
            // A type with a custom single-value encoding (`Float32Samples` is base64, an enum is a string) is a leaf.
            guard let object = json as? [String: Any] else { return }
            for child in mirror.children {
                guard let label = child.label else { continue }
                let childPath = path.isEmpty ? label : "\(path).\(label)"
                guard let slot = object[label] else {
                    // The root's two recorded-body keys are absent by design where a fixture named **no** body — and
                    // only then. A key that is missing while the Swift value holds one is an encoder dropping a body
                    // that was actually recorded, which is the defect this walker exists to catch, so the skip looks
                    // at the value and not only at the name.
                    if path.isEmpty, Self.rootKeysOmittedWhenAbsent.contains(label), isNil(child.value) { continue }
                    found.append("\(childPath) has no key in the JSON")
                    continue
                }
                missingKeys(value: child.value, json: slot, path: childPath, into: &found)
            }
        default:
            return
        }
    }

    private static let fixtures = ["00_zero_compounds", "01_twelve_simultaneous_multi_route",
                                   "02_sparse_90d_gaps_missing_spo2", "03_dst_transition_week",
                                   "04_uncalibrated_night2_baseline", "05_late_night_0215_log",
                                   "06_alcohol_with_body"]

    @Test(.disabled(if: GoldenSnapshotFixtureTests.isWriting, "a plain run has to follow"), arguments: fixtures)
    func everyOptionalInEveryFixtureIsAnExplicitNull(name: String) throws {
        let file = GoldenSnapshotFixtureTests.directory.appendingPathComponent("\(name).json")
        let json = try String(contentsOf: file, encoding: .utf8)
        let snapshot = try GooseGoldenSnapshot.decode(json)
        let tree = try JSONSerialization.jsonObject(with: Data(json.utf8))
        var missing: [String] = []
        missingKeys(value: snapshot, json: tree, path: "", into: &missing)
        #expect(missing.isEmpty, "\(name): \(missing.prefix(10).joined(separator: ", "))")
    }

    /// The narrowed skip's own negative control: an absent `bodyWeightKg` is forgiven only while the Swift value is
    /// `nil`. A snapshot that carries a body whose key the encoder dropped must still be caught at the root, and a
    /// nested object of that name is never forgiven at all.
    @Test func theRootBodyKeysAreForgivenOnlyWhenTheyAreActuallyAbsent() throws {
        struct Root: Codable, Equatable { var biologicalDay: String; var bodyWeightKg: Double?; var bodySex: String? }
        var found: [String] = []
        // Both nil and both keys dropped: this is every fixture but 06, and it must walk clean.
        missingKeys(value: Root(biologicalDay: "2026-03-08", bodyWeightKg: nil, bodySex: nil),
                    json: ["biologicalDay": "2026-03-08"] as Any, path: "", into: &found)
        #expect(found.isEmpty)
        // A body that was recorded and then dropped on the way out: caught, which the name-only skip did not do.
        missingKeys(value: Root(biologicalDay: "2026-03-08", bodyWeightKg: 92, bodySex: "male"),
                    json: ["biologicalDay": "2026-03-08"] as Any, path: "", into: &found)
        #expect(found == ["bodyWeightKg has no key in the JSON", "bodySex has no key in the JSON"])
        // ...and the same name deeper in the tree is not the root's exception.
        var nested: [String] = []
        struct Holder: Codable, Equatable { var body: Root }
        missingKeys(value: Holder(body: Root(biologicalDay: "d", bodyWeightKg: nil, bodySex: nil)),
                    json: ["body": ["biologicalDay": "d"]] as Any, path: "", into: &nested)
        #expect(nested == ["body.bodyWeightKg has no key in the JSON", "body.bodySex has no key in the JSON"])
    }

    /// The walker's own negative control: it must actually find a dropped key, or the test above proves nothing.
    @Test func theWalkerFindsADroppedKey() throws {
        struct Leaf: Codable, Equatable { var present: Double?; var dropped: Double? }
        let leaf = Leaf(present: nil, dropped: nil)
        let good: Any = ["present": NSNull(), "dropped": NSNull()]
        var found: [String] = []
        missingKeys(value: leaf, json: good, path: "", into: &found)
        #expect(found.isEmpty)

        let bad: Any = ["present": NSNull()]   // exactly what `encodeIfPresent` produces for a nil
        missingKeys(value: leaf, json: bad, path: "", into: &found)
        #expect(found == ["dropped has no key in the JSON"])

        // ...and it catches a `0` standing in for a `nil`, which is the other half of the Zero-Fiction law.
        var zeroed: [String] = []
        missingKeys(value: leaf, json: ["present": NSNull(), "dropped": 0] as Any, path: "", into: &zeroed)
        #expect(zeroed.count == 1 && zeroed[0].contains("nil in Swift"))
    }

    /// `encodeIfPresent` is what used to drop the keys, so no type reachable from the golden root may use it.
    @Test func noSnapshotTypeEncodesOptionalsConditionally() throws {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }   // .../Tests/GooseAppStateTests/<file> -> the package
        let sources = root.appendingPathComponent("Sources/GooseAppState")
        var offenders: [String] = []
        let keys = FileManager.default.enumerator(at: sources, includingPropertiesForKeys: nil)
        while let url = keys?.nextObject() as? URL {
            guard url.pathExtension == "swift" else { continue }
            // `Spacetime/PhaseLockEngine` is not reachable from the golden root; everything else here is.
            if url.path.contains("/Spacetime/") { continue }
            // Code only: these files discuss `encodeIfPresent` in their comments, which is not the same as calling it.
            let code = try String(contentsOf: url, encoding: .utf8).split(separator: "\n", omittingEmptySubsequences: false)
                .filter { !$0.trimmingCharacters(in: .whitespaces).hasPrefix("//") }
            if code.contains(where: { $0.contains("encodeIfPresent") }) { offenders.append(url.lastPathComponent) }
        }
        #expect(offenders.isEmpty, "these drop a nil optional's key: \(offenders.joined(separator: ", "))")
    }
}

/// The enum half of the cross-platform contract. Every enum that appears in `GooseGoldenSnapshot` is pinned here by its
/// wire names, in declaration order, and `GoldenSnapshotEnumParityTest` on Android asserts its own enums against the
/// same file. Before this, Kotlin modelled every enum but one as a plain `String`, so `"NOT_A_STAGE"` decoded happily
/// (Gate 1 P0-3).
@Suite struct GoldenSnapshotEnumContractTests {
    static func names<T: RawRepresentable & CaseIterable>(_: T.Type) -> [String] where T.RawValue == String {
        T.allCases.map(\.rawValue)
    }

    static var contract: [String: [String]] {
        [
            "GooseMetricAvailability": names(GooseMetricAvailability.self),
            "GooseCalibrationStage": names(GooseCalibrationStage.self),
            "GooseDataSourceKind": names(GooseDataSourceKind.self),
            "TodayMilestoneKind": names(TodayMilestoneKind.self),
            "GooseMetricSourceKind": names(GooseMetricSourceKind.self),
            "GooseMetricUnit": names(GooseMetricUnit.self),
            "HrvMethod": names(HrvMethod.self),
            "GooseTrendMetric": names(GooseTrendMetric.self),
            "GooseTrendLane": names(GooseTrendLane.self),
            "GooseOverlapKind": names(GooseOverlapKind.self),
            "InjectionSite": names(InjectionSite.self),
            "DoseUnit": names(DoseUnit.self),
            "Route": names(Route.self),
            "Formulation": names(Formulation.self),
            "PkPresetMode": names(PkPresetMode.self),
            "EffectSignalTone": names(EffectSignalTone.self),
            "MetricPolarity": names(MetricPolarity.self),
            "ProgramKind": names(ProgramKind.self),
            "PondLandmarkId": names(PondLandmarkId.self),
            "PondSlotId": names(PondSlotId.self),
            "TwinPropId": names(TwinPropId.self),
            // `AdherenceDayState` carries payloads, so it has no `allCases`; the wire codes are its whole surface.
            "AdherenceDayState": [AdherenceDayState.complete, .partial(taken: 1, due: 2), .missed(due: 1), .skipped,
                                  .cycleOff, .cleanWashout, .unscheduledExtra, .futurePlanned, .inactive].map(\.code),
        ]
    }

    @Test func theEnumWireNamesArePinnedForAndroid() throws {
        let file = GoldenSnapshotFixtureTests.directory.appendingPathComponent("enum-contract.json")
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        let json = String(decoding: try encoder.encode(Self.contract), as: UTF8.self) + "\n"
        if GoldenSnapshotFixtureTests.isWriting {
            try json.write(to: file, atomically: true, encoding: .utf8)
        }
        #expect(try String(contentsOf: file, encoding: .utf8) == json, "the enum contract drifted")
        // Every case is a SCREAMING_SNAKE wire name, never a Swift identifier that Kotlin could not reproduce.
        for (name, cases) in Self.contract {
            #expect(!cases.isEmpty, "\(name)")
            #expect(Set(cases).count == cases.count, "\(name) has a duplicate wire name")
            for value in cases {
                #expect(value == value.uppercased(), "\(name).\(value) is not a wire name")
            }
        }
    }
}
