import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import StrandImport
import WhoopStore

/// The food log on Android (decision 2026-11-08): every `food.*` operation over the shared `FoodLog`,
/// `FoodLibrary` and `FoodCatalog`, so the Kotlin screens only lay out what arrives. Health Connect writing
/// is Android's: operations that add or remove entries return them, and the app writes or deletes the
/// matching records, then reports the record id with `food.setHealthId`.
enum CoreFood {
    struct EntryWire: Codable {
        var id: String, loggedAt: Int, day: String, meal: String?, foodId: String?, name: String, brand: String?
        var grams: Double?, portionLabel: String?, per100g: FoodNutrientValues?, totals: FoodNutrientValues
        var origin: String, recipeId: String?, healthId: String?, photoId: String?

        init(_ e: FoodLogEntry) {
            id = e.id; loggedAt = e.loggedAt; day = e.day; meal = e.meal; foodId = e.foodId; name = e.name; brand = e.brand
            grams = e.grams; portionLabel = e.portionLabel; per100g = e.per100g; totals = e.totals
            origin = e.origin.rawValue; recipeId = e.recipeId; healthId = e.healthId; photoId = e.photoId
        }
    }
    /// `motif` names the still life the meal card shows (`FoodGroupMotif`), nil without one.
    struct MealWire: Codable { var kind: String; var start: Int; var entries: [EntryWire]; var totals: NutrientAmounts; var motif: String? }
    struct MealDayWire: Encodable {
        struct Meal: Encodable { var kind: String; var start: Int }
        var day: String
        var meals: [Meal]
    }
    struct WeekDayWire: Codable { var day: String; var totals: NutrientAmounts }
    struct WeekWire: Encodable {
        var days: [WeekDayWire]
        var loggedDays: Int
        var score: FoodScore.Result?
        var nutrients: FoodNutrientReport.Report?
        var weekNeeded: Int?
        var quality: FoodScore.Quality?
    }
    struct HabitWire: Encodable { var kind: String; var days: Int; var entries: [EntryWire]; var motif: String? }
    struct PointWire: Encodable { var nutrient: String; var plenty: Bool; var watch: Bool }

    /// Stored groups of foods whose id does not carry one, for the meal pictures.
    static func groups(_ entries: [FoodLogEntry], store: WhoopStore) async -> [String: String] {
        var out: [String: String] = [:]
        for id in Set(entries.compactMap(\.foodId)) where FoodGroupMotif.forFoodId(id) == nil {
            if let group = await FoodLibrary.item(store: store, id: id)?.group { out[id] = group }
        }
        return out
    }
    struct DayWire: Codable {
        var day: String, meals: [MealWire], totals: NutrientAmounts
        var otherKcal: Double?, otherSource: String?
        var foodIntakes: [String: [String]]?
    }
    struct RecentWire: Codable { var item: FoodItem; var lastGrams: Double? }

    /// The phone's zone in a call's arguments, as the dose calls take it.
    private static func zone(_ value: Any?) -> PkZone? {
        guard let value, JSONSerialization.isValidJSONObject(value), let data = try? JSONSerialization.data(withJSONObject: value) else { return nil }
        return try? JSONDecoder().decode(GooseZoneRecord.self, from: data).pkZone
    }

