import Foundation
import GRDB
import Crypto
import ZIPFoundation

/// One food the add sheet can offer: from the bundled BLS table, the curated USDA-grounded English catalog,
/// an installed country pack, the wearer's own foods or an online result.
public struct FoodItem: Equatable, Sendable, Identifiable, Codable {
    public enum Source: String, Sendable, Codable { case bls, usda, off, own, online, recipe }

    public var id: String
    public var source: Source
    public var name: String
    public var nameEn: String?
    public var brand: String?
    public var group: String?
    public var nova: Int?
    public var servingG: Double?
    public var servingLabel: String?
    public var per100g: NutrientAmounts
    /// A recipe with any unweighed ingredient has totals for one serving and no density.
    public var portionTotals: [String: Double]?
    public var captureKcal: Double? { portionTotals?["energy_kcal"] ?? per100g[.energyKcal] }
    public var defaultGrams: Double? { portionTotals == nil ? servingG ?? 100 : nil }
    /// The product barcode, for packs, online results and the wearer's scanned foods.
    public var barcode: String?
    /// The BLS food whose values filled this one's gaps, and which nutrients they are (`FoodEstimate`).
    public var estimatedFrom: String?
    public var estimatedKeys: [String]?

    public init(id: String, source: Source, name: String, nameEn: String? = nil, brand: String? = nil,
                group: String? = nil, nova: Int? = nil, servingG: Double? = nil, servingLabel: String? = nil,
                per100g: NutrientAmounts, barcode: String? = nil, estimatedFrom: String? = nil, estimatedKeys: [String]? = nil) {
        self.estimatedFrom = estimatedFrom; self.estimatedKeys = estimatedKeys
        self.id = id; self.source = source; self.name = name; self.nameEn = nameEn; self.brand = brand
        self.group = group; self.nova = nova; self.servingG = servingG; self.servingLabel = servingLabel
        self.per100g = per100g; self.barcode = barcode
    }
}

extension FoodItem {
    /// Cleans German umlauts, quoted German proper dish names, untranslated German culinary prefixes, and known
    /// BLS English spelling bugs (e.g. `"Potatoe"`) so English display names never leak German text.
    public static func sanitizedEnglishName(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return text }

        for (target, replacement) in englishCleanupReplacements {
            if text.contains(target) {
                text = text.replacingOccurrences(of: target, with: replacement)
            }
        }

        // Fix BLS's 13+ "Potatoe " spelling bugs without touching "Potatoes".
        if text.hasPrefix("Potatoe ") {
            text = "Potato " + text.dropFirst("Potatoe ".count)
        } else if text == "Potatoe" {
            text = "Potato"
        }
        text = text.replacingOccurrences(of: " Potatoe ", with: " Potato ")
        text = text.replacingOccurrences(of: " potatoe ", with: " potato ")
        text = text.replacingOccurrences(of: "Potatoe,", with: "Potato,")

        // Strip ASCII/smart quotes around German dish names.
        if text.contains("\"") || text.contains("„") || text.contains("“") || text.contains("”") {
            text = text
                .replacingOccurrences(of: "\"", with: "")
                .replacingOccurrences(of: "„", with: "")
                .replacingOccurrences(of: "“", with: "")
                .replacingOccurrences(of: "”", with: "")
        }

