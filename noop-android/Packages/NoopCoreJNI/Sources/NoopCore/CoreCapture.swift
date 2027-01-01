import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import WhoopStore

/// Food and native journal share the WhoopStore writer. Android's dose log lives in a separate WAL
/// database; a mixed request is refused before any write so the host can route it without a partial commit.
enum CoreCapture {
    private typealias Habit = DefaultNoJournalResolver.Habit
    private typealias MealValue = WhoopStore.CaptureMealFieldValue
    private static let foodOwner = WhoopStore.foodLogSourceId
    private static let journalOwner = JournalRead.nativeSource
    private static let receiptPrefix = "capture.undo.v1:"
    private static let receiptLifetime = 86_400

    private struct SuggestionRequest: Decodable {
        let day: CivilDate
        let hourOfDay: Double
        let limit: Int
        let doseHistory: [CaptureEvent]?
        let stacks: [CaptureStack]?
        let journalHabits: [Habit]?
    }

    private struct Suggestions: Encodable {
        let recents: [CaptureRanker.Recent]
        let stacks: [CaptureRanker.RankedStack]
        let copyYesterday: [CaptureEvent]
        let journalHabits: [DefaultNoJournalResolver.Resolution]
    }

    // meal: items, stack: stack, journal: day + habit, copyYesterday: day (+ optional host doseHistory).
    // at is optional for meal/stack; otherwise the tap instant is used. Copy rechecks the diff under the write lock.
    private struct QuickRequest: Decodable {
        enum Kind: String, Decodable { case dose, meal, stack, journal, copyYesterday }
        let kind: Kind
        let at: CaptureInstant?
        let items: [CaptureMealItem]?
        let stack: CaptureStack?
        let day: CivilDate?
        let habit: Habit?
        let doseHistory: [CaptureEvent]?
    }

    private enum Refusal: String, Error, Encodable {
        case invalidArguments, requiresHostDoseStore, journalAlreadyAnswered, storeFailed
    }
    private struct Failure: Encodable { let error: Refusal }

    private struct UndoToken: Codable, Equatable, Sendable {
        let id: UUID
        let recordRefs: [RecordRef]
        let timestamp: Int

        var key: String { Self.keyPrefix(timestamp) + ":" + id.uuidString }
        static func keyPrefix(_ timestamp: Int) -> String { receiptPrefix + String(format: "%012lld", Int64(timestamp)) }
    }

    // Store the before-image on the core side; a caller can present only a receipt, not arbitrary replacement data.
    private struct MealUndo: Codable, Sendable {
        let token: UndoToken
        let id: String
        let deleted: Bool
        let columns: [String]
        let values: [MealValue]

        init(token: UndoToken, image: WhoopStore.CaptureFoodRowImage, deleted: Bool) {
            self.token = token
            self.id = image.id
            self.deleted = deleted
            let fields = image.undoFields(deleted: deleted)
            self.columns = fields.columns
            self.values = fields.values
        }

        var key: String { token.key + ":meal" }
    }

    private struct QuickReply: Encodable { let undoToken: UndoToken?; let elapsedMs: Double }
    private struct UndoRequest: Decodable { let undoToken: UndoToken }
    private struct UndoReply: Encodable {
        let undone: Bool
        let deletedCount: Int
        let error: Refusal?
    }
    private struct NudgeRequest: Decodable {
        let recordRef: RecordRef
        let deltaMinutes: Int
        let newAmount: Double?
        let exactEpochSeconds: Int?
        let delete: Bool?
    }
    private struct NudgeReply: Encodable, Sendable {
        let updated: Bool
        let recordRef: RecordRef?
        let error: Refusal?
        let undoToken: UndoToken?

        init(updated: Bool, recordRef: RecordRef? = nil, error: Refusal? = nil, undoToken: UndoToken? = nil) {
            self.updated = updated
            self.recordRef = recordRef
            self.error = error
            self.undoToken = undoToken
        }
    }
    private struct DayRequest: Decodable { let day: CivilDate }
    private struct DayHandles: Encodable { let meals: [String: RecordRef] }

