import Foundation
import WhoopStore
#if canImport(Combine)
import Combine
#endif

public enum JournalCatalogBackupKeys: Sendable {
    public static let items = "journal.catalog.v2"
    public static let legacyCustom = "journal.customQuestions"
    public static let legacyHidden = "journal.hiddenQuestions"
}

public enum JournalProfile: Sendable {
    case original, full

    public var questions: [String] {
        switch self {
        case .original: JournalCatalog.original
        case .full: JournalCatalog.starterQuestions
        }
    }
}

public enum JournalCatalog {
    public static let dailyNoteCanonical = "Daily note"

    public static func isDailyNote(_ question: String) -> Bool {
        JournalRead.normalize(question) == JournalRead.normalize(dailyNoteCanonical)
    }

    /// Atomically replaces or clears the native `"Daily note"` row for `dayIso` inside a single SQLite write transaction.
    /// Replacement uses an in-place `ON CONFLICT DO UPDATE` so a failed write rolls back without losing the previous note;
    /// `DELETE` executes only on an explicit clear (`text == nil` or whitespace-only).
    @discardableResult
    public static func setDailyNote(
        in store: WhoopStore,
        dayIso: String,
        text: String?,
        nowMs: Int64? = nil
    ) async throws -> UndoTap? {
        let resolvedNowMs = nowMs ?? store.clockNowMs()
        let trimmed = text?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if trimmed.isEmpty {
            return try await store.deleteJournal(
                deviceId: JournalRead.nativeSource,
                day: dayIso,
                question: dailyNoteCanonical,
                nowMs: resolvedNowMs
            )
        }
        let tap = UndoTap(.answer, .changed, name: dailyNoteCanonical, day: dayIso, nowMs: resolvedNowMs)
        return try await store.upsertUndoableJournalNote(
            deviceId: JournalRead.nativeSource,
            dayIso: dayIso,
            question: dailyNoteCanonical,
            notes: trimmed,
            tap: tap
        )
    }

    fileprivate static let original: [String] = [
        "Did you drink any alcohol?",
        "Did you have caffeine late in the day?",
        "Did you view a screen in bed?",
        "Did you eat close to bedtime?",
        "Did you feel stressed?",
        "Did you use a sauna?",
        "Did you share your bed?",
        "Did you feel sick or ill?",
        "Did you take magnesium?",
        "Did you read before bed?",
    ]

    public static let starterGroups: [String: JournalGroup] = [
        "Did you eat breakfast?": .nutrition,
        "Did you meet your protein goal?": .nutrition,
        "Did you get daylight before noon?": .lifestyle,
        "Did you drink any alcohol?": .nutrition,
        "Did you have caffeine late in the day?": .nutrition,
        "Did you eat close to bedtime?": .nutrition,
        "Did you take magnesium?": .supplements,
        "Did you view a screen in bed?": .lifestyle,
        "Did you use a sauna?": .lifestyle,
        "Did you share your bed?": .lifestyle,
        "Did you read before bed?": .lifestyle,
        "Did you feel sick or ill?": .health,
        "Did you feel stressed?": .behaviour,
    ]

    public static let starterQuestions = [
        "Did you eat breakfast?",
        "Did you meet your protein goal?",
        "Did you get daylight before noon?",
    ] + original

    public static func resolve(imported: [String], stored: [JournalCatalogItem], profile: JournalProfile) -> [JournalCatalogItem] {
        resolve(imported: imported, stored: stored, profile: profile, includeHidden: false)
    }

    public static func resolve(imported: [String], stored: [JournalCatalogItem], profile: JournalProfile,
                               includeHidden: Bool) -> [JournalCatalogItem] {
        var byKey: [String: JournalCatalogItem] = [:]
        for it in stored { byKey[JournalRead.normalize(it.canonical)] = it }
        let aliases = JournalCatalogStore.aliasMap(stored)

        var out: [JournalCatalogItem] = []
        var seen = Set<String>()
        var fallbackIndex = (stored.map(\.sortIndex).max() ?? -1) + 1
        for q in imported + profile.questions {
            let t = aliases[JournalRead.normalize(q)] ?? q.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = JournalRead.normalize(t)
            guard !t.isEmpty, seen.insert(key).inserted else { continue }
            if let saved = byKey[key] {
                out.append(saved)
            } else {
                out.append(JournalCatalogItem(canonical: t, displayName: nil, kind: .bool,
                                              group: Self.starterGroups[t] ?? .other,
                                              sortIndex: fallbackIndex, hidden: false, custom: false))
                fallbackIndex += 1
            }
        }
        for it in stored where it.custom && !seen.contains(JournalRead.normalize(it.canonical))
            && aliases[JournalRead.normalize(it.canonical)] == nil {
            seen.insert(JournalRead.normalize(it.canonical))
            out.append(it)
        }
        if !includeHidden { out.removeAll { $0.hidden } }
        return out
    }

