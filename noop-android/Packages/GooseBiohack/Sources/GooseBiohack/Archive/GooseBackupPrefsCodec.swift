import Foundation

/// The `goose_prefs.json` sidecar of a `.noopbak` (Android `GooseBackupPrefsCodec`, `BackupSettings.kt:261-307`, plus the
/// two digests `CoreBackup.stageExportSidecars` adds): seven whitelisted, non-PII Bool preferences, the journal's SHA-256
/// and its food-cut SHA-256. No MAC addresses, serials, tokens or sync cursors.
public enum GooseBackupPrefsCodec {
    public static let entryName = "goose_prefs.json"
    public static let journalDigestKey = "gooseDoseJournalSha256"
    public static let foodCutKey = "gooseJournalFoodSha256"
    /// In a backup that Android made without the doses: why, in the core's words.
    static let journalLeftOutKey = "gooseDoseJournalLeftOut"

    /// `WHITELIST`, in Kotlin's `linkedMapOf` order (the order keys are written in).
    public static let whitelist: [String] = [
        "noop.backgroundConnection",
        "noop.illnessWatch",
        "noop.batteryAlerts",
        "noop.journalReminder",
        "noop.cycleTracking",
        "noop.spo2CandidateDisplay",
        "goose.structuredExperimentsEnabled",
    ]

    /// Explicit portable v2 extension allowlist (`DC-DUR-022`).
    /// Excludes OS permission grants, device schedules, alarm arming/ownership, BLE write consent,
    /// HealthKit/Health Connect anchors, screen locks, credentials, and tokens.
    public static let portableExtensionAllowlist: [String] = [
        "goose.sleepPlanner.wakeMinutes",
        "goose.sleepPlanner.targetPercent",
        "alarm.weekdays",
        "targetOverrides",
        "food.plan",
        "goose.food.planBurnKcal",
        "goose.prefs.phase_output_mode",
        "journal.catalogue",
        "goose.prefs.pure_oled",
        "goose.prefs.high_contrast",
        "goose.prefs.mono_tint",
        "goose.prefs.piezo_sound",
        "goose.prefs.piezo_haptics",
        "goose.prefs.hide_dose_names",
        "goose.prefs.tabular_numerals",
    ]

    public static let firstImportStampKey = "goose.portablePrefs.firstImportStamped.v2"
    private static let firstImportKeysLedgerSuffix = ".keys"

    private static let excludedExactKeys: Set<String> = [
        "alarm.enabled",
        "alarm.scheduledDeadlineMs",
        "alarm.scheduledWindowStartMs",
        "alarm.watchDeviceId",
        "alarm.lastFiredDeadlineMs",
        "noop.smartAlarmEnabled",
        "windDown.enabled",
        "noop.historyAckEnabled",
        "noop.strapSettingWritesEnabled",
        "noop.fastHistorySync",
        "noop.fastLinkPhy",
        "noop.acceptedTermsVersion",
        "noop.acceptedTermsAt",
        "noop.onboarded",
        "goose.onboardingCompleted",
        "goose.consentVersion",
        "goose.appLock",
        "goose.rawDataDonationEnabled",
        "noop.hcAutoSync",
        "noop.hcWriteback",
        "noop.hcChangesToken",
        "noop.hcChangesTokenScope",
        "noop.hcHrFrontierTs",
        "noop.lastDeviceAddress",
        "noop.lastDeviceModel",
    ]

    private static let excludedSubstrings: [String] = [
        "token",
        "credential",
        "apikey",
        "api_key",
        "secret",
        "password",
        "anchor",
        "cursor",
        "frontier",
        "applock",
        "app_lock",
        "consent",
        "acceptedterms",
        "historyack",
        "strapsettingwrites",
        "blegate",
        "peripheralid",
        "macaddress",
        "watchdevice",
        "scheduleddeadline",
        "scheduledwindow",
    ]

    /// True when `key` carries local permission grants, armed alarm ownership, BLE write consent,
    /// sync anchors, locks, credentials, or tokens that must never cross devices (`DC-DUR-022`).
    static func isExcludedFromPortableImport(_ key: String) -> Bool {
        if excludedExactKeys.contains(key) { return true }
        let lowered = key.lowercased()
        if lowered.hasSuffix(".enabled") && (lowered.contains("alarm") || lowered.contains("winddown") || lowered.contains("schedule")) {
            return true
        }
        return excludedSubstrings.contains { lowered.contains($0) }
    }

    /// True only when `key` is explicitly permitted by `whitelist` or `portableExtensionAllowlist` and not excluded (`DC-DUR-022`).
    static func isAllowedPortableKey(_ key: String) -> Bool {
        guard !isExcludedFromPortableImport(key) else { return false }
        return whitelist.contains(key) || portableExtensionAllowlist.contains(key)
    }

