import Foundation
import Testing
@testable import GooseAppState
import GooseBiohack
import WhoopStore

// The core's dose rules on the sample person's own journal (`spec/sample-person.json`): Tue 22 December 2026, 21:00, in Perth.
// What a rule should answer is read from the file's `expected` and `scenarios`, so neither is typed in here.

struct SamplePerson {
    static let perth = PkZone.fixed(offsetSec: 8 * 3_600)

    let journal: SqliteBiohackStore
    let file: [String: Any]

    init() async throws {
        var folder = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { folder.deleteLastPathComponent() }
        let json = try String(contentsOf: folder.appendingPathComponent("spec/sample-person.json"), encoding: .utf8)
        file = try #require(try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        let now = Self.at("2026-12-22T21:00")
        journal = try SqliteBiohackStore(path: nil, zone: Self.perth, clock: { now })
        _ = try await GooseSamplePerson.seed(json: json, journal: journal, strap: try await WhoopStore.inMemory(), clock: .file)
    }

    /// `2026-12-22T21:00`, on the clock in Perth.
    static func at(_ text: String) -> Int64 {
        let parts = text.split(separator: "T"), clock = parts[1].split(separator: ":").compactMap { Int64($0) }
        return PkLocalDate(iso: String(parts[0]))!.atStartOfDay(perth) + clock[0] * 3_600 + clock[1] * 60
    }

    func at(_ path: String...) -> Any? {
        var here: Any? = file
        for key in path { here = (here as? [String: Any])?[key] }
        return here
    }

    func vial(_ letter: String) async throws -> InventoryLot {
        try #require(try await journal.listInventoryLots(compoundId: nil, activeOnly: false).first { $0.label == "Vial \(letter)" })
    }

    func due(_ moment: String) async throws -> DoseDueState {
        try await DoseDueSlots.resolve(store: journal, nowSec: Self.at(moment), zone: Self.perth)
    }

    func dose(_ compound: String, at moment: String) async throws -> DueDose? {
        try await due(moment).due.first { $0.compoundId == compound }
    }

    /// One dose as the Log dose sheet checks it before a save.
    func make(_ compound: String, _ amount: Double, _ unit: DoseUnit, from lot: InventoryLot? = nil, taken: String? = nil, now: String,
              takenFromVial: Bool = false, route: Route = .subcutaneous) async throws -> Result<PendingDoseCommit, PendingDoseBlockedError> {
        let draft = PendingDoseDraft(
            requestId: UUID().uuidString, compoundId: compound, compoundName: compound, amount: .known(value: amount, unit: unit), route: route,
            formulation: .immediateRelease, lot: lot.map { .confirmed(lotId: $0.id, presetId: $0.presetId, source: .userPicked) } ?? .notRecorded,
            when: taken.map { .at(epochSec: Self.at($0)) } ?? .now, zoneId: "Australia/Perth", takenFromVial: takenFromVial)
        return PendingDoseCommit.make(
            draft, lots: try await journal.listInventoryLots(compoundId: nil, activeOnly: false), nowMs: Self.at(now) * 1_000, zone: Self.perth,
            customCompounds: try await journal.listCustomCompounds(), presets: try await journal.listPresets(compoundId: nil))
    }

    func save(_ commit: PendingDoseCommit) async throws -> String {
        let event = try commit.event(tapMs: commit.nowMs)
        _ = try await journal.commitDoseWithReceipt(event, stackCaptureId: "test:\(event.id)", commitUtcMs: commit.nowMs, requestId: event.id,
                                                    takenFromVial: commit.draft.takenFromVial ? [event.id] : [])
        return event.id
    }

    /// Fri 25 December: a second vial of BPC-157, at half the strength of the first.
    func mixVialE() async throws {
        _ = try await journal.reconstituteAndActivateVial(try ReconstituteVialInput(
            compoundId: "bpc_157", label: "Vial E", vialMg: 5, diluentMl: 2, targetDoseAmount: 250, targetDoseUnit: .mcg, lowThresholdDoses: 0,
            shelfLifeDays: 35, route: .subcutaneous, reconstitutedAtEpochSec: Self.at("2026-12-25T10:00"), deactivatePreviousLots: false))
    }
}