    static func run(_ op: String, args: [String: Any], store: WhoopStore) async -> String {
        let now = Double(store.clockNowMs()) / 1_000
        func string(_ k: String) -> String { args[k] as? String ?? "" }
        func double(_ k: String) -> Double? { (args[k] as? NSNumber)?.doubleValue }
        func date(_ k: String) -> Date { Date(timeIntervalSince1970: double(k) ?? now) }
        func meal(_ k: String) -> FoodLog.MealKind? { (args[k] as? String).flatMap(FoodLog.MealKind.init(rawValue:)) }
        func item(_ value: Any?) -> FoodItem? {
            guard let value, JSONSerialization.isValidJSONObject(value),
                  let data = try? JSONSerialization.data(withJSONObject: value) else { return nil }
            return try? JSONDecoder().decode(FoodItem.self, from: data)
        }
        /// `dosesSettled` is false when the meals are saved and their doses are not right yet. It is absent when the call gave no
        /// `zone`, which it needs to work a dose out.
        struct EntriesWire: Encodable { var entries: [EntryWire], dosesSettled: Bool?, intakeOperation: String? }
        func entries(_ list: [FoodLogEntry], _ dosesSettled: Bool?, operation: String? = nil) -> String {
            CoreRead.json(EntriesWire(entries: list.map(EntryWire.init), dosesSettled: dosesSettled, intakeOperation: operation))
        }
        /// Nil when it is shut, which keeps no meal from being saved.
        func openJournal(_ zone: PkZone) -> SqliteBiohackStore? {
            try? CoreBiohack.openStore(dbPath: args["dbPath"] as? String, zone: zone,
                                       nowEpochSec: Int64(double("nowEpochSec") ?? now))
        }
        /// Runs a write of meals, and with it the rule for the doses they give (`MealDoses`).
        func writing<T: Sendable>(_ days: [String], ids: [String] = [], _ write: () async throws -> T) async throws -> (T, Bool?, MealRemoval?) {
            guard let zone = Self.zone(args["zone"]) else { return (try await write(), nil, nil) }
            let journal = openJournal(zone)
            defer { if let journal { CoreBiohack.closeBeforeAnswering(journal) } }
            let change = try await MealDoses.change(days, ids: ids, meals: store, journal: journal, zone: zone, write)
            return (change.value, change.isSettled, change.removal)
        }
        func intakeKey() -> WhoopStore.FoodIntakeKey? {
            let scope = string("intakeScope"), operation = string("intakeOperation")
            guard !scope.isEmpty, !operation.isEmpty else { return nil }
            return WhoopStore.FoodIntakeKey(scope: scope, operation: operation)
        }
        func saving(_ made: [FoodLogEntry]) async -> String {
            if args["intakeOperation"] != nil {
                guard let key = intakeKey(), let part = args["intakePart"] as? Int else { return #"{"error":"invalid"}"# }
                do {
                    let (saved, settled, _) = try await writing(made.map(\.day)) {
                        try await store.saveFoodIntake(made, key: key, part: part)
                    }
                    guard saved else { return #"{"error":"refused"}"# }
                    return entries(made, settled, operation: key.operation)
                } catch {
                    return #"{"error":"unknownCommit"}"#
                }
            }
            guard !made.isEmpty, let (saved, settled, _) = try? await writing(made.map(\.day), { await FoodLog.save(store: store, made) }),
                  saved else { return #"{"error":"invalid"}"# }
            return entries(made, settled)
        }
        func nutrientReferences() -> [FoodNutrient: FoodReference.Value] {
            FoodReference.values(profileSex: string("sex"), age: (args["age"] as? Int) ?? 40,
                                 weightKg: double("weightKg"), heightCm: double("heightCm"),
                                 energyKcal: double("energyKcal"))
        }
        let catalog = FoodCatalog.shared

        switch op {
        case "food.prepare":
            // Builds the BLS search file on first use, or after an app update brought a newer table.
            do { try await catalog.prepareBundled(); return #"{"ok":true}"# }
            catch { return #"{"error":"catalogUnavailable"}"# }
        case "food.attribution":
            return CoreRead.json(["usda": FoodCatalog.bundledUsdaMeta(), "bls": FoodCatalog.bundledMeta()])
        case "food.search":
            let q = string("query")
            let limit = (args["limit"] as? Int) ?? 40
            let items = await FoodLibrary.search(store: store, query: q, limit: limit)
            let combo = await catalog.comboSuggestion(for: q, singleItemHitCount: items.count)
            struct SearchWire: Encodable {
                var items: [FoodItem]
                var combo: FoodComboSuggestion?
            }
            return CoreRead.json(SearchWire(items: items, combo: combo))
        case "food.recents":
            let recents = await FoodLibrary.recents(store: store, limit: (args["limit"] as? Int) ?? 30)
            return CoreRead.json(["items": recents.map { RecentWire(item: $0.item, lastGrams: $0.lastGrams) }])
        case "food.favourites":
            return CoreRead.json(["items": await FoodLibrary.favourites(store: store)])
        case "food.setFavourite":
            try? await store.setFoodFavourite(.init(foodId: string("foodId"), name: string("name"),
                                                    addedAt: Int(now)),
                                              on: args["on"] as? Bool ?? true)
            return #"{"ok":true}"#
        case "food.item":
            guard let found = await FoodLibrary.item(store: store, id: string("id")) else { return "null" }
            return CoreRead.json(found)
        case "food.barcode":
            guard let found = await FoodLibrary.item(store: store, barcode: string("code")) else { return "null" }
            return CoreRead.json(found)
        case "food.day":
            let day = string("day")
            let summary: FoodLog.DaySummary
            var intakes: [String: [String]]?
            do {
                if let scope = args["intakeScope"] as? String {
                    intakes = try await store.activeFoodIntakes(scope: scope)
                }
                switch try await FoodLog.day(store: store, day) {
                case .success(let resolved):
                    summary = resolved
                case .failure(let storeError):
                    return CoreRead.json(["error": storeError.wireCode, "cause": storeError.cause])
                }
            } catch is CancellationError {
                return CoreRead.json(["error": "cancelled"])
            } catch {
                let storeError = CoreStoreError.classify(error)
                return CoreRead.json(["error": storeError.wireCode, "cause": storeError.cause])
            }
            let other = await FoodLog.otherIntake(store: store, day)
            let groups = await groups(summary.entries, store: store)
            return CoreRead.json(DayWire(day: summary.day, meals: summary.meals.map {
                MealWire(kind: $0.kind.rawValue, start: Int($0.start.timeIntervalSince1970),
                         entries: $0.entries.map(EntryWire.init), totals: $0.totals,
                         motif: FoodGroupMotif.forMeal($0.entries, groups: groups)?.rawValue)
            }, totals: summary.totals, otherKcal: other?.kcal, otherSource: other?.source.rawValue, foodIntakes: intakes))
        case "food.daysInRange":
            let start = string("startDay"), end = string("endDay")
            guard let first = WeightSeries.date(forDay: start), let last = WeightSeries.date(forDay: end),
                  first <= last else { return #"{"days":[]}"# }
            guard let rows = try? await store.foodLogEntries(from: start, to: end) else {
                return #"{"error":"unavailable"}"#
            }
            let grouped = Dictionary(grouping: rows, by: \.day)
            return CoreRead.json(["days": grouped.keys.sorted().map { day in
                MealDayWire(day: day, meals: FoodLog.meals(grouped[day] ?? []).map {
                    .init(kind: $0.kind.rawValue, start: Int($0.start.timeIntervalSince1970))
                })
            }])
        case "food.week":
            // The Day strip keeps the highlight in place. Quality instead ends on the
            // selected date and uses one snapshot of the admitted store for all three readings.
            let qualitySpan = args["qualitySpan"] as? String
            let days: [String]
            let cutoff: Int?
            if let qualitySpan {
                guard qualitySpan == "day" || qualitySpan == "week",
                      let requested = args["cutoffSec"] as? Int else { return #"{"error":"invalid"}"# }
                let through = min(requested, Int(now))
                cutoff = through
                days = FoodLog.weekWindow(shown: string("day"), today: GooseDay(of: through).iso, calendarWeek: false)
            } else {
                cutoff = nil
                days = FoodLog.weekDays(shown: string("day"), today: string("today"))
            }
            guard let first = days.first, let last = days.last else { return "null" }
            let raw = try? await store.foodLogEntries(from: first, to: last)
            let entries: [FoodLogEntry]
            if let cutoff {
                guard let raw else { return #"{"error":"unavailable"}"# }
                entries = await FoodLog.named(raw.filter { $0.loggedAt <= cutoff }, catalog: catalog)
            } else {
                entries = raw ?? []
            }
            let byDay = Dictionary(grouping: entries, by: \.day)
            var score: FoodScore.Result?
            var quality: FoodScore.Quality?
            if args["score"] as? Bool == true {
                var facts: [String: FoodScore.FoodFacts] = [:]
                for id in Set(entries.compactMap(\.foodId)) where !id.hasPrefix("bls:") {
                    if let found = await FoodLibrary.item(store: store, id: id) { facts[id] = .init(group: found.group, nova: found.nova) }
                }
                let sex = string("sex").lowercased()
                let male: Bool? = sex == "male" ? true : sex == "female" ? false : nil
                if qualitySpan != nil {
                    quality = FoodScore.qualityWeek(entries: entries, lastDay: last, facts: facts, male: male)
                } else {
                    score = FoodScore.week(entries: entries, lastDay: last, facts: facts, male: male)
                }
            }
            var nutrients: FoodNutrientReport.Report?
            if let qualitySpan {
                let dayOnly = qualitySpan == "day"
                nutrients = FoodNutrientReport.report(entries: dayOnly ? (byDay[last] ?? []) : entries,
                                                      from: dayOnly ? last : first, to: last,
                                                      references: nutrientReferences())
            }
            return CoreRead.json(WeekWire(days: days.map { day in
                WeekDayWire(day: day, totals: .sum((byDay[day] ?? []).map { NutrientAmounts(stored: $0.totals) }))
            }, loggedDays: byDay.count, score: score, nutrients: nutrients,
                weekNeeded: qualitySpan == nil ? nil : MeanStretch.week.daysNeeded,
                quality: quality))
        case "food.habit":
            // "As usual": a meal eaten on several of the last days, offered at its time of day.
            let today = string("day")
            guard let todayDate = WeightSeries.date(forDay: today),
                  let start = Calendar.current.date(byAdding: .day, value: -FoodRepeat.window, to: todayDate),
                  let yesterday = Calendar.current.date(byAdding: .day, value: -1, to: todayDate) else { return "null" }
            let history = (try? await store.foodLogEntries(from: StoreReader.localDayKey(start), to: StoreReader.localDayKey(yesterday))) ?? []
            let todayEntries = (try? await store.foodLogEntries(from: today, to: today)) ?? []
            guard let habit = FoodRepeat.suggestion(history: history, todayEntries: todayEntries, today: today, now: date("now")) else { return "null" }
            let namedEntries = await FoodLog.named(habit.entries, catalog: catalog)
            return CoreRead.json(HabitWire(kind: habit.kind.rawValue, days: habit.days, entries: namedEntries.map(EntryWire.init),
                                           motif: FoodGroupMotif.forMeal(namedEntries, groups: await groups(namedEntries, store: store))?.rawValue))
        case "food.sentence":
            // The evening sentence's observations, against the same goals the plate and the nutrient card use.
            let entries = (try? await store.foodLogEntries(from: string("day"), to: string("day"))) ?? []
            let references = FoodReference.values(profileSex: string("sex"), age: (args["age"] as? Int) ?? 40,
                                                  weightKg: double("weightKg"), heightCm: double("heightCm"),
                                                  energyKcal: double("energyKcal"))
            let points = FoodDaySentence.points(totals: .sum(entries.map { NutrientAmounts(stored: $0.totals) }),
                                                proteinGoalG: double("proteinGoalG"), references: references)
            return CoreRead.json(["points": points.map { PointWire(nutrient: $0.nutrient.rawValue, plenty: $0.plenty, watch: $0.watch) }])
        case "food.logCart":
            // The add sheet's and the coach's cart: every line becomes an entry in one save.
            // Supports per-line `origin` and `photoId` overrides (falling back to cart-level values).
            let at = date("at")
            let cartOrigin = FoodLogEntry.Origin(rawValue: string("origin")) ?? .search
            let cartPhotoId = (args["photoId"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let lines = (args["items"] as? [[String: Any]]) ?? []
            let made = lines.compactMap { line -> FoodLogEntry? in
                guard let food = item(line["item"]) else { return nil }
                let grams = (line["grams"] as? NSNumber)?.doubleValue
                let count = (line["portions"] as? NSNumber)?.doubleValue
                guard count != nil || line["portions"] == nil, grams != nil || line["grams"] == nil else { return nil }
                let portions = count ?? 1
                if food.portionTotals != nil {
                    guard food.source == .recipe, food.id.hasPrefix("recipe:"), food.servingG == nil, food.per100g.isEmpty,
                          portions.isFinite, portions > 0 else { return nil }
                } else {
                    guard grams != nil, portions == 1 else { return nil }
                }
                let lineOrigin = (line["origin"] as? String).flatMap(FoodLogEntry.Origin.init(rawValue:)) ?? cartOrigin
                let linePhotoId = (line["photoId"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? cartPhotoId
                return FoodLog.entry(for: food, grams: grams, at: at,
                                     origin: lineOrigin, portions: portions,
                                     portionLabel: line["portionLabel"] as? String, meal: meal("meal"),
                                     photoId: linePhotoId)
            }
            guard made.count == lines.count else { return #"{"error":"invalid"}"# }
            return await saving(made)
        case "food.quick":
            guard let kcal = double("kcal") else { return #"{"error":"invalid"}"# }
            let quickOrigin = (args["origin"] as? String).flatMap(FoodLogEntry.Origin.init(rawValue:)) ?? .quick
            let quickPhotoId = (args["photoId"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let entry = FoodLog.quickEntry(name: string("name"), kcal: kcal, proteinG: double("proteinG"),
                                           carbsG: double("carbsG"), fatG: double("fatG"), at: date("at"), meal: meal("meal"),
                                           origin: quickOrigin, photoId: quickPhotoId)
            return await saving([entry])
        case "food.edit":
            guard let old = try? await store.foodLogEntry(id: string("id")) else { return #"{"error":"notFound"}"# }
            let next = FoodLog.edited(old, grams: double("grams"), at: args["at"] != nil ? date("at") : nil,
                                      meal: args["meal"] != nil ? .some(meal("meal")) : nil)
            do {
                let (written, settled, _) = try await writing([old.day, next.day]) { try await store.editFoodVersion(old, with: next) }
                guard let edit = written else { return #"{"error":"conflict"}"# }
                struct EditWire: Encodable {
                    let entry, previous: EntryWire
                    let updatedVersion, previousVersion: String
                    let dosesSettled: Bool?
                }
                let encoder = PropertyListEncoder()
                encoder.outputFormat = .binary
                return CoreRead.json(EditWire(entry: EntryWire(edit.updated.entry), previous: EntryWire(edit.previous.entry),
                                              updatedVersion: try encoder.encode(edit.updated).base64EncodedString(),
                                              previousVersion: try encoder.encode(edit.previous).base64EncodedString(),
                                              dosesSettled: settled))
            } catch { return #"{"error":"unavailable"}"# }
        case "food.revertEdit":
            do {
                struct Result: Encodable { let changed: Bool; let restored, replaced: EntryWire; let dosesSettled: Bool? }
                guard let newData = Data(base64Encoded: string("expected")),
                      let oldData = Data(base64Encoded: string("previous")) else { return #"{"error":"invalid"}"# }
                let decoder = PropertyListDecoder()
                var expected = try decoder.decode(WhoopStore.FoodRowVersion.self, from: newData)
                let previous = try decoder.decode(WhoopStore.FoodRowVersion.self, from: oldData)
                if args.keys.contains("mirroredHealthId") { expected.entry.healthId = args["mirroredHealthId"] as? String }
                let now = expected
                let (written, settled, _) = try await writing([now.entry.day, previous.entry.day]) {
                    try await store.reverseFoodVersion(now, to: previous, recovering: args["recovering"] as? Bool ?? false)
                }
                guard let changed = written else { return #"{"error":"conflict"}"# }
                return CoreRead.json(Result(changed: changed, restored: EntryWire(previous.entry), replaced: EntryWire(now.entry),
                                            dosesSettled: settled))
            } catch { return #"{"error":"unavailable"}"# }
        case "food.snapshot":
            guard let ids = args["ids"] as? [String],
                  let stored = try? await store.foodLogEntries(ids: ids) else { return #"{"error":"unavailable"}"# }
            return CoreRead.json(["entries": stored])
        case "food.restore":
            guard let rows = args["entries"] as? [[String: Any]],
                  let data = try? JSONSerialization.data(withJSONObject: rows),
                  let stored = try? JSONDecoder().decode([FoodLogEntry].self, from: data) else {
                return #"{"error":"invalid"}"#
            }
            do {
                struct RestoreResult: Encodable { var inserted: Int; var entries: [EntryWire]; var dosesSettled: Bool? }
                let (written, settled, _) = try await writing(stored.map(\.day)) { try await store.restoreFoodLogEntries(stored) }
                guard let inserted = written else { return #"{"error":"conflict"}"# }
                return CoreRead.json(RestoreResult(inserted: inserted, entries: stored.map(EntryWire.init), dosesSettled: settled))
            } catch { return #"{"error":"unavailable"}"# }
        case "food.delete":
            // `removal` has the sentence for the notice and the id that `biohack.undo` takes: the meals come back with their doses.
            struct RemovedWire: Encodable { var removed: [EntryWire]; var dosesSettled: Bool?; var removal: MealRemoval? }
            let ids = args["ids"] as? [String] ?? []
            guard let (removed, settled, removal) = try? await writing([], ids: ids, { await FoodLog.delete(store: store, ids: ids) }) else {
                return #"{"error":"unavailable"}"#
            }
            return CoreRead.json(RemovedWire(removed: removed.map(EntryWire.init), dosesSettled: settled, removal: removal))
        case "food.takeBack":
            // The Undo of one save, which is no removal: its meals (`ids`) go with the doses they gave and those typed with them (`doses`),
            // and nothing offers them again. Both lists have to be there, and either can be empty. `answer` is `done`, `notFound` or
            // `changedSince`. With the last, a dose stands in the way: the other three name it, and nothing went.
            struct TakenBackWire: Encodable {
                var answer: String, removed: [EntryWire], dosesSettled: Bool
                var kind: String?, name: String?, atMs: Int64?
            }
            guard let ids = args["ids"] as? [String], let typed = args["doses"] as? [String] else { return #"{"error":"invalid"}"# }
            let zone = Self.zone(args["zone"]), journal = zone.flatMap(openJournal)
            defer { if let journal { CoreBiohack.closeBeforeAnswering(journal) } }
            let intake = intakeKey()
            if args["intakeOperation"] != nil && intake == nil { return #"{"error":"invalid"}"# }
            guard let taken = try? await MealDoses.takeBack(ids, typed: typed, meals: store, journal: journal, zone: zone ?? .utc,
                                                           intake: intake) else {
                return intake == nil ? #"{"error":"unavailable"}"# : #"{"error":"unknownCommit"}"#
            }
            let wire = CoreBiohack.words(taken.answer)
            return CoreRead.json(TakenBackWire(answer: wire.answer, removed: taken.entries.map(EntryWire.init), dosesSettled: taken.isSettled,
                                               kind: wire.kind, name: wire.name, atMs: wire.atMs))
        case "food.copy":
            let originals = (try? await store.foodLogEntries(ids: args["ids"] as? [String] ?? [])) ?? []
            let copies = FoodLog.copies(of: originals, toDays: args["days"] as? [String] ?? [])
            return await saving(copies)
        case "food.setHealthId":
            do {
                try await store.setFoodLogHealthId(entryId: string("id"), healthId: args["healthId"] as? String)
                return #"{"ok":true}"#
            } catch { return #"{"error":"unavailable"}"# }
        case "food.own":
            return CoreRead.json(["items": ((try? await store.customFoods()) ?? []).map(FoodLibrary.item(for:))])
        case "food.saveOwn":
            guard let food = item(args["item"]),
                  let saved = await FoodLibrary.saveOwn(store: store, food,
                                                        origin: CustomFood.Origin(rawValue: string("origin")) ?? .own)
            else { return #"{"error":"invalid"}"# }
            return CoreRead.json(saved)
        case "food.deleteOwn":
            struct DeletedWire: Encodable { let ok: Bool, undoId: String? }
            guard let tap = try? await store.deleteCustomFood(id: string("id")) else { return #"{"ok":false}"# }
            return CoreRead.json(DeletedWire(ok: true, undoId: tap.id))
        case "food.recipes":
            return CoreRead.json(["items": ((try? await store.foodRecipes()) ?? []).compactMap(FoodLog.item(for:))])
        case "food.makeRecipe":
            let ids = args["ids"] as? [String] ?? []
            guard let chosen = try? await store.foodLogEntries(ids: ids), Set(chosen.map(\.id)) == Set(ids),
                  let recipe = FoodLog.recipe(name: string("name"), from: chosen, servings: double("servings") ?? 1,
                                              id: args["recipeId"] as? String ?? UUID().uuidString),
                  (try? await store.saveFoodRecipe(recipe)) == true, let made = FoodLog.item(for: recipe)
            else { return #"{"error":"invalid"}"# }
            return CoreRead.json(made)
        case "food.deleteRecipe":
            return CoreRead.json(["ok": (try? await store.deleteFoodRecipe(id: string("id").replacingOccurrences(of: "recipe:", with: ""))) ?? false])
        case "food.parseLabel":
            let reading = NutritionLabelParser.parse(lines: args["lines"] as? [String] ?? [])
            return CoreRead.json(LabelWire(per100: reading.per100, basis: reading.basis.rawValue,
                                           servingAmount: reading.servingAmount, complete: reading.isComplete))
        case "food.packs":
            return CoreRead.json(["packs": await catalog.installedPacks()])
        case "food.installPack":
            let path = string("path")
            guard path.hasPrefix("/") else { return #"{"error":"invalid"}"# }
            do {
                return CoreRead.json(try await catalog.installPack(archive: URL(fileURLWithPath: path),
                                                                   expectedSha256: string("sha256")))
            } catch let failure as FoodCatalog.Failure {
                return CoreRead.json(["error": failure.rawValue])
            } catch {
                return #"{"error":"invalidArchive"}"#
            }
        case "food.onlineSearch":
            // Only when the wearer chose online search; Kotlin passes the countries it chose.
            do {
                let found = try await FoodOnline.search(string("query"), countries: args["countries"] as? [String] ?? [],
                                                        language: string("language").isEmpty ? "en" : string("language"))
                let preferred = await FoodLibrary.preferKept(store: store, found)
                var seen = Set<String>()
                let deduped = preferred.filter { seen.insert($0.id).inserted }
                return CoreRead.json(["items": deduped])
            } catch { return #"{"error":"offline"}"# }
        case "food.onlineBarcode":
            do {
                guard let found = try await FoodOnline.product(barcode: string("code"),
                    language: string("language").isEmpty ? "en" : string("language")) else { return "null" }
                return CoreRead.json(await FoodLibrary.preferKept(store: store, [found]).first ?? found)
            } catch { return #"{"error":"offline"}"# }
        case "food.importHealth":
            // Health Connect's daily nutrition per app, as Apple's import resolves it: one app per day, the
            // preferred one when several wrote, a day left out when several did and none is preferred.
            let rows = (args["rows"] as? [[String: Any]]) ?? []
            let preferred = (args["preferred"] as? String).flatMap { $0.isEmpty ? nil : $0 }
            let from = string("from"), to = string("to")
            guard !from.isEmpty, !to.isEmpty else { return #"{"error":"invalid"}"# }
            var byDay: [String: [[String: Any]]] = [:]
            for row in rows { if let day = row["day"] as? String { byDay[day, default: []].append(row) } }
            var points: [MetricPoint] = []
            var unresolved: [String] = []
            for (day, candidates) in byDay {
                let chosen = preferred.flatMap { id in candidates.first { $0["source"] as? String == id } }
                    ?? (candidates.count == 1 ? candidates.first : nil)
                guard let chosen else { unresolved.append(day); continue }
                for (key, field) in [(NutritionReads.caloriesKey, "calories"), (NutritionReads.proteinKey, "protein"),
                                     (NutritionReads.carbsKey, "carbs"), (NutritionReads.fatKey, "fat")] {
                    if let value = (chosen[field] as? NSNumber)?.doubleValue, value.isFinite, value > 0 {
                        points.append(MetricPoint(day: day, key: key, value: value))
                    }
                }
            }
            do {
                try await store.replaceMetricSeriesWindow(points, deviceId: MetricResolver.healthConnectSource,
                    keys: [NutritionReads.caloriesKey, NutritionReads.proteinKey, NutritionReads.carbsKey, NutritionReads.fatKey],
                    from: from, to: to)
            } catch { return #"{"error":"storeFailed"}"# }
            struct ImportWire: Encodable { var ok: Bool; var unresolvedDays: [String] }
            return CoreRead.json(ImportWire(ok: true, unresolvedDays: unresolved.sorted()))
        case "food.nutrients":
            // The nutrient card and page: seven days against the EFSA references for this person.
            let references = nutrientReferences()
            if string("span") == "day" {
                // One day as a nutrition label: the same rows, over that day's entries only.
                let raw = (try? await store.foodLogEntries(from: string("day"), to: string("day"))) ?? []
                let entries = await FoodLog.named(raw, catalog: catalog)
                return CoreRead.json(FoodNutrientReport.report(entries: entries, from: string("day"), to: string("day"), references: references))
            }
            return CoreRead.json(await FoodNutrientReport.report(store: store, catalog: catalog, to: string("day"), references: references))
        case "food.goals":
            // The calorie goal (plan or fixed) and its macro split, as Apple's Food page resolves them.
            let plan = FoodTargets.calories(measuredMeanKcal: double("measuredMeanKcal"), allDaysMeanKcal: double("allDaysMeanKcal"),
                                            formulaTdeeKcal: double("formulaTdeeKcal"), dailyDeltaKcal: double("dailyDeltaKcal"))
            guard let calories = FoodTargets.calories(fixedKcal: double("fixedKcal"), plan: plan) else { return "null" }
            let split = FoodTargets.defaultSplit
            let macros = FoodTargets.macros(kcal: calories.kcal, protein: double("proteinPercent") ?? split.protein,
                                            carbs: double("carbsPercent") ?? split.carbs, fat: double("fatPercent") ?? split.fat)
            struct GoalsWire: Encodable { var calories: FoodTargets.Calories; var macros: FoodTargets.Macros? }
            return CoreRead.json(GoalsWire(calories: calories, macros: macros))
        case "food.removePack":
            await catalog.removePack(country: string("country"))
            return #"{"ok":true}"#
        default:
            return #"{"error":"unknownOp"}"#
        }
    }

    struct LabelWire: Codable { var per100: [String: Double]; var basis: String; var servingAmount: Double?; var complete: Bool }
}