    static func run(_ op: String, json: String, reader: StoreReader) async -> String {
        let data = Data(json.utf8)
        let decoder = JSONDecoder()
        do {
            switch op {
            case "capture.suggestions":
                return CoreRead.json(try await suggestions(decoder.decode(SuggestionRequest.self, from: data), reader: reader))
            case "capture.dayHandles":
                let day = try decoder.decode(DayRequest.self, from: data).day
                let images = try await reader.store.captureDayFoodHandles(dayIso: day.iso)
                var meals: [String: RecordRef] = [:]
                meals.reserveCapacity(images.count)
                for image in images {
                    meals[image.id] = foodRef(image)
                }
                return CoreRead.json(DayHandles(meals: meals))
            case "capture.quickLog":
                return CoreRead.json(try await quickLog(decoder.decode(QuickRequest.self, from: data), reader: reader))
            case "capture.undo":
                return CoreRead.json(try await undo(decoder.decode(UndoRequest.self, from: data).undoToken, reader: reader))
            case "capture.nudgeTime":
                return CoreRead.json(try await nudge(decoder.decode(NudgeRequest.self, from: data), reader: reader))
            default:
                return CoreRead.json(Failure(error: .invalidArguments))
            }
        } catch let refusal as Refusal {
            return CoreRead.json(Failure(error: refusal))
        } catch let storeFailure as WhoopStore.CaptureStoreFailure {
            switch storeFailure {
            case .invalidArguments: return CoreRead.json(Failure(error: .invalidArguments))
            case .journalAlreadyAnswered: return CoreRead.json(Failure(error: .journalAlreadyAnswered))
            case .storeFailed: return CoreRead.json(Failure(error: .storeFailed))
            }
        } catch is DecodingError {
            return CoreRead.json(Failure(error: .invalidArguments))
        } catch {
            return CoreRead.json(Failure(error: .storeFailed))
        }
    }

    private static func suggestions(_ request: SuggestionRequest, reader: StoreReader) async throws -> Suggestions {
        guard (0..<24).contains(request.hourOfDay), (0...100).contains(request.limit),
              let from = request.day.addingDays(-60), let to = request.day.addingDays(1) else {
            throw Refusal.invalidArguments
        }
        let doses = try hostDoses(request.doseHistory)
        let importedSources = reader.sourceIDs(for: .imported).map(\.value)
        let snapshot = try await reader.store.captureSuggestionsSnapshot(
            foodFromDayIso: from.iso,
            foodToDayIso: to.iso,
            journalDayIso: request.day.iso,
            importedJournalSources: importedSources,
            nativeJournalSource: journalOwner
        )
        let food = decodeFoodHistory(snapshot.foodHistory)
        let answers = foldedJournalAnswers(imported: snapshot.importedJournal, native: snapshot.nativeJournal)
        let history = doses + food
        let ranked = CaptureRanker.rank(
            history: history,
            targetDay: .init(civilDate: request.day),
            hourOfDay: request.hourOfDay,
            stacks: request.stacks ?? [],
            limit: request.limit
        )
        let habits = (request.journalHabits ?? []).filter(\.defaultNo).map { habit in
            DefaultNoJournalResolver.resolve(habit, explicitAnswer: answers[JournalRead.normalize(habit.question)])
        }
        return Suggestions(
            recents: ranked.recents,
            stacks: ranked.stacks,
            copyYesterday: copy(history, target: request.day),
            journalHabits: habits
        )
    }

    private static func hostDoses(_ history: [CaptureEvent]?) throws -> [CaptureEvent] {
        let events = history ?? []
        guard events.allSatisfy({ if case .dose = $0.item { return true }; return false }) else {
            throw Refusal.invalidArguments
        }
        return events
    }