    /// Resolves the ordered check-in catalogue for a day across imported WHOOP questions, the chosen starter profile
    /// (`.original` 10-item preset or `.full` 13-key union), native-only `"noop-journal"` questions, saved catalogue items
    /// (aliases, numeric units, hidden flags), active custom behaviour records, and active per-day dose suppressions.
    /// Daily notes (`"Daily note"`) are always excluded from structured check-in rows and denominators.
    public static func resolveVisible(
        profile: JournalProfile = .full,
        imported: [String],
        nativeOnly: [String] = [],
        stored: [JournalCatalogItem],
        customTitles: [String] = [],
        suppressedKeys: Set<String> = [],
        includeHidden: Bool = false
    ) -> [JournalCatalogItem] {
        let filteredStored = stored.filter { !isDailyNote($0.canonical) }
        let aliases = JournalCatalogStore.aliasMap(filteredStored)
        var mergedStored = filteredStored
        var knownStoredKeys = Set(filteredStored.map { JournalRead.normalize($0.canonical) })
        for (aliasKey, _) in aliases { knownStoredKeys.insert(aliasKey) }
        let starterKeys = Set(profile.questions.map(JournalRead.normalize))

        var nextSort = (mergedStored.map(\.sortIndex).max() ?? -1) + 1
        for rawTitle in customTitles {
            let trimmed = rawTitle.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = JournalRead.normalize(trimmed)
            guard !trimmed.isEmpty, !isDailyNote(trimmed), !starterKeys.contains(key),
                  knownStoredKeys.insert(key).inserted else { continue }
            mergedStored.append(
                JournalCatalogItem(
                    canonical: trimmed,
                    displayName: nil,
                    kind: .bool,
                    group: starterGroups[trimmed] ?? .behaviour,
                    sortIndex: nextSort,
                    hidden: false,
                    custom: true
                )
            )
            nextSort += 1
        }

        let cleanImported = imported.filter { !isDailyNote($0) }
        let customKeys = Set(mergedStored.filter(\.custom).map { JournalRead.normalize($0.canonical) })
        let baseResolved = resolve(
            imported: cleanImported,
            stored: mergedStored,
            profile: profile,
            includeHidden: true
        )

        var byKey: [String: JournalCatalogItem] = [:]
        for item in mergedStored { byKey[JournalRead.normalize(item.canonical)] = item }

        // Insert native-only questions right after `imported + profile.questions` and before unreferenced custom tail rows,
        // matching Android `starter = starterQuestions + answered` so sample-person's 3 native keys appear at ordinals 12..14.
        var head: [JournalCatalogItem] = []
        var customTail: [JournalCatalogItem] = []
        let preNativeKeys: Set<String> = {
            var keys = Set<String>()
            for q in cleanImported + profile.questions {
                let target = aliases[JournalRead.normalize(q)] ?? q.trimmingCharacters(in: .whitespacesAndNewlines)
                let k = JournalRead.normalize(target)
                if !k.isEmpty { keys.insert(k) }
            }
            return keys
        }()
        for item in baseResolved {
            let key = JournalRead.normalize(item.canonical)
            if preNativeKeys.contains(key) {
                head.append(item)
            } else {
                customTail.append(item)
            }
        }

        var seen = Set(head.map { JournalRead.normalize($0.canonical) })
        var nativeItems: [JournalCatalogItem] = []
        var fallbackSort = (baseResolved.map(\.sortIndex).max() ?? -1) + 1
        for rawNative in nativeOnly where !isDailyNote(rawNative) {
            let resolved = aliases[JournalRead.normalize(rawNative)] ?? rawNative.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = JournalRead.normalize(resolved)
            guard !resolved.isEmpty, seen.insert(key).inserted else { continue }
            if let saved = byKey[key] {
                nativeItems.append(saved)
            } else {
                nativeItems.append(
                    JournalCatalogItem(
                        canonical: resolved,
                        displayName: nil,
                        kind: .bool,
                        group: starterGroups[resolved] ?? .other,
                        sortIndex: fallbackSort,
                        hidden: false,
                        custom: customKeys.contains(key)
                    )
                )
                fallbackSort += 1
            }
        }

        var combined = head + nativeItems
        for tailItem in customTail {
            let key = JournalRead.normalize(tailItem.canonical)
            if seen.insert(key).inserted {
                combined.append(tailItem)
            }
        }

        if !includeHidden {
            combined.removeAll { $0.hidden }
        }
        if !suppressedKeys.isEmpty {
            combined.removeAll { item in
                suppressedKeys.contains { item.matchesNormalized($0) }
            }
        }
        return combined.enumerated().map { idx, item in
            var copy = item
            copy.sortIndex = idx
            return copy
        }
    }

