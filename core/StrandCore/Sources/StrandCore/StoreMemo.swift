import Foundation
import WhoopStore

/// The last thing the core worked out from a store, remembered for the next call. It is given back only for that same store.
///
/// One process can read more than one: the wearer's and the sample person's, or the one before a restore and the one after it.
/// Their devices, days and revision numbers can be the same, so none of those tells them apart. The store itself does. It is held
/// weakly and compared as the object it is: an `ObjectIdentifier` is an address, which the next store can get when the first is gone.
final class StoreMemo<Key: Equatable & Sendable, Value: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private weak var store: WhoopStore?
    private var entry: (key: Key, value: Value)?

    func value(for key: Key, in store: WhoopStore) -> Value? {
        lock.withLock {
            guard let entry, self.store === store, entry.key == key else { return nil }
            return entry.value
        }
    }

    /// What was kept turned out not to be so.
    func forget() { lock.withLock { entry = nil } }

    func keep(_ value: Value, for key: Key, in store: WhoopStore) {
        lock.withLock {
            self.store = store
            entry = (key, value)
        }
    }
}