private func reasons(_ result: Result<PendingDoseCommit, PendingDoseBlockedError>) -> [DoseRefusal.Reason] {
    if case .failure(let blocked) = result { blocked.refusals.map(\.reason) } else { [] }
}

// MARK: Step 2, and the seeder

@Test func everyVialEndsWithWhatTheFileSaysIsLeft() async throws {
    let person = try await SamplePerson()
    let vials = try #require(person.file["vials"] as? [[String: Any]])
    let schedules = try await person.journal.activeSchedules(), presets = try await person.journal.listPresets(compoundId: nil)
    let now = SamplePerson.at("2026-12-22T21:00")
    let history = try await person.journal.supplyHistory(schedules, nowEpochSec: now, zone: SamplePerson.perth)
    let limits: [DosesLeftLimit: String] = [.amount: "amount", .useBy: "use by", .expired: "expired"]
    for vial in vials {
        let name = try #require(vial["name"] as? String), said = try #require(vial["dosesLeft"] as? [String: Any])
        let lot = try await person.vial(name)
        #expect(abs(lot.remainingAmount - (vial["leftMg"] as! Double)) < 1e-9, "Vial \(name) holds \(lot.remainingAmount)")
        let supply = try LotSupplyEvaluator.supply(lot: lot, presets: presets, schedules: schedules, history: history, nowEpochSec: now,
                                                   zone: SamplePerson.perth)
        let left = try #require(supply.dosesLeft)
        #expect(left.count == said["doses"] as? Int && limits[left.limit] == said["limit"] as? String, "Vial \(name): \(left)")
        #expect(supply.draw.map { abs($0.units - (vial["drawUnitsU100"] as! Double)) < 1e-9 } ?? (vial["drawUnitsU100"] == nil), "Vial \(name)")
        #expect(supply.draw == nil || supply.draw?.lotLabel == "Vial \(name)")
    }
}