    /// Pending recurring boolean defaults for visible unanswered boolean rows.
    public static func pendingDefaults(
        defaults: [String: Bool],
        visible: [JournalCatalogItem],
        answeredKeys: Set<String>
    ) -> [String: Bool] {
        guard !defaults.isEmpty else { return [:] }
        var normalizedDefaults: [String: Bool] = [:]
        for (k, v) in defaults {
            let key = JournalRead.normalize(k)
            if !key.isEmpty { normalizedDefaults[key] = v }
        }
        var out: [String: Bool] = [:]
        for item in visible where !item.hidden && item.kind == .bool {
            let isAnswered = answeredKeys.contains { item.matchesNormalized($0) }
            guard !isAnswered else { continue }
            let key = JournalRead.normalize(item.canonical)
            if let val = normalizedDefaults[key] ?? item.aliases.lazy.compactMap({ normalizedDefaults[JournalRead.normalize($0)] }).first {
                out[item.canonical] = val
            }
        }
        return out
    }

    /// First visible unanswered boolean check-in question eligible at `minuteOfDay` (on the `04:00` biological clock).
    /// Questions naming a wall-clock cutoff `HH:mm` wait until that time on the `04:00` day; questions naming `"target"` wait for the page.
    public static func nextUnansweredQuestion(
        in visible: [JournalCatalogItem],
        answeredKeys: Set<String>,
        minuteOfDay: Int? = nil
    ) -> JournalCatalogItem? {
        visible.first { item in
            guard !item.hidden, item.kind == .bool else { return false }
            guard !answeredKeys.contains(where: { item.matchesNormalized($0) }) else { return false }
            let words = item.displayName ?? item.canonical
            guard !words.localizedCaseInsensitiveContains("target") else { return false }
            guard let minuteOfDay else { return true }
            guard let cutoff = extractClockCutoffMinutes(from: words) else { return true }
            let adjustedNow = minuteOfDay < 4 * 60 ? minuteOfDay + 1_440 : minuteOfDay
            let adjustedCutoff = cutoff < 4 * 60 ? cutoff + 1_440 : cutoff
            return adjustedNow >= adjustedCutoff
        }
    }

    private static func extractClockCutoffMinutes(from text: String) -> Int? {
        guard let regex = try? NSRegularExpression(pattern: #"\b([01]\d|2[0-3]):([0-5]\d)\b"#) else { return nil }
        let range = NSRange(text.startIndex..., in: text)
        guard let match = regex.firstMatch(in: text, range: range),
              let hRange = Range(match.range(at: 1), in: text),
              let mRange = Range(match.range(at: 2), in: text),
              let h = Int(text[hRange]),
              let m = Int(text[mRange]) else { return nil }
        return h * 60 + m
    }
}

@MainActor
public final class JournalCatalogStore: ObservableObject {
    public nonisolated static let starterQuestions = JournalProfile.original.questions
    public nonisolated static let starterGroups = JournalCatalog.starterGroups

    @Published public var items: [JournalCatalogItem] { didSet { persistItems() } }

    private let d: UserDefaults
    private enum K {
        static let items = JournalCatalogBackupKeys.items
        static let custom = JournalCatalogBackupKeys.legacyCustom
        static let hidden = JournalCatalogBackupKeys.legacyHidden
    }

    public init(defaults: UserDefaults = .standard) {
        d = defaults
        if let blob = d.data(forKey: K.items),
           let decoded = try? JSONDecoder().decode([JournalCatalogItem].self, from: blob) {
            items = decoded
        } else {
            items = Self.migrateLegacy(
                custom: d.stringArray(forKey: K.custom) ?? [],
                hidden: d.stringArray(forKey: K.hidden) ?? [])
            persistItems()
        }
    }

    private func persistItems() {
        if let blob = try? JSONEncoder().encode(items) { d.set(blob, forKey: K.items) }
    }

