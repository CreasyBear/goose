import Testing
@testable import GooseBiohack

// A compound of the user's own: its id comes from the form and never from its name, and a person reads its name and never its id
// (LIBRARY-007 to LIBRARY-011, LIBRARY-013, LIBRARY-039, LIBRARY-045 to LIBRARY-048).

private let day = PkLocalDate(iso: "2026-03-08")!
private let noon = day.atStartOfDay(.utc) + 12 * 3_600

private func openStore() throws -> SqliteBiohackStore { try SqliteBiohackStore(path: nil, zone: .utc, clock: { noon }) }

private func form(_ name: String, id: String? = nil, unit: DoseUnit = .mg, route: Route = .subcutaneous, halfLife: Double? = nil,
                  peak: Double? = nil, absorbed: Double? = nil, usual: Double? = nil) -> NewCompound {
    NewCompound(requestId: id ?? "form of \(name)", name: name, unit: unit, route: route, halfLifeHours: halfLife, timeToPeakHours: peak,
                bioavailability: absorbed, usualAmount: usual)
}

private func added(_ store: SqliteBiohackStore, _ new: NewCompound) async throws -> PkCompoundSpec {
    guard case .added(let spec) = try await store.addCompound(new) else { throw PkInvalidArgument("\(new.name) is there already") }
    return spec
}

private func dose(_ id: String, _ compound: String, named name: String, _ amount: Double = 5, _ unit: DoseUnit = .mg) throws -> DoseEvent {
    try DoseEvent(id, compound, name, unit.family == .mass ? amount : 0, noon - 3_600, 4, doseAmount: amount, doseUnit: unit,
                  route: .subcutaneous, utcOffsetSeconds: 0)
}

private func program(_ compound: String) throws -> DoseSchedule {
    try DoseSchedule(id: "s", compoundId: compound, startEpochSec: day.plusDays(-1).atStartOfDay(.utc) + 9 * 3_600,
                     steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(5, .mg), intervalHours: 24, durationDays: 90)],
                     route: .subcutaneous)
}

@Test func theSameFormSavedTwiceIsOneCompound() async throws {
    let store = try openStore()
    var bpc = form(" BPC-157 ", id: "form", halfLife: 4.5, usual: 0.25)
    let first = try await added(store, bpc)
    let revision = try await store.journalRevision()
    #expect(try await store.addCompound(bpc) == .added(first))
    #expect(try await store.journalRevision() == revision)
    #expect(first.name == "BPC-157" && first.defaultRoute == .subcutaneous && first.defaultDose == DoseQuantity(0.25, .mg))
    #expect(!first.id.lowercased().contains("bpc") && !first.id.contains("form"))

    // A form that is used again for another compound does not write over its first.
    bpc.name = "TB-500"
    let another = bpc
    await #expect(throws: PkInvalidArgument.self) { try await store.addCompound(another) }
    #expect(try await store.listCustomCompounds() == [first])
}

@Test func aNameThatIsThereAlreadyIsAnsweredWithItsCompound() async throws {
    let store = try openStore()
    let nad = try await added(store, form("NAD"))
    #expect(try await store.addCompound(form(" nad ", unit: .iu)) == .exists(nad))
    #expect(try await store.addCompound(form("caffeine")) == .exists(PkCompoundCatalog.caffeine))
    #expect(try await store.addCompound(form("Ozempic")).compound.id == "semaglutide_sc")
    #expect(try await store.listCustomCompounds() == [nad])

    // Names that a slug would make the same.
    var ids = [nad.id]
    for name in ["NAD+", "NAD +", "N-A-D", "维生素", "Витамин", "💊", "💉"] { ids.append(try await added(store, form(name)).id) }
    #expect(Set(ids).count == ids.count)
    #expect(try await store.listCustomCompounds().first { $0.id == nad.id } == nad)
}

