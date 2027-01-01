import GRDB
import XCTest
import ZIPFoundation
@testable import StrandCore
import WhoopStore

final class FoodCatalogTests: XCTestCase {
    private var directory: URL!

    override func setUpWithError() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent("food-catalog-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: directory)
    }

    private func table(_ rows: [[String]]) -> String {
        let header = FoodCatalogImporter.metaColumns + FoodNutrient.allCases.map(\.rawValue)
        return ([header] + rows.map { row in row + Array(repeating: "", count: header.count - row.count) })
            .map { $0.joined(separator: "\t") }.joined(separator: "\n") + "\n"
    }

    private func pack(country: String, rows: [[String]], format: Int = FoodCatalog.tableFormat) throws -> (URL, String) {
        let url = directory.appendingPathComponent("download-\(UUID().uuidString).zip")
        let archive = try Archive(url: url, accessMode: .create)
        for (name, text) in [("products.tsv", table(rows)),
                             ("pack.json", #"{"tableFormat":\#(format),"country":"\#(country)","iso":"DE","rows":\#(rows.count),"builtAt":"2026-11-08T00:00:00Z"}"#)] {
            let data = Data(text.utf8)
            try archive.addEntry(with: name, type: .file, uncompressedSize: Int64(data.count), compressionMethod: .deflate) {
                position, size in data.subdata(in: Int(position)..<Int(position) + size)
            }
        }
        return (url, try ExerciseMediaPack.sha256(of: url))
    }

    // MARK: Text

    func testNormalisationFoldsAccentsAndSplitsWords() {
        XCTAssertEqual(FoodSearchText.tokens("Müsli, Crème brûlée & Weißbrot 3,5%"),
                       ["musli", "creme", "brulee", "weissbrot"])
        XCTAssertEqual(FoodSearchText.suffixes("vollkornbrot"),
                       ["ollkornbrot", "llkornbrot", "lkornbrot", "kornbrot", "ornbrot", "rnbrot", "nbrot", "brot"])
        XCTAssertEqual(FoodSearchText.suffixes("brot"), [])
        XCTAssertEqual(FoodSearchText.joinedPairs("Hafer Flocken, roh"), ["haferflocken", "flockenroh"])
    }

    func testBarcodeVariantsJoinUpcAndEan() {
        XCTAssertEqual(FoodCatalog.barcodeVariants("012345678905"), ["012345678905", "0012345678905"])
        XCTAssertEqual(FoodCatalog.barcodeVariants("0012345678905"), ["0012345678905", "012345678905"])
        XCTAssertEqual(FoodCatalog.barcodeVariants("12"), [])
    }

    // MARK: Bundled BLS

    func testBlsNamesFollowTheAppLanguage() {
        func name(_ en: String?, _ language: String, source: FoodItem.Source = .bls) -> String {
            FoodItem.displayName(name: "Haferflocken", nameEn: en, source: source, language: language)
        }
        XCTAssertEqual(name("Oat flakes", "de"), "Haferflocken")
        XCTAssertEqual(name("Oat flakes", "en"), "Oat flakes")
        XCTAssertEqual(name("Oat flakes", "es"), "Oat flakes", "every language but German reads the English name")
        XCTAssertEqual(name(nil, "en"), "Haferflocken")
        XCTAssertEqual(name("  ", "fr"), "Haferflocken")
        XCTAssertEqual(name("Oat flakes", "en", source: .off), "Haferflocken", "a product has one name")
    }

    func testOnlineProductsAskForTheAppLanguagesName() {
        XCTAssertEqual(FoodOnline.fields(language: "de"), FoodOnline.fields)
        XCTAssertEqual(FoodOnline.fields(language: "en"), FoodOnline.fields)
        XCTAssertTrue(FoodOnline.fields(language: "es").hasSuffix(",product_name_es"))
        XCTAssertTrue(FoodOnline.fields(language: "pt-PT").hasSuffix(",product_name_pt"), "the language part alone")
        XCTAssertEqual(FoodOnline.fields(language: "de-DE"), FoodOnline.fields)
    }

    func testLoggedBlsFoodsAreNamedInTheAppLanguage() async throws {
        let catalog = FoodCatalog(directory: directory)
        try await catalog.prepareBundled()
        let saved = FoodCatalog.nameLanguage
        defer { FoodCatalog.nameLanguage = saved }
        func logged(_ id: String, _ foodId: String, _ name: String) -> FoodLogEntry {
            FoodLogEntry(id: id, loggedAt: 0, day: "2026-11-09", foodId: foodId, name: name, grams: 50, per100g: nil,
                         totals: [:], origin: .search, createdAt: 0, updatedAt: 0)
        }
        let entry = logged("e1", "bls:C133000", "Hafer Flocken")
        let own = logged("e2", "own:1", "Mein Müsli")
        FoodCatalog.nameLanguage = "en"
        let english = await FoodLog.named([entry, own], catalog: catalog)
        XCTAssertEqual(english.map(\.name), ["Oat flakes", "Mein Müsli"])
        FoodCatalog.nameLanguage = "de"
        let german = await FoodLog.named(english, catalog: catalog)
        XCTAssertEqual(german.map(\.name), ["Hafer Flocken", "Mein Müsli"], "a food logged in English reads German again")
    }

    func testChangingLanguageAndResourceDirectoryInvalidatesCaches() async throws {
        let savedLang = FoodCatalog.nameLanguage
        let savedResDir = FoodCatalog.resourceDirectory
        defer {
            FoodCatalog.nameLanguage = savedLang
            FoodCatalog.resourceDirectory = savedResDir
        }

        FoodCatalog.nameLanguage = "en"
        let catalog = FoodCatalog(directory: directory)
        try await catalog.prepareBundled()

        // Populate nameCache and blsRows under English.
        let enName = await catalog.name(id: "bls:C133000")
        XCTAssertEqual(enName, "Oat flakes")
        let oatmealItem = await catalog.item(id: "bls:C133000")
        let oatmeal = try XCTUnwrap(oatmealItem)
        let enNearest = await catalog.nearestBLS(to: oatmeal, limit: 3)
        XCTAssertFalse(enNearest.isEmpty)

        // Flip language without calling invalidateNameCache() directly; cached names and BLS rows must refresh.
        FoodCatalog.nameLanguage = "de"
        let deName = await catalog.name(id: "bls:C133000")
        XCTAssertEqual(deName, "Hafer Flocken")
        let deNearest = await catalog.nearestBLS(to: oatmeal, limit: 3)
        XCTAssertEqual(deNearest.first?.name, "Hafer Flocken")

        // Changing resourceDirectory must take effect on bundledURL and reset bundledPrepared cleanly.
        let customResDir = directory.appendingPathComponent("custom-res", isDirectory: true)
        try FileManager.default.createDirectory(at: customResDir, withIntermediateDirectories: true)
        FoodCatalog.resourceDirectory = customResDir
        XCTAssertNil(FoodCatalog.bundledURL("food-bls", "tsv"))
        let marker = customResDir.appendingPathComponent("food-bls.json")
        try Data("{}".utf8).write(to: marker)
        XCTAssertEqual(FoodCatalog.bundledURL("food-bls", "json"), marker)
    }

    func testBundledBlsBuildsAndFindsFoodsAndCompounds() async throws {
        let savedLang = FoodCatalog.nameLanguage
        FoodCatalog.nameLanguage = "de"
        defer { FoodCatalog.nameLanguage = savedLang }

        let meta = try XCTUnwrap(FoodCatalog.bundledMeta())
        XCTAssertEqual(meta.rows, 7140)
        XCTAssertEqual(meta.licence, "CC BY 4.0")
        let catalog = FoodCatalog(directory: directory)
        try await catalog.prepareBundled()

        let oats = await catalog.search("haferflocken")
        XCTAssertEqual(oats.first?.id, "bls:C133000", "\(oats.map(\.name))")
        let flakes = await catalog.search("hafer flocken")
        XCTAssertEqual(flakes.first?.id, "bls:C133000")

        let bread = await catalog.search("brot", limit: 200)
        XCTAssertTrue(bread.contains { $0.name == "Vollkornbrot" }, "compound tails are indexed")

        let english = await catalog.search("oat flakes")
        XCTAssertTrue(english.contains { $0.id == "bls:C133000" })

        let item = await catalog.item(id: "bls:C133000")
        XCTAssertEqual(item?.per100g[.energyKcal], 348)
        XCTAssertEqual(item?.source, .bls)

        // A second call with the same table keeps the file.
        let path = directory.appendingPathComponent("bls.sqlite").path
        let before = try FileManager.default.attributesOfItem(atPath: path)[.modificationDate] as? Date
        try await catalog.prepareBundled()
        let after = try FileManager.default.attributesOfItem(atPath: path)[.modificationDate] as? Date
        XCTAssertEqual(before, after)
    }

    func testEnglishSearchFindsEverydayDishesAndUsdaFoodsWithZeroGermanLeakage() async throws {
        let savedLang = FoodCatalog.nameLanguage
        FoodCatalog.nameLanguage = "en"
        defer { FoodCatalog.nameLanguage = savedLang }

        let usdaMeta = try XCTUnwrap(FoodCatalog.bundledUsdaMeta())
        XCTAssertEqual(usdaMeta.licence, "CC0 1.0")
        XCTAssertGreaterThan(usdaMeta.rows, 10_000)

        let catalog = FoodCatalog(directory: directory)
        try await catalog.prepareBundled()

        let eggsOnToast = await catalog.search("eggs on toast")
        XCTAssertEqual(eggsOnToast.first?.name, "Eggs on toast")
        let combo = await catalog.comboSuggestion(for: "eggs on toast", singleItemHitCount: eggsOnToast.count)
        XCTAssertEqual(combo?.parts.count, 2)

        let latte = await catalog.search("latte", limit: 40)
        XCTAssertEqual(latte.first?.name, "Latte")
        XCTAssertTrue(latte.contains { $0.id.hasPrefix("fdc:") }, "official USDA FNDDS latte rows are indexed")
        XCTAssertFalse(latte.contains { $0.id.hasPrefix("bls:") }, "English search excludes German BLS")
        XCTAssertFalse(latte.contains { $0.name.lowercased().contains("pastry") })

        let flatWhite = await catalog.search("flat white")
        XCTAssertEqual(flatWhite.first?.name, "Flat white")

        let greekYoghurt = await catalog.search("greek yoghurt")
        XCTAssertTrue(greekYoghurt.first?.name.contains("Greek yogurt") == true)

        let proteinShake = await catalog.search("protein shake")
        XCTAssertTrue(proteinShake.first?.name.lowercased().contains("protein shake") == true)

        // Backwards compatibility: historical bls:* items still resolve cleanly by ID in English.
        let legacyBls = await catalog.item(id: "bls:C133000")
        XCTAssertEqual(legacyBls?.name, "Oat flakes")
    }

    // MARK: Packs

    func testPackInstallsSearchesAndLooksUpBarcodes() async throws {
        let catalog = FoodCatalog(directory: directory)
        let (zip, sha) = try pack(country: "germany", rows: [
            ["off:4000000000017", "off", "Knusper Müsli", "", "Hofgut", "breakfast-cereals", "3", "40", "40 g", "430", "9", "62", "15"],
            ["off:0012345678905", "off", "Cola", "", "Brause", "", "4", "", "", "42", "0", "10.6", "0"],
        ])
        let installed = try await catalog.installPack(archive: zip, expectedSha256: sha)
        XCTAssertEqual(installed.country, "germany")
        XCTAssertEqual(installed.rows, 2)

        let found = await catalog.search("musli hofgut")
        XCTAssertEqual(found.map(\.id), ["off:4000000000017"])
        XCTAssertEqual(found.first?.servingG, 40)
        XCTAssertEqual(found.first?.nova, 3)
        let byUpc = await catalog.item(barcode: "012345678905")
        XCTAssertEqual(byUpc?.name, "Cola")
        XCTAssertEqual(byUpc?.barcode, "0012345678905")

        await catalog.removePack(country: "germany")
        let gone = await catalog.installedPacks()
        XCTAssertTrue(gone.isEmpty)
    }

    func testABadDownloadLeavesTheOldPack() async throws {
        let catalog = FoodCatalog(directory: directory)
        let (zip, sha) = try pack(country: "germany", rows: [["off:4000000000017", "off", "Müsli", "", "", "", "", "", "", "430", "9", "62", "15"]])
        try await catalog.installPack(archive: zip, expectedSha256: sha)
        do {
            try await catalog.installPack(archive: zip, expectedSha256: String(repeating: "0", count: 64))
            XCTFail("a wrong checksum must not install")
        } catch FoodCatalog.Failure.checksumMismatch {}
        let (future, futureSha) = try pack(country: "germany", rows: [], format: 99)
        do {
            try await catalog.installPack(archive: future, expectedSha256: futureSha)
            XCTFail("an unknown format must not install")
        } catch FoodCatalog.Failure.unknownFormat {}
        let still = await catalog.search("musli")
        XCTAssertEqual(still.count, 1)
    }
}

final class FoodOnlineServingTests: XCTestCase {
    private func product(_ size: String?, quantity: Any?) throws -> FoodItem {
        var payload: [String: Any] = [
            "code": "0012345678905", "product_name": "Example food",
            "nutriments": ["energy-kcal_100g": 80, "proteins_100g": 6, "carbohydrates_100g": 5,
                            "fat_100g": 4, "sodium_100g": 0.125],
        ]
        payload["serving_size"] = size
        payload["serving_quantity"] = quantity
        let data = try JSONSerialization.data(withJSONObject: payload)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        return try XCTUnwrap(FoodOnline.product(json, language: "en"))
    }