    public nonisolated static func migrateLegacy(custom: [String], hidden: [String]) -> [JournalCatalogItem] {
        var out: [JournalCatalogItem] = []
        var seen = Set<String>()
        var i = 0
        for q in custom {
            let t = q.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = norm(q)
            guard !t.isEmpty, seen.insert(key).inserted else { continue }
            out.append(JournalCatalogItem(canonical: t, displayName: nil, kind: .bool,
                                          group: .other, sortIndex: i, hidden: false, custom: true))
            i += 1
        }
        for q in hidden {
            let t = q.trimmingCharacters(in: .whitespacesAndNewlines)
            let key = norm(q)
            guard !t.isEmpty else { continue }
            if let idx = out.firstIndex(where: { norm($0.canonical) == key }) {
                out[idx].hidden = true
            } else if seen.insert(key).inserted {
                out.append(JournalCatalogItem(canonical: t, displayName: nil, kind: .bool,
                                              group: Self.starterGroups[t] ?? .other,
                                              sortIndex: i, hidden: true, custom: false))
                i += 1
            }
        }
        return out
    }

    public var customQuestions: [String] {
        get { items.filter { $0.custom }.sorted { $0.sortIndex < $1.sortIndex }.map(\.canonical) }
        set {
            let keys = Set(newValue.map { Self.norm($0) })
            items.removeAll { $0.custom && !keys.contains(Self.norm($0.canonical)) }
            let existing = Set(items.map { Self.norm($0.canonical) })
            var next = nextSortIndex()
            for q in newValue {
                let key = Self.norm(q)
                let t = q.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !t.isEmpty, !existing.contains(key) else { continue }
                items.append(JournalCatalogItem(canonical: t, displayName: nil, kind: .bool,
                                                group: .other, sortIndex: next,
                                                hidden: false, custom: true))
                next += 1
            }
        }
    }

    public var hiddenQuestions: [String] {
        items.filter { $0.hidden }.map(\.canonical)
    }

    private func nextSortIndex() -> Int { (items.map(\.sortIndex).max() ?? -1) + 1 }

    public nonisolated static func norm(_ s: String) -> String {
        JournalRead.normalize(s)
    }

    public func resolvedItems(imported: [String], profile: JournalProfile = .original, includeHidden: Bool = false) -> [JournalCatalogItem] {
        JournalCatalog.resolve(imported: imported, stored: items, profile: profile, includeHidden: includeHidden)
    }

    public func aliasMap() -> [String: String] {
        Self.aliasMap(items)
    }

    public nonisolated static func aliasMap(_ items: [JournalCatalogItem]) -> [String: String] {
        var out: [String: String] = [:]
        for item in items {
            for alias in item.aliases {
                let key = norm(alias)
                guard !key.isEmpty, key != norm(item.canonical) else { continue }
                out[key] = item.canonical
            }
        }
        return out
    }

    public nonisolated static func aliasOrder(_ items: [JournalCatalogItem]) -> [String: Int] {
        var out: [String: Int] = [:]
        for item in items {
            for (index, alias) in item.aliases.enumerated() {
                out[norm(alias)] = index
            }
        }
        return out
    }

    public nonisolated static func persistedItems(_ defaults: UserDefaults = .standard) -> [JournalCatalogItem] {
        guard let blob = defaults.data(forKey: K.items),
              let decoded = try? JSONDecoder().decode([JournalCatalogItem].self, from: blob) else { return [] }
        return decoded
    }

    public func merge(_ source: String, into target: String) {
        let sourceKey = Self.norm(source)
        let targetKey = Self.norm(target)
        let trimmed = source.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, sourceKey != targetKey else { return }

        var carried: [String] = []
        if let idx = items.firstIndex(where: { Self.norm($0.canonical) == sourceKey }) {
            carried = items[idx].aliases
            items[idx].aliases = []
        }

        edit(target) { item in
            for candidate in [trimmed] + carried {
                let key = Self.norm(candidate)
                guard key != Self.norm(item.canonical),
                      !item.aliases.contains(where: { Self.norm($0) == key }) else { continue }
                item.aliases.append(candidate)
            }
        }
    }

    public func unmerge(_ source: String) {
        let key = Self.norm(source)
        for idx in items.indices {
            items[idx].aliases.removeAll { Self.norm($0) == key }
        }
    }

    public func aliases(of canonical: String) -> [String] {
        item(for: canonical)?.aliases ?? []
    }

    public func item(for canonical: String) -> JournalCatalogItem? {
        let key = Self.norm(canonical)
        return items.first { Self.norm($0.canonical) == key }
    }

