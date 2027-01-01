import Foundation
import StrandCore
import WhoopProtocol
import WhoopStore

/// What a strap sent live while the store could not take it: before it was open, while sample data shows, during a restore,
/// before it was known which strap is linked, or because an open store refused it. The file keeps the time and owner across
/// restarts. Appends are forced off the main thread. If the file cannot take a reading, bounded memory keeps it for retry
/// while the app lives. Only an arrival that cannot fit is counted as omitted.
///
/// It stores nothing itself. `drain` hands the readings over strap by strap, and forgets only what was taken for good.
@MainActor
final class LiveWaiting {
    static let whoop = LiveWaiting(directory: RawHistoryArchives.appRoot.appendingPathComponent("live-waiting", isDirectory: true))
    /// Those of a plain heart-rate strap. They go another way into the store: nothing is scored from them.
    static let plain = LiveWaiting(directory: RawHistoryArchives.appRoot.appendingPathComponent("live-waiting-plain", isDirectory: true))

    /// Who sent it. A WHOOP is known by its link until the registry can be asked; a plain strap by its entry in the list.
    enum Strap: Hashable, Codable, Sendable {
        case link(String), device(String)
    }

    enum Content: Equatable, Codable, Sendable {
        case heartRate(bpm: Int, rr: [Int], contact: StandardHRContact)
        /// One whole frame of the strap's own live service.
        case frame(Data)
        /// Rows that were read already, when the store refused them.
        case rows(Streams, WriteClock)
    }

    struct SaidContact: Equatable, Codable, Sendable {
        let contact: StandardHRContact, atMs: Int64

        /// As a collector takes it.
        var reading: StandardHRReading { StandardHRReading(recvMs: atMs, bpm: 0, rr: [], contact: contact) }
    }

    struct Reading: Equatable, Codable, Sendable {
        let strap: Strap
        let family: String?
        let atMs: Int64
        let content: Content
        /// The phone's time less the strap's, by the strap's last answer when this came. Nil when it had not said it yet. A strap
        /// whose clock is off says a wrong time in an event, and later nobody knows by how much.
        var differenceSec: Int? = nil
        /// What the standard service had said last about skin contact when this frame came. The frame says nothing of it, and
        /// without skin its heart rate is none.
        var contact: SaidContact? = nil
        /// Plain HR only. Nil is the original generation, also on older waiting pages.
        var recordingGeneration: String? = nil

        /// Rows that were refused are offered by themselves. When the store can never take them, nothing else waits with them.
        fileprivate var isRows: Bool { if case .rows = content { true } else { false } }
        fileprivate var readings: Int {
            guard case .rows(let rows, _) = content else { return 1 }
            return max(1, rows.hr.count + rows.events.count + rows.battery.count)
        }

        /// Reserve space for every row, but count an HR reading and the contact flag
        /// it carried only once in the strap log. A contact change alone still counts.
        var omittedReadings: Int {
            guard case .rows(let rows, .phoneReceipt) = content, !rows.events.isEmpty else { return readings }
            let hearts = Set(rows.hr.map(\.ts))
            let paired = rows.events.filter { event in
                guard let contact = StandardHRMapping.contact(of: event) else { return false }
                return contact != .supportedNotDetected && hearts.contains(event.ts)
            }
            return readings - paired.count
        }

        /// Nil for a frame and for rows.
        var standard: StandardHRReading? {
            guard case .heartRate(let bpm, let rr, let contact) = content else { return nil }
            return StandardHRReading(recvMs: atMs, bpm: bpm, rr: rr, contact: contact)
        }
    }

    /// About two weeks of one reading a second.
    static let maxBytes = 200_000_000
    /// So many go into the store at once.
    static let readingsPerWrite = 2_000

    enum Retention: Equatable, Sendable {
        case onDisk, inMemory, omitted
    }

    /// A receipt belongs to one arrival, even when several appends share a force.
    private final class Pending {
        let reading: Reading
        var forced = false
        init(_ reading: Reading) { self.reading = reading }
    }

    private var leftOut = LeftOut()
    private var unwritten: [Pending] = []
    /// Reservations include unforced appends and the older batch being offered across an await.
    private var reserved = 0
    private var drainingMemory = false
    private let memoryLimit: Int
    private let byteLimit: Int
    private let forceFile: @Sendable (Int32) throws -> Void

    private let directory: URL
    private var page: Page?
    /// Keep a failed force's suffix in memory without appending it a second time.
    private var pendingPages: [String: Page] = [:]
    private var lastPageMs: Int64?
    private var bytes: Int?
    private(set) var isDraining = false

    /// The file that is written now.
    @MainActor
    private final class Page {
        let url: URL
        let handle: FileHandle
        /// In the file and not known to be on the disk, so they are kept here as well.
        var unforced: [Pending] = []
        var length = 0
        var forcedLength = 0
        var forcing: Task<Void, Never>?

        init(url: URL, handle: FileHandle) {
            self.url = url
            self.handle = handle
        }
    }