    func testVolumeIsNotProposedOrLoggedAsGrams() async throws {
        let store = try await WhoopStore.inMemory(clockNowMs: { 1_800_000_000_000 })
        defer { try? store.close() }
        let drink = try product("250 ml", quantity: 250)
        let results = await FoodLibrary.preferKept(store: store, [drink])
        let hit = try XCTUnwrap(results.first)
        // The search/barcode result crosses the bridge as FoodItem and the cart returns its chosen grams.
        let item = try JSONDecoder().decode(FoodItem.self, from: JSONEncoder().encode(hit))
        XCTAssertEqual(item.servingLabel, "250 ml")
        XCTAssertNil(item.servingG)
        XCTAssertEqual(item.defaultGrams, 100)
        let at = Date(timeIntervalSince1970: 1_800_000_000)
        let entry = FoodLog.entry(for: item, grams: item.defaultGrams, at: at, origin: .search, id: "example", now: at)
        let saved = try await store.saveFoodIntake([entry], key: .init(scope: "fixture", operation: "log"), part: 0)
        XCTAssertTrue(saved)
        let rows = try await store.foodLogEntries(ids: [entry.id])
        let row = try XCTUnwrap(rows.first)
        XCTAssertEqual(row.grams, 100)
        XCTAssertEqual(row.totals["energy_kcal"], 80)
        XCTAssertEqual(row.totals["protein_g"], 6)
        XCTAssertEqual(row.totals["sodium_mg"], 125)
        XCTAssertEqual(row.per100g, item.per100g.stored)

        let weighed = FoodLog.entry(for: item, grams: 150, at: at, origin: .barcode, now: at)
        XCTAssertEqual(weighed.totals["energy_kcal"], 120)
        XCTAssertEqual(weighed.totals["sodium_mg"], 187.5)
        let own = await FoodLibrary.saveOwn(store: store, item, origin: .online, now: at)
        let offline = await FoodLibrary.ownCopy(store: store, of: item)
        XCTAssertEqual(try XCTUnwrap(offline).id, own?.id)
        XCTAssertEqual(offline?.barcode, item.barcode)
        XCTAssertEqual(offline?.servingLabel, item.servingLabel)
        XCTAssertNil(offline?.servingG)
        XCTAssertEqual(offline?.defaultGrams, 100)
        XCTAssertEqual(offline?.per100g, item.per100g)

        // The app's staging tray keeps the selected grams when it replaces an online item with its own copy.
        let cart = FoodLog.entry(for: try XCTUnwrap(own), grams: item.defaultGrams, at: at, origin: .search, id: "cart", now: at)
        let logged = await FoodLog.save(store: store, [cart])
        XCTAssertTrue(logged)
        let entries = try await store.foodLogEntries(ids: [cart.id])
        XCTAssertEqual(entries.first?.foodId, own?.id)
        XCTAssertEqual(entries.first?.grams, 100)
        XCTAssertEqual(entries.first?.totals["energy_kcal"], 80)
    }