    private func edit(_ canonical: String, mutate: (inout JournalCatalogItem) -> Void) {
        let key = Self.norm(canonical)
        if let idx = items.firstIndex(where: { Self.norm($0.canonical) == key }) {
            mutate(&items[idx])
        } else {
            let t = canonical.trimmingCharacters(in: .whitespacesAndNewlines)
            var fresh = JournalCatalogItem(canonical: t, displayName: nil, kind: .bool,
                                           group: Self.starterGroups[t] ?? .other,
                                           sortIndex: nextSortIndex(), hidden: false, custom: false)
            mutate(&fresh)
            items.append(fresh)
        }
    }

    public func rename(_ canonical: String, to displayName: String) {
        let trimmed = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        edit(canonical) { $0.displayName = trimmed.isEmpty ? nil : trimmed }
    }

    public func setGroup(_ canonical: String, to group: JournalGroup) {
        edit(canonical) { $0.group = group }
    }

    public func setKind(_ canonical: String, to kind: JournalKind) {
        edit(canonical) { $0.kind = kind }
    }

    public func displayName(for canonical: String) -> String {
        item(for: canonical)?.displayName ?? canonical.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    public func isCustom(_ q: String) -> Bool {
        let key = Self.norm(q)
        return items.contains { Self.norm($0.canonical) == key && $0.custom }
    }

    public func addCustom(_ q: String, kind: JournalKind = .bool, group: JournalGroup = .other) {
        let t = q.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        let key = Self.norm(t)
        guard !items.contains(where: { Self.norm($0.canonical) == key }) else { return }
        items.append(JournalCatalogItem(canonical: t, displayName: nil, kind: kind,
                                        group: group, sortIndex: nextSortIndex(),
                                        hidden: false, custom: true))
    }

    public func remove(_ q: String) {
        let key = Self.norm(q)
        if isCustom(q) {
            items.removeAll { Self.norm($0.canonical) == key }
        } else {
            edit(q) { $0.hidden = true }
        }
    }

    public func restore(_ q: String) {
        let key = Self.norm(q)
        if let idx = items.firstIndex(where: { Self.norm($0.canonical) == key }) {
            items[idx].hidden = false
        }
    }
}

public enum JournalKind: Equatable, Codable, Sendable {
    case bool
    case numeric(unitLabel: String?)

    public static var yesNo: JournalKind { .bool }

    public var isNumeric: Bool { if case .numeric = self { return true } else { return false } }
    public var unitLabel: String? { if case let .numeric(u) = self { return u } else { return nil } }
}

public enum JournalGroup: String, CaseIterable, Codable, Sendable {
    case supplements
    case nutrition
    case lifestyle
    case health
    case behaviour
    case other

    public static let displayOrder: [JournalGroup] = [.nutrition, .supplements, .lifestyle, .health, .behaviour, .other]

    public var title: String {
        switch self {
        case .supplements: return String(localized: "Supplements")
        case .nutrition:   return String(localized: "Nutrition")
        case .lifestyle:   return String(localized: "Lifestyle")
        case .health:      return String(localized: "Health")
        case .behaviour:   return String(localized: "Behaviour")
        case .other:       return String(localized: "Other")
        }
    }
}

public struct JournalCatalogItem: Equatable, Codable, Identifiable, Sendable {
    public var canonical: String
    public var displayName: String?
    public var kind: JournalKind
    public var group: JournalGroup
    public var sortIndex: Int
    public var hidden: Bool
    public var custom: Bool
    public var aliases: [String]

    public var id: String { canonical }

    public var display: String {
        displayName ?? canonical
    }

    public func matchesNormalized(_ normalizedKey: String) -> Bool {
        if JournalRead.normalize(canonical) == normalizedKey { return true }
        return aliases.contains { JournalRead.normalize($0) == normalizedKey }
    }

    public init(canonical: String, displayName: String?, kind: JournalKind, group: JournalGroup,
                sortIndex: Int, hidden: Bool, custom: Bool, aliases: [String] = []) {
        self.canonical = canonical
        self.displayName = displayName
        self.kind = kind
        self.group = group
        self.sortIndex = sortIndex
        self.hidden = hidden
        self.custom = custom
        self.aliases = aliases
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        canonical = try c.decode(String.self, forKey: .canonical)
        displayName = try c.decodeIfPresent(String.self, forKey: .displayName)
        kind = try c.decode(JournalKind.self, forKey: .kind)
        group = try c.decode(JournalGroup.self, forKey: .group)
        sortIndex = try c.decode(Int.self, forKey: .sortIndex)
        hidden = try c.decode(Bool.self, forKey: .hidden)
        custom = try c.decode(Bool.self, forKey: .custom)
        aliases = try c.decodeIfPresent([String].self, forKey: .aliases) ?? []
    }
}
