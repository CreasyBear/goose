import Testing
@testable import GooseBiohack

// A number is never read in a unit it was not typed in (PROGRAMS-013, PROGRAMS-047, LIBRARY-016, SUPPLY-035).

@Test(arguments: [
    ("250", DoseUnit.mcg, DoseUnit.mg, "0.25"), ("0.25", .mg, .mcg, "250"), ("0,125", .mg, .mcg, "125"), ("1.5", .g, .mg, "1500"),
    ("250", .mcg, .mcg, "250"),
    // No value in the new unit, or nothing that is an amount: the field is cleared.
    ("250", .mcg, .iu, ""), ("5", .iu, .mg, ""), ("0.5", .ml, .mg, ""), ("0", .mg, .mcg, ""), ("abc", .mg, .g, ""), ("1e3", .mg, .g, ""),
])
func changingTheUnitWritesTheSameDoseOrClearsIt(text: String, from: DoseUnit, to: DoseUnit, reads: String) {
    var entry = DoseAmountEntry(text: text, unit: from)
    entry.pickedUnit = to
    #expect(entry.text == reads && entry.unit == to)
}

@Test func anEditedAmountOpensInItsOwnUnitWithEveryDigit() throws {
    // Two steps of one program, each in the unit it was stored in.
    let steps = [DoseQuantity(500, .mcg), DoseQuantity(0.125, .mg)]
    let entries = steps.map(DoseAmountEntry.init)
    #expect(entries.map(\.text) == ["500", "0.125"])
    #expect(entries.compactMap(\.quantity) == steps)
    #expect(DoseAmountEntry(text: " ", unit: .mg).quantity == nil && DoseAmountEntry(text: "-5", unit: .mg).quantity == nil)
}

@Test func aPresetIsReadInItsOwnUnit() throws {
    func preset(_ mode: PkPresetMode, _ count: Double, _ unit: DoseUnit, strength: Double? = nil) throws -> DoseQuantity? {
        try PkPreset(id: "p", compoundId: "bpc_157", label: "p", mode: mode, unitStrengthMg: strength, defaultCountOrDose: count,
                     unit: unit).doseQuantity
    }
    #expect(try preset(.vialReconstitution, 250, .mcg) == DoseQuantity(250, .mcg))
    #expect(try preset(.clickPen, 2, .mcg, strength: 0.25) == DoseQuantity(500, .mcg))
    #expect(try preset(.capsuleTablet, 2, .mg) == nil)  // two capsules of nobody knows what are not 2 mg
    #expect(try preset(.capsuleTablet, 2, .iu, strength: 5) == nil)
}

@Test func aRestoredAmountWithAnUnknownUnitIsRefused() throws {
    func dose(_ fields: String) -> String {
        #"{"id":"d","compoundId":"bpc_157","compoundName":"BPC-157","doseMg":0.25,"takenAtEpochSec":1760000000,"halfLifeHours":4\#(fields)}"#
    }
    func read(_ fields: String) throws -> DoseQuantity {
        let event = try BiohackJsonCodec.decodeDose(dose(fields))
        return DoseQuantity(event.doseAmount, event.doseUnit)
    }
    #expect(try read(#","doseAmount":250,"doseUnit":"MCG""#) == DoseQuantity(250, .mcg))
    // Both ways of writing the micro sign.
    #expect(try read(",\"doseAmount\":250,\"doseUnit\":\"\u{3BC}g\"") == DoseQuantity(250, .mcg))
    #expect(try read(",\"doseAmount\":250,\"doseUnit\":\"\u{B5}g\"") == DoseQuantity(250, .mcg))
    expectInvalid { _ = try read(#","doseAmount":250,"doseUnit":"micro""#) }
    // An amount that lost its unit is what `doseMg` says it was. It is not 250 mg.
    #expect(try read(#","doseAmount":250"#) == DoseQuantity(0.25, .mg))
    #expect(try read("") == DoseQuantity(0.25, .mg))

    let preset = #"{"id":"p","compoundId":"bpc_157","label":"p","mode":"VIAL_RECONSTITUTION","defaultCountOrDose":250,"unit":"micro"}"#
    expectInvalid { _ = try BiohackJsonCodec.decodePreset(preset) }
}
