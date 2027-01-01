import Foundation

// `BiomarkerVault.kt`: the offline bloodwork vault (optimal vs standard bands, CSV import, unit-safe panel merge,
// longitudinal deltas). `BiomarkerReading` / `BiomarkerPanel` are the store's (`Store/BiohackStoreModels.swift`). String
// handling follows Kotlin's UTF-16 semantics (R6 §1.6 H5): code-unit order, `Char` classification, no canonical equivalence.

public enum BiomarkerBand: String, Sendable, Hashable, CaseIterable {
    case optimal = "OPTIMAL", standard = "STANDARD", outOfRange = "OUT_OF_RANGE"

    public var label: String {
        switch self {
        case .optimal: "OPTIMAL"
        case .standard: "STANDARD"
        case .outOfRange: "OUT OF RANGE"
        }
    }
}

public struct ReferenceRange: Sendable, Hashable {
    public var min: Double?
    public var max: Double?

    public init(min: Double? = nil, max: Double? = nil) {
        self.min = min
        self.max = max
    }

    public func contains(_ value: Double) -> Bool {
        (min.map { value >= $0 } ?? true) && (max.map { value <= $0 } ?? true)
    }

    public func format(_ unit: String) -> String {
        switch (min, max) {
        case let (lo?, hi?): "\(Self.fmtNum(lo))–\(Self.fmtNum(hi)) \(unit)"
        case let (nil, hi?): "≤\(Self.fmtNum(hi)) \(unit)"
        case let (lo?, nil): "≥\(Self.fmtNum(lo)) \(unit)"
        case (nil, nil): unit
        }
    }

    private static func fmtNum(_ v: Double) -> String {
        v == Double(v.kotlinToLong) ? String(v.kotlinToLong) : javaFormatFixed(v, 1)
    }
}

public struct BiomarkerSpec: Sendable, Hashable {
    public var key: String
    public var displayName: String
    public var unit: String
    public var standardBand: ReferenceRange
    public var optimalBand: ReferenceRange
    /// Kotlin `setOf(...)` order, kept for the alias index.
    public var aliases: [String]
    public var category: String
}

public struct BiomarkerLongitudinalDelta: Sendable, Hashable {
    public var markerKey: String
    public var displayName: String
    public var unit: String
    public var latestDate: String
    public var latestValue: Double
    public var latestBand: BiomarkerBand
    public var previousDate: String?
    public var previousValue: Double?
    public var absoluteDelta: Double?
    public var percentDelta: Double?
    public var spec: BiomarkerSpec?
}

extension BiomarkerReading {
    package static func limitText(_ raw: String?) -> String? {
        guard let text = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
              let first = text.first, "<>≤≥".contains(first) else { return nil }
        return text
    }

    public var reportedLimit: String? {
        if let original = Self.limitText(valueText) { return original }
        let op = qualifier.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !op.isEmpty, value.isFinite else { return nil }
        let number = String(value)
        return op + (number.hasSuffix(".0") ? String(number.dropLast(2)) : number)
    }
}

public enum BiomarkerVault {
    /// Hard row cap on CSV imports (`LabMarkerCsvImport.MAX_ROWS`).
    public static let maxCsvRows = 50_000