    private static func quickLog(_ request: QuickRequest, reader: StoreReader) async throws -> QuickReply {
        let start = ContinuousClock.now
        let now = Int(clamping: reader.store.clockNowMs() / 1_000)
        let events: [CaptureEvent]
        switch request.kind {
        case .dose:
            throw Refusal.requiresHostDoseStore
        case .journal, .copyYesterday:
            events = []
        case .meal, .stack:
            guard let at = request.at ?? instant(now) else { throw Refusal.invalidArguments }
            if request.kind == .stack {
                guard let stack = request.stack, !stack.items.isEmpty else { throw Refusal.invalidArguments }
                events = stack.expanded(at: at)
            } else {
                guard let items = request.items, !items.isEmpty else { throw Refusal.invalidArguments }
                events = items.map { CaptureEvent(item: .meal($0), at: at) }
            }
        }
        let meals = try writableMeals(events)
        let doses = try hostDoses(request.doseHistory)
        let activeOwner = analysisOwner(for: reader)
        let pruneBefore = UndoToken.keyPrefix(now - receiptLifetime)

        let operation: WhoopStore.QuickCaptureOperation<UndoToken>
        if request.kind == .journal {
            guard let day = request.day, let habit = request.habit, habit.defaultNo else {
                throw Refusal.invalidArguments
            }
            let normalized = JournalRead.normalize(habit.question)
            guard !normalized.isEmpty else { throw Refusal.invalidArguments }
            let importedSources = reader.sourceIDs(for: .imported).map(\.value)
            operation = .journal(
                dayIso: day.iso,
                dayUtcMidnightEpochSeconds: day.utcMidnightEpochSeconds,
                question: habit.question,
                importedSources: importedSources,
                nativeSource: journalOwner,
                isAlreadyAnswered: { imported, native in
                    foldedJournalAnswers(imported: imported, native: native)[normalized] != nil
                },
                mintReceipt: { rowid in
                    let ref = RecordRef(
                        kind: "journal",
                        ownerId: journalOwner,
                        recordId: String(rowid),
                        timestamp: day.utcMidnightEpochSeconds
                    )
                    let token = UndoToken(id: UUID(), recordRefs: [ref], timestamp: now)
                    return (receipt: token, key: token.key, encodedJSON: CoreRead.json(token))
                }
            )
        } else if request.kind == .copyYesterday {
            guard let day = request.day,
                  let yesterday = day.addingDays(-1),
                  let tomorrow = day.addingDays(1) else {
                throw Refusal.invalidArguments
            }
            operation = .meals(
                historyWindow: (fromDayIso: yesterday.iso, toDayIso: tomorrow.iso),
                resolveBatch: { historyRows in
                    let history = decodeFoodHistory(historyRows)
                    let batch = try writableMeals(copy(doses + history, target: day))
                    return batch.map { makeMealWrite($0.0, at: $0.1, origin: "copy") }
                },
                mintReceipt: { inserted in
                    let refs = inserted.map(foodRef)
                    let token = UndoToken(id: UUID(), recordRefs: refs, timestamp: now)
                    return (receipt: token, key: token.key, encodedJSON: CoreRead.json(token))
                }
            )
        } else {
            let writes = meals.map { makeMealWrite($0.0, at: $0.1, origin: "quick") }
            operation = .meals(
                historyWindow: nil,
                resolveBatch: { _ in writes },
                mintReceipt: { inserted in
                    let refs = inserted.map(foodRef)
                    let token = UndoToken(id: UUID(), recordRefs: refs, timestamp: now)
                    return (receipt: token, key: token.key, encodedJSON: CoreRead.json(token))
                }
            )
        }

        let token = try await reader.store.commitQuickCaptureTransaction(
            operation: operation,
            nowEpochSeconds: now,
            receiptPrefix: receiptPrefix,
            pruneBeforeKey: pruneBefore,
            activeAnalysisOwner: activeOwner
        )
        let elapsed = start.duration(to: .now).components
        return QuickReply(
            undoToken: token,
            elapsedMs: Double(elapsed.seconds) * 1_000 + Double(elapsed.attoseconds) / 1e15
        )
    }