@Test func aDoseThatIsDueNowIsCountedOnceAmongTheDosesLeft() async throws {
    let person = try await SamplePerson()
    // Sat 26 December, 21:01: the weekly dose is due and not taken. Then it is taken.
    let due = try #require(try await person.dose("semaglutide_sc", at: "2026-12-26T21:01"))
    #expect(due.drawLot?.label == "Vial A" && due.drawLot?.dosesLeft?.count == 4 && due.drawLot?.dosesLeft?.limit == .useBy)
    _ = try await IntakeCommit.takeDue(slotKeys: [due.slotKey], shown: [due.slotKey: ShownDose(due)], lotDecisions: [due.scheduleId: try #require(due.drawLot).decision],
                                       store: person.journal, nowMs: SamplePerson.at("2026-12-26T21:01") * 1_000, zone: SamplePerson.perth)
    let schedules = try await person.journal.activeSchedules(), now = SamplePerson.at("2026-12-26T21:02")
    let after = try LotSupplyEvaluator.supply(
        lot: try await person.vial("A"), presets: [], schedules: schedules,
        history: try await person.journal.supplyHistory(schedules, nowEpochSec: now, zone: SamplePerson.perth), nowEpochSec: now, zone: SamplePerson.perth)
    #expect(after.dosesLeft?.count == 3)
}

// MARK: Steps 1 and 5

@Test func aDoseFarAboveTheUsualIsAskedAboutWithBothDraws() async throws {
    let person = try await SamplePerson()
    let doses = try await person.journal.listAllDoses(), customs = try await person.journal.listCustomCompounds()
    func habit(_ id: String) -> CompoundHabit {
        CompoundHabit(compoundId: id, doses: doses.map(DoseDueSlots.DoseEvidence.init),
                      spec: GoosePkSampling.resolveSpec(id, customCompounds: customs))
    }
    let usual = try #require(person.at("expected", "usualDose") as? [String: String])
    for (id, said) in usual { #expect(habit(id).usual?.quantity.exactText == said && habit(id).usual?.source == .yours, "\(id)") }

    let scenario = try #require(person.at("scenarios", "saturday", "tenTimes") as? [String: Any])
    let recent = doses.filter { $0.compoundId == "semaglutide_sc" }.map { DoseQuantity($0.doseAmount, $0.doseUnit) }
    let vialA = try await person.vial("A")
    let commit = try await person.make("semaglutide_sc", 2.5, .mg, from: vialA, now: "2026-12-26T21:01").get()
    let large = try #require(commit.largeAmount(recent: recent))
    #expect(large.typed.exactText == scenario["typed"] as? String && large.usual.exactText == scenario["usual"] as? String)
    #expect(abs(large.multiple - 10) < 1e-9)
    #expect(abs(try #require(large.typedDraw).units - (scenario["drawUnitsU100"] as! Double)) < 1e-9)
    #expect(large.usualDraw?.lotLabel == "Vial A" && large.typedDraw?.lotLabel == "Vial A")
    // The same dose typed in mL is as large.
    #expect(try await person.make("semaglutide_sc", 0.5, .ml, from: vialA, now: "2026-12-26T21:01").get().largeAmount(recent: recent) != nil)
    // The dose the program gives is not.
    #expect(try await person.make("semaglutide_sc", 0.25, .mg, from: vialA, now: "2026-12-26T21:01").get().largeAmount(recent: recent) == nil)
}

@Test func whatNobodyKnowsIsMissingAndNeverZero() async throws {
    let person = try await SamplePerson()
    let own = try #require(try await person.journal.listCustomCompounds().first { $0.id == "bpc_157" })
    #expect(own.defaultDose.amount == 0 && UsualDose(logged: [], spec: own) == nil)
    #expect(PendingDoseLargeAmount(DoseQuantity(250, .mg), usualOf: own) == nil)
    // Two doses are not enough to go by, and there is no dose of the catalogue's to fall back on.
    #expect(UsualDose(logged: [DoseQuantity(250, .mcg), DoseQuantity(250, .mcg)], spec: own) == nil)

    let doses = try await person.journal.listAllDoses().map(DoseDueSlots.DoseEvidence.init)
    let bpc = CompoundHabit(compoundId: "bpc_157", doses: doses, spec: own)
    #expect(bpc.lastUnit == .mcg && bpc.lastRoute == .subcutaneous)
    let never = CompoundHabit(compoundId: "tirzepatide_sc", doses: doses, spec: PkCompoundCatalog.findByIdOrAlias("tirzepatide_sc"))
    #expect(never.lastUnit == nil && never.lastRoute == nil && never.usual?.source == .goose)
}

// MARK: Step 3

@Test func aDoseFromAnExpiredVialIsAskedAboutAndSavedAfterAYes() async throws {
    let person = try await SamplePerson()
    let vialB = try await person.vial("B")
    func dose(taken: String?, word: Bool) async throws -> Result<PendingDoseCommit, PendingDoseBlockedError> {
        try await person.make("semaglutide_sc", 0.25, .mg, from: vialB, taken: taken, now: "2026-12-22T21:00", takenFromVial: word)
    }
    for taken in ["2026-12-20T21:00", nil] {
        let asked = try await dose(taken: taken, word: false)
        #expect(reasons(asked) == [.expiredLot])
        if case .failure(let question) = asked { #expect(question.asksIfTaken) }
        // The dose is what happened, also when it was just now.
        #expect(reasons(try await dose(taken: taken, word: true)) == [])
    }
    #expect(try await person.journal.getInventoryLot(vialB.id)?.remainingAmount == vialB.remainingAmount)

    let commit = try await dose(taken: "2026-12-20T21:00", word: true).get()
    #expect(PendingDoseCommit.savedLines([commit]).joined().contains("expired") && commit.draw?.lotLabel == "Vial B")
    // The store asks again, and does not take the page's word for another dose.
    let event = try commit.event(tapMs: commit.nowMs, doseId: "now")
    await #expect(throws: DoseStackCommitError.self) {
        _ = try await person.journal.commitDoseWithReceipt(event, stackCaptureId: "now", commitUtcMs: commit.nowMs, requestId: "now",
                                                            takenFromVial: ["other"])
    }
    let id = try await person.save(commit)
    #expect(try await person.journal.getInventoryLot(vialB.id)?.remainingAmount == vialB.remainingAmount - 0.25)

    // Saved once, it says so by itself: a later edit needs no word, and a screen reads it from the dose and the vial.
    var saved = try #require(try await person.journal.getDoseById(id))
    #expect(VialRule.hadExpired(vialB, for: saved))
    saved.note = "after dinner"
    try await person.journal.updateDose(saved)
    #expect(try await person.journal.getDoseById(id)?.note == "after dinner")
}

// MARK: Step 4

@Test func aDoseLoggedByHandFillsItsSlotOrIsAskedAboutOnce() async throws {
    let person = try await SamplePerson()
    let evening = "2026-12-22T21:40"
    func slot() async throws -> DueDose? { try await person.dose("bpc_157", at: evening) }
    func log(_ amount: Double, _ unit: DoseUnit) async throws -> String {
        try await person.save(try await person.make("bpc_157", amount, unit, taken: "2026-12-22T21:32", now: evening).get())
    }
    let due = try #require(try await slot())
    #expect(due.nearDose == nil)

    // The same amount, in another unit, is that dose. When it is deleted the slot is due again.
    let same = try await log(0.25, .mg)
    #expect(try await slot() == nil)
    #expect(try await IntakeCommit.takeDue(slotKeys: [due.slotKey], shown: [due.slotKey: ShownDose(due)], store: person.journal, nowMs: SamplePerson.at(evening) * 1_000,
                                           zone: SamplePerson.perth) == .alreadyLogged)
    #expect(try await person.journal.deleteDose(same))
    #expect(try await slot()?.slotKey == due.slotKey)

    // Another amount leaves it due and is asked about. "No" ends the question, "Yes" fills the slot with the dose as it was logged.
    func answer(_ dose: String, _ yes: Bool) async throws -> Bool {
        try await IntakeCommit.answerNearDose(slotKey: due.slotKey, doseId: dose, wasTheDueDose: yes, store: person.journal,
                                              nowMs: SamplePerson.at(evening) * 1_000, zone: SamplePerson.perth)
    }
    let other = try await log(200, .mcg)
    let near = try #require(try await slot()?.nearDose)
    #expect(near.doseId == other && near.amount == 200 && near.unit == .mcg)
    #expect(try await answer(other, false))
    #expect(try await slot()?.slotKey == due.slotKey)
    #expect(try await slot()?.nearDose == nil)

    let third = try await log(300, .mcg)
    #expect(try await slot()?.nearDose?.doseId == third)
    #expect(try await answer(third, true))
    #expect(try await slot() == nil)
    let kept = try #require(try await person.journal.getDoseById(third))
    #expect(kept.doseAmount == 300 && kept.doseUnit == .mcg && kept.externalRefId == due.slotKey)
}

