import Foundation
import WhoopProtocol
import WhoopStore
#if canImport(Darwin)
import Darwin
#elseif canImport(Android)
import Android
#else
import Glibc
#endif

/// Append-only on-disk archive of the history frames that became no row (#77 / #91, STRAP-054).
///
/// The strap frees acked history the instant we send HISTORICAL_DATA_RESULT. On an unmapped
/// firmware layout the Backfiller decodes those records to zero rows, yet still has to ack the trim
/// (refusing would wedge the whole offload on a re-send loop). Without somewhere to put the raw
/// bytes first, every undecodable record is gone forever while the UI shows a healthy "History
/// synced". This archive is the user's only remaining copy — and the corpus a later layout mapping
/// re-ingests.
///
/// Format: newline-delimited JSON, one object per line, fsynced before returning so the bytes are
/// durable BEFORE the trim ack deletes the strap's copy (the whole point):
///   {"capturedAtMs":Double,"trim":Int,"clockDevice":Int,"clockWall":Int,"family":"whoop4"|"whoop5","frameHex":String}
/// `clockDevice` and `clockWall` are the strap's own clock answer at that sync and the phone's time with it. They are
/// there only when the strap had answered: for a record whose day is not known there will be no better evidence.
/// Frames carry sensor payloads, not identifiers — no serials/MACs land here. The companion Android
/// archive uses the same record shape so one mapping toolchain reads both.
///
/// Two stores, because they wait for different things:
///  - `rejected_history.jsonl`, then `rejected_history-000002.jsonl` and so on: frames this version cannot read. A
///    later version may, so `replay` decodes them again.
///  - `undated_history/`: whole records whose own time cannot be right, or that say none (STRAP-054). They
///    decode today. Only their day is unknown. `dateUndated` gives them one when the answers of the strap's clock leave
///    exactly one. The date that such a record says is never taken for its day: next year a record dated next year would
///    look right.
///
/// NOTHING IN THESE TWO IS EVER REMOVED. The strap was told that it may free every one of these records, so a line that
/// gave way to another would be a record lost for good. When there is no room, the new frames are refused
/// (`Full`), the block is held, and they stay on the strap.
///
/// `high_rate/` is a third one, for intact high-rate records (`isHighRateHistoryFrame`). They come only after raw data was switched
/// on, 290 MB for each day of it, and nothing in Goose is worked out from them. So there the oldest file gives way when they take
/// more than `Limits.highRateBytes`, and `keepHighRate` says how many records went. Their lines have `"frame64"`, the frame in
/// base64, in place of `"frameHex"`.
///
/// A record whose payload is all zero is written as its first bytes, how many zeros follow, and its last four bytes:
///   {…,"family":"whoop5","headHex":String,"zeroBytes":Int,"tailHex":String}
/// Its bytes come back exactly. An MG was seen to send one of 1,584 bytes every second, and this way it takes about
/// 200 bytes and not 3,300.
///
/// A write that a dying phone cut off spoils the line it was writing and no other (STRAP-055): the next
/// write starts on a new line, and a line without its end is not read.
public struct RawHistoryArchive {
    /// The first file for frames this version cannot read, under `<AppSupport>/com.noopapp.noop/` or a strap's folder.
    public static let fileName = "rejected_history.jsonl"
    /// Folder beside it for the records whose time cannot be right.
    public static let undatedDirectoryName = "undated_history"
    /// Folder beside it for the high-rate records.
    public static let highRateDirectoryName = "high_rate"

    /// How much one strap's archive may hold, and what that is counted against.
    public struct Limits: Sendable {
        /// A new file is started when the newest one has reached this size, so that no file is too long to be read
        /// back at once.
        public var fileBytes = 8 * 1024 * 1024
        /// Up to this size the archive only needs a disk that takes the write. By our estimate that is twice what a
        /// full strap can hand over.
        public var ownBytes = 256 * 1024 * 1024
        /// What the high-rate records may take beside that, about 16 hours of them. Only whole files give way, and never the newest.
        public var highRateBytes = 256 * 1024 * 1024
        /// Above `ownBytes` it is counted against what the phone has left, and this much of that is left free. Android
        /// itself warns of low storage at 500 MB.
        public var spareBytes = 500 * 1024 * 1024
        /// The bytes that are free where the archive stands; nil when the system does not say. Then a write is tried.
        public var freeBytes: @Sendable (URL) -> Int? = { folder in
            let attributes = try? FileManager.default.attributesOfFileSystem(forPath: folder.path)
            return (attributes?[.systemFreeSize] as? NSNumber)?.intValue
        }
        public init() {}
    }