    func testServingLabelsKeepWeightsAndOrdinaryDefaults() throws {
        for label in ["250mL", "1 glass (250 ML)", "250 millilitres", "25 cl", "0.25 L", "8 fl oz"] {
            let item = try product(label, quantity: "250")
            XCTAssertNil(item.servingG, label)
            XCTAssertEqual(item.servingLabel, label)
        }
        XCTAssertEqual(try product("40 g", quantity: 40).servingG, 40)
        XCTAssertEqual(try product("1 bar (37.5g)", quantity: "37.5").servingG, 37.5)
        XCTAssertEqual(try product("37,5\u{00a0}G", quantity: 37.5).servingG, 37.5)
        XCTAssertEqual(try product("250 ml/265 g", quantity: 265).servingG, 265)
        XCTAssertNil(try product("250 ml/265 g", quantity: 250).servingG)
        XCTAssertEqual(try product("1 scoop (40 g) with 250 ml water", quantity: 40).servingG, 40)
        XCTAssertNil(try product("1 scoop (40 g) with 250 ml water", quantity: 250).servingG)
        XCTAssertNil(try product("250 mg", quantity: 250).servingG)
        XCTAssertNil(try product("250 ml (1250 g)", quantity: 250).servingG)
        XCTAssertNil(try product(nil, quantity: 250).servingG)
        XCTAssertNil(try product("5001 g", quantity: 5001).servingG)
        XCTAssertNil(try product("0 g", quantity: 0).servingG)
        let missing = try product(nil, quantity: nil)
        XCTAssertNil(missing.servingG)
        XCTAssertEqual(missing.defaultGrams, 100)
    }
}

final class FoodLogTests: XCTestCase {
    private let oats = FoodItem(id: "bls:C133000", source: .bls, name: "Hafer Flocken",
                                per100g: NutrientAmounts([.energyKcal: 348, .proteinG: 13.22, .fiberG: 10]))