// MARK: Step 6

@Test func aVialIsOfferedWithAllThatTellsItApartAndNoneIsPickedOfTwo() async throws {
    let person = try await SamplePerson()
    let only = try #require(try await person.dose("bpc_157", at: "2026-12-22T21:30")?.drawLot)
    #expect(only.label == "Vial C" && only.draw?.concentrationMgPerMl == 5 && only.draw?.lotLabel == "Vial C")
    #expect(only.milliliters == 0.05 && only.mixedDayIso == "2026-12-01" && only.useByIso == "2027-01-05" && only.dosesLeft?.count == 7)

    try await person.mixVialE()
    let moments = ["2026-12-26T21:30", "2026-12-26T21:31"]
    for moment in moments {
        let due = try #require(try await person.dose("bpc_157", at: moment))
        #expect(due.drawLot == nil && due.usableLots.map(\.label) == ["Vial C", "Vial E"], "\(moment)")
        // The same dose is twice the units from the weaker vial, and each says whose units they are.
        #expect(due.usableLots.map(\.draw?.lotLabel) == ["Vial C", "Vial E"])
        #expect(abs(try #require(due.usableLots[1].u100Units) - 2 * (try #require(due.usableLots[0].u100Units))) < 1e-9)
    }
    // Part of a stack was saved: the other dose still has no vial of the core's choosing.
    let now = SamplePerson.at("2026-12-26T21:31") * 1_000
    let weekly = try #require(try await person.dose("semaglutide_sc", at: "2026-12-26T21:31"))
    _ = try await IntakeCommit.takeDue(slotKeys: [weekly.slotKey], shown: [weekly.slotKey: ShownDose(weekly)], store: person.journal, nowMs: now, zone: SamplePerson.perth)
    let left = try #require(try await person.dose("bpc_157", at: "2026-12-26T21:32"))
    #expect(left.drawLot == nil)

    // Taken with no vial named, it draws from none of them.
    let before = try await person.journal.listInventoryLots(compoundId: nil, activeOnly: false).map(\.remainingAmount)
    _ = try await IntakeCommit.takeDue(slotKeys: [left.slotKey], shown: [left.slotKey: ShownDose(left)], store: person.journal, nowMs: now + 60_000, zone: SamplePerson.perth)
    #expect(try await person.journal.findDoseByExternalRef(left.slotKey)?.lotId == nil)
    #expect(try await person.journal.listInventoryLots(compoundId: nil, activeOnly: false).map(\.remainingAmount) == before)
}