    /// There is no room, so nothing was written. The strap must not be told: it keeps the records.
    public struct Full: Error { public init() {} }

    /// First byte of a record's PAYLOAD region — everything past the record header, ending at the 4-byte
    /// CRC32 trailer. 21 on WHOOP 5/MG (magic @0, seq @11, unix ts @15–18, a constant @19–20), and 17 on
    /// WHOOP 4: the same +4 that shifts the type byte 4→8 and the version byte 5→9, because the puffin
    /// envelope is 4 bytes longer. Starting AFTER the header is load-bearing — a region that included the
    /// non-zero seq/timestamp bytes would never test as all-zero.
    public static func payloadStart(_ family: DeviceFamily) -> Int { family == .whoop5 ? 21 : 17 }

    /// Bytes of the CRC32 trailer excluded from the payload region.
    public static let crcTrailerBytes = 4

    /// A payload region shorter than this is not judged at all (`hasZeroPayload` returns false): written as
    /// it is, it takes no more room.
    public static let minPayloadBytesToJudge = 32

    /// True when EVERY byte of the frame's payload region is zero, so that the region is its length and nothing else.
    public static func hasZeroPayload(_ frame: [UInt8], family: DeviceFamily) -> Bool {
        let start = payloadStart(family)
        let end = frame.count - crcTrailerBytes
        guard end - start >= minPayloadBytesToJudge else { return false }
        for i in start..<end where frame[i] != 0 { return false }
        return true
    }

    /// Outcome of an archive attempt.
    public enum Result {
        /// Every frame is on the disk (fsynced). `count` is how many of them this version cannot read. The
        /// ones kept for their time alone are not in it: the caller reports `count` as "could not be decoded".
        case written(count: Int)
        /// Never returned. A caller that switches over it tells the strap all the same, so an archive without room
        /// says `failed`. Goes when iOS has moved to `Backfiller.init(archives:)`.
        case capReached(count: Int)
        /// It is not on the disk: the write failed, or there is no room. The caller must NOT ack — hold the cursor so
        /// the strap re-sends the chunk (no data loss either way).
        case failed
    }

    private let directory: URL
    /// The folder that was there before any archive. Every one below it may have been made by a write of this archive.
    private let root: URL
    private let limits: Limits
    /// The opt-in HR-from-PPG sub-lag interpolation switch the app passes; off by default.
    private let subLagInterp: () -> Bool

    /// Default location: `<AppSupport>/com.noopapp.noop/`, created on demand. Overridable for tests. Without `root` only
    /// `directory` itself is taken to be new.
    public init(directory: URL? = nil, root: URL? = nil, limits: Limits = Limits(),
                subLagInterp: @escaping () -> Bool = { false }) {
        self.subLagInterp = subLagInterp
        let own = directory ?? RawHistoryArchives.appRoot
        self.directory = own
        self.root = (root ?? own.deletingLastPathComponent()).standardizedFileURL
        self.limits = limits
        #if os(iOS)
        // Migrate an archive created by an older build while launch is normally foreground/unlocked.
        // The write path repeats this before every append so a first background write is covered too.
        try? prepareStorageForBackgroundAccess()
        #endif
    }

    /// The first file for frames this version cannot read (does not create anything).
    public var fileURL: URL { directory.appendingPathComponent(RawHistoryArchive.fileName) }

    /// `keep` for a caller that only wants a yes or a no.
    public func archive(_ frames: [[UInt8]], trim: UInt32, family: DeviceFamily) -> Result {
        guard let unreadable = try? keep(frames, trim: trim, family: family, clock: nil) else { return .failed }
        return .written(count: unreadable)
    }