    private func date(_ day: String, _ hour: Int, _ minute: Int = 0) -> Date {
        Calendar.current.date(bySettingHour: hour, minute: minute, second: 0, of: WeightSeries.date(forDay: day)!)!
    }

    func testEntryScalesThePer100gSnapshot() {
        let entry = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 7), origin: .search, id: "e")
        XCTAssertEqual(entry.day, "2026-11-08")
        XCTAssertEqual(entry.totals["energy_kcal"], 174)
        XCTAssertEqual(entry.totals["protein_g"]!, 6.61, accuracy: 1e-9)
        let edited = FoodLog.edited(entry, grams: 100)
        XCTAssertEqual(edited.totals["energy_kcal"], 348)
        XCTAssertEqual(edited.per100g, entry.per100g)
    }

    func testMealsGroupByTimeAndByChosenMeal() {
        let a = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 7, 0), origin: .search, id: "a")
        let b = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 7, 30), origin: .search, id: "b")
        let c = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 12, 30), origin: .search, id: "c")
        let d = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 15, 30), origin: .search, meal: .lunch, id: "d")
        let meals = FoodLog.meals([c, b, a, d])
        XCTAssertEqual(meals.map { $0.entries.map(\.id) }, [["a", "b"], ["c"], ["d"]])
        XCTAssertEqual(meals.map(\.kind), [.breakfast, .lunch, .lunch])
        XCTAssertEqual(meals[0].totals[.energyKcal], 348)
    }

    func testCopiesKeepTheTimeOfDayAndDropTheHealthRecord() {
        var entry = FoodLog.entry(for: oats, grams: 50, at: date("2026-11-08", 7, 15), origin: .search, id: "a")
        entry.healthId = "HK"
        let copies = FoodLog.copies(of: [entry], toDays: ["2026-11-09", "2026-11-10"])
        XCTAssertEqual(copies.map(\.day), ["2026-11-09", "2026-11-10"])
        XCTAssertTrue(copies.allSatisfy { $0.healthId == nil && $0.origin == .copy && $0.id != "a" })
        XCTAssertEqual(Calendar.current.component(.minute, from: Date(timeIntervalSince1970: TimeInterval(copies[0].loggedAt))), 15)
    }

    func testMixedAndUnweighedRecipesKeepEveryIngredientAcrossReopen() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let path = directory.appendingPathComponent("portions.sqlite").path
        let at = date("2026-11-08", 12)
        let measured = FoodLog.entry(for: oats, grams: 50, at: at, origin: .search)
        var sauce = FoodLog.quickEntry(name: "Sauce", kcal: 200, at: at)
        sauce.totals["fiber_g"] = 3
        sauce.totals["alcohol_g"] = 4
        let side = FoodLog.quickEntry(name: "Side", kcal: 300, proteinG: 8, at: at)
        let mixed = try XCTUnwrap(FoodLog.recipe(name: "Mixed", from: [measured, sauce], servings: 2, id: "mixed", now: at))
        let unweighed = try XCTUnwrap(FoodLog.recipe(name: "Pair", from: [sauce, side], servings: 1, id: "pair", now: at))
        let historical = FoodRecipe(id: "old", name: "Plate, 1 portion as 100 g", servings: 1,
                                    items: [.init(foodId: nil, name: "Plate", grams: 100, per100g: ["energy_kcal": 500])],
                                    createdAt: 1, updatedAt: 2)
        do {
            let store = try await WhoopStore(path: path)
            for recipe in [mixed, unweighed, historical] {
                let saved = try await store.saveFoodRecipe(recipe)
                XCTAssertTrue(saved)
            }
            try store.close()
        }
        let store = try await WhoopStore(path: path)
        defer { try? store.close() }
        let recipes = try await store.foodRecipes()
        XCTAssertEqual(recipes, [mixed, unweighed, historical])
        XCTAssertEqual(mixed.items.map(\.name), [measured.name, sauce.name])
        XCTAssertEqual(mixed.items.last?.basis, .portion(totals: sauce.totals))
        let result = await FoodLibrary.item(store: store, id: "recipe:mixed")
        let serving = try XCTUnwrap(result)
        XCTAssertNil(serving.servingG)
        XCTAssertTrue(serving.per100g.isEmpty)
        XCTAssertEqual(serving.servingLabel, "1 portion, weight not recorded")
        XCTAssertEqual(serving.portionTotals?["energy_kcal"], 187)
        XCTAssertEqual(serving.portionTotals?["fiber_g"], 4)
        XCTAssertEqual(serving.portionTotals?["alcohol_g"], 2)
        let both = FoodLog.entry(for: serving, grams: nil, at: at, origin: .recipe, portions: 2)
        XCTAssertEqual(both.totals["energy_kcal"], 374)
        XCTAssertNil(both.grams)
        XCTAssertEqual(both.portionLabel, "2 portions, weight not recorded")
        let pairResult = await FoodLibrary.item(store: store, id: "recipe:pair")
        let pair = try XCTUnwrap(pairResult)
        XCTAssertEqual(pair.portionTotals, ["energy_kcal": 500, "protein_g": 8, "fiber_g": 3, "alcohol_g": 4])
        let logged = FoodLog.entry(for: pair, grams: nil, at: at, origin: .search)
        XCTAssertNil(logged.grams)
        XCTAssertNil(logged.per100g)
        let weighed = FoodLog.edited(logged, grams: 350)
        XCTAssertEqual(weighed.totals, logged.totals)
        XCTAssertNil(weighed.portionLabel)
        XCTAssertEqual(weighed.loggedAt, logged.loggedAt)
        let half = FoodLog.edited(weighed, grams: 175)
        XCTAssertEqual(try XCTUnwrap(half.totals["energy_kcal"]), 250, accuracy: 1e-8)
        XCTAssertEqual(try XCTUnwrap(half.totals["fiber_g"]), 1.5, accuracy: 1e-8)
        let legacy = await FoodLibrary.item(store: store, id: "recipe:old")
        let old = try XCTUnwrap(legacy)
        XCTAssertEqual(old.servingG, 100)
        XCTAssertNil(old.portionTotals)
        XCTAssertEqual(FoodLog.entry(for: old, grams: 350, at: at, origin: .search).totals["energy_kcal"], 1750)
    }

    func testRecipeIsPer100gOfThePot() throws {
        let milk = FoodItem(id: "bls:M111000", source: .bls, name: "Milch", per100g: NutrientAmounts([.energyKcal: 64]))
        let entries = [FoodLog.entry(for: oats, grams: 80, at: Date(), origin: .search),
                       FoodLog.entry(for: milk, grams: 320, at: Date(), origin: .search)]
        let recipe = try XCTUnwrap(FoodLog.recipe(name: "Porridge", from: entries, servings: 2, id: "r"))
        let item = try XCTUnwrap(FoodLog.item(for: recipe))
        XCTAssertEqual(item.id, "recipe:r")
        XCTAssertEqual(item.servingG, 200)
        // (80 × 3.48 + 320 × 0.64) / 400 g × 100 g
        XCTAssertEqual(item.per100g[.energyKcal]!, (278.4 + 204.8) / 4, accuracy: 1e-9)
    }

    func testFoodLogDaysFeedNutritionReadsAboveHealthAndBelowAManualDay() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertMetricSeries([MetricPoint(day: "2026-11-08", key: NutritionReads.caloriesKey, value: 2_500),
                                            MetricPoint(day: "2026-11-08", key: NutritionReads.carbsKey, value: 300)],
                                           deviceId: MetricResolver.appleHealthSource)
        let saved = await FoodLog.save(store: store, [FoodLog.entry(for: oats, grams: 100, at: date("2026-11-08", 8), origin: .search)])
        XCTAssertTrue(saved)
        var day = await NutritionReads.nutritionByDay(store: store, from: "2026-11-08", to: "2026-11-08")["2026-11-08"]
        XCTAssertEqual(day?.calories, 348)
        XCTAssertEqual(day?.caloriesSource, .foodLog)
        XCTAssertEqual(try XCTUnwrap(day?.proteinG), 13.22, accuracy: 1e-9)
        XCTAssertEqual(day?.carbsG, 300, "a macro the log does not know keeps the imported value")

        let manual = await NutritionReads.recordManualNutrition(store: store, .init(
            day: "2026-11-08", calories: 2_000, proteinG: nil, carbsG: nil, fatG: nil, isConfirmedNoIntake: false))
        XCTAssertTrue(manual)
        day = await NutritionReads.nutritionByDay(store: store, from: "2026-11-08", to: "2026-11-08")["2026-11-08"]
        XCTAssertEqual(day?.calories, 2_000)
        XCTAssertEqual(day?.caloriesSource, .manual)
    }

    func testTheDayKeysMatchNutritionReads() {
        XCTAssertEqual(WhoopStore.foodLogDayKeys.map(\.key),
                       [NutritionReads.caloriesKey, NutritionReads.proteinKey, NutritionReads.carbsKey, NutritionReads.fatKey])
        XCTAssertEqual(WhoopStore.foodLogDayKeys.map(\.nutrient), FoodNutrient.macros.map(\.rawValue))
    }
}