@Test func aDoseThatIsNotSavedStillSaysHowMuchAndFromWhichVial() async throws {
    let person = try await SamplePerson()
    let vialC = try await person.vial("C")
    let blocked = try await person.make("bpc_157", 2, .mg, from: vialC, now: "2026-12-22T21:31")
    guard case .failure(let error) = blocked, let refusal = error.refusals.first else { Issue.record("it was let through"); return }
    #expect(refusal.reason == .lotTooSmall && refusal.amount == 2 && refusal.unit == .mg)
    #expect(refusal.draw?.lotLabel == "Vial C" && refusal.draw?.concentrationMgPerMl == 5)
}

@Test func aStackIsWeighedAgainstItsVialWhateverUnitsItIsTypedIn() async throws {
    let person = try await SamplePerson()
    let vialC = try await person.vial("C"), now = "2026-12-22T21:31"
    // 1.75 mg is left. 1.5 mg fits, and 0.1 mL at 5 mg/mL is another 0.5 mg.
    let stack = [try await person.make("bpc_157", 1.5, .mg, from: vialC, now: now).get(),
                 try await person.make("bpc_157", 0.1, .ml, from: vialC, now: now).get()]
    let short = PendingDoseCommit.shortfalls(stack, lots: [vialC])
    #expect(short.map(\.index) == [1] && short.first?.lotLabel == "Vial C")
    let first = try #require(short.first)
    #expect(abs(first.neededAmount - 0.5) < 1e-9 && abs(first.leftAmount - 0.25) < 1e-9)
    // A page that can ask ("Was it taken from this vial?") gets the refusal for the whole stack, and nothing is taken (REFUSE-1).
    await #expect(throws: DoseStackCommitError.self) {
        _ = try await person.journal.commitDoseStackWithReceipt(try stack.map { try $0.event(tapMs: $0.nowMs) }, stackCaptureId: "asked",
                                                                commitUtcMs: SamplePerson.at(now) * 1_000, requestId: "asked",
                                                                takenFromVial: [])
    }
    #expect(try await person.vial("C").remainingAmount == vialC.remainingAmount)

    // The user says of the second that it came from this vial. Both are saved, and one Undo puts back the 1.75 mg.
    let yes = [stack[0], try await person.make("bpc_157", 0.1, .ml, from: vialC, now: now, takenFromVial: true).get()]
    #expect(PendingDoseCommit.shortfalls(yes, lots: [vialC]).isEmpty)
    let doses = try yes.map { try $0.event(tapMs: $0.nowMs) }
    let receipt = try await person.journal.commitDoseStackWithReceipt(
        doses, stackCaptureId: "yes", commitUtcMs: SamplePerson.at(now) * 1_000, requestId: "yes", takenFromVial: [doses[1].id])
    #expect(receipt.stockLotEffects[0].lotCountedShort == nil && abs((receipt.stockLotEffects[1].lotCountedShort ?? 0) - 0.25) < 1e-9)
    #expect(try await person.vial("C").remainingAmount == 0)
    #expect(try await person.journal.undo(operationId: receipt.operationId, nowMs: SamplePerson.at(now) * 1_000 + 1) == .done)
    #expect(abs(try await person.vial("C").remainingAmount - vialC.remainingAmount) < 1e-9)
}

// MARK: Step 7