    /// Durably keeps `frames`, one JSONL line each, and returns how many of them this version cannot read. When it
    /// returns, all of them are on the disk; when it throws, the caller must not tell the strap. It throws `Full` when
    /// there is no room for them. The caller passes the frames of a history block that became no row; whole records are
    /// here for their time alone and go to `undated_history/`, everything else to `rejected_history.jsonl`.
    ///
    /// `trim` and `family` tag each line so the corpus is replayable. `clock` is what the strap was read by
    /// (`Backfiller.clockRef`), nil when it has not said; a guess is not written down.
    ///
    /// A frame that already stands at the end of its store is not written a second time. While history
    /// acknowledgement is off the strap hands over the same oldest block at every sync.
    @discardableResult
    public func keep(_ frames: [[UInt8]], trim: UInt32, family: DeviceFamily, clock: ClockRef?) throws -> Int {
        guard !frames.isEmpty else { return 0 }
        // Ensure the directory exists AND (on iOS) carries after-first-unlock protection before the reads
        // below, so a locked background wake can read the existing archive rather than failing the mandatory
        // pre-ack write.
        try prepareStorageForBackgroundAccess()
        let answered = clock?.source == .strapAnswer ? clock : nil
        var byStore: [Store: [[UInt8]]] = [:]
        for frame in frames {
            byStore[isReadableHistoryFrame(frame, family: family) ? .undated : .unreadable, default: []].append(frame)
        }
        var held = 0, incoming = 0
        var writes: [(lines: [String], store: Store, files: [File])] = []
        for store in [Store.undated, .unreadable] {
            let files = try self.files(of: store)
            held += files.reduce(0) { $0 + Self.size(of: $1.url) }
            guard let frames = byStore[store] else { continue }
            let lines = Self.newLines(frames, trim: trim, family: family, clock: answered, after: files.last?.url)
            incoming += Self.bytes(lines)
            writes.append((lines: lines, store: store, files: files))
        }
        guard hasRoom(for: incoming, beside: held) else { throw Full() }
        for write in writes { try append(write.lines, to: write.store, after: write.files.last) }
        return byStore[.unreadable]?.count ?? 0
    }

    /// Durably keeps intact high-rate records apart from everything else, and returns how many older ones gave way. When it returns,
    /// all of `frames` are on the disk; when it throws, the caller must not tell the strap. A block that comes again is not written
    /// a second time.
    @discardableResult
    public func keepHighRate(_ frames: [[UInt8]], trim: UInt32, clock: ClockRef?) throws -> Int {
        guard !frames.isEmpty else { return 0 }
        try prepareStorageForBackgroundAccess()
        let newest = try files(of: .highRate).last
        let lines = Self.newLines(frames, trim: trim, family: .whoop5, clock: clock?.source == .strapAnswer ? clock : nil,
                                  after: newest?.url, inBase64: true)
        try append(lines, to: .highRate, after: newest)
        // Afterwards, so that nothing goes for a write that then fails. A file that cannot be removed goes with the next block.
        var files = try? self.files(of: .highRate), gone = 0
        var held = files?.reduce(0) { $0 + Self.size(of: $1.url) } ?? 0
        while held > limits.highRateBytes, let oldest = files?.first, (files?.count ?? 0) > 1 {
            let bytes = Self.size(of: oldest.url), records = (try? Self.lines(of: oldest.url).count) ?? 0
            guard (try? FileManager.default.removeItem(at: oldest.url)) != nil else { break }
            files?.removeFirst()
            held -= bytes
            gone += records
        }
        return gone
    }

    /// The files of `high_rate/`, oldest first. Read them one at a time with `records(in:)`.
    public func highRateFiles() throws -> [URL] { try files(of: .highRate).map(\.url) }

    private func hasRoom(for incoming: Int, beside held: Int) -> Bool {
        if incoming == 0 || held + incoming <= limits.ownBytes { return true }
        guard let free = limits.freeBytes(directory) else { return true }
        return free - incoming >= limits.spareBytes
    }

    // MARK: - Its files

    private enum Store { case undated, unreadable, highRate }
    private typealias File = (number: Int, url: URL)

    private func folder(of store: Store) -> URL {
        switch store {
        case .undated: return directory.appendingPathComponent(Self.undatedDirectoryName, isDirectory: true)
        case .highRate: return directory.appendingPathComponent(Self.highRateDirectoryName, isDirectory: true)
        case .unreadable: return directory
        }
    }

