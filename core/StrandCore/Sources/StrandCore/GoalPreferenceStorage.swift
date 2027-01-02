import Foundation

/// The existing goals format uses property-list values. Apple keeps UserDefaults; Android supplies
/// an in-memory transaction image and commits its goals.bundle through the shared SQLite store.
public protocol GoalPreferenceStorage: AnyObject, Sendable {
    func object(forKey key: String) -> Any?
    func set(_ value: Any?, forKey key: String)
    func removeObject(forKey key: String)
    func dictionaryRepresentation() -> [String: Any]
    func data(forKey key: String) -> Data?
    func string(forKey key: String) -> String?
    func stringArray(forKey key: String) -> [String]?
    func array(forKey key: String) -> [Any]?
    func bool(forKey key: String) -> Bool
    func integer(forKey key: String) -> Int
    func double(forKey key: String) -> Double
}

extension UserDefaults: GoalPreferenceStorage {}

/// All goal stores in one app session resolve preferences through the same backing image.
public enum GoalPreferences: Sendable {
    private final class StorageBox: @unchecked Sendable {
        private let lock = NSLock()
        private var current: any GoalPreferenceStorage

        init(_ initial: any GoalPreferenceStorage) {
            self.current = initial
        }

        func get() -> any GoalPreferenceStorage {
            lock.withLock { current }
        }

        func set(_ next: any GoalPreferenceStorage) {
            lock.withLock { current = next }
        }
    }

    #if os(Android)
    private static let box = StorageBox(GoalPreferenceImage())
    #else
    private static let box = StorageBox(UserDefaults.standard)
    #endif

    public static var standard: any GoalPreferenceStorage {
        get { box.get() }
        set { box.set(newValue) }
    }
}

/// A Foundation-compatible property-list image guarded by an `NSLock`.
public final class GoalPreferenceImage: GoalPreferenceStorage, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: Any]
    public init(_ values: [String: Any] = [:]) { self.values = values }
    public enum DecodeError: Error, Sendable { case invalidImage }
    public convenience init(serialized data: Data?) throws {
        guard let data else { self.init(); return }
        guard let values = try PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any]
        else { throw DecodeError.invalidImage }
        self.init(values)
    }
    public func serialized() throws -> Data {
        try PropertyListSerialization.data(fromPropertyList: dictionaryRepresentation(), format: .binary, options: 0)
    }
    public func object(forKey key: String) -> Any? { lock.withLock { values[key] } }
    public func set(_ value: Any?, forKey key: String) { lock.withLock { values[key] = value } }
    public func removeObject(forKey key: String) { _ = lock.withLock { values.removeValue(forKey: key) } }
    public func dictionaryRepresentation() -> [String: Any] { lock.withLock { values } }
    public func data(forKey key: String) -> Data? { object(forKey: key) as? Data }
    public func string(forKey key: String) -> String? {
        let value = object(forKey: key)
        return value as? String ?? (value as? NSNumber)?.stringValue
    }
    public func array(forKey key: String) -> [Any]? { object(forKey: key) as? [Any] }
    public func stringArray(forKey key: String) -> [String]? { object(forKey: key) as? [String] }
    public func bool(forKey key: String) -> Bool {
        let value = object(forKey: key)
        if let number = value as? NSNumber { return number.boolValue }
        guard let string = value as? String else { return false }
        return ["true", "yes", "1"].contains(string.lowercased())
    }
    public func integer(forKey key: String) -> Int {
        let value = object(forKey: key)
        return (value as? NSNumber)?.intValue ?? (value as? String).flatMap(Int.init) ?? 0
    }
    public func double(forKey key: String) -> Double {
        let value = object(forKey: key)
        return (value as? NSNumber)?.doubleValue ?? (value as? NSString)?.doubleValue ?? 0
    }
}