    private static func makeMealWrite(
        _ meal: CaptureMealItem,
        at: CaptureInstant,
        origin: String
    ) -> WhoopStore.CaptureMealWrite {
        let portion = meal.portionLabel ?? meal.count.map { String($0) }
        return WhoopStore.CaptureMealWrite(
            loggedAt: at.utcSeconds,
            dayIso: at.civilDate.iso,
            foodId: meal.foodId,
            name: meal.name,
            grams: meal.grams,
            portionLabel: portion,
            per100gJSON: meal.per100g.map(CoreRead.json),
            totalsJSON: CoreRead.json(totals(for: meal)),
            origin: origin
        )
    }

    private static func writableMeals(_ events: [CaptureEvent]) throws -> [(CaptureMealItem, CaptureInstant)] {
        // Refuse the entire mixed batch even when a dose appears after the first meal.
        if events.contains(where: { if case .dose = $0.item { return true }; return false }) {
            throw Refusal.requiresHostDoseStore
        }
        return try events.compactMap { event in
            guard case .meal(let meal) = event.item else { return nil }
            guard !meal.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  meal.grams.map(validGrams) ?? true,
                  meal.count.map({ $0.isFinite && $0 > 0 }) ?? true,
                  meal.grams == nil || meal.count == nil,
                  validNutrients(meal.per100g ?? [:]),
                  validTotals(totals(for: meal)) else {
                throw Refusal.invalidArguments
            }
            return (meal, event.at)
        }
    }

    private static func undo(_ token: UndoToken, reader: StoreReader) async throws -> UndoReply {
        let stale = UndoReply(undone: false, deletedCount: 0, error: nil)
        if token.recordRefs.contains(where: { $0.kind == "dose" }) {
            return UndoReply(undone: false, deletedCount: 0, error: .requiresHostDoseStore)
        }
        let now = Int(clamping: reader.store.clockNowMs() / 1_000)
        guard (now - receiptLifetime...now).contains(token.timestamp), !token.recordRefs.isEmpty else {
            return stale
        }

        var targets: [WhoopStore.CaptureUndoTarget] = []
        targets.reserveCapacity(token.recordRefs.count)
        for ref in token.recordRefs {
            switch ref.kind {
            case "meal":
                guard ref.ownerId == foodOwner,
                      let separator = ref.recordId.lastIndex(of: ":") else {
                    return stale
                }
                let mealId = String(ref.recordId[..<separator])
                targets.append(.meal(
                    mealId: mealId,
                    timestamp: ref.timestamp,
                    matchesExpectedRef: { image in foodRef(image) == ref }
                ))
            case "journal":
                guard ref.ownerId == journalOwner,
                      let rowid = Int64(ref.recordId) else {
                    return stale
                }
                targets.append(.journal(
                    rowid: rowid,
                    ownerId: journalOwner,
                    timestamp: ref.timestamp,
                    matchesDayTimestamp: { dayIso in
                        CivilDate(iso: dayIso)?.utcMidnightEpochSeconds == ref.timestamp
                    }
                ))
            default:
                return stale
            }
        }

        let outcome = try await reader.store.undoCaptureReceiptTransaction(
            receiptKey: token.key,
            expectedReceiptJSON: CoreRead.json(token),
            mealUndoKey: token.key + ":meal",
            decodeMealUndo: { raw in
                let before = try JSONDecoder().decode(MealUndo.self, from: Data(raw.utf8))
                guard before.token == token,
                      let expectedRef = before.token.recordRefs.first else {
                    return nil
                }
                return WhoopStore.CaptureDecodedMealUndo(
                    mealId: before.id,
                    deleted: before.deleted,
                    expectedTimestamp: expectedRef.timestamp,
                    matchesExpectedCurrentRef: { image in foodRef(image) == expectedRef },
                    columns: before.columns,
                    values: before.values
                )
            },
            targets: targets,
            nowEpochSeconds: now,
            activeAnalysisOwner: analysisOwner(for: reader)
        )
        return UndoReply(undone: outcome.undone, deletedCount: outcome.deletedCount, error: nil)
    }