    private static func name(of number: Int, in store: Store) -> String {
        switch store {
        case .undated: return String(format: "undated-%06d.jsonl", number)
        case .highRate: return String(format: "high_rate-%06d.jsonl", number)
        // The first one has the name that every build has read and written so far.
        case .unreadable: return number == 1 ? fileName : String(format: "rejected_history-%06d.jsonl", number)
        }
    }

    private static func number(of name: String, in store: Store) -> Int? {
        if store == .unreadable, name == fileName { return 1 }
        let prefix = store == .undated ? "undated-" : store == .highRate ? "high_rate-" : "rejected_history-", suffix = ".jsonl"
        guard name.hasPrefix(prefix), name.hasSuffix(suffix) else { return nil }
        return Int(name.dropFirst(prefix.count).dropLast(suffix.count))
    }

    /// The files of one store, oldest first. None when it was never written; throws when its folder is there and cannot
    /// be read, which is not the same.
    private func files(of store: Store) throws -> [File] {
        let folder = self.folder(of: store)
        guard FileManager.default.fileExists(atPath: folder.path) else { return [] }
        return try FileManager.default.contentsOfDirectory(atPath: folder.path)
            .compactMap { name -> File? in
                Self.number(of: name, in: store).map { (number: $0, url: folder.appendingPathComponent(name)) }
            }
            .sorted { $0.number < $1.number }
    }

    /// The newest file grows until it has reached `fileBytes`. Then a new one is started.
    private func append(_ lines: [String], to store: Store, after newest: File?) throws {
        if let newest, lines.isEmpty || Self.size(of: newest.url) < limits.fileBytes {
            return try appendDurably(lines, to: newest.url)
        }
        let folder = self.folder(of: store)
        if !FileManager.default.fileExists(atPath: folder.path) {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            protect(folder)
        }
        try appendDurably(lines, to: folder.appendingPathComponent(Self.name(of: (newest?.number ?? 0) + 1, in: store)))
    }

    /// The files of `undated_history/`, oldest first. Read them one at a time with `records(in:)`.
    public func undatedFiles() throws -> [URL] { try files(of: .undated).map(\.url) }

    /// The files of frames this version cannot read, oldest first.
    public func unreadableFiles() throws -> [URL] { try files(of: .unreadable).map(\.url) }

    /// The JSONL lines for `frames`, without the ones that already stand at the end of `file`. A line without the
    /// strap's clock does not count when there is a clock now: the second line has the evidence that the first lacks.
    private static func newLines(_ frames: [[UInt8]], trim: UInt32, family: DeviceFamily, clock: ClockRef?,
                                 after file: URL?, inBase64: Bool = false) -> [String] {
        let capturedAtMs = Date().timeIntervalSince1970 * 1000
        let pair = clock.map { "\"clockDevice\":\($0.device),\"clockWall\":\($0.wall)," } ?? ""
        // Fast encoder: one line per REJECTED frame, which on an unmapped-layout strap is every
        // frame of every chunk. Hand-built JSON: the only dynamic text is hex (always [0-9a-f]) so no
        // escaping is needed, and this avoids a JSONEncoder allocation per frame on the offload hot path.
        let lines = frames.map { frame -> (hex: String, text: String) in
            let hex = frame.hexLower
            var bytes = inBase64 ? "\"frame64\":\"\(Data(frame).base64EncodedString())\"" : "\"frameHex\":\"\(hex)\""
            if hasZeroPayload(frame, family: family) {
                let head = payloadStart(family)
                bytes = "\"headHex\":\"\(hex.prefix(2 * head))\",\"zeroBytes\":\(frame.count - crcTrailerBytes - head),"
                    + "\"tailHex\":\"\(hex.suffix(2 * crcTrailerBytes))\""
            }
            return (hex, "{\"capturedAtMs\":\(capturedAtMs),\"trim\":\(Int(trim)),\(pair)"
                + "\"family\":\"\(family.rawValue)\",\(bytes)}\n")
        }
        guard let file, let first = lines.first else { return lines.map(\.text) }
        // The same frames take the same room, but for the clock and a few digits of the time and the cursor.
        let written = lastFrames(of: file, bytes: bytes(lines.map(\.text)) + 96 * lines.count + first.text.utf8.count,
                                 withClock: clock != nil)
        return lines.filter { !written.contains($0.hex) }.map(\.text)
    }