    static let catalog: [BiomarkerSpec] = [
        BiomarkerSpec(key: "apob", displayName: "ApoB", unit: "mg/dL", standardBand: ReferenceRange(min: 0.0, max: 130.0),
                      optimalBand: ReferenceRange(min: 0.0, max: 80.0),
                      aliases: ["apob", "apo b", "apolipoprotein b", "apolipoprotein-b"], category: "Lipids"),
        BiomarkerSpec(key: "hs_crp", displayName: "hs-CRP", unit: "mg/L", standardBand: ReferenceRange(min: 0.0, max: 3.0),
                      optimalBand: ReferenceRange(min: 0.0, max: 1.0),
                      aliases: ["hscrp", "hs-crp", "hs crp", "high sensitivity crp", "c-reactive protein", "crp"], category: "Inflammation"),
        BiomarkerSpec(key: "ferritin", displayName: "Ferritin", unit: "ng/mL", standardBand: ReferenceRange(min: 30.0, max: 400.0),
                      optimalBand: ReferenceRange(min: 70.0, max: 150.0), aliases: ["ferritin", "serum ferritin"], category: "Iron"),
        BiomarkerSpec(key: "vitamin_d", displayName: "Vitamin D", unit: "ng/mL", standardBand: ReferenceRange(min: 30.0, max: 100.0),
                      optimalBand: ReferenceRange(min: 50.0, max: 80.0),
                      aliases: ["vitamin d", "vit d", "25-oh vitamin d", "25-hydroxy vitamin d", "vitamin_d"], category: "Micronutrients"),
        BiomarkerSpec(key: "free_t", displayName: "Free Testosterone", unit: "pg/mL", standardBand: ReferenceRange(min: 47.0, max: 244.0),
                      optimalBand: ReferenceRange(min: 120.0, max: 220.0),
                      aliases: ["free t", "free testosterone", "testosterone free", "free_t"], category: "Hormones"),
        BiomarkerSpec(key: "hba1c", displayName: "HbA1c", unit: "%", standardBand: ReferenceRange(min: 4.0, max: 5.6),
                      optimalBand: ReferenceRange(min: 4.5, max: 5.1),
                      aliases: ["hba1c", "a1c", "hemoglobin a1c", "glycated hemoglobin"], category: "Glycemic"),
        BiomarkerSpec(key: "omega_3", displayName: "Omega-3 Index", unit: "%", standardBand: ReferenceRange(min: 4.0, max: 12.0),
                      optimalBand: ReferenceRange(min: 8.0, max: 12.0),
                      aliases: ["omega-3", "omega 3", "omega-3 index", "omega3", "omega_3"], category: "Lipids"),
        BiomarkerSpec(key: "cortisol", displayName: "AM Cortisol", unit: "ug/dL", standardBand: ReferenceRange(min: 6.2, max: 19.4),
                      optimalBand: ReferenceRange(min: 10.0, max: 16.0),
                      aliases: ["cortisol", "am cortisol", "morning cortisol", "serum cortisol"], category: "Hormones"),
    ]

    private static let byKey: [String: BiomarkerSpec] = Dictionary(catalog.map { ($0.key, $0) }, uniquingKeysWith: { _, last in last })

    /// `buildMap { put(...) }`: a later spec's token replaces an earlier one.
    private static let byAlias: [String: BiomarkerSpec] = {
        var map: [String: BiomarkerSpec] = [:]
        for spec in catalog {
            map[normalizeToken(spec.key)] = spec
            map[normalizeToken(spec.displayName)] = spec
            for alias in spec.aliases { map[normalizeToken(alias)] = spec }
        }
        return map
    }()

    public static func specFor(_ markerKeyOrName: String) -> BiomarkerSpec? {
        if let s = byKey[markerKeyOrName] { return s }
        if let s = byAlias[normalizeToken(markerKeyOrName)] { return s }
        let trimmed = Array(markerKeyOrName.kotlinTrim().utf16)
        // `startsWith("custom_", ignoreCase = true)` then `substring(7)`.
        if trimmed.count >= 7, String(decoding: trimmed[0..<7], as: UTF16.self).lowercasedUS == "custom_" {
            let stripped = String(decoding: trimmed[7...], as: UTF16.self)
            if let s = byKey[stripped] { return s }
            if let s = byAlias[normalizeToken(stripped)] { return s }
        }
        return nil
    }

    /// Canonical comparison token for a unit: collapses whitespace, lowercases, maps `µ`/`μ` to `u`. Never converts between
    /// distinct physical units (`mg/dL` vs `mmol/L`).
    package static func canonicalUnitToken(_ unit: String) -> String {
        let trimmed = unit.kotlinTrim()
        if trimmed.isEmpty { return "" }
        var out: [UInt16] = []
        var lastWasSpace = false
        for ch in trimmed.utf16 {
            if kotlinIsWhitespace(ch) {
                if !lastWasSpace {
                    out.append(0x20)
                    lastWasSpace = true
                }
            } else if ch == 0x00B5 || ch == 0x03BC {
                out.append(UInt16(UInt8(ascii: "u")))
                lastWasSpace = false
            } else {
                out.append(kotlinLowercaseChar(ch))
                lastWasSpace = false
            }
        }
        return String(decoding: out, as: UTF16.self)
    }

    /// Strict unit compatibility: equal non-blank canonical tokens, never a conversion.
    public static func areUnitsCompatible(_ unitA: String, _ unitB: String) -> Bool {
        let a = canonicalUnitToken(unitA)
        let b = canonicalUnitToken(unitB)
        return !a.isEmpty && !b.isEmpty && a.utf16.elementsEqual(b.utf16)
    }