    /// Atomically stamps first-import values only for permitted portable keys that have no local value yet (`DC-DUR-022`).
    /// Safe across interrupted upgrades: previously chosen local values and already-stamped keys are never overwritten.
    @discardableResult
    static func stampFirstImportIfMissing(
        _ incoming: [String: any Sendable],
        into defaults: UserDefaults,
        stampKey: String = firstImportStampKey
    ) -> Set<String> {
        if defaults.bool(forKey: stampKey) { return [] }
        let ledgerKey = stampKey + firstImportKeysLedgerSuffix
        var previouslyStamped = Set(defaults.stringArray(forKey: ledgerKey) ?? [])
        var newlyStamped = Set<String>()

        let allowedOrder = whitelist + portableExtensionAllowlist
        for key in allowedOrder {
            guard isAllowedPortableKey(key),
                  !previouslyStamped.contains(key),
                  defaults.object(forKey: key) == nil,
                  let candidate = validatedFirstImportValue(incoming[key], forKey: key) else { continue }
            defaults.set(candidate, forKey: key)
            previouslyStamped.insert(key)
            newlyStamped.insert(key)
            defaults.set(previouslyStamped.sorted(), forKey: ledgerKey)
        }
        defaults.set(true, forKey: stampKey)
        return newlyStamped
    }

    private static func validatedFirstImportValue(_ raw: (any Sendable)?, forKey key: String) -> Any? {
        guard let raw else { return nil }
        if whitelist.contains(key) || key.hasPrefix("goose.prefs.") && key != "goose.prefs.phase_output_mode" {
            if let num = raw as? NSNumber {
                #if canImport(Darwin)
                guard CFGetTypeID(num) == CFBooleanGetTypeID() else { return nil }
                #else
                guard String(cString: num.objCType) == "c" else { return nil }
                #endif
                return num.boolValue
            }
            return raw as? Bool
        }
        switch key {
        case "goose.sleepPlanner.wakeMinutes":
            guard let v = strictInt(raw), (0...1_439).contains(v) else { return nil }
            return v
        case "goose.sleepPlanner.targetPercent":
            guard let v = strictInt(raw), [70, 85, 100].contains(v) else { return nil }
            return v
        case "goose.prefs.phase_output_mode":
            guard let s = raw as? String, ["hapticAndPiezo", "hapticOnly", "quiet"].contains(s) else { return nil }
            return s
        case "goose.food.planBurnKcal":
            guard let d = strictDouble(raw), d.isFinite, d > 0 else { return nil }
            return d
        case "food.plan":
            guard let s = raw as? String, !s.isKotlinBlank, (try? OrgJson.parseObject(s)) != nil else { return nil }
            return s
        case "alarm.weekdays":
            guard let list = raw as? [Int], list.allSatisfy({ (1...7).contains($0) }) else { return nil }
            return Array(Set(list)).sorted()
        case "targetOverrides":
            guard let map = raw as? [String: Int],
                  map.allSatisfy({ k, v in Int(k).map({ (1...7).contains($0) }) == true && (0...1_439).contains(v) }) else {
                return nil
            }
            return map
        case "journal.catalogue":
            if let data = raw as? Data, (try? JSONSerialization.jsonObject(with: data)) != nil { return data }
            if let s = raw as? String, !s.isKotlinBlank { return s }
            return nil
        default:
            return nil
        }
    }

    private static func strictInt(_ raw: Any) -> Int? {
        if let n = raw as? NSNumber {
            #if canImport(Darwin)
            guard CFGetTypeID(n) != CFBooleanGetTypeID() else { return nil }
            #else
            guard String(cString: n.objCType) != "c" else { return nil }
            #endif
            let d = n.doubleValue
            guard d.isFinite, d.rounded(.towardZero) == d, d >= Double(Int.min), d <= Double(Int.max) else { return nil }
            return n.intValue
        }
        return raw as? Int
    }

    private static func strictDouble(_ raw: Any) -> Double? {
        if let n = raw as? NSNumber {
            #if canImport(Darwin)
            guard CFGetTypeID(n) != CFBooleanGetTypeID() else { return nil }
            #else
            guard String(cString: n.objCType) != "c" else { return nil }
            #endif
            return n.doubleValue
        }
        return raw as? Double
    }

    /// `encode` followed by `stageExportSidecars`: the whitelisted Bool values (anything else is dropped), then the journal
    /// digest and, only with it, the food cut. `nil` when the object would be empty, so no entry is written.
    public static func encode(_ values: [String: any Sendable], journalDigest: String? = nil, foodCut: String? = nil) -> String? {
        var obj = OrgJsonObject()
        for key in whitelist {
            if let b = values[key] as? Bool { obj.put(key, b) }
        }
        if let journalDigest {
            obj.put(journalDigestKey, journalDigest)
            if let foodCut { obj.put(foodCutKey, foodCut) }
        }
        return obj.keys.isEmpty ? nil : try? obj.toString()
    }

    /// `decode`: the whitelisted keys holding a JSON boolean; unreadable text gives an empty map.
    public static func decode(_ json: String) -> [String: Bool] {
        guard let obj = try? OrgJson.parseObject(json) else { return [:] }
        var out: [String: Bool] = [:]
        for key in whitelist {
            if case .bool(let b)? = obj.opt(key) { out[key] = b }
        }
        return out
    }

    /// The advertised journal digest and food cut (`optString(...).ifBlank { null }`).
    public static func digests(_ json: String) -> (journal: String?, foodCut: String?) {
        guard let obj = try? OrgJson.parseObject(json) else { return (nil, nil) }
        return (obj.optString(journalDigestKey).nilIfKotlinBlank, obj.optString(foodCutKey).nilIfKotlinBlank)
    }
}

extension String {
    /// Kotlin `ifBlank { null }`.
    var nilIfKotlinBlank: String? { isKotlinBlank ? nil : self }
}