    /// The frames, as hex, on the whole lines within the last `bytes` of `file`. Nothing when there is none. With
    /// `withClock` only the lines that have the strap's clock.
    private static func lastFrames(of file: URL, bytes: Int, withClock: Bool) -> Set<String> {
        guard let handle = try? FileHandle(forReadingFrom: file) else { return [] }
        defer { try? handle.close() }
        guard let end = try? handle.seekToEnd(),
              (try? handle.seek(toOffset: end > UInt64(bytes) ? end - UInt64(bytes) : 0)) != nil,
              let tail = try? handle.read(upToCount: bytes) else { return [] }
        return Set(tail.split(separator: 0x0A).compactMap { line in
            guard let found = fields(String(decoding: line, as: UTF8.self)), !withClock || found.clock != nil
            else { return nil }
            return found.hex
        })
    }

    private static func bytes(_ lines: [String]) -> Int { lines.reduce(0) { $0 + $1.utf8.count } }

    private static func size(of file: URL) -> Int {
        ((try? FileManager.default.attributesOfItem(atPath: file.path))?[.size] as? Int) ?? 0
    }

    /// Adds whole lines to `file` and returns only when they are on the disk: the strap may free its own copy
    /// right after this. With no lines it does the same for what stands there already, which an earlier call may
    /// have written and then failed to sync.
    private func appendDurably(_ lines: [String], to file: URL) throws {
        let isNew = !FileManager.default.fileExists(atPath: file.path)
        if isNew {
            guard FileManager.default.createFile(atPath: file.path, contents: nil) else {
                throw CocoaError(.fileWriteUnknown)
            }
            protect(file)
        }
        let handle = try FileHandle(forUpdating: file)
        defer { try? handle.close() }
        var data = Data()
        // A phone that died in the middle of a write leaves half a line. Written straight behind it, the first
        // record of this batch would join that half line and neither could be read (STRAP-055).
        let end = try handle.seekToEnd()
        if end > 0 {
            try handle.seek(toOffset: end - 1)
            if try handle.read(upToCount: 1) != Data([0x0A]) { data.append(0x0A) }
            try handle.seekToEnd()
        }
        data.append(contentsOf: lines.joined().utf8)
        try handle.write(contentsOf: data)
        try Self.flush(handle.fileDescriptor)   // durable BEFORE the ack — the point of the archive
        if isNew || lines.isEmpty { try flushFolders(of: file) }
    }

