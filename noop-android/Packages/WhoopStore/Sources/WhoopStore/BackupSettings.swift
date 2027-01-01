import Foundation

/// The `settings.json` payload inside a `.noopbak` backup (#1000) and its versioned PortableSettings v2 contract.
///
/// The root object preserves the flat 28-key legacy `settings.json` wire format byte-for-byte when only base keys
/// are present (`DC-DUR-016`), and carries the 15 optional cross-platform v2 settings inside an explicit versioned
/// `"portableV2": {"version": 2, "fields": { ... }}` envelope (`DC-DUR-043..057`). Unknown, wrong-kind, and
/// malformed fields are never coerced and never mutate existing destination values; valid payloads unsupported
/// on the receiving platform are retained in a sidecar defaults bag so re-export round-trips losslessly.
public enum BackupSettings {

    /// Canonical entry name inside the `.noopbak` ZIP. Matches the Android exporter byte-for-byte.
    public static let entryName = "settings.json"
    public static let portableV2ExtensionKey = "portableV2"
    public static let portableV2SchemaVersion = 2

    /// The JSON kind a legacy whitelisted base key must decode to.
    public enum Kind: String, Sendable, Codable {
        case int, double, string
    }

    /// Extended JSON value kinds supported across base v1 and portable v2 descriptors.
    public enum PortableValueKind: String, Sendable, Codable {
        case int
        case double
        case string
        case bool
        case intArray
        case intMap
        case object
    }

    /// Single-owner descriptor for a portable backup setting (`DC-DUR-016`).
    public struct PortableFieldDescriptor: Sendable, Equatable, Codable {
        public let key: String
        public let schemaVersion: Int
        public let valueKind: PortableValueKind
        public let legacyKind: Kind?
        public let appleDefaultsKey: String?
        public let retainsUnsupportedPayload: Bool

        public init(
            key: String,
            schemaVersion: Int,
            valueKind: PortableValueKind,
            legacyKind: Kind? = nil,
            appleDefaultsKey: String? = nil,
            retainsUnsupportedPayload: Bool = false
        ) {
            self.key = key
            self.schemaVersion = schemaVersion
            self.valueKind = valueKind
            self.legacyKind = legacyKind
            self.appleDefaultsKey = appleDefaultsKey
            self.retainsUnsupportedPayload = retainsUnsupportedPayload
        }
    }

    /// Distinct failure/skip categories reported by `decodeWithReport` and `applyWithReport` (`DC-DUR-018`).
    public enum SkipReason: String, Sendable, Equatable, Codable {
        case missingMember
        case invalidContainer
        case unsupportedVersion
        case unknownKey
        case wrongKind
        case malformed
    }

    /// Structured per-field outcome of decoding or applying `settings.json` (`R2`, `DC-DUR-018`).
    public struct FieldReport: Sendable, Equatable, Codable {
        public var applied: Set<String>
        public var skipped: [String: SkipReason]
        public var pending: Set<String>

        public init(
            applied: Set<String> = [],
            skipped: [String: SkipReason] = [:],
            pending: Set<String> = []
        ) {
            self.applied = applied
            self.skipped = skipped
            self.pending = pending
        }
    }

    public struct DecodeOutcome: Sendable {
        public let values: [String: Any]
        public let report: FieldReport

        public init(values: [String: Any], report: FieldReport) {
            self.values = values
            self.report = report
        }
    }

    /// Canonical cross-platform descriptor registry (`DC-DUR-016`, `DC-DUR-031..057`).
    public enum PortableSettings {
        public static let schemaVersion = 2