final class FoodNutrientReportTests: XCTestCase {
    private func entry(_ day: String, kcal: Double, _ values: [String: Double]) -> FoodLogEntry {
        FoodLogEntry(id: UUID().uuidString, loggedAt: 0, day: day, foodId: "x", name: "Food \(kcal)", grams: 100,
                     per100g: nil, totals: values.merging(["energy_kcal": kcal]) { a, _ in a }, origin: .search,
                     createdAt: 0, updatedAt: 0)
    }

    func testAveragesOverLoggedDaysAndJudgesAgainstTheReference() {
        let references = FoodReference.values(sex: .female, age: 40, weightKg: 70, heightCm: 170, energyKcal: 2_000)
        let entries = [entry("2026-11-05", kcal: 1_000, ["vitamin_c_mg": 50, "iron_mg": 20]),
                       entry("2026-11-06", kcal: 1_000, ["vitamin_c_mg": 150, "iron_mg": 20]),
                       entry("2026-11-07", kcal: 1_000, ["vitamin_c_mg": 50, "iron_mg": 20]),
                       entry("2026-11-08", kcal: 1_000, ["vitamin_c_mg": 150, "iron_mg": 20])]
        let report = FoodNutrientReport.report(entries: entries, from: "2026-11-02", to: "2026-11-08", references: references)
        XCTAssertEqual(report.loggedDays, 4)
        let c = report.rows.first { $0.nutrient == .vitaminCMg }!
        XCTAssertEqual(c.average, 100)
        XCTAssertEqual(c.today, 150)
        XCTAssertEqual(c.status, .fine)          // women 95 mg
        let iron = report.rows.first { $0.nutrient == .ironMg }!
        XCTAssertEqual(iron.status, .fine)       // 20 mg against 16 mg
        // Three days are no week, so nothing is judged against a habit.
        let three = FoodNutrientReport.report(entries: Array(entries.suffix(3)), from: "2026-11-02", to: "2026-11-08", references: references)
        XCTAssertEqual(three.loggedDays, 3)
        XCTAssertEqual(three.judgedCount, 0)
    }

