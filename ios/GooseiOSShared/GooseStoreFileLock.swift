import Darwin
import Foundation

/// A widget operation holds a shared lock from before SQLite open through close. A
/// restore holds an exclusive lock through swap, recovery and publication.
final class GooseStoreFileLock: Sendable {
    static let pendingName = ".goose-restore-pending"
    static let settledName = ".goose-restore-settled"
    private let descriptor: Int32

    init(directory: URL, exclusive: Bool) throws {
        let path = directory.appendingPathComponent(".goose-store.lock").path
        let fd = open(path, O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        guard flock(fd, (exclusive ? LOCK_EX : LOCK_SH) | LOCK_NB) == 0 else {
            let failure = POSIXError(.init(rawValue: errno) ?? .EIO)
            close(fd)
            throw failure
        }
        if !exclusive, !Self.restoreSettled(in: directory) {
            close(fd)
            throw POSIXError(.EBUSY)
        }
        descriptor = fd
    }

    static func restoreSettled(in directory: URL) -> Bool {
        var info = stat()
        for name in [pendingName, settledName] {
            guard lstat(directory.appendingPathComponent(name).path, &info) != 0, errno == ENOENT else { return false }
        }
        return true
    }

    deinit { close(descriptor) }
}
