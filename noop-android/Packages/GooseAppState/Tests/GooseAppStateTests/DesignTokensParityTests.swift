import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

// Swift half of the design-token contract: every value in `spec/design-tokens.json` (generated from Kotlin by
// tools/gen_design_tokens.py) equals `GooseDesignTokens.swift`, both ways, and the 1,000-name compound fixture resolves
// to the same canonical key, FNV-1a hash and slot as Kotlin `GooseCompoundColors` (`DesignTokensParityTest.kt`).

private let noopAndroid = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent()

private func object(_ path: String) throws -> [String: Any] {
    let data = try Data(contentsOf: noopAndroid.appendingPathComponent(path))
    return try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any], "\(path) is not an object")
}

/// Re-read per use: a global `[String: Any]` is not Sendable, and the file is small.
private var tokens: [String: Any] {
    do { return try object("spec/design-tokens.json") } catch { fatalError("spec/design-tokens.json: \(error)") }
}

private func dict(_ any: Any?) -> [String: Any] { any as? [String: Any] ?? [:] }
private func num(_ any: Any?) -> Double { (any as? NSNumber)?.doubleValue ?? .nan }
private func int(_ any: Any?) -> Int { (any as? NSNumber)?.intValue ?? Int.min }
private func str(_ any: Any?) -> String? { any as? String }

/// JSON object keys in file order (JSONSerialization drops order; Kotlin and Swift both keep source order).
private func orderedKeys(_ path: [String]) throws -> [String] {
    let text = try String(contentsOf: noopAndroid.appendingPathComponent("spec/design-tokens.json"), encoding: .utf8)
    var lines = Substring(text).split(separator: "\n", omittingEmptySubsequences: false)[...]
    for (depth, key) in path.enumerated() {
        let indent = String(repeating: "  ", count: depth + 1)
        guard let at = lines.firstIndex(where: { $0.hasPrefix("\(indent)\"\(key)\": {") }) else { return [] }
        lines = lines[(at + 1)...]
    }
    let indent = String(repeating: "  ", count: path.count + 1)
    var keys: [String] = []
    for line in lines {
        if line.hasPrefix(String(indent.dropLast(2)) + "}") { break }
        guard line.hasPrefix(indent + "\""), !line.hasPrefix(indent + " ") else { continue }
        let rest = line.dropFirst(indent.count + 1)
        if let end = rest.firstIndex(of: "\"") { keys.append(String(rest[..<end])) }
    }
    return keys
}

@Test func formatIsOne() {
    #expect(int(tokens["tokensFormat"]) == 1)
}