    func testAnUnstatedNutrientIsIncompleteNotLow() {
        let references = FoodReference.values(sex: .male, age: 40, weightKg: 80, heightCm: 180, energyKcal: 2_500)
        let entries = [entry("2026-11-08", kcal: 2_000, [:]), entry("2026-11-08", kcal: 200, ["vitamin_d_ug": 1])]
        let row = FoodNutrientReport.report(entries: entries, from: "2026-11-02", to: "2026-11-08", references: references)
            .rows.first { $0.nutrient == .vitaminDUg }!
        XCTAssertEqual(row.status, .incomplete)
        XCTAssertLessThan(row.coverage, 0.2)
    }

    func testProteinFollowsTheWeightAtBmi25AndEpaCountsDha() {
        let references = FoodReference.values(sex: .male, age: 40, weightKg: 200, heightCm: 180, energyKcal: 3_000)
        XCTAssertEqual(references[.proteinG]!.amount, 0.83 * 25 * 1.8 * 1.8, accuracy: 1e-9)
        let row = FoodNutrientReport.report(entries: [entry("2026-11-08", kcal: 500, ["epa_g": 0.1, "dha_g": 0.2])],
                                            from: "2026-11-08", to: "2026-11-08", references: references)
            .rows.first { $0.nutrient == .epaG }!
        XCTAssertEqual(row.average, 0.3, accuracy: 1e-9)
        XCTAssertEqual(row.status, .fine)
        XCTAssertEqual(references[.saltG]?.kind, .atMost)
    }
}