        // Transliterate any remaining German umlauts / sharp s so English displays never show ä/ö/ü/ß.
        if text.unicodeScalars.contains(where: { germanDiacritics[$0] != nil }) {
            var out = ""
            out.reserveCapacity(text.utf8.count)
            for scalar in text.unicodeScalars {
                if let mapped = germanDiacritics[scalar] {
                    out += mapped
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
            text = out
        }

        while text.contains("  ") {
            text = text.replacingOccurrences(of: "  ", with: " ")
        }
        text = text.replacingOccurrences(of: " ,", with: ",")
        return text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// The name to show in `language` (an ISO language code): BLS rows carry an English name beside the German
    /// one, and every language but German reads the cleaned English one, since it is closer than German to all of them.
    /// Every other source has a single name.
    public static func displayName(name: String, nameEn: String?, source: Source, language: String) -> String {
        guard source == .bls, language != "de",
              let english = nameEn?.trimmingCharacters(in: .whitespaces), !english.isEmpty else { return name }
        return sanitizedEnglishName(english)
    }

    private static let germanDiacritics: [Unicode.Scalar: String] = [
        "ä": "a", "ö": "o", "ü": "u", "ß": "ss",
        "Ä": "A", "Ö": "O", "Ü": "U",
    ]

    private static let englishCleanupReplacements: [(String, String)] = [
        ("Bergkäse (Alpine cheese)", "Alpine cheese"),
        ("Butterkäse cheese", "Butter cheese"),
        ("Steppenkäse cheese", "Steppe cheese"),
        ("Franzbrötchen Danish pastry", "Cinnamon Danish pastry"),
        ("Hobelspäne pastry", "Crispy ribbon pastry"),
        ("Potato rösti (fried grated potatoes)", "Potato rosti (fried grated potatoes)"),
        ("Potato rösti", "Potato rosti"),
        ("Bernese rösti", "Bernese rosti"),
        ("Pumpkin rösti", "Pumpkin rosti"),
        ("Königsberger Klopse meatballs", "German meatballs"),
        ("Wickelklöße wrapped potato dumplings", "Wrapped potato dumplings"),
        ("Bäckerin-Kartoffeln (potato gratin)", "Potato gratin"),
        ("Berner Würstel (small sausages filled with cheese, wrapped in bacon)", "Cheese-stuffed bacon sausages"),
        ("Flädle fried strips of crepe", "Crepe strips"),
        ("Grießnockerln semolina dumplings", "Semolina dumplings"),
        ("Schwemmklößchen small dumplings", "Small dumplings"),
        ("Mehlpüfferchen fried (small flour pancakes)", "Small flour pancakes fried"),
        ("Geflügeljagdwurst sausage", "Poultry pork sausage"),
        ("Schweinekümmelmagen pork brawn", "Pork brawn"),
        ("Brawn Presssäckel", "Pork brawn"),
        ("Göttinger Bierwurst", "German beer sausage"),
        ("Göttinger ham bologna", "German ham bologna"),
        ("Landjäger sausage", "Smoked beef pork sausage"),
        ("Teewurst sausage finely/coarsely minced/Rügenwalder style", "Smoked spreadable sausage"),
        ("Kümmel/Aquavit", "Caraway Aquavit"),
        ("Königin soup", "Creamy chicken soup"),
        ("Karthäuser dumplings", "Bread roll dumplings"),
    ]
}

/// One constituent item of a multi-food combo suggestion (e.g. `"eggs"` + `"toast"` from `"eggs on toast"`).
public struct FoodComboPart: Equatable, Sendable, Codable {
    public var query: String
    public var item: FoodItem
    public var suggestedGrams: Double
    public var portionLabel: String?

    public init(query: String, item: FoodItem, suggestedGrams: Double, portionLabel: String? = nil) {
        self.query = query
        self.item = item
        self.suggestedGrams = suggestedGrams
        self.portionLabel = portionLabel
    }
}

/// A 1-tap multi-item combo suggestion for composite English queries such as `"eggs on toast"` or `"salmon and rice"`.
public struct FoodComboSuggestion: Equatable, Sendable, Codable {
    public var label: String
    public var parts: [FoodComboPart]

    public init(label: String, parts: [FoodComboPart]) {
        self.label = label
        self.parts = parts
    }
}

/// An installed country pack of Open Food Facts products.
public struct InstalledFoodPack: Equatable, Sendable, Codable {
    public var country: String
    public var iso: String
    public var rows: Int
    public var builtAt: String
    public var sha256: String
}

/// The read-only food catalogues: the BLS table every build carries, the curated USDA-grounded English dishes,
/// and the country packs the wearer chose to download. Each SQLite index lives in Application Support (never in
/// the wearer's store, never in a backup), built by `FoodCatalogImporter` from the shared table format, so iOS
/// and Android search the same index with the same normalisation.
public actor FoodCatalog {
    public static let shared = FoodCatalog()

    /// Format of the table the builders write (`TABLE_FORMAT` in `Tools/food_catalog_common.py`).
    public static let tableFormat = 1
    /// Format of the SQLite files built here; bumping rebuilds them automatically from their source (0 WhoopStore migrations).
    static let fileFormat = 2

    private final class StaticConfigBox: @unchecked Sendable {
        private let lock = NSLock()
        private var _resourceDirectory: URL?
        private var _nameLanguage = "en"
        private var _generation: UInt64 = 0

        func getResourceDirectory() -> URL? {
            lock.lock()
            defer { lock.unlock() }
            return _resourceDirectory
        }

        func setResourceDirectory(_ url: URL?) {
            lock.lock()
            if _resourceDirectory != url {
                _resourceDirectory = url
                _generation &+= 1
            }
            lock.unlock()
        }

        func getNameLanguage() -> String {
            lock.lock()
            defer { lock.unlock() }
            return _nameLanguage
        }

        func setNameLanguage(_ language: String) {
            lock.lock()
            if _nameLanguage != language {
                _nameLanguage = language
                _generation &+= 1
            }
            lock.unlock()
        }

        func snapshot() -> (resourceDirectory: URL?, nameLanguage: String, generation: UInt64) {
            lock.lock()
            defer { lock.unlock() }
            return (_resourceDirectory, _nameLanguage, _generation)
        }
    }

    private static let staticConfig = StaticConfigBox()

    /// Folder holding `food-bls.tsv` and `food-bls.json`. Android ships them as assets and sets this before the
    /// first read; nil on Apple, where the package bundle has them.
    public static var resourceDirectory: URL? {
        get { staticConfig.getResourceDirectory() }
        set { staticConfig.setResourceDirectory(newValue) }
    }
    /// The app language the catalogue names & searches its foods in (`FoodItem.displayName`). Defaults to English
    /// (`"en"`) so non-German users never see German food names or German suffix pollution; Android/Apple pass `"de"`
    /// only when German is selected.
    public static var nameLanguage: String {
        get { staticConfig.getNameLanguage() }
        set { staticConfig.setNameLanguage(newValue) }
    }

    public enum Failure: String, Error {
        case bundledTableMissing, invalidArchive, unsafeArchive, checksumMismatch, unknownFormat, packTooLarge,
             notEnoughSpace
    }

    private let directoryOverride: URL?
    private var queues: [String: DatabaseQueue] = [:]
    private var bundledPrepared = false
    private var observedConfigGeneration: UInt64 = 0
    private var observedResourceDirectory: URL?
    private var observedNameLanguage = "en"
    /// The BLS rows held for composition matching; 7,140 foods, read once.
    private var blsRows: [FoodItem]?
    private var blsMaxima: [FoodNutrient: Double]?

    public init(directory: URL? = nil) {
        self.directoryOverride = directory
        let snap = Self.staticConfig.snapshot()
        self.observedConfigGeneration = snap.generation
        self.observedResourceDirectory = snap.resourceDirectory
        self.observedNameLanguage = snap.nameLanguage
    }

    public var directory: URL {
        if let directoryOverride { return directoryOverride }
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("FoodCatalog", isDirectory: true)
    }

    /// Clears cached localized names and BLS composition rows when language or resource directory changes.
    public func invalidateNameCache() {
        nameCache.removeAll()
        blsRows = nil
        blsMaxima = nil
    }

    private func syncConfigIfChanged() {
        let snap = Self.staticConfig.snapshot()
        guard snap.generation != observedConfigGeneration else { return }
        let dirChanged = snap.resourceDirectory != observedResourceDirectory
        observedConfigGeneration = snap.generation
        observedResourceDirectory = snap.resourceDirectory
        observedNameLanguage = snap.nameLanguage
        invalidateNameCache()
        if dirChanged {
            bundledPrepared = false
            queues.removeAll()
        }
    }

    private func ensureBundledIfShared() {
        syncConfigIfChanged()
        guard directoryOverride == nil, !bundledPrepared else { return }
        try? prepareBundled()
    }

    private func includeCuratedEnglish() -> Bool {
        Self.nameLanguage != "de" && (directoryOverride == nil || bundledPrepared)
    }

    // MARK: Bundled BLS

    /// The BLS table's provenance, as `Tools/build_food_catalog.py` wrote it.
    public struct BundledMeta: Codable, Equatable, Sendable {
        public var tableFormat: Int, source: String, version: String, rows: Int, licence: String, citation: String,
                   doi: String, publisher: String, url: String, tableSha256: String
    }

    public nonisolated static func bundledURL(_ name: String, _ ext: String) -> URL? {
        if let resourceDirectory {
            let url = resourceDirectory.appendingPathComponent("\(name).\(ext)")
            return FileManager.default.fileExists(atPath: url.path) ? url : nil
        }
        #if os(Android)
        return nil
        #else
        return Bundle.module.url(forResource: name, withExtension: ext)
        #endif
    }

    public nonisolated static func bundledMeta() -> BundledMeta? {
        guard let url = bundledURL("food-bls", "json"), let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(BundledMeta.self, from: data)
    }

    public nonisolated static func bundledUsdaMeta() -> BundledMeta? {
        guard let url = bundledURL("food-usda", "json"), let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(BundledMeta.self, from: data)
    }

    /// Builds the bundled USDA (primary English) and BLS (German & legacy `bls:*` compatibility) search files when
    /// missing or older than their bundled tables. Cheap when current.
    public func prepareBundled() throws {
        syncConfigIfChanged()
        guard let blsTable = Self.bundledURL("food-bls", "tsv"), let blsMeta = Self.bundledMeta(),
              blsMeta.tableFormat == Self.tableFormat else { throw Failure.bundledTableMissing }
        try prepareBundledTable(key: "bls", table: blsTable, meta: blsMeta, indexSuffixes: true)
        if let usdaTable = Self.bundledURL("food-usda", "tsv"), let usdaMeta = Self.bundledUsdaMeta(),
           usdaMeta.tableFormat == Self.tableFormat {
            try prepareBundledTable(key: "usda", table: usdaTable, meta: usdaMeta, indexSuffixes: false)
        }
        bundledPrepared = true
    }

    private func prepareBundledTable(key: String, table: URL, meta: BundledMeta, indexSuffixes: Bool) throws {
        let target = fileURL(key)
        if let current = try? openFile(target),
           (try? current.read({ try Self.metaValue($0, "tableSha256") })) == meta.tableSha256,
           (try? current.read({ try Self.metaValue($0, "fileFormat") })) == String(Self.fileFormat) {
            queues[key] = current
            return
        }
        queues[key] = nil
        try FoodCatalogImporter.build(table: table, into: target, meta: [
            "source": meta.source, "tableSha256": meta.tableSha256, "rows": String(meta.rows), "version": meta.version,
        ], indexSuffixes: indexSuffixes)
        queues[key] = try openFile(target)
    }

    // MARK: Packs

    public func installedPacks() -> [InstalledFoodPack] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
        return names.filter { $0.hasPrefix("off-") && $0.hasSuffix(".sqlite") }.sorted().compactMap { name in
            let key = String(name.dropLast(".sqlite".count))
            guard let queue = try? queue(for: key) else { return nil }
            return try? queue.read { db in
                guard let country = try Self.metaValue(db, "country") else { return nil }
                return InstalledFoodPack(country: country, iso: try Self.metaValue(db, "iso") ?? "",
                                         rows: Int(try Self.metaValue(db, "rows") ?? "") ?? 0,
                                         builtAt: try Self.metaValue(db, "builtAt") ?? "",
                                         sha256: try Self.metaValue(db, "archiveSha256") ?? "")
            }
        }
    }

    /// Installs a downloaded pack. Checks the archive's SHA-256 against the manifest's, reads only the two
    /// entries a pack has, builds the search file beside the old one and swaps it in last, so a failure at any
    /// point leaves the previous pack in place.
    @discardableResult
    public func installPack(archive: URL, expectedSha256: String) throws -> InstalledFoodPack {
        guard try ExerciseMediaPack.sha256(of: archive) == expectedSha256.lowercased() else { throw Failure.checksumMismatch }
        let zip: Archive
        do { zip = try Archive(url: archive, accessMode: .read) } catch { throw Failure.invalidArchive }
        let fm = FileManager.default
        try fm.createDirectory(at: directory, withIntermediateDirectories: true)
        let staging = directory.appendingPathComponent(".staging-\(UUID().uuidString)", isDirectory: true)
        try fm.createDirectory(at: staging, withIntermediateDirectories: true)
        defer { try? fm.removeItem(at: staging) }
        var table: URL?
        var packMeta: [String: Any] = [:]
        for entry in zip {
            guard entry.type == .file, !entry.path.contains("/"), !entry.path.contains("\\") else {
                if entry.type == .symlink { throw Failure.unsafeArchive }
                continue
            }
            switch entry.path {
            case "products.tsv":
                guard entry.uncompressedSize <= 2_000_000_000 else { throw Failure.packTooLarge }
                let out = staging.appendingPathComponent("products.tsv")
                try Self.extract(entry, from: zip, to: out, limit: Int64(entry.uncompressedSize))
                table = out
            case "pack.json":
                guard entry.uncompressedSize <= 100_000 else { throw Failure.packTooLarge }
                var data = Data()
                _ = try zip.extract(entry) { data.append($0) }
                packMeta = (try JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
            default:
                continue
            }
        }
        guard let table, let country = packMeta["country"] as? String,
              country.range(of: "^[a-z0-9-]{2,60}$", options: .regularExpression) != nil else { throw Failure.invalidArchive }
        guard (packMeta["tableFormat"] as? Int) == Self.tableFormat else { throw Failure.unknownFormat }
        let attributes = try fm.attributesOfFileSystem(forPath: directory.path)
        let tableBytes = (try? fm.attributesOfItem(atPath: table.path)[.size] as? NSNumber)?.int64Value ?? 0
        if let free = attributes[.systemFreeSize] as? NSNumber, free.int64Value < tableBytes * 2 + 50_000_000 {
            throw Failure.notEnoughSpace
        }
        let key = "off-\(country)"
        let built = staging.appendingPathComponent("\(key).sqlite")
        try FoodCatalogImporter.build(table: table, into: built, meta: [
            "source": "off", "country": country, "iso": packMeta["iso"] as? String ?? "",
            "rows": String(packMeta["rows"] as? Int ?? 0), "builtAt": packMeta["builtAt"] as? String ?? "",
            "archiveSha256": expectedSha256.lowercased(),
        ], indexSuffixes: false)
        queues[key] = nil
        let target = fileURL(key)
        if fm.fileExists(atPath: target.path) { _ = try fm.replaceItemAt(target, withItemAt: built) }
        else { try fm.moveItem(at: built, to: target) }
        Self.excludeFromBackup(target)
        guard let installed = installedPacks().first(where: { $0.country == country }) else { throw Failure.invalidArchive }
        return installed
    }

    public func removePack(country: String) {
        let key = "off-\(country)"
        queues[key] = nil
        try? FileManager.default.removeItem(at: fileURL(key))
    }

    /// Truthful food-catalogue row counts and installed country order for `foodSettings` (`DC-P3FBW-123`).
    public func catalogSummary() -> (packCounts: [Int32], countries: [String]) {
        let usdaRows = Int32(Self.bundledUsdaMeta()?.rows ?? 0)
        let blsRowsCount = Int32(Self.bundledMeta()?.rows ?? 0)
        let curatedRows = Int32(includeCuratedEnglish() ? FoodEverydayCatalog.entries.count : 0)
        let packs = installedPacks()
        let packRows = packs.map { Int32(max(0, $0.rows)) }
        let countries = packs.map { $0.iso.isEmpty ? $0.country : $0.iso }
        return ([usdaRows + blsRowsCount + curatedRows] + packRows, countries)
    }

    // MARK: Search

    /// Foods matching `query`, best first, across curated English staples (when non-German), BLS, and every installed pack.
    /// For multi-food English phrases with few exact single-row hits (e.g. `"salmon with broccoli"`), also surfaces
    /// top constituent items cleanly.
    public func search(_ query: String, limit: Int = 40) -> [FoodItem] {
        ensureBundledIfShared()
        var results = searchSingle(query, limit: limit)
        if Self.nameLanguage != "de", results.count < 3, let subQueries = FoodSearchText.splitComboQuery(query) {
            var seen = Set(results.map(\.id))
            for sub in subQueries {
                for item in searchSingle(sub, limit: 3) where seen.insert(item.id).inserted {
                    results.append(item)
                    if results.count >= limit { break }
                }
                if results.count >= limit { break }
            }
        }
        return Array(results.prefix(limit))
    }

    /// Multi-item combo split suggestion for composite English phrases (e.g. `"eggs on toast"`, `"salmon and rice"`,
    /// `"yogurt with berries"`), returning constituent items ready for 1-tap staging.
    public func comboSuggestion(for query: String, singleItemHitCount: Int = 0) -> FoodComboSuggestion? {
        guard Self.nameLanguage != "de" else { return nil }
        ensureBundledIfShared()
        guard let subQueries = FoodSearchText.splitComboQuery(query) else { return nil }
        let fullCompact = FoodSearchText.normalised(query).replacingOccurrences(of: " ", with: "")
        var parts: [FoodComboPart] = []
        var usedIds = Set<String>()

        for sub in subQueries {
            let candidates = searchSingle(sub, limit: 6)
            // Prefer constituent items over the composite dish itself when decomposing a combo phrase.
            let chosen = candidates.first(where: { cand in
                guard !usedIds.contains(cand.id) else { return false }
                let candCompact = FoodSearchText.normalised(cand.name).replacingOccurrences(of: " ", with: "")
                return candCompact != fullCompact && !candCompact.contains(fullCompact)
            }) ?? candidates.first(where: { !usedIds.contains($0.id) })
            guard let item = chosen else { return nil }
            usedIds.insert(item.id)
            let (grams, label) = Self.suggestedComboPortion(for: sub, item: item)
            parts.append(FoodComboPart(query: sub, item: item, suggestedGrams: grams, portionLabel: label))
        }

        guard parts.count >= 2 else { return nil }
        let label = parts.map(\.item.name).joined(separator: " + ")
        return FoodComboSuggestion(label: label, parts: parts)
    }

    private static func suggestedComboPortion(for subQuery: String, item: FoodItem) -> (Double, String?) {
        let lower = subQuery.lowercased()
        let baseGrams = item.servingG ?? 100.0
        // If user asked for plural "eggs" and the matched single item is 1 egg (~46–55 g), suggest 2 eggs.
        if (lower == "eggs" || lower.hasSuffix(" eggs")), baseGrams >= 40, baseGrams <= 60 {
            return (baseGrams * 2.0, "2 large eggs")
        }
        // If user asked for "toast" and the matched single slice is 25–50 g, suggest 2 slices.
        if lower == "toast", baseGrams >= 24, baseGrams <= 50 {
            return (baseGrams * 2.0, "2 slices")
        }
        return (baseGrams, item.servingLabel)
    }

    private func searchSingle(_ query: String, limit: Int) -> [FoodItem] {
        let language = Self.nameLanguage
        let isEnglish = language != "de"
        let words = FoodSearchText.searchTokens(query, language: language)
        guard !words.isEmpty, limit > 0 else { return [] }

        let queryGroups: [[(term: String, weight: Double)]] = isEnglish
            ? words.map { FoodSearchText.expandEnglishToken($0) }
            : words.map { [($0, 1.0)] }
        let rawCompactQuery = FoodSearchText.normalised(query).replacingOccurrences(of: " ", with: "")
        let rawTokenSet = Set(FoodSearchText.tokens(query) + words)
        let firstWord = words[0]

        var scored: [(item: FoodItem, score: Double)] = []
        if includeCuratedEnglish() {
            scored += FoodEverydayCatalog.search(
                queryGroups: queryGroups,
                rawCompactQuery: rawCompactQuery,
                firstWord: firstWord,
                limit: limit
            )
        }

        for key in searchCatalogKeys(isEnglish: isEnglish) {
            guard let queue = try? queue(for: key) else { continue }
            let sourceBonus = key == "usda" ? 1.0 : (key == "bls" ? 0.5 : 0.0)
            let hits = (try? queue.read { db in
                try Self.search(
                    db: db,
                    queryGroups: queryGroups,
                    words: words,
                    rawCompactQuery: rawCompactQuery,
                    rawTokenSet: rawTokenSet,
                    language: language,
                    limit: limit
                )
            }) ?? []
            scored += hits.map { ($0.item, $0.score + sourceBonus) }
        }

        var seen = Set<String>()
        return scored
            .sorted { $0.score != $1.score ? $0.score > $1.score : $0.item.name < $1.item.name }
            .filter { seen.insert($0.item.id).inserted }
            .prefix(limit)
            .map(\.item)
    }

    /// BLS foods with the most similar make-up per 100 g (`FoodEstimate.distance`), for borrowing missing values by
    /// composition rather than by name: a protein pudding resembles low-fat quark more than vanilla pudding.
    public func nearestBLS(to item: FoodItem, limit: Int = 8) -> [FoodItem] {
        ensureBundledIfShared()
        return loadBLSRows().compactMap { candidate in FoodEstimate.distance(item, candidate).map { (candidate, $0) } }
            .sorted { $0.1 < $1.1 }.prefix(limit).map(\.0)
    }

    /// The highest value any BLS food has for `nutrient`, the plausibility ceiling for a model's estimate.
    public func blsMaximum(_ nutrient: FoodNutrient) -> Double? {
        ensureBundledIfShared()
        if blsMaxima == nil {
            var maxima: [FoodNutrient: Double] = [:]
            for row in loadBLSRows() {
                for (n, value) in row.per100g.values where value > (maxima[n] ?? -1) { maxima[n] = value }
            }
            blsMaxima = maxima
        }
        return blsMaxima?[nutrient]
    }

    /// The BLS rows, read once and held for composition matching.
    private func loadBLSRows() -> [FoodItem] {
        syncConfigIfChanged()
        if let blsRows { return blsRows }
        let rows = (try? queue(for: "bls").read { db in try Row.fetchAll(db, sql: "SELECT * FROM food").compactMap(Self.item) }) ?? []
        if !rows.isEmpty { blsRows = rows }
        return rows
    }

    /// A catalogue food's name in the app language, remembered per id: logged meals and recent foods ask for it on
    /// every read, and a name never changes while the app runs.
    public func name(id: String) -> String? {
        ensureBundledIfShared()
        let key = Self.nameLanguage + "|" + id
        if let known = nameCache[key] { return known }
        let found = item(id: id)?.name
        if let found { nameCache[key] = found }
        return found
    }
    private var nameCache: [String: String] = [:]

    public func item(id: String) -> FoodItem? {
        if id.hasPrefix("en:"), let curated = FoodEverydayCatalog.byId[id] {
            return curated
        }
        ensureBundledIfShared()
        let orderedKeys: [String]
        if id.hasPrefix("fdc:") {
            orderedKeys = ["usda"]
        } else if id.hasPrefix("bls:") {
            orderedKeys = ["bls"]
        } else {
            orderedKeys = catalogKeys()
        }
        for key in orderedKeys {
            guard let queue = try? queue(for: key),
                  let row = try? queue.read({ try Row.fetchOne($0, sql: "SELECT * FROM food WHERE id = ?", arguments: [id]) })
            else { continue }
            return Self.item(row)
        }
        return nil
    }

    /// A packaged product by barcode. EAN-13 and the 12-digit UPC-A of the same product are one code.
    public func item(barcode: String) -> FoodItem? {
        for code in Self.barcodeVariants(barcode) {
            if let found = item(id: "off:\(code)") { return found }
        }
        return nil
    }

    public nonisolated static func barcodeVariants(_ raw: String) -> [String] {
        let digits = raw.filter(\.isNumber)
        guard (6...14).contains(digits.count) else { return [] }
        var out = [digits]
        if digits.count == 12 { out.append("0" + digits) }
        if digits.count == 13, digits.hasPrefix("0") { out.append(String(digits.dropFirst())) }
        return out
    }

    // MARK: Files

    private func offCatalogKeys() -> [String] {
        let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
        return names.filter { $0.hasPrefix("off-") && $0.hasSuffix(".sqlite") }.sorted().map { String($0.dropLast(7)) }
    }

    private func catalogKeys() -> [String] {
        ["usda", "bls"] + offCatalogKeys()
    }

    private func searchCatalogKeys(isEnglish: Bool) -> [String] {
        let off = offCatalogKeys()
        if isEnglish {
            let hasUsda = queues["usda"] != nil || FileManager.default.fileExists(atPath: fileURL("usda").path)
            return (hasUsda ? ["usda"] : ["bls"]) + off
        }
        return ["bls"] + off
    }

    private func fileURL(_ key: String) -> URL { directory.appendingPathComponent("\(key).sqlite") }

    private func queue(for key: String) throws -> DatabaseQueue {
        if let queue = queues[key] { return queue }
        let queue = try openFile(fileURL(key))
        queues[key] = queue
        return queue
    }

    private func openFile(_ url: URL) throws -> DatabaseQueue {
        guard FileManager.default.fileExists(atPath: url.path) else { throw Failure.bundledTableMissing }
        var configuration = Configuration()
        configuration.readonly = true
        return try DatabaseQueue(path: url.path, configuration: configuration)
    }

    static func metaValue(_ db: Database, _ key: String) throws -> String? {
        try String.fetchOne(db, sql: "SELECT value FROM meta WHERE key = ?", arguments: [key])
    }

    static func excludeFromBackup(_ url: URL) {
        #if os(iOS) || os(macOS)
        var url = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        #endif
    }

    private static func extract(_ entry: Entry, from archive: Archive, to out: URL, limit: Int64) throws {
        FileManager.default.createFile(atPath: out.path, contents: nil)
        let handle = try FileHandle(forWritingTo: out)
        defer { try? handle.close() }
        var written: Int64 = 0
        _ = try archive.extract(entry) { chunk in
            guard written + Int64(chunk.count) <= limit else { throw Failure.packTooLarge }
            try handle.write(contentsOf: chunk)
            written += Int64(chunk.count)
        }
    }

    // MARK: Query

    /// Niche/dessert/processed modifiers penalized when the user did NOT type them (e.g. searching "egg"
    /// penalizes "Egg liqueur" / "Egg nog", searching "toast" penalizes "Toast gluten-free").
    private static let nicheModifiers: [(phrase: String, token: String)] = [
        ("gluten free", "gluten"), ("egg free", "free"), ("lactose free", "lactose"),
        ("liqueur", "liqueur"), ("egg nog", "nog"), ("pate", "pate"),
        ("powder", "powder"), ("instant", "instant"), ("baby", "baby"),
        ("dumpling", "dumpling"), ("torte", "torte"), ("cake", "cake"),
        ("ice cream", "ice"), ("pastry", "pastry"), ("deep fried", "deep"),
        ("battered", "battered"), ("chocolate", "chocolate"), ("biscuit", "biscuit"),
        ("cracker", "cracker"), ("sausage", "sausage"), ("wurst", "wurst"),
        ("blood", "blood"), ("spirit", "spirit"), ("marzipan", "marzipan"),
        ("candy", "candy"), ("canned", "canned"), ("dehydrated", "dehydrated"),
        ("soup", "soup"), ("sauce", "sauce"), ("stock", "stock"),
        ("pie", "pie"), ("strudel", "strudel"), ("dip", "dip"),
    ]

    private static let germanCompositeGroups: Set<String> = ["X", "Y", "W", "D"]

    /// Candidates per word group, intersected within the active language lane; ranked deterministically by
    /// whole-word matches, active-language prefix/exact fit, staple/modifier clarity, and shorter names.
    static func search(
        db: Database,
        queryGroups: [[(term: String, weight: Double)]],
        words: [String],
        rawCompactQuery: String,
        rawTokenSet: Set<String>,
        language: String,
        limit: Int
    ) throws -> [(item: FoodItem, score: Double)] {
        let isEnglish = language != "de"
        let lane = isEnglish ? "en" : "de"
        var matches: [Int64: Double]?

        for group in queryGroups {
            var groupHits: [Int64: Double] = [:]
            for (term, weight) in group {
                let rows = try Row.fetchAll(db, sql: """
                    SELECT food, MAX(whole) AS whole FROM token
                    WHERE lang IN (?, 'all') AND token >= ? AND token < ?
                    GROUP BY food LIMIT 20000
                    """, arguments: [lane, term, term + "\u{10FFFF}"])
                for row in rows {
                    let food: Int64 = row["food"], whole: Int = row["whole"]
                    let candidateWeight = (whole == 1 ? 1.0 : 0.4) * weight
                    if candidateWeight > (groupHits[food] ?? 0.0) {
                        groupHits[food] = candidateWeight
                    }
                }
            }
            if let previous = matches {
                var next: [Int64: Double] = [:]
                for (food, w) in groupHits {
                    if let prevW = previous[food] {
                        next[food] = prevW + w
                    }
                }
                matches = next
            } else {
                matches = groupHits
            }
            if matches?.isEmpty != false { return [] }
        }

        guard let matches else { return [] }
        // Deterministic ordering avoids Swift Dictionary hash-randomization dropping valid staples before scoring.
        let poolCap = max(limit * 16, 400)
        let best = matches
            .sorted { $0.value != $1.value ? $0.value > $1.value : $0.key < $1.key }
            .prefix(poolCap)
        let ids = best.map(\.key)
        let placeholders = Array(repeating: "?", count: ids.count).joined(separator: ",")
        let rows = try Row.fetchAll(db, sql: "SELECT rowid AS rid, * FROM food WHERE rowid IN (\(placeholders))",
                                    arguments: StatementArguments(ids))
        let first = words[0], query = words.joined()
        return rows.compactMap { row -> (FoodItem, Double)? in
            guard let item = item(row) else { return nil }
            let rid: Int64 = row["rid"]
            let normalised = FoodSearchText.normalised(item.name)
            let compact = normalised.replacingOccurrences(of: " ", with: "")
            var score = (matches[rid] ?? 0.0) * 3.5
            if normalised.hasPrefix(first) || compact.hasPrefix(first) { score += 4.5 }
            let exactHit = compact == query || compact == rawCompactQuery
                || (compact.hasPrefix(query) && compact.count - query.count <= 4)
            if exactHit { score += 6.5 }
            if let brand = item.brand, FoodSearchText.normalised(brand).hasPrefix(first) { score += 1.0 }

            if isEnglish {
                for modifier in nicheModifiers {
                    if normalised.contains(modifier.phrase), !rawTokenSet.contains(modifier.token) {
                        score -= 4.5
                    }
                }
                if item.source == .bls, !exactHit, let grp = item.group, germanCompositeGroups.contains(grp) {
                    score -= 2.5
                }
                if item.source == .usda, item.servingG != nil {
                    score += 0.6
                }
            }

            score -= Double(item.name.count) / 30.0
            return (item, score)
        }
    }

    static func item(_ row: Row) -> FoodItem? {
        guard let id: String = row["id"], let sourceRaw: String = row["source"],
              let source = FoodItem.Source(rawValue: sourceRaw), let name: String = row["name"] else { return nil }
        var amounts: [FoodNutrient: Double] = [:]
        for nutrient in FoodNutrient.allCases {
            if let value: Double = row["n_\(nutrient.rawValue)"] { amounts[nutrient] = value }
        }
        func text(_ column: String) -> String? { (row[column] as String?).flatMap { $0.isEmpty ? nil : $0 } }
        let rawNameEn = text("name_en")
        let cleanNameEn = rawNameEn.map(FoodItem.sanitizedEnglishName)
        return FoodItem(id: id, source: source,
                        name: FoodItem.displayName(name: name, nameEn: cleanNameEn, source: source, language: nameLanguage),
                        nameEn: cleanNameEn, brand: text("brand"),
                        group: text("grp"), nova: row["nova"], servingG: row["serving_g"],
                        servingLabel: text("serving_label"), per100g: NutrientAmounts(amounts),
                        barcode: source == .off ? String(id.dropFirst(4)) : nil)
    }
}

/// Builds a catalogue's search file from the shared table format.
public enum FoodCatalogImporter {
    static let metaColumns = ["id", "source", "name", "name_en", "brand", "group", "nova", "serving_g", "serving_label"]

    /// Reads `table` line by line and writes `into` (replaced). `indexSuffixes` adds German compound tails to the
    /// `"de"` lane only ("brot" finds "Vollkornbrot") so English queries never suffer cross-language suffix false
    /// positives ("latte" never matches "Blätterteig").
    public static func build(table: URL, into target: URL, meta: [String: String], indexSuffixes: Bool) throws {
        let fm = FileManager.default
        try fm.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        let temporary = target.deletingLastPathComponent().appendingPathComponent(".\(UUID().uuidString).sqlite")
        defer { try? fm.removeItem(at: temporary) }
        let queue = try DatabaseQueue(path: temporary.path)
        let nutrientColumns = FoodNutrient.allCases.map { "n_\($0.rawValue) REAL" }.joined(separator: ", ")
        try queue.write { db in
            try db.execute(sql: """
                CREATE TABLE meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL);
                CREATE TABLE food (rowid INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, source TEXT NOT NULL,
                    name TEXT NOT NULL, name_en TEXT, brand TEXT, grp TEXT, nova INTEGER, serving_g REAL,
                    serving_label TEXT, \(nutrientColumns));
                CREATE TABLE token (token TEXT NOT NULL, food INTEGER NOT NULL, whole INTEGER NOT NULL, lang TEXT NOT NULL);
                """)
        }
        let reader = try LineReader(url: table)
        guard let header = reader.next()?.components(separatedBy: "\t"),
              header == metaColumns + FoodNutrient.allCases.map(\.rawValue) else { throw FoodCatalog.Failure.unknownFormat }
        let insertColumns = ["id", "source", "name", "name_en", "brand", "grp", "nova", "serving_g", "serving_label"]
            + FoodNutrient.allCases.map { "n_\($0.rawValue)" }
        let insertSQL = "INSERT OR IGNORE INTO food (\(insertColumns.joined(separator: ", "))) VALUES ("
            + Array(repeating: "?", count: insertColumns.count).joined(separator: ", ") + ")"
        let isBls = meta["source"] == "bls"
        let isUsda = meta["source"] == "usda"
        var rows = 0
        var done = false
        while !done {
            // Batches keep one transaction from holding hundreds of thousands of rows in memory.
            try queue.write { db in
                let insert = try db.makeStatement(sql: insertSQL)
                let token = try db.makeStatement(sql: "INSERT INTO token (token, food, whole, lang) VALUES (?, ?, ?, ?)")
                var batch = 0
                while batch < 5_000 {
                    guard let line = reader.next() else { done = true; return }
                    let cells = line.components(separatedBy: "\t")
                    guard cells.count == header.count, !cells[0].isEmpty, !cells[2].isEmpty else { continue }
                    var values: [DatabaseValueConvertible?] = []
                    for (index, cell) in cells.enumerated() {
                        switch index {
                        case 0...5, 8: values.append(cell.isEmpty && index > 2 ? nil : cell)
                        case 6: values.append(Int(cell))
                        default: values.append(Double(cell))
                        }
                    }
                    try insert.execute(arguments: StatementArguments(values))
                    guard db.changesCount > 0 else { continue }
                    let food = db.lastInsertedRowID

                    if isBls {
                        // German lane (`lang = "de"`): German words, joined pairs, German-only suffixes, plus EN whole words.
                        var deWords: [String: Int] = [:]
                        for word in FoodSearchText.tokens(cells[2] + " " + cells[4]) { deWords[word] = 1 }
                        for pair in FoodSearchText.joinedPairs(cells[2]) where deWords[pair] == nil { deWords[pair] = 1 }
                        if indexSuffixes {
                            for word in Array(deWords.keys) {
                                for tail in FoodSearchText.suffixes(word) where deWords[tail] == nil { deWords[tail] = 0 }
                            }
                        }
                        let cleanEn = FoodItem.sanitizedEnglishName(cells[3])
                        for word in FoodSearchText.tokens(cleanEn) where deWords[word] == nil { deWords[word] = 1 }
                        for (word, whole) in deWords { try token.execute(arguments: [word, food, whole, "de"]) }

                        // English lane (`lang = "en"`): sanitized English words + singularised stems + EN joinedPairs ONLY.
                        // Zero German tokens and zero suffixes -> zero cross-language false positives.
                        var enWords: [String: Int] = [:]
                        let enSource = cleanEn.isEmpty ? cells[2] : cleanEn
                        for word in FoodSearchText.tokens(enSource + " " + cells[4]) {
                            enWords[word] = 1
                            let stem = FoodSearchText.singularize(word)
                            if enWords[stem] == nil { enWords[stem] = 1 }
                        }
                        for pair in FoodSearchText.joinedPairs(enSource) where enWords[pair] == nil { enWords[pair] = 1 }
                        for (word, whole) in enWords { try token.execute(arguments: [word, food, whole, "en"]) }
                    } else if isUsda {
                        // USDA English catalog (`lang = "en"`): native English tokens + singularised stems + joinedPairs.
                        // Zero suffixes -> zero cross-language or partial-word false positives.
                        var enWords: [String: Int] = [:]
                        for word in FoodSearchText.tokens(cells[2] + " " + cells[4]) {
                            enWords[word] = 1
                            let stem = FoodSearchText.singularize(word)
                            if enWords[stem] == nil { enWords[stem] = 1 }
                        }
                        for pair in FoodSearchText.joinedPairs(cells[2]) where enWords[pair] == nil { enWords[pair] = 1 }
                        for (word, whole) in enWords { try token.execute(arguments: [word, food, whole, "en"]) }
                    } else {
                        // Country packs (`off-*`): searchable in every language lane via `lang = "all"`.
                        var allWords: [String: Int] = [:]
                        let combined = cells[2] + " " + cells[3] + " " + cells[4]
                        for word in FoodSearchText.tokens(combined) {
                            allWords[word] = 1
                            let stem = FoodSearchText.singularize(word)
                            if allWords[stem] == nil { allWords[stem] = 1 }
                        }
                        for pair in FoodSearchText.joinedPairs(cells[2]) where allWords[pair] == nil { allWords[pair] = 1 }
                        for (word, whole) in allWords { try token.execute(arguments: [word, food, whole, "all"]) }
                    }

                    rows += 1
                    batch += 1
                }
            }
        }
        try queue.write { db in
            try db.execute(sql: "CREATE INDEX token_lang_prefix ON token(lang, token)")
            var all = meta
            all["fileFormat"] = String(FoodCatalog.fileFormat)
            all["importedRows"] = String(rows)
            for (key, value) in all {
                try db.execute(sql: "INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", arguments: [key, value])
            }
        }
        try queue.vacuum()
        try queue.close()
        if fm.fileExists(atPath: target.path) { try fm.removeItem(at: target) }
        try fm.moveItem(at: temporary, to: target)
        FoodCatalog.excludeFromBackup(target)
    }
}

/// UTF-8 lines of a file, read in 1 MiB chunks, so a country pack is never held in memory whole.
final class LineReader {
    private let handle: FileHandle
    private var buffer = Data()
    private var finished = false

    init(url: URL) throws { handle = try FileHandle(forReadingFrom: url) }
    deinit { try? handle.close() }

    func next() -> String? {
        while true {
            if let newline = buffer.firstIndex(of: 0x0A) {
                let line = buffer[buffer.startIndex..<newline]
                buffer.removeSubrange(buffer.startIndex...newline)
                var text = String(decoding: line, as: UTF8.self)
                if text.hasSuffix("\r") { text.removeLast() }
                return text
            }
            if finished {
                guard !buffer.isEmpty else { return nil }
                defer { buffer.removeAll() }
                return String(decoding: buffer, as: UTF8.self)
            }
            let chunk = (try? handle.read(upToCount: 1 << 20)) ?? nil
            if let chunk, !chunk.isEmpty { buffer.append(chunk) } else { finished = true }
        }
    }
}