@Test func aDeletedCompoundIsNotTakenOverByTheNextOneOfItsName() async throws {
    let store = try openStore()
    let old = try await added(store, form("My peptide", id: "one", halfLife: 4))
    try await store.logDose(try dose("d", old.id, named: old.name))
    #expect(try await store.deleteCustomCompound(old.id))

    let new = try await added(store, form("My peptide", id: "two", unit: .iu))
    #expect(new.id != old.id)
    #expect(try await store.listCustomCompounds().first { $0.id == old.id } == old)
    #expect(try await store.getDoseById("d")?.compoundId == old.id)
    #expect(try await store.deletedCompoundIds() == [old.id])
    // The deleted one's own form, arriving late, does not bring it back.
    await #expect(throws: PkInvalidArgument.self) { try await store.addCompound(form("My peptide 2", id: "one")) }
    #expect(try await store.deletedCompoundIds() == [old.id])
}

@Test func aCompoundKeepsWhatWasGivenAndSaysWhatWasNot() async throws {
    let store = try openStore()
    let bare = try await added(store, form("Bare", route: .intramuscular))
    #expect(bare.halfLifeHours == nil && bare.defaultRoute == .intramuscular && bare.defaultDose == DoseQuantity(0, .mg))
    #expect(!GooseCompoundPlaces.hasCurve(bare))
    try await store.logDose(try dose("d", bare.id, named: bare.name))
    #expect(try await store.getDoseById("d")?.compoundName == "Bare")

    let half = try await added(store, form("Half", halfLife: 6))
    #expect(half.model == .bateman1Comp(.init(halfLifeHours: 6, timeToPeakHours: 1.5)))
    #expect(half.provenance.citation.contains("Time to peak 1.5 h, worked out from the half-life."))
    let whole = try await added(store, form("Whole", halfLife: 1_400, peak: 300, absorbed: 0.8))
    #expect(whole.model == .bateman1Comp(.init(halfLifeHours: 1_400, timeToPeakHours: 300, bioavailability: 0.8)))
    #expect(!whole.provenance.citation.contains("worked out"))
    #expect(try await store.listCustomCompounds().first { $0.id == whole.id } == whole)
}

/// A figure that nobody gave is an estimate on the form before the save, in the stored compound, in the answer to the other phone, and in
/// a compound that an older form stored.
@Test func aFigureThatNobodyGaveIsMarkedAsAnEstimate() async throws {
    let store = try openStore(), new = form("Half", halfLife: 6), words = "Time to peak 1.5 h, worked out from the half-life. All of a dose is taken as absorbed."
    #expect(new.assumes == words)
    #expect(form("", halfLife: 6, peak: 2).assumes == "All of a dose is taken as absorbed.")
    #expect(form("Bare").assumes == nil && form("Whole", halfLife: 6, peak: 2, absorbed: 0.8).assumes == nil && form("Wrong", halfLife: 0).assumes == nil)

    _ = try await added(store, new)
    let stored = try #require(try await store.listCustomCompounds().first)
    #expect(stored.estimates == [.timeToPeak, .shareAbsorbed] && stored.estimateNote == words)
    let sent = try OrgJson.parseObject(try BiohackJsonCodec.encodeListedCompound(stored, isDeleted: false))
    #expect(try sent.getString("estimateNote") == words)
    #expect(try !BiohackJsonCodec.encodeCustomCompound(stored).contains("estimate"))
    // The user's own half-life changes the curve, and the time to peak stays the one that was worked out.
    #expect(try stored.withUserOverrideHalfLife(9).estimates == [.timeToPeak, .shareAbsorbed])

    var older = stored
    older.provenance.citation = "User custom half-life 6.0h"
    #expect(older.estimateNote == words)
    #expect(PkCompoundCatalog.all.allSatisfy { $0.estimates.isEmpty })
}