final class FoodEstimateTests: XCTestCase {
    private let muesli = FoodItem(id: "off:4000000000017", source: .off, name: "Knusper Müsli",
                                  per100g: NutrientAmounts([.energyKcal: 430, .proteinG: 9, .carbsG: 62, .fatG: 15, .sugarG: 18,
                                                            .ironMg: 7]), barcode: "4000000000017")
    private let bls = FoodItem(id: "bls:C990000", source: .bls, name: "Müsli mit Trockenobst",
                               per100g: NutrientAmounts([.energyKcal: 370, .proteinG: 10, .carbsG: 60, .fatG: 12,
                                                         .ironMg: 3.1, .magnesiumMg: 120, .vitaminEMg: 2, .sugarG: 20]))

    func testOnlyGapsAreBorrowedAndMarked() {
        XCTAssertTrue(FoodEstimate.needsFilling(muesli))
        let filled = FoodEstimate.filled(muesli, from: bls)
        XCTAssertEqual(filled.per100g[.energyKcal], 430, "label values stay")
        XCTAssertEqual(filled.per100g[.sugarG], 18)
        XCTAssertEqual(filled.per100g[.ironMg], 7, "a stated micronutrient stays")
        XCTAssertEqual(filled.per100g[.magnesiumMg], 120)
        XCTAssertEqual(filled.estimatedFrom, "bls:C990000")
        XCTAssertEqual(filled.estimatedKeys, ["magnesium_mg", "vitamin_e_mg"])
        XCTAssertFalse(FoodEstimate.needsFilling(filled), "a filled product is not matched again")
        XCTAssertFalse(FoodEstimate.needsFilling(bls), "BLS foods are complete")
    }

    func testEntriesCarryTheMarksIntoTheReport() async throws {
        let filled = FoodEstimate.filled(muesli, from: bls)
        let entry = FoodLog.entry(for: filled, grams: 100, at: Date(), origin: .search)
        XCTAssertEqual(entry.estimatedKeys, ["magnesium_mg", "vitamin_e_mg"])
        let store = try await WhoopStore.inMemory()
        try await store.saveFoodLogEntries([entry])
        let stored = try await store.foodLogEntry(id: entry.id)
        XCTAssertEqual(stored?.estimatedKeys, entry.estimatedKeys)
        let report = FoodNutrientReport.report(entries: [entry], from: entry.day, to: entry.day,
                                               references: FoodReference.values(profileSex: "male", age: 40, weightKg: 80,
                                                                                heightCm: 180, energyKcal: 2_500))
        XCTAssertEqual(report.rows.first { $0.nutrient == .magnesiumMg }?.estimatedShare, 1)
        XCTAssertEqual(report.rows.first { $0.nutrient == .ironMg }?.estimatedShare, 0)

        let kept = await FoodLibrary.saveOwn(store: store, filled, origin: .online)
        XCTAssertEqual(kept?.estimatedFrom, "bls:C990000")
        XCTAssertEqual(kept?.estimatedKeys, ["magnesium_mg", "vitamin_e_mg"])

        // The next time, from anywhere, the product comes back with its micronutrients.
        let byId = await FoodLibrary.item(store: store, id: "off:4000000000017")
        XCTAssertEqual(byId?.per100g[.magnesiumMg], 120)
        let byBarcode = await FoodLibrary.item(store: store, barcode: "4000000000017")
        XCTAssertEqual(byBarcode?.per100g[.magnesiumMg], 120)
        let online = await FoodLibrary.preferKept(store: store, [muesli])
        XCTAssertEqual(online.first?.per100g[.magnesiumMg], 120)
        XCTAssertFalse(FoodEstimate.needsFilling(try XCTUnwrap(byId)), "no second model call")
    }
}

final class FoodCompositionMatchTests: XCTestCase {
    func testAProteinPuddingBorrowsFromQuarkNotFromVanillaPudding() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("food-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let catalog = FoodCatalog(directory: directory)
        try await catalog.prepareBundled()
        let pudding = FoodItem(id: "off:1", source: .off, name: "High Protein Pudding Vanille",
                               per100g: NutrientAmounts([.energyKcal: 76, .proteinG: 10, .carbsG: 5.6, .sugarG: 4.5, .fatG: 1.5]))
        let near = await catalog.nearestBLS(to: pudding, limit: 8)
        XCTAssertFalse(near.isEmpty)
        XCTAssertTrue(near.contains { $0.name.contains("quark") || $0.name.contains("Quark") || $0.name.contains("Skyr") },
                      "\(near.map(\.name))")
        let vanillaItem = await catalog.item(id: "bls:Y861653")
        let vanilla = try XCTUnwrap(vanillaItem)
        XCTAssertFalse(FoodEstimate.closeEnough(pudding, vanilla), "an ordinary pudding is too unlike to lend values")
        XCTAssertNil(FoodEstimate.filled(pudding, from: vanilla).estimatedFrom)
        let quarkItem = await catalog.item(id: "bls:M713100")
        let quark = try XCTUnwrap(quarkItem)
        XCTAssertTrue(FoodEstimate.closeEnough(pudding, quark))
        XCTAssertNotNil(FoodEstimate.filled(pudding, from: quark).estimatedFrom)
    }
}