    /// Returns when what was written is on the disk. On Apple's systems a plain sync leaves it in the drive's
    /// own cache, which is lost when the phone dies.
    private static func flush(_ descriptor: Int32) throws {
        #if canImport(Darwin)
        if fcntl(descriptor, F_FULLFSYNC) == 0 { return }
        #endif
        guard fsync(descriptor) == 0 else { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
    }

    /// A new file is found again after a power cut only when every folder on the way to it is on the disk as well. All of
    /// them are flushed, also those that stood there already: the write that made one may have died before it came here.
    private func flushFolders(of file: URL) throws {
        var folder = file.deletingLastPathComponent().standardizedFileURL
        while true {
            let descriptor = open(folder.path, O_RDONLY)
            guard descriptor >= 0 else { throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno)) }
            defer { _ = close(descriptor) }
            try Self.flush(descriptor)
            guard folder.path != root.path, folder.path.hasPrefix(root.path) else { return }
            folder.deleteLastPathComponent()
        }
    }

    /// Make the reject archive readable after the first unlock, matching the primary SQLite store's policy
    /// in `StorePaths`. Background BLE can be woken while the phone is locked; the iOS default (complete)
    /// protection would otherwise make this mandatory pre-ack write fail and force the strap to resend the
    /// same history chunk. Applied to the directory (future files inherit it) and any archive left by an
    /// older build. Non-iOS platforms only need the directory created — protection classes don't apply.
    private func prepareStorageForBackgroundAccess() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        protect(directory)
        protect(fileURL)
    }

    /// Best-effort — the directory policy is the durable guarantee; a new file gets its own as well.
    private func protect(_ url: URL) {
        #if os(iOS)
        try? FileManager.default.setAttributes(
            [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: url.path)
        #endif
    }

    /// One archived line as it is read back.
    public struct Record: Equatable, Sendable {
        public let frame: [UInt8]
        public let family: DeviceFamily
        /// When the phone read it from the strap, in unix seconds; nil when the line does not say.
        public let readAtSec: Int?
        /// What the strap said its clock was at that sync; nil when it had not said, or an older build wrote the line.
        public let clock: ClockRef?
    }

    /// The frame bytes + family of one archived JSONL line, or `nil` if the line is malformed.
    /// Hand-parsed to match the hand-built writer. Twin of the Android `RawHistoryArchive.parseArchiveLine`, which
    /// reads no line with `headHex`: the core writes those, and only into its own folders.
    public static func parseArchiveLine<S: StringProtocol>(_ line: S) -> (frame: [UInt8], family: DeviceFamily)? {
        record(String(line)).map { ($0.frame, $0.family) }
    }

    private static func record(_ line: String) -> Record? {
        guard let found = fields(line), let family = DeviceFamily(rawValue: found.family),
              let frame = Self.frame(hex: found.hex) else { return nil }
        return Record(frame: frame, family: family,
                      readAtSec: found.readAtMs.flatMap { Int(exactly: ($0 / 1000).rounded(.down)) }, clock: found.clock)
    }

    /// The bytes of a frame written as hex, or nil when it is not hex.
    public static func frame(hex: String) -> [UInt8]? {
        guard hex.count % 2 == 0 else { return nil }
        var bytes = [UInt8](); bytes.reserveCapacity(hex.count / 2); var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2)
            guard let b = UInt8(hex[i..<j], radix: 16) else { return nil }
            bytes.append(b); i = j
        }
        return bytes
    }

    /// The text fields of the LAST object on a line. A build before 23 December 2026 wrote straight behind a
    /// half line, so the first record after a cut-off write shares its line; it is whole and can be read. A
    /// value without its closing quote is a cut-off one, and is no value.
    private static func fields(_ line: String) -> (family: String, hex: String, readAtMs: Double?, clock: ClockRef?)? {
        guard let start = line.lastIndex(of: "{") else { return nil }
        let object = line[start...]
        func text(_ key: String) -> String? {
            guard let open = object.range(of: "\"\(key)\":\""),
                  let close = object[open.upperBound...].firstIndex(of: "\"") else { return nil }
            return String(object[open.upperBound..<close])
        }
        // The numbers stand before `frameHex` or `frame64`, which is thousands of signs long and is not looked through for them.
        let short = (object.range(of: "\"frameHex\"") ?? object.range(of: "\"frame64\"")).map { object[..<$0.lowerBound] } ?? object
        func number(_ key: String) -> Substring? {
            short.range(of: "\"\(key)\":").map { short[$0.upperBound...].prefix { $0 != "," } }
        }
        func whole(_ key: String) -> Int? { number(key).flatMap { Int($0) } }
        var hex = text("frameHex") ?? text("frame64").flatMap { Data(base64Encoded: $0) }.map { [UInt8]($0).hexLower }
        if hex == nil, let head = text("headHex"), let tail = text("tailHex"), let zeros = whole("zeroBytes"),
           (0...Int(UInt16.max)).contains(zeros) {
            hex = head + String(repeating: "00", count: zeros) + tail
        }
        guard let family = text("family"), let hex else { return nil }
        var clock: ClockRef?
        if let device = whole("clockDevice"), let wall = whole("clockWall") { clock = ClockRef(device: device, wall: wall) }
        return (family, hex, number("capturedAtMs").flatMap { Double($0) }, clock)
    }

    /// The lines of `file`, without their line ends. Empty when there is no file; throws when there is one and
    /// it cannot be read. Read as bytes, so that one damaged line does not make every other line unreadable.
    private static func lines(of file: URL) throws -> [String] {
        guard FileManager.default.fileExists(atPath: file.path) else { return [] }
        return try Data(contentsOf: file).split(separator: 0x0A).map { String(decoding: $0, as: UTF8.self) }
    }

    /// Every record of one archive file, oldest first. Lines that cannot be read are skipped. Throws when the
    /// file is there and cannot be read, which is not the same as an empty one.
    public static func records(in file: URL) throws -> [Record] {
        try lines(of: file).compactMap(record)
    }

    /// Every frame this version could not read when it came, with its strap family, oldest first. Malformed lines are
    /// skipped; an archive that is absent or empty yields []. The records kept for their time alone are not here: see
    /// `undatedFiles`.
    public func readAll() -> [(frame: [UInt8], family: DeviceFamily)] {
        ((try? unreadableFiles().flatMap { try Self.records(in: $0) }) ?? []).map { ($0.frame, $0.family) }
    }

    /// Every frame that stands in this archive, whatever it is kept for, by its `mark`. It reads all of the files, so ask
    /// once for many frames. Throws when one of them cannot be read.
    public func marks() throws -> Set<Int> {
        var marks = Set<Int>()
        for file in try undatedFiles() + unreadableFiles() {
            for record in try Self.records(in: file) { marks.insert(Self.mark(record.frame)) }
        }
        return marks
    }

    /// Tells a frame from any other for as long as the app runs. Not for a file: it is another one after a restart.
    public static func mark(_ frame: [UInt8]) -> Int { frame.hashValue }

    /// Re-decode every archived frame through the CURRENT decoder and insert whatever now decodes.
    /// The strap freed these records when they were acked, so this archive is the ONLY way banked
    /// history backfills after a newly-landed layout (e.g. WHOOP 4.0 v25). Idempotent: offloaded rows
    /// dedupe by (deviceId, ts), so a re-run can't double-insert. Returns rows recovered (for logging).
    /// Throws if a store insert fails or the file cannot be read — the caller MUST NOT advance the replay
    /// gate in that case, or these records (whose only surviving copy is this archive) would never be
    /// retried. (#152)
    @discardableResult
    public func replay(into store: BackfillStoreWriting, deviceId: String) async throws -> Int {
        let times = try await StrapTimes.of(deviceId, in: store)
        var rows = 0
        for file in try unreadableFiles() { rows += try await replay(file, into: store, deviceId: deviceId, by: times) }
        return try await rows + dateUndated(into: store, deviceId: deviceId)
    }

    // MARK: - Records without a day

    /// The row of the store that says what the last look at the undated records rested on (`grounds`). It is in the store and not
    /// beside the files, so a store that was put back from a backup gets the records again that it does not have.
    private var lookedAt: String { "undated_looked_at:\(directory.lastPathComponent)" }

    /// A number that is another one when a look can find more: the rule, the files, the clock's answers, and whether there is one since
    /// the last record was kept.
    private static func grounds(_ files: [File], _ times: StrapTimes) -> Int {
        let newest = files.compactMap { try? FileManager.default.attributesOfItem(atPath: $0.url.path)[.modificationDate] as? Date }.max()
        let isHeard = times.isHeard(since: Int(newest?.timeIntervalSince1970 ?? 0))
        let all = "1|\(files.reduce(0) { $0 + size(of: $1.url) })|\(isHeard)|\(times.grounds)"
        let sum = all.utf8.reduce(UInt64(0xCBF2_9CE4_8422_2325)) { ($0 ^ UInt64($1)) &* 0x100_0000_01B3 }
        return Int(truncatingIfNeeded: sum)
    }

    /// Stores the records without a day that have one now, by what the strap's clock has said before and since
    /// (`StrapTimes.clocks(ofKept:)`), and returns how many were new. They stay in the archive: nothing in it is ever removed. Twice
    /// it stores nothing twice.
    ///
    /// Only for records whose second can be no time. One that lies outside of what the strap says it holds has a date of its own
    /// that nobody can check, and stays without.
    @discardableResult
    public func dateUndated(into store: BackfillStoreWriting, deviceId: String) async throws -> Int {
        let files = try self.files(of: .undated)
        guard !files.isEmpty else { return 0 }
        let known = try await StrapTimes.of(deviceId, in: store), grounds = Self.grounds(files, known)
        guard try await store.cursor(lookedAt) != grounds else { return 0 }

        // `places` counts the lines of all files.
        var kept: [StrapTimes.Kept] = [], places: [Int] = [], lines = 0
        var seen = Set<Int>(), said = Set<StrapTimes.Reading>()
        for file in files {
            for record in try Self.records(in: file.url) {
                defer { lines += 1 }
                if let clock = record.clock.flatMap({ StrapTimes.Reading($0) }) { said.insert(clock) }
                let frame = parseFrame(record.frame, family: record.family)
                guard seen.insert(Self.mark(record.frame)).inserted, let sec = strapSecond(of: frame), let readAt = record.readAtSec,
                      !isPlausibleHistoricalUnix(sec, wallNow: readAt) else { continue }
                kept.append(StrapTimes.Kept(sec: sec, readAt: readAt, isEvent: frame.typeName == "EVENT"))
                places.append(lines)
            }
        }
        // A line has the answer of its own sync, also from before the core kept them all.
        let times = known.hearing(Array(said)).known(at: Int(Date().timeIntervalSince1970))
        let clocks = Dictionary(zip(places, times.clocks(ofKept: kept)).compactMap { place, clock in clock.map { (place, $0) } },
                                uniquingKeysWith: { first, _ in first })

        var rows = 0, start = 0
        for file in files where !clocks.isEmpty {
            let records = try Self.records(in: file.url)
            let byClock = Dictionary(grouping: records.indices.filter { clocks[start + $0] != nil }, by: { clocks[start + $0] })
            for (clock, wanted) in byClock {
                guard let clock else { continue }
                rows += try await insert(wanted.map { records[$0] }, into: store, deviceId: deviceId, by: clock)
            }
            start += records.count
        }
        // After the rows and in the same store, so wherever it stands they do too.
        try await store.setCursor(lookedAt, grounds)
        return rows
    }

    /// The records of one line after another that came in one write: the same block, read by the same clock.
    private struct Written: Equatable { let family: DeviceFamily, clock: ClockRef?, readAtSec: Int? }

    private func replay(_ file: URL, into store: BackfillStoreWriting, deviceId: String, by times: StrapTimes) async throws -> Int {
        try await insert(try Self.records(in: file), into: store, deviceId: deviceId, by: times)
    }

    /// The row of the store that says when rows came out of an archive that no pass has scored yet (`RawHistoryArchives.unscored`). 0
    /// when there are none.
    static let unscoredCursor = "archived_rows_unscored"

    private func insert(_ archived: [Record], into store: BackfillStoreWriting, deviceId: String,
                       by times: StrapTimes) async throws -> Int {
        // Before the rows. They are new only once, and an app that ends in between would never score their days.
        let noted = try await store.cursor(Self.unscoredCursor) ?? 0
        try await store.setCursor(Self.unscoredCursor, max(Int(Date().timeIntervalSince1970), noted + 1))
        var rows = 0, new = 0, start = 0
        func written(_ index: Int) -> Written {
            Written(family: archived[index].family, clock: archived[index].clock, readAtSec: archived[index].readAtSec)
        }
        while start < archived.count {
            let batch = written(start)
            let end = archived[start...].indices.first { written($0) != batch } ?? archived.count
            // By the rules of a sync, at the time of that sync: what the strap said about its clock moves a record, and
            // no record is younger than the sync that brought it.
            let block = HistoryBlock(archived[start..<end].map(\.frame), family: batch.family,
                                     clock: batch.clock ?? .unread(at: batch.readAtSec ?? 0), oldestUnix: nil,
                                     newestUnix: nil, nowUnix: batch.readAtSec, strapTimes: times, subLagInterp: subLagInterp())
            // Count rows ACTUALLY inserted, not decoded: under the per-app-version gate the archive
            // replays every release, and dedupe makes those re-runs insert 0 — counting decoded rows
            // would log a false "retro-decoded N" success on every update. (#152)
            let stored = try await store.insert(block.decoded, deviceId: deviceId, clock: .strapClockRaw)
            rows += stored.gravity
            new += stored.hr + stored.rr + stored.events + stored.battery + stored.spo2 + stored.skinTemp + stored.resp + stored.gravity
            start = end
        }
        if new == 0 { try await store.setCursor(Self.unscoredCursor, noted) }
        return rows
    }
}
