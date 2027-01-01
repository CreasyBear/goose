import Foundation

/// Packs the whole goals system into one string for the `.noopbak` settings payload, and unpacks it on
/// restore.
public enum GoalBackupBundle: Sendable {
    public static let settingsKey = "goals.bundle"
    public static let version = 1

    public static let fixedKeys = ["ai.goals", "coach.goalActions.v1", "coach.goalContributions.v1",
                                   "training.restWeekdays", "momentum.stepGoal"]

    public static func keys(in defaults: any GoalPreferenceStorage) -> [String] {
        let fixed = fixedKeys
        let prefixed = defaults.dictionaryRepresentation().keys.filter { $0.hasPrefix("goals.") && $0 != settingsKey }
        return Array(Set(fixed + prefixed)).sorted()
    }

    public static func encode(from defaults: any GoalPreferenceStorage) -> String? {
        var entries: [String: String] = [:]
        let snapshot = GoalPreferenceImage(defaults.dictionaryRepresentation())
        for key in keys(in: snapshot) {
            guard let value = snapshot.object(forKey: key),
                  let data = try? PropertyListSerialization.data(fromPropertyList: [value], format: .binary,
                                                                 options: 0)
            else { continue }
            entries[key] = data.base64EncodedString()
        }
        guard !entries.isEmpty,
              let json = try? JSONSerialization.data(withJSONObject: ["v": version, "entries": entries],
                                                     options: [.sortedKeys]) else { return nil }
        return String(data: json, encoding: .utf8)
    }

    @discardableResult
    public static func apply(_ bundle: String, to defaults: any GoalPreferenceStorage) -> Int {
        guard let data = bundle.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let entries = object["entries"] as? [String: String] else { return 0 }
        var written = 0
        for (key, encoded) in entries {
            guard key.hasPrefix("goals.") || fixedKeys.contains(key),
                  let plist = Data(base64Encoded: encoded),
                  let wrapped = try? PropertyListSerialization.propertyList(from: plist, format: nil) as? [Any],
                  let value = wrapped.first else { continue }
            defaults.set(value, forKey: key)
            written += 1
        }
        return written
    }
}
