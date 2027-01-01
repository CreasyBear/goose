import Foundation
import WhoopStore

/// Puts on the disk what has to outlive a phone that dies. What the app wrote outlives the app by itself.
enum GooseDisk {
    /// Returns once all that was written to `descriptor` is on the disk. A plain sync leaves it in the drive's own cache, which a
    /// phone that dies loses. `drivesCache: false` is for a write that a later one takes along.
    static func force(_ descriptor: Int32, drivesCache: Bool = true) throws {
        if drivesCache, fcntl(descriptor, F_FULLFSYNC) == 0 { return }
        guard fsync(descriptor) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
    }

    /// The same for a file, or for a folder: a new file is found again only when its folder was forced too.
    static func force(_ url: URL, drivesCache: Bool = true) throws {
        let descriptor = open(url.path, O_RDONLY | O_CLOEXEC)
        guard descriptor >= 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        defer { close(descriptor) }
        try force(descriptor, drivesCache: drivesCache)
    }

    /// Puts `data` in the place of `url`, contents first and then the name. A phone that dies meanwhile has the old file or the
    /// new one, whole.
    static func replace(_ url: URL, with data: Data, drivesCache: Bool = true) throws {
        let directory = url.deletingLastPathComponent()
        let next = directory.appendingPathComponent(".\(url.lastPathComponent)-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: next) }
        try data.write(to: next, options: .completeFileProtectionUntilFirstUserAuthentication)
        try force(next, drivesCache: drivesCache)
        guard rename(next.path, url.path) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        try force(directory, drivesCache: drivesCache)
    }
}

extension WhoopStore {
    /// Returns once everything this store has saved so far is on the disk. An everyday save can still be lost with the phone. This
    /// cursor's write is the one that takes every save before it along; nobody reads its value, and it stays.
    func forceToDisk() async throws {
        try await setCursor(Self.strapTrimCursor, try await cursor(Self.strapTrimCursor) ?? 0)
    }
}