    private static func nudge(_ request: NudgeRequest, reader: StoreReader) async throws -> NudgeReply {
        let now = Int(clamping: reader.store.clockNowMs() / 1_000)
        let ref = request.recordRef
        let stale = NudgeReply(updated: false)
        if ref.kind == "dose" { return NudgeReply(updated: false, error: .requiresHostDoseStore) }
        guard ref.kind == "meal", ref.ownerId == foodOwner else { return stale }
        let (delta, overflow) = request.deltaMinutes.multipliedReportingOverflow(by: 60)
        guard !overflow, request.newAmount.map(validGrams) ?? true,
              request.exactEpochSeconds == nil || delta == 0 else {
            throw Refusal.invalidArguments
        }
        guard let separator = ref.recordId.lastIndex(of: ":") else { return stale }
        let mealId = String(ref.recordId[..<separator])
        let activeOwner = analysisOwner(for: reader)
        let pruneBefore = UndoToken.keyPrefix(now - receiptLifetime)

        let action: WhoopStore.CaptureMealNudgeAction<NudgeReply>
        if request.delete == true {
            guard delta == 0, request.newAmount == nil, request.exactEpochSeconds == nil else {
                throw Refusal.invalidArguments
            }
            action = .delete(
                mintUndo: { previous in
                    let token = UndoToken(id: UUID(), recordRefs: [ref], timestamp: now)
                    let undo = MealUndo(token: token, image: previous, deleted: true)
                    return (
                        receipt: NudgeReply(updated: true, undoToken: token),
                        tokenKey: token.key,
                        tokenJSON: CoreRead.json(token),
                        mealUndoKey: undo.key,
                        mealUndoJSON: CoreRead.json(undo)
                    )
                }
            )
        } else {
            let (shifted, shiftOverflow) = ref.timestamp.addingReportingOverflow(delta)
            let timestamp = request.exactEpochSeconds ?? shifted
            guard !shiftOverflow, let at = instant(timestamp) else { throw Refusal.invalidArguments }
            action = .update(
                newTimestamp: timestamp,
                newDayIso: at.civilDate.iso,
                prepareUpdate: { current in
                    let grams = current.grams
                    guard timestamp != ref.timestamp || (request.newAmount != nil && request.newAmount != grams) else {
                        return nil
                    }
                    var totalsJSON = current.totals
                    var portionLabel = current.portionLabel
                    if let amount = request.newAmount, amount != grams {
                        let facts = decodeNutrients(current.per100g, with: JSONDecoder())
                        let scaled = facts.map { $0.mapValues { $0 * amount / 100 } } ?? [:]
                        // A portion with totals but no per-100g basis cannot be rescaled safely.
                        guard validTotals(scaled), facts != nil || totalsJSON == "{}" else {
                            throw Refusal.invalidArguments
                        }
                        totalsJSON = CoreRead.json(scaled)
                        portionLabel = nil
                    }
                    return (
                        grams: request.newAmount ?? grams,
                        portionLabel: portionLabel,
                        totalsJSON: totalsJSON
                    )
                },
                mintUndo: { previous, updated in
                    let updatedRef = foodRef(updated)
                    let token = UndoToken(id: UUID(), recordRefs: [updatedRef], timestamp: now)
                    let undo = MealUndo(token: token, image: previous, deleted: false)
                    return (
                        receipt: NudgeReply(updated: true, recordRef: updatedRef, undoToken: token),
                        tokenKey: token.key,
                        tokenJSON: CoreRead.json(token),
                        mealUndoKey: undo.key,
                        mealUndoJSON: CoreRead.json(undo)
                    )
                }
            )
        }

        return try await reader.store.nudgeCaptureMealTransaction(
            mealId: mealId,
            refTimestamp: ref.timestamp,
            matchesExpectedRef: { image in foodRef(image) == ref },
            action: action,
            nowEpochSeconds: now,
            receiptPrefix: receiptPrefix,
            pruneBeforeKey: pruneBefore,
            activeAnalysisOwner: activeOwner
        ) ?? stale
    }