    private let clock: GooseClock
    init(directory: URL, clock: GooseClock = .live(), byteLimit: Int = LiveWaiting.maxBytes,
         memoryLimit: Int = 4_096, forceFile: @escaping @Sendable (Int32) throws -> Void = { try GooseDisk.force($0) }) {
        self.directory = directory
        self.clock = clock
        self.byteLimit = byteLimit
        self.memoryLimit = memoryLimit
        self.forceFile = forceFile
    }

    var isEmpty: Bool { reserved == 0 && files().isEmpty }

    func add(_ reading: Reading, onOverflow: () -> Void = {}) {
        guard enqueue(reading) == nil else { return }
        if !drainingMemory, !unwritten.isEmpty { writeWaiting() }
        onOverflow()
    }

    func keep(_ reading: Reading) async -> Retention {
        // The file may have recovered while RAM was full. Let a force release the older
        // reservations before refusing this batch.
        if !drainingMemory, reading.readings > memoryLimit - reserved {
            writeWaiting()
            await page?.forcing?.value
        }
        guard let pending = enqueue(reading) else { return .omitted }
        if unwritten.isEmpty { await page?.forcing?.value }
        return pending.forced ? .onDisk : .inMemory
    }

    private func enqueue(_ reading: Reading) -> Pending? {
        guard reading.readings <= memoryLimit - reserved else {
            leftOut.add(.storeNotReady, reading.omittedReadings)
            return nil
        }
        let pending = Pending(reading)
        reserved += reading.readings
        unwritten.append(pending)
        if !drainingMemory { writeWaiting() }
        return pending
    }

    private func writeWaiting() {
        while let next = unwritten.first {
            guard write(next) else { break }
            unwritten.removeFirst()
        }
        if let page { force(page) }
    }

    func takeLeftOut() -> LeftOut {
        defer { leftOut = LeftOut() }
        return leftOut
    }

    /// Hands over what waits, oldest first, in runs of one strap and one word about its clock. `store` answers true once the
    /// store has the run, false when it could not take it, and nil when nobody knows yet whose it is. `isKept` answers whether
    /// all that the store took so far outlives a phone that dies now. Nothing is forgotten before that. A run that was taken and
    /// stands here still, because that failed or the app was stopped in between, is taken again: the store has each reading once.
    func drain(isKept: @MainActor () async -> Bool, _ store: @MainActor ([Reading]) async -> Bool?) async {
        _ = await drainAndCountRemoved(isKept: isKept) { run in
            await store(run) == true ? .stored : .retry
        }
    }

    enum Disposition { case stored, retry, removed }

    /// Count removed straps' readings only when the page or RAM reservation is
    /// actually retired. A failed force or file replacement can offer it again.
    func drainAndCountRemoved(isKept: @MainActor () async -> Bool,
                              _ store: @MainActor ([Reading]) async -> Disposition) async -> Int {
        guard !isDraining else { return 0 }
        var removed = 0
        isDraining = true
        defer { isDraining = false }
        // Freeze both parts of this pass before yielding. New arrivals cannot pass a RAM backlog.
        page = nil
        let inMemory = unwritten.map(\.reading)
        unwritten = []
        drainingMemory = !inMemory.isEmpty
        let names = Set(files().map(\.lastPathComponent)).union(pendingPages.keys)
        for name in names.sorted() {
            let url = directory.appendingPathComponent(name)
            await pendingPages[name]?.forcing?.value
            let failed = pendingPages[name]
            // A failed force can leave any part of the suffix in the file. Offer its RAM copy exactly once.
            let data: Data
            if failed?.forcedLength == 0 { data = Data() }
            else if let file = try? Data(contentsOf: url) { data = file }
            else { continue }
            let lines = data.prefix(failed?.forcedLength ?? data.count).split(separator: UInt8(ascii: "\n"))
            var readings = lines.compactMap { try? JSONDecoder().decode(Reading.self, from: $0) }
            let malformed = lines.count - readings.count
            if let failed { readings.append(contentsOf: failed.unforced.map(\.reading)) }
            let (left, discarded) = await untaken(readings, store)
            if failed == nil, !lines.isEmpty, left.count == lines.count { continue }
            guard await isKept() else { continue }
            do {
                if left.isEmpty { try FileManager.default.removeItem(at: url) }
                else { try await Self.replace(url, with: left) }
            } catch let error as CocoaError where left.isEmpty && error.code == .fileNoSuchFile {
                // A failed force may have left no file. The store now has the entire batch.
            } catch { continue }
            pendingPages[name] = nil
            removed += discarded
            if let failed { reserved -= failed.unforced.reduce(0) { $0 + $1.reading.readings } }
            leftOut.add(.failedCheck, malformed)
        }
        bytes = nil
        let (remaining, discarded) = await untaken(inMemory, store)
        var left = remaining
        if left.count < inMemory.count {
            if await isKept() { removed += discarded } else { left = inMemory }
        }
        reserved -= inMemory.reduce(0) { $0 + $1.readings } - left.reduce(0) { $0 + $1.readings }
        unwritten = left.map(Pending.init) + unwritten
        drainingMemory = false
        // The disk can have room again, and nothing new may come to try it with.
        if !unwritten.isEmpty { writeWaiting() }
        return removed
    }