@Test func aSnoozedDoseIsStillDueWithTheTimeItsReminderComes() async throws {
    let person = try await SamplePerson()
    let scenario = try #require(person.at("scenarios", "snoozed", "oneOfTwo") as? [String: String])
    let moment = try #require(scenario["at"]), until = SamplePerson.at("2026-12-26T" + (try #require(scenario["until"])))
    // The file's journal ends on 22 December. The morning stack of the 26th is taken, or it would be due as well.
    let morning = "2026-12-26T07:31"
    let stack = try await person.due(morning).split(nowSec: SamplePerson.at(morning)).now.flatMap(\.doses)
    #expect(Set(stack.map(\.compoundId)) == ["rhodiola_rosea", "magnesium_glycinate"])
    _ = try await IntakeCommit.takeDue(slotKeys: stack.map(\.slotKey), shown: Dictionary(uniqueKeysWithValues: stack.map { ($0.slotKey, ShownDose($0)) }), store: person.journal, nowMs: SamplePerson.at(morning) * 1_000,
                                       zone: SamplePerson.perth)
    let plain = try await person.due(moment)
    let weekly = try #require(plain.due.first { $0.compoundId == scenario["compound"] })
    let other = try #require(plain.due.first { $0.compoundId == scenario["other"] })

    let tapped = until - DoseSnoozes.lastsSec
    #expect(try await DoseSnoozes.start(weekly.slotKey, tappedAtSec: tapped, store: person.journal, nowSec: tapped, zone: SamplePerson.perth) == until)
    let snoozed = try await person.due(moment)
    // The same doses with the same vials, whether or not anyone knows of the snooze.
    #expect(snoozed.due.map(\.slotKey) == plain.due.map(\.slotKey) && snoozed.due.map(\.usableLots) == plain.due.map(\.usableLots))
    #expect(snoozed.split(nowSec: SamplePerson.at(moment)).now.flatMap(\.doses).count == 2)
    #expect(snoozed.due.first { $0.slotKey == weekly.slotKey }?.snoozedUntilSec == until)
    #expect(snoozed.due.first { $0.slotKey == other.slotKey }?.snoozedUntilSec == nil)
}

// MARK: Steps 8 and 9

@Test func aVialIsJudgedAsItWasWhenTheDoseWasTaken() async throws {
    let person = try await SamplePerson()
    // Tue 22 December, 20:00: a new vial is mixed the old way, which closes the two before it.
    _ = try await person.journal.reconstituteAndActivateVial(try ReconstituteVialInput(
        compoundId: "semaglutide_sc", label: "Vial F", vialMg: 10, diluentMl: 2, targetDoseAmount: 0.25, targetDoseUnit: .mg, lowThresholdDoses: 0,
        shelfLifeDays: 30, route: .subcutaneous, reconstitutedAtEpochSec: SamplePerson.at("2026-12-22T20:00"), deactivatePreviousLots: true))
    let now = "2026-12-22T21:00", a = try await person.vial("A"), b = try await person.vial("B"), f = try await person.vial("F")
    #expect(!a.isActiveDraw && !b.isActiveDraw && f.isActiveDraw)
    func asked(_ lot: InventoryLot, _ amount: Double, _ taken: String?, word: Bool = false) async throws -> [DoseRefusal.Reason] {
        reasons(try await person.make("semaglutide_sc", amount, .mg, from: lot, taken: taken, now: now, takenFromVial: word))
    }
    // While Vial B was open, and before Vial A was mixed. It does not matter that B holds less than the second dose.
    for amount in [0.25, 1] {
        #expect(try await asked(b, amount, "2026-12-05T22:00") == [])
        #expect(try await asked(a, amount, "2026-12-05T22:00") == [.lotNotMixedYet])
    }
    // After Vial B's last day, and still before Vial A.
    #expect(try await asked(b, 0.25, "2026-12-16T21:00") == [.expiredLot])
    #expect(try await asked(b, 0.25, "2026-12-16T21:00", word: true) == [])
    #expect(try await asked(a, 0.25, "2026-12-16T21:00") == [.lotNotMixedYet])
    // Once Vial A was mixed.
    #expect(try await asked(a, 0.25, "2026-12-18T09:00") == [])
    // Closed by now: neither, whatever is said.
    #expect(try await asked(a, 0.25, nil) == [.lotClosed])
    #expect(try await asked(b, 0.25, nil, word: true).first == .lotClosed)

    // The list has the closed vial with its day, and the core does not pick it.
    let lots = try await person.journal.listInventoryLots(compoundId: nil, activeOnly: false)
    let then = DoseDueSlots.usableLots(compoundId: "semaglutide_sc", quantity: DoseQuantity(0.25, .mg), route: .subcutaneous, lots: lots,
                                       presets: [], atSec: SamplePerson.at("2026-12-20T09:00"), zone: SamplePerson.perth)
    #expect(then.map(\.label) == ["Vial A"] && then.first?.closedDayIso == "2026-12-22" && DoseDueSlots.drawLot(among: then) == nil)

    // The dose took more than was left. The vial is empty, still closed, and what is counted of the open ones has not changed.
    let counter = try await person.journal.getInventory("semaglutide_sc")?.remainingAmount
    _ = try await person.save(try await person.make("semaglutide_sc", 1, .mg, from: b, taken: "2026-12-05T22:00", now: now).get())
    let after = try await person.vial("B")
    #expect(after.remainingAmount == 0 && !after.isActiveDraw)
    #expect(try await person.journal.getInventory("semaglutide_sc")?.remainingAmount == counter)
}