    /// The curated vault key, or a lowercase snake_case key (`%` -> `pct`, `LabMarkerCsvImport.customKey`) otherwise.
    package static func canonicalMarkerKey(_ markerKeyOrName: String) -> String {
        if let spec = specFor(markerKeyOrName) { return spec.key }
        let t = Array(markerKeyOrName.kotlinTrim().lowercasedUS.utf16)
        if t.isEmpty { return "" }
        func isAlnum(_ c: UInt16) -> Bool { (0x61...0x7A).contains(c) || (0x30...0x39).contains(c) }
        let underscore = UInt16(UInt8(ascii: "_"))
        var sb: [UInt16] = []
        var lastWasUnderscore = false
        for i in t.indices {
            let ch = t[i]
            if ch == UInt16(UInt8(ascii: "%")) {
                if !sb.isEmpty && !lastWasUnderscore { sb.append(underscore) }
                sb.append(contentsOf: "pct".utf16)
                lastWasUnderscore = false
                if i + 1 < t.count && isAlnum(t[i + 1]) {
                    sb.append(underscore)
                    lastWasUnderscore = true
                }
            } else if isAlnum(ch) {
                sb.append(ch)
                lastWasUnderscore = false
            } else if !lastWasUnderscore {
                sb.append(underscore)
                lastWasUnderscore = true
            }
        }
        // `trim('_')`
        while sb.first == underscore { sb.removeFirst() }
        while sb.last == underscore { sb.removeLast() }
        return String(decoding: sb, as: UTF16.self)
    }

    /// Identity ignoring the `custom_` namespace used by `LabMarkerCsvImport`.
    static func normalizedMarkerIdentity(_ markerKeyOrName: String) -> String {
        let canon = canonicalMarkerKey(markerKeyOrName)
        let stripped = canon.hasPrefix("custom_") ? String(canon.dropFirst(7)) : canon
        return stripped.isEmpty ? canon : stripped
    }

    /// Unit-safe deduplication key `(identity, date, canonical unit)`.
    static func readingDedupKey(_ reading: BiomarkerReading) -> String {
        let name = reading.markerKey.isKotlinBlankUTF16 ? reading.displayName : reading.markerKey
        return "\(normalizedMarkerIdentity(name))|\(reading.date.kotlinTrim())|\(canonicalUnitToken(reading.unit))"
    }

    /// Merges primary (vault) and secondary (Lab Book) panels with idempotent `(marker, date, unit)` deduplication;
    /// primary readings win and primary panels sort before secondary ones on the same date.
    package static func mergePanelsUnitSafe(primaryPanels: [BiomarkerPanel], secondaryPanels: [BiomarkerPanel]) -> [BiomarkerPanel] {
        struct GroupKey: Hashable {
            var date: String
            var tier: Int
            var lab: String
        }
        var seenKeys = Set<[UInt16]>()
        var groupOrder: [GroupKey] = []
        var grouped: [GroupKey: [BiomarkerReading]] = [:]

        func ingest(_ panels: [BiomarkerPanel], tier: Int) {
            let ordered = panels.kotlinSortedBy { a, b in
                if !a.date.utf16.elementsEqual(b.date.utf16) { return String.kotlinLess(a.date, b.date) }
                return String.kotlinLess(a.panelId, b.panelId)
            }
            for panel in ordered {
                for raw in panel.readings {
                    let hasQualitative = raw.valueText.map { !$0.isKotlinBlankUTF16 } == true
                    if (!raw.value.isFinite && !hasQualitative) || raw.date.isKotlinBlankUTF16 { continue }
                    let canonKey = normalizedMarkerIdentity(raw.markerKey.isKotlinBlankUTF16 ? raw.displayName : raw.markerKey)
                    if canonKey.isEmpty { continue }
                    let spec = specFor(canonKey)
                    var normalized = raw
                    normalized.markerKey = spec?.key ?? canonKey
                    normalized.displayName = spec?.displayName ?? (raw.displayName.isKotlinBlankUTF16 ? canonKey : raw.displayName)
                    normalized.unit = raw.unit.kotlinTrim()
                    normalized.date = raw.date.kotlinTrim()
                    normalized.labName = raw.labName.isKotlinBlankUTF16 ? panel.labName : raw.labName
                    if seenKeys.insert(Array(readingDedupKey(normalized).utf16)).inserted {
                        let lab = !normalized.labName.isKotlinBlankUTF16 ? normalized.labName
                            : (!panel.labName.isKotlinBlankUTF16 ? panel.labName : "Local Lab Panel")
                        let key = GroupKey(date: normalized.date, tier: tier, lab: lab)
                        if grouped[key] == nil { groupOrder.append(key) }
                        grouped[key, default: []].append(normalized)
                    }
                }
            }
        }

        ingest(primaryPanels, tier: 0)
        ingest(secondaryPanels, tier: 1)

        let sortedKeys = groupOrder.kotlinSortedBy { a, b in
            if !a.date.utf16.elementsEqual(b.date.utf16) { return String.kotlinLess(a.date, b.date) }
            if a.tier != b.tier { return a.tier < b.tier }
            return String.kotlinLess(a.lab, b.lab)
        }
        return sortedKeys.enumerated().map { idx, key in
            BiomarkerPanel(panelId: "unified_\(key.date)_\(idx + 1)", date: key.date, labName: key.lab,
                           readings: (grouped[key] ?? []).kotlinSortedBy { String.kotlinLess($0.markerKey, $1.markerKey) })
        }
    }

