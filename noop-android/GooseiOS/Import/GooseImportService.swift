import Foundation
import GooseBiohack
import StrandCore
import StrandImport
import WhoopStore
import ZIPFoundation

enum GooseImportService {
    enum Failure: LocalizedError {
        case unsupported, invalid, oversized, conflicting

        var errorDescription: String? {
            switch self {
            case .unsupported: "Choose a WHOOP export, an Apple Health export, a vault, or a complete Goose backup."
            case .invalid: "The export is incomplete or contains unreadable records."
            case .oversized: "The export is too large to import."
            case .conflicting: "The export contains conflicting records or members."
            }
        }
    }

    enum Input {
        case whoop(URL, ImportSummary)
        case apple(AppleHealthImportResult)
        case backup
        /// The dose journal as JSON, from either phone (`SqliteBiohackStore.exportVault`).
        case vault(String)
    }

    private static let csvLimit = 256 << 20
    private static let archiveLimit = 6 << 30

    static func scratch(in root: URL) throws -> URL {
        var url = root.appendingPathComponent("goose-import-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700,
                                                             .protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do { try url.setResourceValues(values) }
        catch {
            try? FileManager.default.removeItem(at: url)
            throw error
        }
        return url
    }

    static func stage(_ source: URL, in scratch: URL) throws -> URL {
        let acquired = source.startAccessingSecurityScopedResource()
        defer { if acquired { source.stopAccessingSecurityScopedResource() } }
        let reader = NSFileCoordinator()
        var coordinationError: NSError?
        var result: Result<URL, Error> = .failure(Failure.invalid)
        reader.coordinate(readingItemAt: source, options: [], error: &coordinationError) { url in
            result = Result {
                let values = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .isSymbolicLinkKey])
                guard values.isRegularFile == true, values.isSymbolicLink != true,
                      let size = values.fileSize, size > 0 else { throw Failure.invalid }
                guard size <= archiveLimit else { throw Failure.oversized }
                try Task.checkCancellation()
                let input = scratch.appendingPathComponent("input", isDirectory: true)
                try FileManager.default.createDirectory(at: input, withIntermediateDirectories: false)
                let copy = input.appendingPathComponent(source.lastPathComponent)
                try FileManager.default.copyItem(at: url, to: copy)
                return copy
            }
        }
        if let coordinationError { throw coordinationError }
        return try result.get()
    }

    static func preflight(_ url: URL, in scratch: URL) throws -> Input {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let head = try file.read(upToCount: 4096) ?? Data()
        if head.starts(with: [0x50, 0x4b]) {
            let zip = try Archive(url: url, accessMode: .read)
            let entries = try NoopBakArchive.checkedEntries(in: zip, at: url)
            let names = entries.map { ($0.path as NSString).lastPathComponent.lowercased() }
            if names.contains(NoopBakArchive.coreEntry) || names.contains(NoopBakArchive.journalEntry)
                || url.pathExtension.lowercased() == "noopbak" {
                return .backup
            }
            let xmlIndices = names.indices.filter { names[$0] == "export.xml" }
            guard xmlIndices.count <= 1 else { throw Failure.conflicting }
            let apple = !xmlIndices.isEmpty
            let probeDirectory = scratch.appendingPathComponent("csv-header", isDirectory: true)
            if apple { try FileManager.default.createDirectory(at: probeDirectory, withIntermediateDirectories: false) }
            let folder = scratch.appendingPathComponent("members", isDirectory: true)
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
            var csvs: [URL] = []
            var total: UInt64 = 0
            var paths: Set<String> = []
            for (index, entry) in entries.enumerated() {
                try Task.checkCancellation()
                guard paths.insert(entry.path.lowercased()).inserted else { throw Failure.conflicting }
                if entry.type == .directory { continue }
                guard entry.type == .file else { throw Failure.invalid }
                let isCSV = names[index].hasSuffix(".csv")
                let selected = apple ? xmlIndices.contains(index) : isCSV
                let limit = UInt64(!apple && selected ? csvLimit : archiveLimit)
                guard entry.uncompressedSize <= limit, UInt64(archiveLimit) - total >= entry.uncompressedSize else {
                    throw Failure.oversized
                }
                total += entry.uncompressedSize
                let destination = folder.appendingPathComponent(names[index])
                var out: FileHandle?
                if selected {
                    guard !FileManager.default.fileExists(atPath: destination.path),
                          FileManager.default.createFile(atPath: destination.path, contents: nil) else {
                        throw Failure.conflicting
                    }
                    out = try FileHandle(forWritingTo: destination)
                }
                defer { try? out?.close() }
                var written: UInt64 = 0
                var header = CSVHeaderProbe()
                let crc = try zip.extract(entry, skipCRC32: false) { data in
                    try Task.checkCancellation()
                    guard UInt64(data.count) <= entry.uncompressedSize - written else { throw Failure.invalid }
                    written += UInt64(data.count)
                    try out?.write(contentsOf: data)
                    if apple && isCSV { try header.append(data) }
                }
                guard written == entry.uncompressedSize, crc == entry.checksum else { throw Failure.invalid }
                if apple && isCSV,
                   try isWhoopCSV(header.record(), named: names[index], in: probeDirectory) { throw Failure.conflicting }
                if selected && !apple { csvs.append(destination) }
            }
            if apple { return try appleInput(folder.appendingPathComponent("export.xml")) }
            return try whoopInput(csvs, folder: folder)
        }

        if url.pathExtension.lowercased() == "noopbak" || head.starts(with: Data("SQLite format 3".utf8)) {
            return .backup
        }
        let prefix = String(decoding: head, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        if prefix.hasPrefix("<") || prefix.hasPrefix("\u{FEFF}<") || url.pathExtension.lowercased() == "xml" {
            return try appleInput(url)
        }
        if prefix.hasPrefix("{") {
            guard try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0 <= csvLimit else { throw Failure.oversized }
            let rawData = try Data(contentsOf: url)
            guard let json = String(data: rawData, encoding: .utf8) else { throw Failure.invalid }
            return try classifyJSONInput(json, rawData: rawData)
        }
        guard url.pathExtension.lowercased() == "csv" else { throw Failure.unsupported }
        return try whoopInput([url], folder: url)
    }

    /// Classifies JSON files before opening or mutating any store (`DC-DUR-644`):
    /// - Unrelated valid JSON objects (such as `{"cycles":[]}` or `{}`) are rejected as `.unsupported`.
    /// - Truncated JSON or recognizable Biohack vault envelopes with bad versions, checksums, or payloads
    ///   are rejected as `.invalid` without touching either store.
    private static func classifyJSONInput(_ json: String, rawData: Data) throws -> Input {
        let parsed: Any
        do {
            parsed = try JSONSerialization.jsonObject(with: rawData)
        } catch {
            throw Failure.invalid
        }
        guard let obj = parsed as? [String: Any] else {
            throw Failure.unsupported
        }

        let isRecognizableVault: Bool
        if let rawFormat = obj["format"] {
            if let format = rawFormat as? String {
                if format.isEmpty {
                    isRecognizableVault = hasLegacyVaultMarkers(obj)
                } else if format.hasPrefix("goose-biohack-vault") {
                    isRecognizableVault = true
                } else {
                    isRecognizableVault = false
                }
            } else {
                isRecognizableVault = obj["payload"] != nil || obj["sha256"] != nil
            }
        } else {
            isRecognizableVault = hasLegacyVaultMarkers(obj)
        }

        guard isRecognizableVault else {
            throw Failure.unsupported
        }
        do {
            try BiohackVaultCodec.verifyVaultJson(json)
            return .vault(json)
        } catch {
            throw Failure.invalid
        }
    }

    private static func hasLegacyVaultMarkers(_ obj: [String: Any]) -> Bool {
        let hasPayload = obj["payload"] != nil
        let hasSha = obj["sha256"] != nil
        let hasExportedAt = obj["exportedAtMs"] != nil
        let hasSchema = obj["schemaVersion"] != nil
        return (hasPayload && hasSha)
            || (hasPayload && hasSchema && hasExportedAt)
            || (hasSha && hasSchema && hasExportedAt)
    }

    /// Keep one logical record while ZIP extraction continues through the CRC check.
    private struct CSVHeaderProbe {
        private static let limit = 64 * 1024
        private var bytes = Data()
        private var scanned = 0
        private var quoted = false
        private var finished = false

        mutating func append(_ chunk: Data) throws {
            guard !finished else { return }
            for byte in chunk {
                if !quoted && (byte == 10 || byte == 13) {
                    if !recordBytes.allSatisfy({ $0 == 32 }) {
                        finished = true
                        return
                    }
                    bytes.removeAll(keepingCapacity: true)
                } else {
                    // Escaped double quotes toggle twice, even across extraction chunks.
                    if byte == 34 { quoted.toggle() }
                    bytes.append(byte)
                }
                guard scanned < Self.limit else { throw Failure.oversized }
                scanned += 1
            }
        }

        private var recordBytes: Data.SubSequence {
            bytes.starts(with: [0xef, 0xbb, 0xbf]) ? bytes.dropFirst(3) : bytes[...]
        }

        func record() throws -> Data {
            guard !quoted else { throw Failure.invalid }
            return recordBytes.allSatisfy { $0 == 32 } ? Data() : bytes
        }
    }

    /// The loose-file importer owns filename aliases and header normalization.
    private static func isWhoopCSV(_ bytes: Data, named name: String, in directory: URL) throws -> Bool {
        let probe = directory.appendingPathComponent(name)
        defer { try? FileManager.default.removeItem(at: probe) }

        func recognized(_ record: Data) throws -> Bool {
            var header = record
            header.append(10)
            try header.write(to: probe)
            do {
                _ = try ImportCoordinator().importWhoopExport(from: probe)
                return true
            } catch ImportError.notAZipOrFolder {
                return false
            }
        }

        if try recognized(bytes) { return true }
        // StrandImport falls back to Latin-1 if any byte in the full CSV makes UTF-8 invalid.
        // An otherwise valid UTF-8 header must be unrecognized in both decodings.
        let content = bytes.starts(with: [0xef, 0xbb, 0xbf]) ? bytes.dropFirst(3) : bytes
        guard content.contains(where: { $0 >= 0x80 }) else { return false }
        let latin1 = String(data: content, encoding: .isoLatin1)
        if String(data: content, encoding: .utf8) == nil {
            guard latin1 != nil else { throw Failure.invalid }
            return false  // the first probe already used Latin-1
        }
        guard let latin1 else { return false }
        return try recognized(Data(latin1.utf8))
    }

    private static func appleInput(_ url: URL) throws -> Input {
        let result = try ImportCoordinator().importAppleHealth(from: url, retainRawSamples: false)
        guard result.summary.recordCount > 0, result.summary.skippedSpans == 0 else { throw Failure.invalid }
        return .apple(result)
    }

    private static func whoopInput(_ csvs: [URL], folder: URL) throws -> Input {
        guard !csvs.isEmpty else { throw Failure.unsupported }
        let parser = ImportCoordinator()
        var summary = ImportSummary(sourceKind: .whoopExport, recordCount: 0, earliest: nil, latest: nil, countsByCategory: [:])
        for csv in csvs {
            let size = try csv.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
            guard size <= csvLimit else { throw Failure.oversized }
            let count = try canonicalizeCSV(at: csv)
            let result = try parser.importWhoopExport(from: csv)
            let categories = result.summary.countsByCategory.filter { $0.value > 0 }
            guard categories.count == 1, let (category, parsed) = categories.first, parsed == count, parsed > 0,
                  result.cycles.allSatisfy({ $0.cycleStart != nil }),
                  result.sleeps.allSatisfy({ ($0.sleepOnset ?? .distantFuture) < ($0.wakeOnset ?? .distantPast) }),
                  result.workouts.allSatisfy({ ($0.workoutStart ?? .distantFuture) < ($0.workoutEnd ?? .distantPast) }),
                  result.journal.allSatisfy({ $0.cycleStart != nil && $0.question != nil }) else { throw Failure.invalid }
            guard summary.countsByCategory[category] == nil else { throw Failure.conflicting }
            try validateKeys(result)
            summary.countsByCategory[category] = parsed
            summary.recordCount += parsed
            summary.earliest = [summary.earliest, result.summary.earliest].compactMap { $0 }.min()
            summary.latest = [summary.latest, result.summary.latest].compactMap { $0 }.max()
        }
        return .whoop(folder, summary)
    }

    private static func validateKeys(_ result: WhoopImportResult) throws {
        func unique<Row: Equatable, Key: Hashable>(_ rows: [Row], by key: (Row) -> Key) throws {
            var indexed: [Key: Row] = [:]
            for row in rows {
                let identity = key(row)
                if let previous = indexed[identity], previous != row { throw Failure.conflicting }
                indexed[identity] = row
            }
        }
        let rounded = result.cycles.compactMap(\.restingHeartRate)
            + result.workouts.compactMap(\.avgHeartRate) + result.workouts.compactMap(\.maxHeartRate)
        guard rounded.allSatisfy({ Int(exactly: $0.rounded()) != nil }) else { throw Failure.invalid }
        try unique(result.cycles) {
            WhoopDayKeying.wakeDayKey(wake: $0.wakeOnset, end: $0.cycleEnd, start: $0.cycleStart, tzOffsetMin: $0.tzOffsetMin)
        }
        try unique(result.sleeps, by: \.sleepOnset)
        try unique(result.workouts) { [$0.workoutStart?.description ?? "", $0.activityName ?? "Workout"] }
        try unique(result.journal) { [$0.cycleStart?.description ?? "", $0.question ?? ""] }
    }

    /// Check record boundaries before calling StrandImport, whose CSV reader intentionally tolerates short rows.
    private static func canonicalizeCSV(at url: URL) throws -> Int {
        let bytes = try Data(contentsOf: url)
        var separators: [UInt8: Int] = [44: 0, 59: 0, 9: 0]
        var quoted = false
        let body = bytes.starts(with: [0xef, 0xbb, 0xbf]) ? bytes.dropFirst(3) : bytes[...]
        var probe = CSVHeaderProbe()
        try probe.append(bytes)
        let headerBytes = try probe.record()
        let headerBody = headerBytes.starts(with: [0xef, 0xbb, 0xbf]) ? headerBytes.dropFirst(3) : headerBytes[...]
        for byte in headerBody {
            if byte == 34 { quoted.toggle() }
            if !quoted {
                if byte == 10 || byte == 13 { break }
                if separators[byte] != nil { separators[byte, default: 0] += 1 }
            }
        }
        let delimiter = [UInt8(44), 59, 9].reduce(UInt8(44)) { (separators[$1] ?? 0) > (separators[$0] ?? 0) ? $1 : $0 }
        var width = 0, fields = 1
        var records: [Data.SubSequence] = []
        var start = body.startIndex
        var content = false, fieldStart = true, closed = false
        quoted = false
        for index in body.indices {
            let byte = body[index]
            if byte == 34 {
                guard quoted || fieldStart || closed else { throw Failure.invalid }
                quoted.toggle()
                closed = !quoted
                fieldStart = false
                content = true
            } else if !quoted && (byte == 10 || byte == 13) {
                if content || fields > 1 {
                    if records.isEmpty { width = fields }
                    guard fields == width else { throw Failure.invalid }
                    records.append(body[start..<index])
                }
                start = index + 1
                fields = 1
                content = false
                fieldStart = true
                closed = false
            } else if !quoted && byte == delimiter {
                fields += 1
                fieldStart = true
                closed = false
            } else {
                guard !closed, byte != 0 else { throw Failure.invalid }
                content = content || byte != 32
                fieldStart = false
            }
        }
        guard !quoted else { throw Failure.invalid }
        if content || fields > 1 {
            guard records.isEmpty || fields == width else { throw Failure.invalid }
            records.append(body[start..<body.endIndex])
        }
        guard let header = records.first, records.count > 1 else { throw Failure.invalid }
        var canonical = Data(header)
        canonical.append(10)
        for row in records.dropFirst().sorted(by: { $0.lexicographicallyPrecedes($1) }) {
            canonical.append(contentsOf: row)
            canonical.append(10)
        }
        try canonical.write(to: url, options: .atomic)
        return records.count - 1
    }

    static func prepareRows(_ input: Input, into url: URL) async throws -> ImportSummary {
        let store = try await WhoopStore(path: url.path)
        defer { try? store.close() }
        switch input {
        case .whoop(let folder, let summary):
            let mapped = try await WhoopImporter.importExport(url: folder, into: store, deviceId: "my-whoop")
            guard mapped.recordCount == summary.recordCount else { throw Failure.invalid }
            // The shared mapper uses JSON objects for stage totals and workout zones.
            // Canonical key order makes equivalent source rows compare equal on retries.
            try await store.canonicalizeImportedWorkoutAndSleepJSON()
            return summary
        case .apple(let result):
            try await writeApple(result, into: store)
            return result.summary
        case .backup, .vault: // neither goes through these rows (`importFile`)
            throw Failure.unsupported
        }
    }

    private static func writeApple(_ result: AppleHealthImportResult, into store: WhoopStore) async throws {
        let deviceId = "apple-health"
        let days = AppleHealthAggregator.aggregate(result)
        func whole(_ value: Double?) -> Int? { value.flatMap { Int(exactly: $0.rounded()) } }
        _ = try await store.upsertAppleDaily(days.map {
            AppleDaily(day: $0.day, steps: whole($0.steps), activeKcal: $0.activeKcal, basalKcal: $0.basalKcal,
                       vo2max: $0.vo2max, avgHr: whole($0.avgHr), maxHr: whole($0.maxHr), walkingHr: whole($0.walkingHr),
                       weightKg: $0.weightKg)
        }, deviceId: deviceId)
        _ = try await store.upsertDailyMetrics(days.map {
            DailyMetric(day: $0.day, totalSleepMin: $0.asleepMin, efficiency: nil, deepMin: $0.deepMin, remMin: $0.remMin,
                        lightMin: $0.coreMin, disturbances: nil, restingHr: whole($0.restingHr), avgHrv: nil,
                        recovery: nil, strain: nil, exerciseCount: nil, spo2Pct: $0.spo2Pct, respRateBpm: $0.respRate,
                        steps: whole($0.steps), avgSdnn: $0.hrvSDNN)
        }, deviceId: deviceId)
        _ = try await store.upsertMetricSeries(AppleHealthAggregator.metricPoints(days).map {
            MetricPoint(day: $0.day, key: $0.key, value: $0.value)
        }, deviceId: deviceId)
        _ = try await store.upsertWorkouts(result.workouts.map {
            WorkoutRow(startTs: Int($0.start.timeIntervalSince1970), endTs: Int($0.end.timeIntervalSince1970),
                       sport: $0.activityType, source: WorkoutSource.appleHealthSource,
                       durationS: $0.durationS, energyKcal: $0.energyKcal, avgHr: whole($0.avgHr), maxHr: whole($0.maxHr),
                       strain: nil, distanceM: $0.distanceM, zonesJSON: nil, notes: nil, steps: nil)
        }, deviceId: deviceId)
    }

    /// Reuse the store's existing row mappers in scratch and delegate the atomic multi-table merge,
    /// DATA-012 collision/dismissal protection, and `analysisInputRevision` stamping to `WhoopStore`.
    static func persist(_ prepared: URL, into store: WhoopStore) async throws -> Int {
        try await store.mergePreparedImportDatabase(at: prepared)
    }
}