final class FoodModelEstimateTests: XCTestCase {
    func testModelValuesAreMarkedApartAndBoundedAndNotJudged() {
        let bar = FoodItem(id: "off:2", source: .off, name: "Protein Bar",
                           per100g: NutrientAmounts([.energyKcal: 380, .proteinG: 33, .carbsG: 30, .fatG: 12, .calciumMg: 300]))
        let filled = FoodEstimate.filledByModel(bar, values: [.magnesiumMg: 150, .ironMg: 9_999, .calciumMg: 1],
                                                ceiling: { _ in 500 })
        XCTAssertEqual(filled.per100g[.magnesiumMg], 150)
        XCTAssertNil(filled.per100g[.ironMg], "beyond 1.5 times any BLS food")
        XCTAssertEqual(filled.per100g[.calciumMg], 300, "a stated value is never replaced")
        XCTAssertEqual(filled.estimatedFrom, FoodEstimate.aiSource)
        XCTAssertEqual(filled.estimatedKeys, ["ai:magnesium_mg"])
        let entry = FoodLog.entry(for: filled, grams: 100, at: Date(), origin: .search)
        let row = FoodNutrientReport.report(entries: [entry], from: entry.day, to: entry.day,
                                            references: FoodReference.values(profileSex: "male", age: 40, weightKg: 80,
                                                                             heightCm: 180, energyKcal: 2_500))
            .rows.first { $0.nutrient == .magnesiumMg }!
        XCTAssertEqual(row.modelShare, 1)
        XCTAssertEqual(row.status, .mostlyModel)
    }
}

final class FoodDemoSeedTests: XCTestCase {
    func testTheDemoWeekFindsItsFoodsAndSeedsOnce() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent("food-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = try await WhoopStore.inMemory()
        let catalog = FoodCatalog(directory: directory)
        let seeded = await FoodDemoSeed.seedIfEmpty(store: store, catalog: catalog)
        XCTAssertGreaterThan(seeded, 60, "most dishes resolve to a BLS food")
        let again = await FoodDemoSeed.seedIfEmpty(store: store, catalog: catalog)
        XCTAssertEqual(again, 0)
        let own = try await store.customFoods()
        XCTAssertEqual(own.first?.estimatedFrom.map { $0.hasPrefix("bls:") }, true, "the pudding borrowed from quark")
        XCTAssertNil(own.first?.sourceId.flatMap { $0.hasPrefix("own:") ? $0 : nil })
        let recipes = try await store.foodRecipes()
        XCTAssertEqual(recipes.count, 1)
        let all = try await store.foodLogEntries(from: "0000-00-00", to: "9999-99-99")
        let byIds = try await store.foodLogEntries(ids: [try XCTUnwrap(all.first?.id)])
        XCTAssertEqual(byIds.count, 1)
        XCTAssertTrue(all.contains { $0.name == "Oat flakes" }, "the demo shows the BLS's English names")
    }
}

final class FoodTargetTests: XCTestCase {
    func testMacroGoalsSplitTheCalorieGoal() throws {
        let m = try XCTUnwrap(FoodTargets.macros(kcal: 2_000, protein: 25, carbs: 45, fat: 30))
        XCTAssertEqual(m.proteinG, 125, accuracy: 1e-9)
        XCTAssertEqual(m.carbsG, 225, accuracy: 1e-9)
        XCTAssertEqual(m.fatG, 2_000 * 0.3 / 9, accuracy: 1e-9)
        let scaled = try XCTUnwrap(FoodTargets.macros(kcal: 2_000, protein: 50, carbs: 90, fat: 60))
        XCTAssertEqual(scaled.proteinG, 125, accuracy: 1e-9)
    }

    func testAFixedGoalWinsAndPinsFallBack() {
        let plan = FoodTargets.calories(measuredMeanKcal: 2_500, allDaysMeanKcal: nil, formulaTdeeKcal: nil, dailyDeltaKcal: -500)
        XCTAssertEqual(FoodTargets.calories(fixedKcal: 1_800, plan: plan)?.kcal, 1_800)
        XCTAssertEqual(FoodTargets.calories(fixedKcal: 0, plan: plan)?.kcal, 2_000)
        XCTAssertEqual(FoodTargets.pinned(from: "iron_mg,bogus,vitamin_d_ug"), [.ironMg, .vitaminDUg])
        XCTAssertEqual(FoodTargets.pinned(from: nil), FoodTargets.defaultPinned)
    }
}