    private func untaken(_ readings: [Reading], _ store: @MainActor ([Reading]) async -> Disposition) async -> ([Reading], Int) {
        var left: [Reading] = [], start = 0, removed = 0
        while start < readings.count {
            let first = readings[start]
            var end = start + 1
            while !first.isRows, end < readings.count, !readings[end].isRows, readings[end].strap == first.strap,
                  readings[end].recordingGeneration == first.recordingGeneration,
                  readings[end].differenceSec == first.differenceSec, end - start < Self.readingsPerWrite { end += 1 }
            let run = Array(readings[start..<end])
            switch await store(run) {
            case .stored: break
            case .removed: removed += run.reduce(0) { $0 + $1.omittedReadings }
            case .retry: left += run
            }
            start = end
        }
        return (left, removed)
    }

    private func write(_ pending: Pending) -> Bool {
        do {
            let held = bytes ?? files().reduce(0) { $0 + ((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
            bytes = held
            guard held < byteLimit else { return false }
            let line = try JSONEncoder().encode(pending.reading) + Data("\n".utf8)
            guard line.count <= byteLimit - held else { return false }
            let page = try self.page ?? newPage()
            self.page = page
            try page.handle.write(contentsOf: line)
            page.length += line.count
            page.unforced.append(pending)
            bytes = held + line.count
            return true
        } catch {
            // The next one begins a new file. What stands in this one is still forced; one that holds nothing goes.
            if let page {
                if page.length == 0 { try? FileManager.default.removeItem(at: page.url) }
                else { try? page.handle.truncate(atOffset: UInt64(page.length)) }
                force(page)
            }
            page = nil
            bytes = nil
            return false
        }
    }

    /// Forces what stands in `page` to the disk, one time after the other until nothing waits for it. How many live readings a
    /// phone that dies may lose is the core's to say, `CollectorPolicy.readingsPerSave`. Forcing each one stays inside that.
    private func force(_ page: Page) {
        guard page.forcing == nil, !page.unforced.isEmpty else { return }
        pendingPages[page.url.lastPathComponent] = page
        page.forcing = Task {
            while !page.unforced.isEmpty {
                guard await forceOnce(page) else {
                    // Seal this page. Keep its unconfirmed suffix until drain forces the store or a replacement file.
                    if self.page === page { self.page = nil }
                    try? page.handle.close()
                    page.forcing = nil
                    return
                }
            }
            pendingPages[page.url.lastPathComponent] = nil
            page.forcing = nil
        }
    }

    private func forceOnce(_ page: Page) async -> Bool {
        let count = page.unforced.count, length = page.length
        let descriptor = page.handle.fileDescriptor, folder = page.forcedLength == 0 ? directory : nil
        let forceFile = self.forceFile
        let isDown = await Task.detached {
            do {
                try forceFile(descriptor)
                if let folder {
                    try GooseDisk.force(folder)
                    try GooseDisk.force(folder.deletingLastPathComponent())
                }
                return true
            } catch { return false }
        }.value
        guard isDown else { return false }
        page.forcedLength = length
        for pending in page.unforced.prefix(count) {
            pending.forced = true
            reserved -= pending.reading.readings
        }
        page.unforced.removeFirst(count)
        return true
    }

    private func newPage() throws -> Page {
        let fm = FileManager.default
        try fm.createDirectory(at: directory, withIntermediateDirectories: true)
        // The name sorts by the time the file was begun.
        // Two rotations can land in the same millisecond, including after a failed force.
        let previous = lastPageMs ?? files().last.flatMap { Int64($0.lastPathComponent.prefix(14)) } ?? -1
        let stamp = max(clock.nowMs(), previous + 1)
        let name = String(format: "%014lld-%@.jsonl", stamp, String(UUID().uuidString.prefix(8)))
        let url = directory.appendingPathComponent(name)
        try Data().write(to: url, options: [.withoutOverwriting, .completeFileProtectionUntilFirstUserAuthentication])
        lastPageMs = stamp
        return Page(url: url, handle: try FileHandle(forWritingTo: url))
    }

    private nonisolated static func replace(_ url: URL, with readings: [Reading]) async throws {
        var data = Data()
        for reading in readings { data += try JSONEncoder().encode(reading) + Data("\n".utf8) }
        try GooseDisk.replace(url, with: data)
    }

    private func files() -> [URL] {
        ((try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.fileSizeKey])) ?? [])
            .filter { $0.pathExtension == "jsonl" }.sorted { $0.lastPathComponent < $1.lastPathComponent }
    }

    /// The rows of the heart rates in `run`. They go to the store in one write that says whether it worked. A `Collector` that
    /// was given them would save by itself in between, and nobody would hear how that went.
    static func rows(of run: [Reading], family: DeviceFamily?) -> Streams {
        StandardHRMapping.rows(of: run.compactMap(\.standard), channel: StandardHRMapping.channel(family), before: nil).streams
    }
}