    private static func decodeFoodHistory(_ rows: [WhoopStore.CaptureFoodHistoryRow]) -> [CaptureEvent] {
        let decoder = JSONDecoder()
        var events: [CaptureEvent] = []
        events.reserveCapacity(rows.count)
        for row in rows {
            guard let at = instant(row.loggedAt) else { continue }
            let meal = CaptureMealItem(
                name: row.name,
                foodId: row.foodId,
                grams: row.grams,
                per100g: decodeNutrients(row.per100gJSON, with: decoder),
                totals: decodeNutrients(row.totalsJSON, with: decoder),
                portionLabel: row.portionLabel
            )
            events.append(CaptureEvent(item: .meal(meal), at: at))
        }
        return events
    }

    private static func copy(_ history: [CaptureEvent], target: CivilDate) -> [CaptureEvent] {
        CaptureRanker.copyYesterday(history: history, targetDay: .init(civilDate: target)).compactMap { event in
            let day = event.at.civilDate.days(to: target) == 1 ? target : target.addingDays(1)
            guard let day else { return nil }
            let localSecond = (event.at.utcSeconds + event.at.tzOffsetSeconds + 86_400) % 86_400
            let wall = day.utcMidnightEpochSeconds + localSecond
            // Spring-forward gaps have no valid instant. For a repeated hour use the earlier instant.
            let before = wall - HostTimeZone.offsetSec(forEpoch: wall - 86_400)
            let after = wall - HostTimeZone.offsetSec(forEpoch: wall + 86_400)
            let match = [before, after].sorted().first { $0 + HostTimeZone.offsetSec(forEpoch: $0) == wall }
            guard let match, let at = instant(match) else { return nil }
            return CaptureEvent(item: event.item, at: at)
        }
    }

    private static func foldedJournalAnswers(imported: [JournalEntry], native: [JournalEntry]) -> [String: Bool] {
        let folded = JournalRead.fold(imported: imported, native: native, aliases: [:])
        return Dictionary(
            folded.map { (JournalRead.normalize($0.question), $0.answeredYes) },
            uniquingKeysWith: { first, _ in first }
        )
    }

    private static func foodRef(_ image: WhoopStore.CaptureFoodRowImage) -> RecordRef {
        // A stable primary key and a version of the exact stored row. Amount-only edits and external writes
        // with a second-resolution clock must make an old RecordRef stale even if loggedAt did not move.
        let version = Sha256.hex(CoreRead.json(image.columnDescriptions))
        return RecordRef(
            kind: "meal",
            ownerId: foodOwner,
            recordId: image.id + ":" + version,
            timestamp: image.loggedAt
        )
    }

    private static func analysisOwner(for reader: StoreReader) -> String {
        reader.activeDeviceId.isEmpty ? MetricResolver.whoopSource : reader.activeDeviceId
    }

    private static func decodeNutrients(_ raw: String?, with decoder: JSONDecoder) -> [String: Double]? {
        guard let raw else { return nil }
        if raw == "{}" { return [:] }
        return try? decoder.decode([String: Double].self, from: Data(raw.utf8))
    }

    private static func totals(for meal: CaptureMealItem) -> [String: Double] {
        if let grams = meal.grams, let facts = meal.per100g { return facts.mapValues { $0 * grams / 100 } }
        return meal.totals ?? [:]
    }

    private static func validGrams(_ value: Double) -> Bool { value.isFinite && value > 0 && value <= 10_000 }
    private static func validNutrients(_ values: [String: Double]) -> Bool {
        values.values.allSatisfy { $0.isFinite && $0 >= 0 && $0 < 1_000_000 }
    }
    private static func validTotals(_ values: [String: Double]) -> Bool {
        validNutrients(values) && (values["energy_kcal"] ?? 0) < 50_000
    }

    private static func instant(_ epoch: Int) -> CaptureInstant? {
        guard (0..<253_402_214_400).contains(epoch) else { return nil }
        return CaptureInstant(utcSeconds: epoch, tzOffsetSeconds: HostTimeZone.offsetSec(forEpoch: epoch))
    }
}
