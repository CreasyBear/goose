@testable import GooseBiohack
import Testing

// `org.json` byte compatibility and the payload codecs (Android `BiohackJsonCodec` keys, defaults and refusals).

@Test func orgJsonWritesNumbersAndStringsLikeAndroid() throws {
    var o = OrgJsonObject()
    try o.put("integral", 150.0)
    try o.put("fraction", 5.5)
    try o.put("tiny", 0.00001)
    try o.put("big", 12_345_678.5)
    try o.put("huge", 1e20)
    try o.put("negZero", -0.0)
    try o.put("milli", 0.001)
    o.put("long", Int64(1_760_000_000))
    o.put("slash", "a/b \"q\" \\ \n\t\u{01}")
    o.put("flag", true)
    #expect(try o.toString() == #"{"integral":150,"fraction":5.5,"tiny":1.0E-5,"big":1.23456785E7,"huge":1.0E20,"negZero":-0,"milli":0.001,"long":1760000000,"slash":"a\/b \"q\" \\ \n\t\u0001","flag":true}"#)
    #expect(throws: OrgJsonError.self) { try o.put("nan", .nan) }
    // Re-putting a key keeps its slot; `put(name, null)` removes it.
    o.put("integral", "x")
    o.put("fraction", nil)
    #expect(o.keys.prefix(2) == ["integral", "tiny"])
}