        /// Exact 28 flat base v1 descriptors.
        public static let baseDescriptors: [PortableFieldDescriptor] = [
            .init(key: "profile.age", schemaVersion: 1, valueKind: .int, legacyKind: .int, appleDefaultsKey: "profile.ageYears"),
            .init(key: "profile.sex", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.sex"),
            .init(key: "profile.weightKg", schemaVersion: 1, valueKind: .double, legacyKind: .double, appleDefaultsKey: "profile.weightKg"),
            .init(key: "profile.heightCm", schemaVersion: 1, valueKind: .double, legacyKind: .double, appleDefaultsKey: "profile.heightCm"),
            .init(key: "profile.waistCm", schemaVersion: 1, valueKind: .double, legacyKind: .double, appleDefaultsKey: "profile.waistCm"),
            .init(key: "profile.hrMax", schemaVersion: 1, valueKind: .int, legacyKind: .int, appleDefaultsKey: "profile.maxHrBpm"),
            .init(key: "profile.zoneMode", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.zoneMode", retainsUnsupportedPayload: true),
            .init(key: "profile.zonePercentEdges", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.zonePercentEdges", retainsUnsupportedPayload: true),
            .init(key: "profile.zoneBpmEdges", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.zoneBpmEdges", retainsUnsupportedPayload: true),
            .init(key: "profile.hrZoneThresholds", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.hrZoneThresholds"),
            .init(key: "units.system", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "units.system"),
            .init(key: "units.distance", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "units.distance"),
            .init(key: "units.temperature", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "units.temperature"),
            .init(key: "units.skinTempDisplay", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "units.skinTempDisplay"),
            .init(key: "training.weightUnit", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "training.weightUnit", retainsUnsupportedPayload: true),
            .init(key: "effort.scale", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "effort.scale"),
            .init(key: "dayCycle.mode", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "noop.dayCycleMode"),
            .init(key: "sleep.stagerMethod", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "noopSleepStagerMethod"),
            .init(key: "today.hostedCards", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "today.hostedCards"),
            .init(key: "workout.guidance.plan", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "workout.guidance.plan", retainsUnsupportedPayload: true),
            .init(key: "workout.guidance.templates", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "workout.guidance.templates", retainsUnsupportedPayload: true),
            .init(key: "journal.customBehaviors", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: nil),
            .init(key: "energy.bmrFormulaLog", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "energy.bmrFormulaLog", retainsUnsupportedPayload: true),
            .init(key: "profile.vo2maxManual", schemaVersion: 1, valueKind: .double, legacyKind: .double, appleDefaultsKey: "profile.vo2maxManual", retainsUnsupportedPayload: true),
            .init(key: "profile.vo2maxManualDay", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: "profile.vo2maxManualDay", retainsUnsupportedPayload: true),
            .init(key: "profile.vo2maxManualWeightKg", schemaVersion: 1, valueKind: .double, legacyKind: .double, appleDefaultsKey: "profile.vo2maxManualWeightKg", retainsUnsupportedPayload: true),
            .init(key: "profile.activityLevelOverride", schemaVersion: 1, valueKind: .int, legacyKind: .int, appleDefaultsKey: "profile.activityLevelOverride", retainsUnsupportedPayload: true),
            .init(key: "goals.bundle", schemaVersion: 1, valueKind: .string, legacyKind: .string, appleDefaultsKey: nil, retainsUnsupportedPayload: true),
        ]

        /// Exact 15 optional portable v2 descriptors (`DC-DUR-043..057`).
        public static let portableV2Descriptors: [PortableFieldDescriptor] = [
            .init(key: "goose.sleepPlanner.wakeMinutes", schemaVersion: 2, valueKind: .int, appleDefaultsKey: "goose.sleepPlanner.wakeMinutes"),
            .init(key: "goose.sleepPlanner.targetPercent", schemaVersion: 2, valueKind: .int, appleDefaultsKey: "goose.sleepPlanner.targetPercent"),
            .init(key: "alarm.weekdays", schemaVersion: 2, valueKind: .intArray, appleDefaultsKey: nil, retainsUnsupportedPayload: true),
            .init(key: "targetOverrides", schemaVersion: 2, valueKind: .intMap, appleDefaultsKey: nil, retainsUnsupportedPayload: true),
            .init(key: "food.plan", schemaVersion: 2, valueKind: .string, appleDefaultsKey: "food.plan"),
            .init(key: "goose.food.planBurnKcal", schemaVersion: 2, valueKind: .double, appleDefaultsKey: "goose.food.planBurnKcal"),
            .init(key: "goose.prefs.phase_output_mode", schemaVersion: 2, valueKind: .string, appleDefaultsKey: "goose.prefs.phase_output_mode", retainsUnsupportedPayload: true),
            .init(key: "journal.catalogue", schemaVersion: 2, valueKind: .object, appleDefaultsKey: "journal.catalog.v2"),
            .init(key: "goose.prefs.pure_oled", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.pure_oled"),
            .init(key: "goose.prefs.high_contrast", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.high_contrast"),
            .init(key: "goose.prefs.mono_tint", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.mono_tint"),
            .init(key: "goose.prefs.piezo_sound", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.piezo_sound"),
            .init(key: "goose.prefs.piezo_haptics", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.piezo_haptics"),
            .init(key: "goose.prefs.hide_dose_names", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.hide_dose_names"),
            .init(key: "goose.prefs.tabular_numerals", schemaVersion: 2, valueKind: .bool, appleDefaultsKey: "goose.prefs.tabular_numerals"),
        ]

        public static let allDescriptors: [PortableFieldDescriptor] = baseDescriptors + portableV2Descriptors

        public static let baseByKey: [String: PortableFieldDescriptor] = Dictionary(
            uniqueKeysWithValues: baseDescriptors.map { ($0.key, $0) }
        )

        public static let portableV2ByKey: [String: PortableFieldDescriptor] = Dictionary(
            uniqueKeysWithValues: portableV2Descriptors.map { ($0.key, $0) }
        )

        public static var baseKeys: Set<String> { Set(baseDescriptors.map(\.key)) }
        public static var portableV2Keys: Set<String> { Set(portableV2Descriptors.map(\.key)) }
        public static var allKeys: Set<String> { baseKeys.union(portableV2Keys) }

        /// Verifies that a platform binding table covers every registered descriptor without omission or drift (`DC-DUR-016`, `DC-DUR-017`).
        public static func verifyBindingKeys(_ boundKeys: Set<String>, includePortableV2: Bool = true) throws {
            let expected = includePortableV2 ? allKeys : baseKeys
            let missing = expected.subtracting(boundKeys).sorted()
            let unexpected = boundKeys.subtracting(expected).sorted()
            if !missing.isEmpty || !unexpected.isEmpty {
                throw NSError(
                    domain: "WhoopStore.PortableSettings",
                    code: 1,
                    userInfo: [
                        NSLocalizedDescriptionKey:
                            "PortableSettings binding mismatch (missing=\(missing), unexpected=\(unexpected))"
                    ]
                )
            }
        }

        public static func descriptorsJSON() -> String {
            guard let data = try? JSONEncoder().encode(allDescriptors),
                  let text = String(data: data, encoding: .utf8) else { return "[]" }
            return text
        }
    }

    /// THE legacy 28-key flat whitelist — derived directly from `PortableSettings.baseDescriptors` (`DC-DUR-016`).
    public static let whitelist: [String: Kind] = Dictionary(
        uniqueKeysWithValues: PortableSettings.baseDescriptors.compactMap { desc in
            desc.legacyKind.map { (desc.key, $0) }
        }
    )

    /// Canonical base JSON key → Apple `UserDefaults` storage key.
    public static let appleDefaultsKey: [String: String] = Dictionary(
        uniqueKeysWithValues: PortableSettings.baseDescriptors.compactMap { desc in
            desc.appleDefaultsKey.map { (desc.key, $0) }
        }
    )

    public static let birthYearDefaultsKey = "profile.birthYear"
    public static let birthDateDefaultsKey = "profile.dateOfBirth"
    private static let retainedWeekdaysDefaultsKey = "goose.portable.retained.alarm.weekdays"
    private static let retainedTargetOverridesDefaultsKey = "goose.portable.retained.targetOverrides"
    private static let appleJournalCatalogDefaultsKey = "journal.catalog.v2"
    public static let dualSuitePortableV2Keys: Set<String> = [
        "goose.prefs.pure_oled",
        "goose.prefs.high_contrast",
        "goose.prefs.mono_tint",
        "goose.prefs.piezo_sound",
        "goose.prefs.piezo_haptics",
        "goose.prefs.hide_dose_names",
        "goose.prefs.tabular_numerals",
        "alarm.weekdays",
        "targetOverrides",
        "journal.catalogue",
    ]

    // MARK: - Snapshot / apply (UserDefaults boundary)

    /// Exports all explicitly set base v1 and portable v2 settings from `defaults`.
    /// Unset keys are omitted so restoring onto another device never stamps factory defaults over local choices.
    public static func snapshot(from defaults: UserDefaults) -> [String: Any] {
        var out: [String: Any] = [:]
        for desc in PortableSettings.baseDescriptors {
            guard let kind = desc.legacyKind,
                  let storageKey = desc.appleDefaultsKey,
                  let raw = defaults.object(forKey: storageKey),
                  case .valid(let coerced) = validateBaseValue(raw, key: desc.key, kind: kind) else { continue }
            out[desc.key] = coerced
        }
        for desc in PortableSettings.portableV2Descriptors {
            if let exported = exportPortableV2Field(desc.key, from: defaults) {
                out[desc.key] = exported
            }
        }
        return out
    }

    /// Applies whitelisted base v1 and portable v2 values into `defaults` (and optional `groupDefaults` for widget/group keys).
    public static func apply(_ values: [String: Any], to defaults: UserDefaults) {
        _ = applyValues(values, to: defaults, groupDefaults: nil, externalHandlers: [:])
    }

    /// Decodes `data` and applies all valid base v1 and portable v2 fields, returning a per-field `FieldReport` (`R2`, `DC-DUR-018`).
    @discardableResult
    public static func applyWithReport(
        _ data: Data?,
        to defaults: UserDefaults,
        groupDefaults: UserDefaults? = nil,
        externalHandlers: [String: (Any) throws -> Bool] = [:]
    ) -> FieldReport {
        let decoded = decodeWithReport(data)
        guard !decoded.values.isEmpty else { return decoded.report }
        let applyOutcome = applyValues(
            decoded.values,
            to: defaults,
            groupDefaults: groupDefaults,
            externalHandlers: externalHandlers
        )
        var report = decoded.report
        report.applied = applyOutcome.applied
        for (k, reason) in applyOutcome.skipped {
            report.skipped[k] = reason
        }
        report.pending = applyOutcome.pending
        return report
    }

    private static func applyValues(
        _ values: [String: Any],
        to defaults: UserDefaults,
        groupDefaults: UserDefaults?,
        externalHandlers: [String: (Any) throws -> Bool]
    ) -> FieldReport {
        var applied = Set<String>()
        var skipped: [String: SkipReason] = [:]
        var pending = Set<String>()

        for desc in PortableSettings.baseDescriptors {
            guard let kind = desc.legacyKind, let raw = values[desc.key] else { continue }
            switch validateBaseValue(raw, key: desc.key, kind: kind) {
            case .wrongKind:
                skipped[desc.key] = .wrongKind
            case .malformed:
                skipped[desc.key] = .malformed
            case .valid(let coerced):
                if let storageKey = desc.appleDefaultsKey {
                    defaults.set(coerced, forKey: storageKey)
                    applied.insert(desc.key)
                } else if let handler = externalHandlers[desc.key] {
                    if (try? handler(coerced)) == true {
                        applied.insert(desc.key)
                    } else {
                        pending.insert(desc.key)
                    }
                } else if let groupDefaults, desc.key == "journal.customBehaviors", let text = coerced as? String {
                    groupDefaults.set(text, forKey: desc.key)
                    applied.insert(desc.key)
                } else {
                    pending.insert(desc.key)
                }
            }
        }

        // Preserve exact civil birthday (`profile.dateOfBirth`) when present; clear stale approximate `profile.birthYear`
        // so `GooseBody` never computes an age that disagrees with a restored `profile.age` (#146, R2).
        if applied.contains("profile.age") {
            if !hasExactStoredBirthDate(in: defaults), !(groupDefaults.map(hasExactStoredBirthDate(in:)) ?? false) {
                defaults.removeObject(forKey: birthYearDefaultsKey)
                groupDefaults?.removeObject(forKey: birthYearDefaultsKey)
            } else {
                defaults.removeObject(forKey: birthYearDefaultsKey)
            }
        }

        for desc in PortableSettings.portableV2Descriptors {
            guard let raw = values[desc.key] else { continue }
            switch validatePortableV2Value(raw, key: desc.key) {
            case .wrongKind:
                skipped[desc.key] = .wrongKind
            case .malformed:
                skipped[desc.key] = .malformed
            case .valid(let validated):
                if let handler = externalHandlers[desc.key] {
                    if (try? handler(validated)) == true {
                        applied.insert(desc.key)
                    } else {
                        pending.insert(desc.key)
                    }
                    continue
                }
                if applyPortableV2Field(desc.key, value: validated, to: defaults, mirrorGroup: groupDefaults) {
                    applied.insert(desc.key)
                } else {
                    skipped[desc.key] = .malformed
                }
            }
        }

        return FieldReport(applied: applied, skipped: skipped, pending: pending)
    }

    private static func hasExactStoredBirthDate(in defaults: UserDefaults) -> Bool {
        guard let text = defaults.string(forKey: birthDateDefaultsKey)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !text.isEmpty else { return false }
        let parts = text.split(separator: " ")
        return parts.count == 1 && isValidCivilDate(String(parts[0]))
    }

    // MARK: - JSON codec

    /// Encodes whitelisted base v1 fields flat at root and optional portable v2 fields inside `"portableV2"` (`DC-DUR-016`).
    /// Returns `nil` when neither base v1 nor portable v2 fields are present.
    public static func encode(_ values: [String: Any]) -> Data? {
        var root: [String: Any] = [:]
        for desc in PortableSettings.baseDescriptors {
            guard let kind = desc.legacyKind,
                  let raw = values[desc.key],
                  case .valid(let coerced) = validateBaseValue(raw, key: desc.key, kind: kind) else { continue }
            root[desc.key] = coerced
        }

        var v2Fields: [String: Any] = [:]
        if let envelope = values[portableV2ExtensionKey] as? [String: Any],
           let nestedFields = envelope["fields"] as? [String: Any] {
            for desc in PortableSettings.portableV2Descriptors {
                if let raw = nestedFields[desc.key],
                   case .valid(let validated) = validatePortableV2Value(raw, key: desc.key) {
                    v2Fields[desc.key] = validated
                }
            }
        }
        for desc in PortableSettings.portableV2Descriptors {
            if let raw = values[desc.key],
               case .valid(let validated) = validatePortableV2Value(raw, key: desc.key) {
                v2Fields[desc.key] = validated
            }
        }

        if !v2Fields.isEmpty {
            root[portableV2ExtensionKey] = [
                "version": portableV2SchemaVersion,
                "fields": v2Fields,
            ]
        }

        guard !root.isEmpty else { return nil }
        return try? JSONSerialization.data(withJSONObject: root, options: [.sortedKeys])
    }

    /// Decodes `settings.json` to its validated base v1 + portable v2 dictionary.
    /// When only legacy keys are present, returns the exact flat 28-key subset.
    public static func decode(_ data: Data) -> [String: Any] {
        decodeWithReport(data).values
    }

    /// Decodes `settings.json` with a full `FieldReport` distinguishing applied/valid, unknown, wrong-kind,
    /// malformed, unsupported-version, invalid-container, and missing-member inputs (`DC-DUR-016`, `DC-DUR-018`).
    public static func decodeWithReport(_ data: Data?) -> DecodeOutcome {
        guard let data else {
            return DecodeOutcome(values: [:], report: FieldReport(skipped: [entryName: .missingMember]))
        }
        guard !data.isEmpty,
              let parsed = try? JSONSerialization.jsonObject(with: data),
              let obj = parsed as? [String: Any] else {
            return DecodeOutcome(values: [:], report: FieldReport(skipped: [entryName: .invalidContainer]))
        }

        var out: [String: Any] = [:]
        var applied = Set<String>()
        var skipped: [String: SkipReason] = [:]
        let hasPortableEnvelope = obj[portableV2ExtensionKey] != nil

        for key in obj.keys.sorted() {
            let raw = obj[key]!
            if key == portableV2ExtensionKey {
                guard let envelope = raw as? [String: Any] else {
                    skipped[portableV2ExtensionKey] = .wrongKind
                    continue
                }
                guard let versionRaw = envelope["version"],
                      let version = coerce(versionRaw, to: .int) as? Int else {
                    skipped[portableV2ExtensionKey] = .malformed
                    continue
                }
                guard version == portableV2SchemaVersion else {
                    skipped[portableV2ExtensionKey] = .unsupportedVersion
                    continue
                }
                guard let fields = envelope["fields"] as? [String: Any] else {
                    skipped[portableV2ExtensionKey] = .malformed
                    continue
                }
                for fieldKey in fields.keys.sorted() {
                    let fieldRaw = fields[fieldKey]!
                    guard PortableSettings.portableV2ByKey[fieldKey] != nil else {
                        skipped[fieldKey] = .unknownKey
                        continue
                    }
                    switch validatePortableV2Value(fieldRaw, key: fieldKey) {
                    case .valid(let validated):
                        out[fieldKey] = validated
                        applied.insert(fieldKey)
                    case .wrongKind:
                        skipped[fieldKey] = .wrongKind
                    case .malformed:
                        skipped[fieldKey] = .malformed
                    }
                }
                continue
            }

            if let desc = PortableSettings.baseByKey[key], let kind = desc.legacyKind {
                switch validateBaseValue(raw, key: key, kind: kind) {
                case .valid(let coerced):
                    out[key] = coerced
                    applied.insert(key)
                case .wrongKind:
                    skipped[key] = .wrongKind
                case .malformed:
                    skipped[key] = .malformed
                }
                continue
            }

            if !hasPortableEnvelope, PortableSettings.portableV2ByKey[key] != nil {
                switch validatePortableV2Value(raw, key: key) {
                case .valid(let validated):
                    out[key] = validated
                    applied.insert(key)
                case .wrongKind:
                    skipped[key] = .wrongKind
                case .malformed:
                    skipped[key] = .malformed
                }
                continue
            }

            skipped[key] = .unknownKey
        }

        return DecodeOutcome(values: out, report: FieldReport(applied: applied, skipped: skipped, pending: []))
    }

    // MARK: - Validation & Coercion

    private enum ValidationOutcome {
        case valid(Any)
        case wrongKind
        case malformed
    }

    private static let allowedZoneModes: Set<String> = ["auto", "percent", "bpm", "hrr"]
    private static let allowedLiftingUnits: Set<String> = ["kilograms", "pounds"]
    private static let allowedPhaseModes: Set<String> = ["hapticAndPiezo", "hapticOnly", "quiet"]
    private static let allowedDietGoals: Set<String> = ["lose", "maintain", "gain", "recomp"]
    private static let allowedDietSteerings: Set<String> = ["manual", "coached"]
    private static let allowedJournalGroups: Set<String> = [
        "supplements", "nutrition", "lifestyle", "health", "behaviour", "other",
        "Supplements", "Nutrition", "Lifestyle", "Health", "Behaviour", "Other",
    ]

    private static func validateBaseValue(_ raw: Any, key: String, kind: Kind) -> ValidationOutcome {
        if raw is NSNull { return .wrongKind }
        guard let coerced = coerce(raw, to: kind) else { return .wrongKind }
        switch key {
        case "profile.zoneMode":
            guard let mode = coerced as? String, allowedZoneModes.contains(mode) else { return .malformed }
            return .valid(mode)
        case "profile.zonePercentEdges":
            guard let text = coerced as? String, isValidPercentEdges(text) else { return .malformed }
            return .valid(text)
        case "profile.zoneBpmEdges":
            guard let text = coerced as? String, isValidBpmEdges(text) else { return .malformed }
            return .valid(text)
        case "training.weightUnit":
            guard let unit = coerced as? String, allowedLiftingUnits.contains(unit) else { return .malformed }
            return .valid(unit)
        case "workout.guidance.plan":
            guard let text = coerced as? String, isValidJSONObjectString(text) else { return .malformed }
            return .valid(text)
        case "workout.guidance.templates":
            guard let text = coerced as? String, isValidJSONArrayString(text) else { return .malformed }
            return .valid(text)
        case "energy.bmrFormulaLog":
            guard let text = coerced as? String, isValidFormulaLog(text) else { return .malformed }
            return .valid(text)
        case "profile.vo2maxManual":
            guard let val = coerced as? Double, val.isFinite, val > 0 else { return .malformed }
            return .valid(val)
        case "profile.vo2maxManualDay":
            guard let day = coerced as? String, isValidCivilDate(day) else { return .malformed }
            return .valid(day)
        case "profile.vo2maxManualWeightKg":
            guard let kg = coerced as? Double, kg.isFinite, kg > 0 else { return .malformed }
            return .valid(kg)
        case "profile.activityLevelOverride":
            guard let code = coerced as? Int, (0...5).contains(code) else { return .malformed }
            return .valid(code)
        case "goals.bundle":
            guard let text = coerced as? String, isValidJSONObjectString(text) else { return .malformed }
            return .valid(text)
        default:
            if let dbl = coerced as? Double, !dbl.isFinite { return .malformed }
            return .valid(coerced)
        }
    }

    private static func validatePortableV2Value(_ raw: Any, key: String) -> ValidationOutcome {
        if raw is NSNull { return .wrongKind }
        switch key {
        case "goose.sleepPlanner.wakeMinutes":
            guard let minute = coerce(raw, to: .int) as? Int else { return .wrongKind }
            guard (0...1_439).contains(minute) else { return .malformed }
            return .valid(minute)
        case "goose.sleepPlanner.targetPercent":
            guard let pct = coerce(raw, to: .int) as? Int else { return .wrongKind }
            guard pct == 70 || pct == 85 || pct == 100 else { return .malformed }
            return .valid(pct)
        case "alarm.weekdays":
            guard let arr = raw as? [Any] else { return .wrongKind }
            var days = Set<Int>()
            for elem in arr {
                guard let day = coerce(elem, to: .int) as? Int else { return .wrongKind }
                guard (1...7).contains(day) else { return .malformed }
                days.insert(day)
            }
            return .valid(days.sorted())
        case "targetOverrides":
            guard let dict = raw as? [String: Any] else { return .wrongKind }
            var cleaned: [String: Int] = [:]
            for (k, v) in dict {
                guard let minute = coerce(v, to: .int) as? Int else { return .wrongKind }
                guard let day = Int(k), String(day) == k, (1...7).contains(day), (0...1_439).contains(minute) else {
                    return .malformed
                }
                cleaned[String(day)] = minute
            }
            return .valid(cleaned)
        case "food.plan":
            guard let text = raw as? String else { return .wrongKind }
            guard isValidDietPlanJSON(text) else { return .malformed }
            return .valid(text)
        case "goose.food.planBurnKcal":
            guard let burn = coerce(raw, to: .double) as? Double else { return .wrongKind }
            guard burn.isFinite, burn > 0 else { return .malformed }
            return .valid(burn)
        case "goose.prefs.phase_output_mode":
            guard let mode = raw as? String else { return .wrongKind }
            guard allowedPhaseModes.contains(mode) else { return .malformed }
            return .valid(mode)
        case "journal.catalogue":
            guard let obj = raw as? [String: Any] else { return .wrongKind }
            guard let normalized = normalizePortableJournalCatalogue(obj) else { return .malformed }
            return .valid(normalized)
        case "goose.prefs.pure_oled",
             "goose.prefs.high_contrast",
             "goose.prefs.mono_tint",
             "goose.prefs.piezo_sound",
             "goose.prefs.piezo_haptics",
             "goose.prefs.hide_dose_names",
             "goose.prefs.tabular_numerals":
            guard let flag = strictBool(raw) else { return .wrongKind }
            return .valid(flag)
        default:
            return .malformed
        }
    }

    // MARK: - Portable v2 UserDefaults Projection & Retention

    private static func exportPortableV2Field(_ key: String, from defaults: UserDefaults) -> Any? {
        switch key {
        case "goose.sleepPlanner.wakeMinutes",
             "goose.sleepPlanner.targetPercent",
             "food.plan",
             "goose.food.planBurnKcal",
             "goose.prefs.phase_output_mode",
             "goose.prefs.pure_oled",
             "goose.prefs.high_contrast",
             "goose.prefs.mono_tint",
             "goose.prefs.piezo_sound",
             "goose.prefs.piezo_haptics",
             "goose.prefs.hide_dose_names",
             "goose.prefs.tabular_numerals":
            guard let raw = defaults.object(forKey: key),
                  case .valid(let validated) = validatePortableV2Value(raw, key: key) else { return nil }
            return validated
        case "alarm.weekdays":
            if let text = defaults.string(forKey: retainedWeekdaysDefaultsKey),
               let data = text.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data),
               case .valid(let validated) = validatePortableV2Value(parsed, key: key) {
                return validated
            }
            return nil
        case "targetOverrides":
            if let text = defaults.string(forKey: retainedTargetOverridesDefaultsKey),
               let data = text.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data),
               case .valid(let validated) = validatePortableV2Value(parsed, key: key) {
                return validated
            }
            return nil
        case "journal.catalogue":
            return exportPortableJournalCatalogue(from: defaults)
        default:
            return nil
        }
    }

    private static func applyPortableV2Field(
        _ key: String,
        value: Any,
        to defaults: UserDefaults,
        mirrorGroup: UserDefaults?
    ) -> Bool {
        switch key {
        case "goose.sleepPlanner.wakeMinutes",
             "goose.sleepPlanner.targetPercent",
             "food.plan",
             "goose.food.planBurnKcal",
             "goose.prefs.phase_output_mode":
            defaults.set(value, forKey: key)
            return true
        case "goose.prefs.pure_oled",
             "goose.prefs.high_contrast",
             "goose.prefs.mono_tint",
             "goose.prefs.piezo_sound",
             "goose.prefs.piezo_haptics",
             "goose.prefs.hide_dose_names",
             "goose.prefs.tabular_numerals":
            guard let boolVal = value as? Bool else { return false }
            defaults.set(boolVal, forKey: key)
            if let mirrorGroup, mirrorGroup !== defaults {
                mirrorGroup.set(boolVal, forKey: key)
            }
            return true
        case "alarm.weekdays":
            guard let data = try? JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]),
                  let text = String(data: data, encoding: .utf8) else { return false }
            defaults.set(text, forKey: retainedWeekdaysDefaultsKey)
            if let mirrorGroup, mirrorGroup !== defaults {
                mirrorGroup.set(text, forKey: retainedWeekdaysDefaultsKey)
            }
            return true
        case "targetOverrides":
            guard let data = try? JSONSerialization.data(withJSONObject: value, options: [.sortedKeys]),
                  let text = String(data: data, encoding: .utf8) else { return false }
            defaults.set(text, forKey: retainedTargetOverridesDefaultsKey)
            if let mirrorGroup, mirrorGroup !== defaults {
                mirrorGroup.set(text, forKey: retainedTargetOverridesDefaultsKey)
            }
            return true
        case "journal.catalogue":
            guard let dict = value as? [String: Any],
                  let data = encodeAppleJournalCatalogueBlob(from: dict) else { return false }
            defaults.set(data, forKey: appleJournalCatalogDefaultsKey)
            if let mirrorGroup, mirrorGroup !== defaults {
                mirrorGroup.set(data, forKey: appleJournalCatalogDefaultsKey)
            }
            return true
        default:
            return false
        }
    }

    // MARK: - Journal Catalogue Portable Codec (`DC-DUR-050`)

    private static func normalizeJournalKey(_ raw: String) -> String {
        var result = ""
        var prevSpace = true
        for ch in raw.unicodeScalars {
            if CharacterSet.whitespacesAndNewlines.contains(ch) {
                if !prevSpace { result.append(" ") }
                prevSpace = true
            } else {
                result.unicodeScalars.append(ch)
                prevSpace = false
            }
        }
        return result.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private static func normalizePortableJournalCatalogue(_ obj: [String: Any]) -> [String: Any]? {
        guard let versionRaw = obj["version"],
              let version = coerce(versionRaw, to: .int) as? Int,
              version == 2,
              let entriesRaw = obj["entries"] as? [Any] else { return nil }
        var seen = Set<String>()
        var normalizedEntries: [[String: Any]] = []
        for (index, itemRaw) in entriesRaw.enumerated() {
            guard let item = itemRaw as? [String: Any],
                  let canonicalRaw = item["canonical"] as? String else { return nil }
            let canonical = canonicalRaw.trimmingCharacters(in: .whitespacesAndNewlines)
            let normKey = normalizeJournalKey(canonical)
            guard !normKey.isEmpty, seen.insert(normKey).inserted else { return nil }

            guard let kind = item["kind"] as? String, kind == "bool" || kind == "numeric" else { return nil }
            guard let custom = strictBool(item["custom"]),
                  let hidden = strictBool(item["hidden"]) else { return nil }

            var unit: String?
            if let u = item["unit"] ?? item["unitLabel"], !(u is NSNull) {
                guard let uStr = u as? String else { return nil }
                let trimmed = uStr.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty {
                    guard kind == "numeric" else { return nil }
                    unit = trimmed
                }
            }

            var group = "other"
            if let g = item["group"], !(g is NSNull) {
                guard let gStr = g as? String, allowedJournalGroups.contains(gStr) else { return nil }
                group = gStr.lowercased()
            }

            var sortIndex = index
            if let s = item["sortIndex"], !(s is NSNull) {
                guard let sInt = coerce(s, to: .int) as? Int else { return nil }
                sortIndex = sInt
            }

            var displayName: String?
            if let d = item["displayName"], !(d is NSNull) {
                guard let dStr = d as? String else { return nil }
                let trimmed = dStr.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty { displayName = trimmed }
            }

            var aliases: [String] = []
            if let aRaw = item["aliases"], !(aRaw is NSNull) {
                guard let aArr = aRaw as? [Any] else { return nil }
                for elem in aArr {
                    guard let alias = elem as? String else { return nil }
                    let trimmed = alias.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !normalizeJournalKey(trimmed).isEmpty else { return nil }
                    aliases.append(trimmed)
                }
            }

            var row: [String: Any] = [
                "canonical": canonical,
                "kind": kind,
                "group": group,
                "sortIndex": sortIndex,
                "custom": custom,
                "hidden": hidden,
                "aliases": aliases,
            ]
            if let unit { row["unit"] = unit }
            if let displayName { row["displayName"] = displayName }
            normalizedEntries.append(row)
        }
        return [
            "version": 2,
            "entries": normalizedEntries,
        ]
    }

    private static func exportPortableJournalCatalogue(from defaults: UserDefaults) -> [String: Any]? {
        let data: Data?
        if let rawData = defaults.data(forKey: appleJournalCatalogDefaultsKey) {
            data = rawData
        } else if let rawText = defaults.string(forKey: appleJournalCatalogDefaultsKey) {
            data = rawText.data(using: .utf8)
        } else {
            data = nil
        }
        guard let data,
              let parsed = try? JSONSerialization.jsonObject(with: data),
              let arr = parsed as? [[String: Any]] else { return nil }
        var entries: [[String: Any]] = []
        for (idx, item) in arr.enumerated() {
            guard let canonical = item["canonical"] as? String else { continue }
            var kindString = "bool"
            var unit: String?
            if let kindStr = item["kind"] as? String {
                kindString = (kindStr == "numeric") ? "numeric" : "bool"
                unit = item["unit"] as? String ?? item["unitLabel"] as? String
            } else if let kindObj = item["kind"] as? [String: Any] {
                if let numObj = kindObj["numeric"] as? [String: Any] {
                    kindString = "numeric"
                    unit = numObj["unitLabel"] as? String
                }
            }
            var entry: [String: Any] = [
                "canonical": canonical,
                "kind": kindString,
                "group": ((item["group"] as? String) ?? "other").lowercased(),
                "sortIndex": (coerce(item["sortIndex"] as Any, to: .int) as? Int) ?? idx,
                "custom": strictBool(item["custom"]) ?? false,
                "hidden": strictBool(item["hidden"]) ?? false,
                "aliases": (item["aliases"] as? [String]) ?? [],
            ]
            if let unit, !unit.isEmpty, kindString == "numeric" { entry["unit"] = unit }
            if let displayName = item["displayName"] as? String, !displayName.isEmpty {
                entry["displayName"] = displayName
            }
            entries.append(entry)
        }
        return normalizePortableJournalCatalogue(["version": 2, "entries": entries])
    }

    private static func encodeAppleJournalCatalogueBlob(from portableCatalogue: [String: Any]) -> Data? {
        guard let normalized = normalizePortableJournalCatalogue(portableCatalogue),
              let entries = normalized["entries"] as? [[String: Any]] else { return nil }
        let appleItems: [[String: Any]] = entries.map { entry in
            let isNumeric = (entry["kind"] as? String) == "numeric"
            let kindObj: [String: Any]
            if isNumeric {
                var numericPayload: [String: Any] = [:]
                if let unit = entry["unit"] as? String, !unit.isEmpty {
                    numericPayload["unitLabel"] = unit
                }
                kindObj = ["numeric": numericPayload]
            } else {
                kindObj = ["bool": [String: Any]()]
            }
            var out: [String: Any] = [
                "canonical": entry["canonical"] ?? "",
                "kind": kindObj,
                "group": ((entry["group"] as? String) ?? "other").lowercased(),
                "sortIndex": entry["sortIndex"] ?? 0,
                "hidden": entry["hidden"] ?? false,
                "custom": entry["custom"] ?? false,
                "aliases": entry["aliases"] ?? [String](),
            ]
            if let displayName = entry["displayName"] as? String, !displayName.isEmpty {
                out["displayName"] = displayName
            }
            return out
        }
        return try? JSONSerialization.data(withJSONObject: appleItems, options: [.sortedKeys])
    }

    // MARK: - Domain Validators

    private static func isValidPercentEdges(_ text: String) -> Bool {
        let parts = text.split(separator: ",", omittingEmptySubsequences: false)
        guard parts.count == 5 else { return false }
        var prev = 0.0
        for part in parts {
            guard let v = Double(part.trimmingCharacters(in: .whitespaces)),
                  v.isFinite, v > prev, v <= 100.0 else { return false }
            prev = v
        }
        return true
    }

    private static func isValidBpmEdges(_ text: String) -> Bool {
        let parts = text.split(separator: ",", omittingEmptySubsequences: false)
        guard parts.count == 5 else { return false }
        var prev = 29
        for part in parts {
            guard let v = Int(part.trimmingCharacters(in: .whitespaces)),
                  v > prev, (30...250).contains(v) else { return false }
            prev = v
        }
        return true
    }

    private static func isValidJSONObjectString(_ text: String) -> Bool {
        guard let data = text.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) else { return false }
        return parsed is [String: Any]
    }

    private static func isValidJSONArrayString(_ text: String) -> Bool {
        guard let data = text.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) else { return false }
        return parsed is [Any]
    }

    private static func isValidFormulaLog(_ text: String) -> Bool {
        if text.isEmpty { return true }
        guard let data = text.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data) else { return false }
        return parsed is [Any] || parsed is [String: Any]
    }

    private static func isValidDietPlanJSON(_ text: String) -> Bool {
        guard let data = text.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let goal = obj["goal"] as? String, allowedDietGoals.contains(goal),
              let startDay = obj["startDay"] as? String, isValidCivilDate(startDay),
              let startWeight = coerce(obj["startWeightKg"] as Any, to: .double) as? Double,
              startWeight.isFinite, startWeight > 0 else { return false }
        if let steering = obj["steering"], !(steering is NSNull) {
            guard let s = steering as? String, allowedDietSteerings.contains(s) else { return false }
        }
        return true
    }

    private static func isValidCivilDate(_ text: String) -> Bool {
        let bytes = Array(text.utf8)
        guard bytes.count == 10, bytes[4] == UInt8(ascii: "-"), bytes[7] == UInt8(ascii: "-") else { return false }
        let parts = text.split(separator: "-")
        guard parts.count == 3,
              let year = Int(parts[0]), (1900...2200).contains(year),
              let month = Int(parts[1]), (1...12).contains(month),
              let day = Int(parts[2]), (1...31).contains(day) else { return false }
        let isLeap = (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
        let maxDay: Int
        switch month {
        case 2: maxDay = isLeap ? 29 : 28
        case 4, 6, 9, 11: maxDay = 30
        default: maxDay = 31
        }
        return day <= maxDay
    }

    private static func coerce(_ value: Any, to kind: Kind) -> Any? {
        switch kind {
        case .string:
            return value as? String
        case .int:
            guard let n = value as? NSNumber, !isBoolean(n) else { return nil }
            let dbl = n.doubleValue
            guard dbl.isFinite, dbl.rounded(.towardZero) == dbl,
                  dbl >= Double(Int.min), dbl <= Double(Int.max) else { return nil }
            return n.intValue
        case .double:
            guard let n = value as? NSNumber, !isBoolean(n) else { return nil }
            return n.doubleValue
        }
    }

    private static func strictBool(_ value: Any?) -> Bool? {
        guard let value else { return nil }
        if let n = value as? NSNumber {
            guard isBoolean(n) else { return nil }
            return n.boolValue
        }
        return value as? Bool
    }

    private static func isBoolean(_ n: NSNumber) -> Bool {
#if canImport(Darwin)
        CFGetTypeID(n) == CFBooleanGetTypeID()
#else
        // corelibs Foundation boxes JSON booleans with the Objective-C `c` type encoding.
        String(cString: n.objCType) == "c"
#endif
    }
}