@Test func whatAFormCannotMeanIsRefusedAndNothingIsWritten() async throws {
    let store = try openStore()
    let wrong = [
        form("  "), form("No form", id: " "), form("Zero", usual: 0), form("Less", usual: -1), form("Not a number", usual: .nan),
        form("Zero", halfLife: 0), form("Forever", halfLife: 8_761), form("Not a number", halfLife: .infinity), form("Before", halfLife: 5, peak: -1),
        form("Peak alone", peak: 2), form("Share alone", absorbed: 0.5), form("None", halfLife: 5, absorbed: 0), form("Over", halfLife: 5, absorbed: 1.1),
    ]
    for new in wrong { await #expect(throws: PkInvalidArgument.self, "\(new)") { try await store.addCompound(new) } }
    #expect(try await store.listCustomCompounds().isEmpty)
}

@Test func aCompoundKeepsItsKindOfUnitOnceSomethingNamesIt() async throws {
    let users: [@Sendable (SqliteBiohackStore, String) async throws -> Void] = [
        { store, id in try await store.logDose(try dose("d", id, named: "Mine")) },
        { store, id in try await store.upsertSchedule(try program(id)) },
        { store, id in
            try await store.saveInventoryLot(try InventoryLot(id: "v", compoundId: id, label: "v", mode: .vialReconstitution, initialAmount: 10,
                                                              unitLabel: "mg", vialMg: 10))
        },
    ]
    for use in users {
        let store = try openStore()
        let mine = try await added(store, form("Mine", id: "form", halfLife: 4))
        var changed = mine
        (changed.unitFamily, changed.defaultDose) = (.activity, DoseQuantity(0, .iu))
        try await store.upsertCustomCompound(changed)  // nothing names it yet
        try await store.upsertCustomCompound(mine)
        try await use(store, mine.id)

        let edit = changed
        await #expect(throws: PkInvalidArgument.self) { try await store.upsertCustomCompound(edit) }
        await #expect(throws: PkInvalidArgument.self) { try await store.addCompound(form("Mine", id: "form", unit: .iu, halfLife: 4)) }
        #expect(try await store.listCustomCompounds() == [mine])

        // Another unit of the same kind, and another half-life, are edits.
        var finer = mine
        (finer.defaultDose, finer.model) = (DoseQuantity(250, .mcg), .bateman1Comp(.init(halfLifeHours: 5, timeToPeakHours: 1)))
        try await store.upsertCustomCompound(finer)
        #expect(try await store.listCustomCompounds() == [finer])
    }
}

@Test func nobodyReadsAnId() async throws {
    let store = try openStore()
    let mine = try await added(store, form("My peptide"))
    // The iPhone sends a compound of the user's own by its id where the name goes.
    let sent = try dose("d", mine.id, named: mine.id)
    try await store.logDose(sent)
    try await store.logDose(sent)  // the same dose again
    #expect(try await store.getDoseById("d")?.compoundName == "My peptide")
    try await store.updateDose(sent)
    #expect(try await store.getDoseById("d")?.compoundName == "My peptide")
    _ = try await store.commitDoseWithReceipt(try dose("e", mine.id, named: mine.id), stackCaptureId: "e", commitUtcMs: noon * 1_000, requestId: "e")
    #expect(try await store.getDoseById("e")?.compoundName == "My peptide")

    // Android's library has compounds that the core does not know. Their doses are named, their programs are not.
    try await store.upsertSchedule(try program("kava"))
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: noon, zone: .utc).due.map(\.compoundName) == [CompoundName.unknown])
    try await store.logDose(try dose("k", "kava", named: "Kava", 250))
    #expect(try await DoseDueSlots.resolve(store: store, nowSec: noon, zone: .utc).due.map(\.compoundName) == ["Kava"])
    var edited = try dose("k", "kava", named: "kava", 250)
    edited.note = "with food"
    try await store.updateDose(edited)
    #expect(try await store.getDoseById("k")?.compoundName == "Kava")

    let draft = PendingDoseDraft(requestId: "r", compoundId: mine.id, compoundName: mine.id, amount: .known(value: 5, unit: .mg),
                                 route: .subcutaneous, formulation: .immediateRelease)
    let commit = try PendingDoseCommit.make(draft, lots: [], nowMs: noon * 1_000, zone: .utc, customCompounds: [mine]).get()
    #expect(commit.compoundName == "My peptide" && commit.sentence().contains("My peptide"))
    #expect(try commit.event(tapMs: noon * 1_000).compoundName == "My peptide")
}