@Test func orgJsonParsesLiteralsAndCoercesLikeJsonJava() throws {
    let o = try OrgJson.parseObject(#"{"i":5,"l":6000000000,"d":5.0,"e":1e3,"s":"7.9","t":"TRUE","n":null,'single':'q', bare: word}"#)
    #expect(o.opt("i") == .int(5) && o.opt("l") == .long(6_000_000_000) && o.opt("d") == .double(5) && o.opt("e") == .double(1000))
    #expect(try o.getString("d") == "5.0")            // `String.valueOf(Double)`
    #expect(try o.getInt("s") == 7)
    #expect(try o.getDouble("s") == 7.9)
    #expect(try o.getInt("l") == Int(Int32(truncatingIfNeeded: Int64(6_000_000_000))))  // `Long.intValue()` wraps
    #expect(try o.getBoolean("t"))
    #expect(o.isNull("n") && o.isNull("missing") && o.optString("n") == "null")
    #expect(o.optString("single") == "q" && o.optString("bare") == "word")
    #expect(throws: OrgJsonError.self) { _ = try o.getDouble("n") }
    #expect(throws: OrgJsonError.self) { _ = try OrgJson.parseObject("[1,2]") }
    #expect(throws: OrgJsonError.self) { _ = try OrgJson.parseObject(#"{"a":1,}"#) }
    #expect(try OrgJson.parseArray("[1,,2]") == [.int(1), .null, .int(2)])
}

@Test func javaDoubleToStringMatchesJdkLayout() {
    let cases: [(Double, String)] = [(1.0, "1.0"), (0.1, "0.1"), (100.0, "100.0"), (1e7, "1.0E7"), (9_999_999.0, "9999999.0"),
                                     (0.001, "0.001"), (0.0009, "9.0E-4"), (-2.5e-7, "-2.5E-7"), (123.456, "123.456"),
                                     (Double.greatestFiniteMagnitude, "1.7976931348623157E308")]
    // shortcut: subnormal extremes (Java prints `Double.MIN_VALUE` as 4.9E-324, shortest digits give 5.0E-324) are a known
    // boundary-watch case for the R6-01b-4b vault SHA; no stored value is subnormal.
    for (value, expected) in cases { #expect(OrgJson.javaDoubleToString(value) == expected, "\(value)") }
}

@Test func doseCodecKeepsAndroidKeysAndDefaults() throws {
    let d = try DoseEvent("d1", "caffeine", "Caffeine", 150, 1_760_000_000, 5.5, scheduleId: "s1", note: "a/b", overrideHalfLifeHours: 7,
                          sourceKind: .schedule, externalRefId: "sched:s1:1", utcOffsetSeconds: -18_000,
                          stack: try DoseStack(recipe: StackRecipe(name: "AM", signature: "sig"), version: 2, memberIds: ["d1", "d2"]))
    let json = try BiohackJsonCodec.encodeDose(d)
    #expect(json == #"{"id":"d1","compoundId":"caffeine","compoundName":"Caffeine","doseStack":{"name":"AM","signature":"sig","version":2,"members":["d1","d2"]},"doseMg":150,"takenAtEpochSec":1760000000,"halfLifeHours":5.5,"doseAmount":150,"doseUnit":"MG","route":"ORAL","formulation":"IMMEDIATE_RELEASE","fedState":"AUTO","scheduleId":"s1","doseUnknown":false,"note":"a\/b","overrideHalfLifeHours":7,"sourceKind":"SCHEDULE","externalRefId":"sched:s1:1","userModified":false,"utcOffsetSeconds":-18000}"#)
    #expect(try BiohackJsonCodec.decodeDose(json) == d)
    // A legacy six-field row decodes with Android's defaults, ignoring unknown keys.
    let legacy = try BiohackJsonCodec.decodeDose(#"{"id":"x","compoundId":"c","compoundName":"C","doseMg":2,"takenAtEpochSec":1,"halfLifeHours":3,"future":[1],"route":"bogus","scheduleId":"  "}"#)
    #expect(legacy.doseAmount == 2 && legacy.doseUnit == .mg && legacy.route == .oral && legacy.scheduleId == nil && legacy.utcOffsetSeconds == nil)
    // Invalid values throw instead of building an invalid dose.
    #expect(throws: PkInvalidArgument.self) {
        _ = try BiohackJsonCodec.decodeDose(#"{"id":"x","compoundId":"c","compoundName":"C","doseMg":-1,"takenAtEpochSec":1,"halfLifeHours":3}"#)
    }
    #expect(throws: PkInvalidArgument.self) {  // the stack must contain this dose
        _ = try BiohackJsonCodec.decodeDose(#"{"id":"x","compoundId":"c","compoundName":"C","doseMg":1,"takenAtEpochSec":1,"halfLifeHours":3,"doseStack":{"name":"n","signature":"s","version":1,"members":["y"]}}"#)
    }
}

@Test func customCompoundCodecRoundTripsAndRefusesReversedRanges() throws {
    let spec = PkCompoundSpec(id: "x", name: "X", category: .custom, defaultRoute: .oral, defaultFormulation: .immediateRelease, unitFamily: .mass,
                              defaultDose: DoseQuantity(10, .mg), model: .tissueStore(.init(linkedBiomarkerKey: "ferritin", steadyStateWeeks: 4...8, washoutDays: 30)),
                              provenance: PkProvenance(sourceTier: .userCustom, citation: "c", tmaxRangeHours: 1...2), qualitativeNotes: "",
                              aliases: ["b", "a"])
    let json = try BiohackJsonCodec.encodeCustomCompound(spec)
    #expect(json.contains(#""aliases":["a","b"]"#))
    #expect(try BiohackJsonCodec.decodeCustomCompound(json) == spec)
    let reversed = json.replacingOccurrences(of: #""steadyStateWeeksStart":4"#, with: #""steadyStateWeeksStart":9"#)
    #expect(throws: PkInvalidArgument.self) { _ = try BiohackJsonCodec.decodeCustomCompound(reversed) }
    let reversedTmax = json.replacingOccurrences(of: #""tmaxRangeStart":1"#, with: #""tmaxRangeStart":3"#)
    #expect(throws: PkInvalidArgument.self) { _ = try BiohackJsonCodec.decodeCustomCompound(reversedTmax) }
}

@Test func twinCodecFailsClosedAndKeepsTheMask() throws {
    let state = try GooseTwinPersistedState(lifetimeXp: 5, level: 2, unlockedGearMask: Int64(bitPattern: 0x8000_0000_0000_0001),
                                            pinnedMountOverride: .campfireChair, updatedEpochSec: 3)
    let json = try GooseTwinStateJsonCodec.encode(state)
    #expect(json.contains(#""gearMaskHex":"8000000000000001""#))
    #expect(GooseTwinStateJsonCodec.decodeOrNull(json) == state)
    #expect(GooseTwinStateJsonCodec.decodeOrNull("{not json") == nil)
    #expect(GooseTwinStateJsonCodec.decodeOrNull(#"{"v":0}"#) == nil)
    #expect(GooseTwinStateJsonCodec.decodeOrNull(#"{"gearMaskHex":"zz"}"#) == nil)
    // Out-of-range and unknown fields clamp or fall back, and an eye-bridge prop cannot be pinned as headgear.
    let clamped = try #require(GooseTwinStateJsonCodec.decodeOrNull(#"{"lv":999,"stg":0,"lin":"NOPE","headPin":"LAB_GOGGLES","xp":-4}"#))
    #expect(clamped.level == 200 && clamped.activeStage == 1 && clamped.activeLineage == .zenLotus && clamped.pinnedHeadOverride == nil && clamped.lifetimeXp == 0)
    #expect(GooseTwinStateJsonCodec.decodeOrDefault(nil) == GooseTwinPersistedState.defaults)
}

@Test func pendingFoodWriteTracksAndAcknowledgesDays() async throws {
    let store = try SqliteBiohackStore(path: nil, zone: storeZone, clock: fixedClock)
    let pending = PendingFoodWrite()
    let id = try await pending.begin(store, days: ["2026-12-09", "2026-12-10", "2026-12-09"])
    let payload = try #require(try await store.recoveries()[id])
    #expect(payload == #"{"kind":"foodSync","days":["2026-12-09","2026-12-10"]}"#)
    #expect(PendingFoodWrite.blocksExport(try OrgJson.parseObject(payload)))
    try await pending.acknowledgeReconciledDay(store, id: id, payload: payload, day: "2026-12-09")
    #expect(try await store.recoveries()[id] == payload)  // still active in this process: untouched
    await pending.release(id)
    try await pending.acknowledgeReconciledDay(store, id: id, payload: payload, day: "2026-12-09")
    let remaining = try #require(try await store.recoveries()[id])
    #expect(remaining == #"{"kind":"foodSync","days":["2026-12-10"]}"#)
    try await pending.acknowledgeReconciledDay(store, id: id, payload: remaining, day: "2026-12-10")
    #expect(try await store.recoveries()[id] == nil)
    #expect(!PendingFoodWrite.blocksExport(try OrgJson.parseObject(#"{"kind":"foodEdit","undoing":true,"reverted":false}"#)))
    #expect(PendingFoodWrite.blocksExport(try OrgJson.parseObject(#"{"kind":"foodRemoval","phase":"started"}"#)))
}

@Test func orgJsonParserMatchesAndroidOnMalformedInput() throws {
    // An unterminated block comment is an error, not end of input.
    #expect(throws: OrgJsonError("Unterminated comment")) { _ = try OrgJson.parseObject(#"{/*"a":1}"#) }
    #expect(try OrgJson.parseObject(#"{/* note */"a":1}"#).opt("a") == .int(1))
    // `JSONObject.put` refuses NaN and Infinity, even when they arrive as bare literals.
    #expect(throws: OrgJsonError.self) { _ = try OrgJson.parseObject(#"{"a":NaN}"#) }
    #expect(throws: OrgJsonError.self) { _ = try OrgJson.parseObject(#"{"a":-Infinity}"#) }
    #expect(try OrgJson.parseArray("[NaN]").count == 1)  // `JSONArray.put(Object)` has no such check
    // A `>` after either ':' or '=' is skipped.
    #expect(try OrgJson.parseObject(#"{"a":>1,"b"=>2,"c"=3}"#).keys == ["a", "b", "c"])
    #expect(try OrgJson.parseObject(#"{"a":>1}"#).opt("a") == .int(1))
}