    /// One representative reading per marker per date: the spec-unit-compatible one, else the first with a unit, else
    /// the first.
    static func selectCanonicalReadingForDate(_ sameDayReadings: [BiomarkerReading], spec: BiomarkerSpec?) throws -> BiomarkerReading {
        guard let first = sameDayReadings.first else { throw PkInvalidArgument("sameDayReadings must not be empty") }
        if sameDayReadings.count == 1 { return first }
        if let spec, let match = sameDayReadings.first(where: { areUnitsCompatible($0.unit, spec.unit) }) { return match }
        return sameDayReadings.first { !$0.unit.isKotlinBlankUTF16 } ?? first
    }

    public static func classify(_ markerKeyOrName: String, _ value: Double) -> BiomarkerBand {
        guard let spec = specFor(markerKeyOrName) else { return .standard }
        if spec.optimalBand.contains(value) { return .optimal }
        if spec.standardBand.contains(value) { return .standard }
        return .outOfRange
    }

    /// Parses a bloodwork CSV (`date`, `marker`, `value`, optional `unit` / `lab` headers in any order) into
    /// chronologically ordered panels.
    public static func parseCsv(_ csvText: String) -> [BiomarkerPanel] {
        let lines = kotlinLines(csvText).map { $0.kotlinTrim() }.filter { !$0.isEmpty && $0.utf16.first != 0x23 }
        if lines.count < 2 { return [] }

        let header = splitCsvLine(lines[0]).map(normalizeToken)
        func index(_ names: Set<String>) -> Int { header.firstIndex(where: names.contains) ?? -1 }
        let dateIdx = index(["date", "drawndate", "collectiondate", "paneldate"])
        let markerIdx = index(["marker", "biomarker", "name", "test", "analyte"])
        let valueIdx = index(["value", "result", "numericvalue"])
        let unitIdx = index(["unit", "units"])
        let labIdx = index(["lab", "labname", "panel", "provider"])
        if dateIdx < 0 || markerIdx < 0 || valueIdx < 0 { return [] }

        struct GroupKey: Hashable {
            var date: String
            var lab: String
        }
        var groupOrder: [GroupKey] = []
        var grouped: [GroupKey: [BiomarkerReading]] = [:]
        for (rowIdx, line) in lines.dropFirst().enumerated() {
            if rowIdx >= maxCsvRows { break }
            let cols = splitCsvLine(line)
            if cols.count <= Swift.max(dateIdx, markerIdx, valueIdx) { continue }
            let date = cols[dateIdx].kotlinTrim()
            let rawMarker = cols[markerIdx].kotlinTrim()
            let rawValue = cols[valueIdx].kotlinTrim()
            if date.isEmpty || rawMarker.isEmpty || rawValue.isEmpty { continue }

            guard let (qualifier, numericValue) = parseNumericWithQualifier(rawValue) else { continue }
            let spec = specFor(rawMarker)
            let markerKey = spec?.key ?? canonicalMarkerKey(rawMarker)
            if markerKey.isEmpty { continue }
            let unit = unitIdx >= 0 && unitIdx < cols.count ? cols[unitIdx].kotlinTrim() : ""
            let lab = labIdx >= 0 && labIdx < cols.count ? cols[labIdx].kotlinTrim() : ""
            let reading = BiomarkerReading(markerKey: markerKey, displayName: spec?.displayName ?? rawMarker, value: numericValue,
                                           unit: unit, date: date, labName: lab, qualifier: qualifier)
            let key = GroupKey(date: date, lab: lab)
            if grouped[key] == nil { groupOrder.append(key) }
            grouped[key, default: []].append(reading)
        }

        return groupOrder.kotlinSortedBy { String.kotlinLess($0.date, $1.date) }.enumerated().map { idx, key in
            BiomarkerPanel(panelId: "panel_\(key.date)_\(idx + 1)", date: key.date,
                           labName: key.lab.isKotlinBlankUTF16 ? "Local Lab Panel" : key.lab, readings: grouped[key] ?? [])
        }
    }