@Test func primitivesMatchBothWays() throws {
    let json = dict(dict(tokens["color"])["primitives"])
    #expect(try orderedKeys(["color", "primitives"]) == GoosePrimitive.allCases.map(\.rawValue))
    for p in GoosePrimitive.allCases { #expect(str(json[p.rawValue]) == p.color.hex, "\(p)") }
    #expect(json.count == GoosePrimitive.allCases.count)
}

@Test func rolesMatchBothWays() throws {
    let color = dict(tokens["color"])
    let json = dict(color["roles"])
    #expect(try orderedKeys(["color", "roles"]) == GooseColorRole.allCases.map(\.rawValue))
    for role in GooseColorRole.allCases { #expect(str(json[role.rawValue]) == GooseColorRoles.dark[role].hex, "\(role)") }
    #expect(json.count == GooseColorRole.allCases.count)
    #expect((color["zoneColors"] as? [String]) == GooseColorRoles.dark.zoneColors.map(\.hex))
    #expect((tokens["compoundPalette"] as? [String]) == GooseColorRoles.dark.compoundPalette.map(\.hex))
}

@Test(arguments: [(false, false), (true, false), (false, true), (true, true)])
func variantsApplyLikeResolveGooseTokens(pureOled: Bool, highContrast: Bool) {
    let color = dict(tokens["color"])
    let variants = dict(color["variants"])
    var expected = dict(color["roles"]).compactMapValues { $0 as? String }
    if pureOled { for (k, v) in dict(dict(variants["pureOled"])["set"]) { expected[k] = v as? String } }
    if highContrast {
        let overrides = dict(variants["highContrast"])
        for (k, v) in dict(overrides["copyRole"]) { expected[k] = expected[v as? String ?? ""] }
        for (k, v) in dict(overrides["set"]) { expected[k] = v as? String }
    }
    let resolved = GooseColorRoles.dark.resolved(pureOled: pureOled, highContrast: highContrast)
    for role in GooseColorRole.allCases { #expect(resolved[role].hex == expected[role.rawValue], "\(role)") }
    #expect(resolved.zoneColors == GooseColorRoles.dark.zoneColors)
    #expect(resolved.compoundPalette == GooseColorRoles.dark.compoundPalette)

    let scrim = dict(color["materialScrim"])
    let base = resolved[try! #require(GooseColorRole(rawValue: str(scrim["role"]) ?? ""))]
    #expect(resolved.materialScrim == base.withAlpha8(UInt8(int(scrim["alpha8"]))))
    #expect(int(scrim["alpha8"]) == Int(Float(num(scrim["alpha"])) * 255 + 0.5)) // Compose packs alpha this way
}

@Test func typeMatchesBothWays() throws {
    let json = dict(tokens["type"])
    #expect(try orderedKeys(["type"]) == GooseTypeRole.allCases.map(\.rawValue))
    for role in GooseTypeRole.allCases {
        let j = dict(json[role.rawValue]), s = role.spec
        #expect(str(j["family"]) == s.family.rawValue, "\(role)")
        #expect(int(j["weight"]) == s.weight, "\(role)")
        #expect(num(j["size"]) == s.size, "\(role)")
        #expect(num(j["lineHeight"]) == s.lineHeight, "\(role)")
        #expect(num(j["letterSpacing"]) == s.letterSpacing, "\(role)")
        #expect((j["features"] as? [String]) == s.features, "\(role)")
        #expect(str(j["colorRole"]) == s.colorRole.rawValue, "\(role)")
        #expect(s.family.weights.contains(s.weight), "\(role) uses a weight its family does not ship")
    }
    let pub = dict(tokens["typePublic"])
    #expect(try orderedKeys(["typePublic"]) == GooseTypeRole.publicRoles.map(\.name))
    for (name, role) in GooseTypeRole.publicRoles { #expect(str(pub[name]) == role.rawValue, "\(name)") }

    let fonts = dict(tokens["fonts"])
    #expect(try orderedKeys(["fonts"]) == GooseFontFamily.allCases.map(\.rawValue))
    for family in GooseFontFamily.allCases {
        #expect((dict(fonts[family.rawValue])["weights"] as? [Int]) == family.weights, "\(family)")
    }
    #expect(num(tokens["monumentMaxFontScale"]) == GooseTypeLimits.monumentMaxFontScale)
    #expect(num(tokens["minReadableSp"]) == GooseTypeLimits.minReadableSp)
    #expect(GooseTypeLimits.clampedMonumentFontScale(2.0) == 1.15)
    #expect(GooseTypeLimits.clampedMonumentFontScale(1.0) == 1.0)
}

@Test func spacingAndRadiusMatchBothWays() throws {
    let names = try orderedKeys(["spacing"]) + orderedKeys(["spacingSpineOnly"])
    #expect(names == GooseSpacing.all.map(\.name))
    let values = dict(tokens["spacing"]).merging(dict(tokens["spacingSpineOnly"])) { a, _ in a }
    for (name, value) in GooseSpacing.all { #expect(num(values[name]) == value, "\(name)") }
    #expect(values.count == GooseSpacing.all.count)
    #expect((tokens["spacingSteps"] as? [NSNumber])?.map(\.doubleValue) == GooseSpacing.steps)
    // Deprecated off-scale steps (S6/S10/S14) are aliases Kotlin keeps for source compatibility; Swift never offers them.
    for (old, target) in dict(tokens["spacingDeprecated"]) {
        #expect(!GooseSpacing.all.contains { $0.name == old }, "\(old)")
        #expect(GooseSpacing.all.contains { $0.name == target as? String }, "\(old) -> \(target)")
    }
    #expect(GooseSpacing.dockedPageClearance == GooseSpacing.s32 + GooseSpacing.s32 + GooseSpacing.s12)

    let radius = dict(tokens["radius"])
    #expect(try orderedKeys(["radius"]) == GooseRadius.all.map(\.name))
    for (name, value) in GooseRadius.all { #expect(num(radius[name]) == value, "\(name)") }
    #expect((tokens["radiusPublic"] as? [String]) == GooseRadius.publicNames)
}

@Test func motionMatchesBothWays() throws {
    let motion = dict(tokens["motion"])
    let springs = dict(motion["springs"]), tweens = dict(motion["tweens"])
    #expect(try orderedKeys(["motion", "springs"]) == GooseMotionTokens.springs.map(\.name))
    for (name, spec) in GooseMotionTokens.springs {
        #expect(num(dict(springs[name])["dampingRatio"]) == spec.dampingRatio, "\(name)")
        #expect(num(dict(springs[name])["stiffness"]) == spec.stiffness, "\(name)")
    }
    #expect(try orderedKeys(["motion", "tweens"]) == GooseMotionTokens.tweens.map(\.name))
    for (name, spec) in GooseMotionTokens.tweens {
        let j = dict(tweens[name])
        #expect(int(j["durationMillis"]) == spec.durationMillis, "\(name)")
        #expect(int(j["delayMillis"]) == spec.delayMillis, "\(name)")
        let e = spec.easing
        #expect((j["cubicBezier"] as? [NSNumber])?.map(\.doubleValue) == [e.x1, e.y1, e.x2, e.y2], "\(name)")
    }
    let constants = motion.filter { $0.key != "springs" && $0.key != "tweens" }
    #expect(constants.count == GooseMotionTokens.constants.count)
    for (name, value) in GooseMotionTokens.constants { #expect(num(constants[name]) == value, "\(name)") }
}

@Test func sourceLabelsMatchBothWays() {
    let labels = dict(tokens["sourceLabels"])
    #expect((labels["kinds"] as? [String]) == GooseDataSourceKind.allCases.map(\.rawValue))
    let footer = dict(labels["footer"]), ios = dict(labels["footerIOS"]), inline = dict(labels["inlineSuffix"])
    for kind in GooseDataSourceKind.allCases {
        #expect(str(footer[kind.rawValue]) == kind.footerLabel(.android), "\(kind)")
        #expect(str(ios[kind.rawValue]) == kind.footerLabel(.ios), "\(kind)")
        #expect(str(inline[kind.rawValue]) == kind.inlineSuffix, "\(kind)")
    }
    #expect(GooseDataSourceKind.primaryStrap.footerLabel(.ios) == nil)
    #expect(GooseDataSourceKind.healthConnect.footerLabel(.ios) == "Apple Health")
    #expect(GooseDataSourceKind.healthConnect.footerLabel(.android) == "Health Connect")
}

@Test func glossaryMatchesBothWays() throws {
    let json = dict(tokens["glossary"])
    #expect(try orderedKeys(["glossary"]) == GooseGlossary.all.map(\.name))
    for (name, value) in GooseGlossary.all { #expect(str(json[name]) == value, "\(name)") }
    #expect(GooseGlossary.spo2 == "SpO\u{2082}")
}

@Test func slotEdgeCases() {
    #expect(GooseCompoundSlotResolver.canonicalKey("") == "")
    #expect(GooseCompoundSlotResolver.canonicalKey(" \t\u{A0}\u{3000} ") == "")
    #expect(GooseCompoundSlotResolver.fnv1a32UTF16("") == GooseCompoundSlots.fnvOffset)
    #expect(GooseCompoundSlotResolver.slot(for: "") == Int((GooseCompoundSlots.fnvOffset & Int32.max) % 12))
    #expect(GooseCompoundSlotResolver.slot(for: "Ozempic") == 6)
    #expect(GooseCompoundSlotResolver.slot(for: "caffeine", paletteSize: 1) == 0)
    #expect(KotlinText.trim("\u{1C}x\u{1F}") == "x")
    #expect(KotlinText.trim("\u{85}x") == "\u{85}x")
    // One surrogate pair hashes as two UTF-16 units, not one scalar.
    let pair = GooseCompoundSlotResolver.fnv1a32UTF16("\u{1F600}")
    let units = (GooseCompoundSlots.fnvOffset ^ 0xD83D) &* GooseCompoundSlots.fnvPrime
    #expect(pair == (units ^ 0xDE00) &* GooseCompoundSlots.fnvPrime)
}

@Test func tokensCrossConcurrencyDomains() async {
    let roles = await Task.detached { GooseColorRoles.dark.resolved(pureOled: true, highContrast: true) }.value
    #expect(roles.surfaceCanvas == GoosePrimitive.pureOledBlack.color)
    let spec = await Task.detached { GooseTypeRole.monument.spec }.value
    #expect(spec.features == ["tnum"])
    let slots = await withTaskGroup(of: Int.self, returning: [Int].self) { group in
        for name in ["caffeine", "Ozempic", "unknown thing", "🧪"] {
            group.addTask { GooseCompoundSlotResolver.slot(for: name) }
        }
        return await group.reduce(into: []) { $0.append($1) }
    }
    #expect(slots.count == 4)
    let motion = await Task.detached { (GooseMotionTokens.sheet, GooseDataSourceKind.healthConnect) }.value
    #expect(motion.0.dampingRatio == 0.85)
    #expect(motion.1.footerLabel(.ios) == "Apple Health")
}
