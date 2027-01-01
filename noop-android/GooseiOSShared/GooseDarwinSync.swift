import Foundation

/// The cross-process "biohack store changed" ping (arch §4.3): a widget intent that writes `goose_biohack.sqlite` posts it,
/// and a running app observes it and reloads its snapshots off the main actor. A Darwin notification carries no payload,
/// so both sides re-read the store; nothing here touches SQLite.
enum GooseDarwinSync {
    static let biohackChanged = "io.github.creasybear.goose.biohack.changed"

    static func post(_ name: String = biohackChanged) {
        CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(), CFNotificationName(name as CFString),
                                             nil, nil, true)
    }

    /// One element per notification (coalesced to the newest while nobody is reading), until the consuming task ends.
    /// The C callback captures nothing: it reaches the stream through the observer pointer, which the stream's
    /// termination unregisters before the box is released. Both happen on the main queue, where the Darwin center
    /// delivers, so a callback already in flight finishes before the box can go (D50 n4).
    static func changes(_ name: String = biohackChanged) -> AsyncStream<Void> {
        let (stream, continuation) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let box = ObserverBox(raw: Unmanaged.passRetained(Observer(continuation)))
        CFNotificationCenterAddObserver(CFNotificationCenterGetDarwinNotifyCenter(), box.raw.toOpaque(), { _, observer, _, _, _ in
            guard let observer else { return }
            Unmanaged<Observer>.fromOpaque(observer).takeUnretainedValue().continuation.yield()
        }, name as CFString, nil, .deliverImmediately)
        continuation.onTermination = { _ in
            Task { @MainActor in
                CFNotificationCenterRemoveObserver(CFNotificationCenterGetDarwinNotifyCenter(), box.raw.toOpaque(), CFNotificationName(name as CFString), nil)
                box.raw.release()
            }
        }
        return stream
    }

    private struct ObserverBox: @unchecked Sendable {
        let raw: Unmanaged<Observer>
    }

    private final class Observer: Sendable {
        let continuation: AsyncStream<Void>.Continuation
        init(_ continuation: AsyncStream<Void>.Continuation) { self.continuation = continuation }
    }
}