    /// Latest value, band and delta against the previous draw for every marker across `panels`.
    public static func computeLongitudinalDeltas(_ panels: [BiomarkerPanel]) -> [BiomarkerLongitudinalDelta] {
        computeLongitudinalDeltas(panels, isLimit: { _ in false })
    }

    /// Check the canonical endpoints after date selection. Skipping a limit before selection
    /// would silently compare against an older draw.
    package static func measuredDeltas(_ panels: [BiomarkerPanel]) -> [BiomarkerLongitudinalDelta] {
        computeLongitudinalDeltas(panels, isLimit: { $0.reportedLimit != nil })
    }

    private static func computeLongitudinalDeltas(
        _ panels: [BiomarkerPanel], isLimit: (BiomarkerReading) -> Bool
    ) -> [BiomarkerLongitudinalDelta] {
        var markerOrder: [String] = []
        var byMarker: [String: [BiomarkerReading]] = [:]
        for panel in panels.kotlinSortedBy({ String.kotlinLess($0.date, $1.date) }) {
            for reading in panel.readings where reading.value.isFinite || isLimit(reading) {
                if byMarker[reading.markerKey] == nil { markerOrder.append(reading.markerKey) }
                byMarker[reading.markerKey, default: []].append(reading)
            }
        }
        return markerOrder.compactMap { key in
            let list = byMarker[key] ?? []
            let spec = specFor(key)
            // Collapse same-date readings to one canonical representative so an alternate unit never becomes `previous`.
            var dateOrder: [String] = []
            var byDate: [String: [BiomarkerReading]] = [:]
            for r in list {
                if byDate[r.date] == nil { dateOrder.append(r.date) }
                byDate[r.date, default: []].append(r)
            }
            // Each group is non-empty, so the selection cannot throw.
            let perDate = dateOrder.kotlinSortedBy(String.kotlinLess).compactMap { try? selectCanonicalReadingForDate(byDate[$0] ?? [], spec: spec) }
            let latest = perDate[perDate.count - 1]
            guard !isLimit(latest) else { return nil }
            let prior = perDate.dropLast().last
            let prev = prior.flatMap { isLimit($0) ? nil : $0 }
            let change: Double? = prev.flatMap { prior in
                // Preserve the raw numeric CSV contract, including unitless series.
                // The marker projection separately requires verified, matching source units.
                guard let end = Decimal(string: String(latest.value)),
                      let start = Decimal(string: String(prior.value)) else { return nil }
                let value = NSDecimalNumber(decimal: end - start).doubleValue
                return value.isFinite ? value : nil
            }
            let pctDelta: Double? = change.flatMap { difference in
                guard let prev, Swift.abs(prev.value) > 1e-9 else { return nil }
                let percent = difference / Swift.abs(prev.value) * 100
                return percent.isFinite ? percent : nil
            }
            return BiomarkerLongitudinalDelta(
                markerKey: key, displayName: spec?.displayName ?? latest.displayName, unit: latest.unit.kotlinTrim(),
                latestDate: latest.date, latestValue: latest.value, latestBand: classify(key, latest.value), previousDate: prev?.date,
                previousValue: prev?.value, absoluteDelta: change, percentDelta: pctDelta, spec: spec)
        }
    }