@Test func aVialLastsThroughItsLastDayOnTheClockWhereTheDoseIsTaken() async throws {
    let person = try await SamplePerson()
    let vialC = try await person.vial("C")
    func answer(_ moment: String, zone: PkZone = SamplePerson.perth) -> VialRule.Answer {
        VialRule.answer(vialC, compoundId: "bpc_157", quantity: DoseQuantity(250, .mcg), route: .subcutaneous, atSec: SamplePerson.at(moment),
                        presets: [], zone: zone)
    }
    // Its last day is Tue 5 January, and that day ends at 04:00 the next morning.
    for moment in ["2027-01-05T23:00", "2027-01-06T03:59"] { #expect(answer(moment) == .gives(draw: 0.25), "\(moment)") }
    #expect(answer("2027-01-06T04:00") == .refuses(.expiredLot))
    // The same moment is still the evening of the 5th five hours to the west.
    #expect(answer("2027-01-06T04:00", zone: .fixed(offsetSec: 3 * 3_600)) == .gives(draw: 0.25))
}

@Test func aVialWithNoWaterIsNeverOffered() async throws {
    let person = try await SamplePerson()
    let blocked = reasons(try await person.make("tirzepatide_sc", 2.5, .mg, from: try await person.vial("D"), now: "2026-12-22T21:00"))
    #expect(blocked == [.lotNotMixedYet])
}

// MARK: The levels

/// The file says what the model gives, with the meals that were eaten: a coffee after a meal is taken up later than one on an empty
/// stomach. The levels are written as a page writes them, whole from 10 and with two figures below 1.
@Test func theLevelsOfTheFileAreTheOnesTheModelGives() async throws {
    let person = try await SamplePerson()
    let meals = try #require(person.at("food", "meals") as? [[String: Any]]).compactMap { ($0["at"] as? String).map { SamplePerson.at($0) } }
    let groups = GoosePkSampling.groupByCompound(try await person.journal.listAllDoses().map { try $0.toPkDoseInput() },
                                                 customCompounds: try await person.journal.listCustomCompounds())
    func levels(_ compound: String, _ moments: [Int64]) throws -> [Double] {
        let group = try #require(groups.first { $0.spec.id == compound })
        return try GoosePkSampling.levels(group.spec, group.doses, at: moments, meals: meals).central
    }
    for (key, moment) in [("levelNow", "2026-12-22T21:00"), ("levelAtBed", "2026-12-22T23:00"), ("levelMondayBed", "2026-12-21T23:00")] {
        for (compound, expected) in try #require(person.at("expected", key) as? [String: Double]) {
            let level = try levels(compound, [SamplePerson.at(moment)])[0]
            #expect(abs(level - expected) <= (expected < 1 ? 0.005 : 0.5), "\(key) \(compound): \(level)")
        }
    }
    let peak = SamplePerson.at(try #require(person.at("expected", "caffeinePeak", "at") as? String))
    let around = try levels("caffeine", [peak - 300, peak, peak + 300])
    #expect(around.max() == around[1] && around[1].rounded() == person.at("expected", "caffeinePeak", "level") as? Double)
    let below = SamplePerson.at(try #require(person.at("expected", "caffeineBelow50At") as? String))
    let crossing = try levels("caffeine", [below, below + 60])
    #expect(crossing[0] >= 50 && crossing[1] < 50, "\(crossing)")
}