    private static func parseNumericWithQualifier(_ raw: String) -> (String, Double)? {
        let trimmed = Array(raw.kotlinTrim().utf16)
        let qualifier = ["<=", ">=", "<", ">"].first { trimmed.starts(with: $0.utf16) } ?? ""
        let rest = String(decoding: trimmed.dropFirst(qualifier.utf16.count), as: UTF16.self).kotlinTrim()
        let numStr = String(decoding: rest.utf16.filter { $0 != 0x2C }, as: UTF16.self)
        if numStr.utf16.contains(where: { "fFdD".utf16.contains($0) }) { return nil }
        guard let num = kotlinToDoubleOrNull(numStr), num.isFinite else { return nil }
        return (qualifier, num)
    }

    /// `lowercase(Locale.US).filter { it.isLetterOrDigit() }` on UTF-16 units (a surrogate is neither).
    private static func normalizeToken(_ raw: String) -> String {
        var out = String.UnicodeScalarView()
        for scalar in raw.lowercasedUS.unicodeScalars where scalar.value <= 0xFFFF {
            switch scalar.properties.generalCategory {
            case .uppercaseLetter, .lowercaseLetter, .titlecaseLetter, .modifierLetter, .otherLetter, .decimalNumber:
                out.append(scalar)
            default:
                break
            }
        }
        return String(out)
    }

    private static func splitCsvLine(_ line: String) -> [String] {
        let quote = UInt16(UInt8(ascii: "\"")), comma = UInt16(UInt8(ascii: ","))
        let u = Array(line.utf16)
        var out: [String] = []
        var cur: [UInt16] = []
        var inQuotes = false
        var i = 0
        while i < u.count {
            let c = u[i]
            if c == quote {
                if inQuotes && i + 1 < u.count && u[i + 1] == quote {
                    cur.append(quote)
                    i += 1
                } else {
                    inQuotes.toggle()
                }
            } else if c == comma && !inQuotes {
                out.append(String(decoding: cur, as: UTF16.self))
                cur.removeAll()
            } else {
                cur.append(c)
            }
            i += 1
        }
        out.append(String(decoding: cur, as: UTF16.self))
        return out
    }
}

/// Kotlin `lineSequence()`: splits on `\r\n`, `\n` and `\r`.
func kotlinLines(_ text: String) -> [String] {
    let u = Array(text.utf16)
    var lines: [String] = []
    var start = 0
    var i = 0
    while i < u.count {
        if u[i] == 0x0A || u[i] == 0x0D {
            lines.append(String(decoding: u[start..<i], as: UTF16.self))
            i += u[i] == 0x0D && i + 1 < u.count && u[i + 1] == 0x0A ? 2 : 1
            start = i
        } else {
            i += 1
        }
    }
    lines.append(String(decoding: u[start...], as: UTF16.self))
    return lines
}

/// Kotlin `String.toDoubleOrNull()` (Java `Double.parseDouble` grammar): decimal via `OrgJson.javaParseDouble`, plus Java
/// hex floats (`0x1.8p1`, binary exponent required).
func kotlinToDoubleOrNull(_ s: String) -> Double? {
    if let v = OrgJson.javaParseDouble(s) { return v }
    var body = Substring(s)
    while let f = body.unicodeScalars.first, f.value <= 0x20 { body = body.dropFirst() }
    while let l = body.unicodeScalars.last, l.value <= 0x20 { body = body.dropLast() }
    var negative = false
    if body.hasPrefix("+") || body.hasPrefix("-") {
        negative = body.hasPrefix("-")
        body = body.dropFirst()
    }
    guard body.hasPrefix("0x") || body.hasPrefix("0X"), body.contains(where: { $0 == "p" || $0 == "P" }),
          body.dropFirst(2).allSatisfy({ $0.isHexDigit || $0 == "." || $0 == "p" || $0 == "P" || $0 == "+" || $0 == "-" }),
          let v = Double(String(body)) else { return nil }
    return negative ? -v : v
}

extension String {
    /// Kotlin `isBlank()`: every UTF-16 unit is `Char.isWhitespace()`.
    var isKotlinBlankUTF16: Bool { utf16.allSatisfy(kotlinIsWhitespace) }
}

/// Kotlin `Char.lowercaseChar()` (Java `Character.toLowerCase(char)`, simple 1:1 mapping); surrogates are unchanged.
func kotlinLowercaseChar(_ u: UInt16) -> UInt16 {
    guard let scalar = Unicode.Scalar(u), let lower = scalar.properties.lowercaseMapping.unicodeScalars.first,
          lower.value <= 0xFFFF else { return u }
    return UInt16(lower.value)
}
