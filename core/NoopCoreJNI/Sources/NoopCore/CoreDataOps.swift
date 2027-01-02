import Foundation
import StrandCore
import WhoopProtocol
import WhoopStore

/// The operations on strap data that are not part of a sync, behind `CoreCall`.
enum CoreDataOps {
    /// Blocks as they came from the strap, for example out of Android's raw copy.
    private struct ImportFrames: Decodable {
        struct Block: Decodable {
            let frames: [String]
            /// What the strap said its clock was, and the phone's time then. Without both a record keeps the time it says.
            let clockDevice: Int?, clockWall: Int?
            /// When the phone got them from the strap. No record can be younger.
            let readAtSec: Int
        }
        let deviceId: String
        let family: String
        let blocks: [Block]
    }

    private struct Imported: Encodable {
        /// The blocks that were read, and their frames.
        var blocks = 0, frames = 0
        var readRows: [String: Int] = [:], newRows: [String: Int] = [:]
        /// Set aside now, by reason.
        var leftOut = LeftOut()
        /// Set aside earlier. They were judged when they came and stand in the strap's archive, so they are not read again.
        var inArchive = 0
        /// There is no store for these yet. They are kept nowhere but in the copy.
        var highRate = 0
        /// Why it did not go on. The blocks after the first `blocks` were not read.
        var stopped: String?
    }

    /// Readings of the standard heart-rate service, as the phone got them.
    private struct StoreReadings: Decodable {
        let deviceId: String
        /// Left out for a strap that is no WHOOP.
        let family: String?
        /// True with the first readings after the strap was connected: its first word about contact is kept then.
        let connected: Bool?
        let readings: [StandardHRReading]
    }

    /// The strap's own live frames. Each one carries all that its time follows from.
    private struct StoreFrames: Decodable {
        struct Frame: Decodable {
            let hex: String
            let receivedAtSec: Int
            /// The phone's time less the strap's, by what the strap had answered on this connection when the frame came. Left
            /// out when it had not answered, or when the two agreed.
            let clockBehindSec: Int?
            /// What the standard service had said last on this connection. Left out when it had said nothing.
            let contact: StandardHRContact?
        }
        let deviceId: String
        let family: String
        /// As they came, the oldest first.
        let frames: [Frame]
    }

    private struct Stored: Encodable {
        /// What was found in them, by kind, and what of it is new in the store.
        let readRows, newRows: [String: Int]
    }

    private struct Refused: Encodable {
        let error: String
        var field: String?
    }

    private struct AskClock: Decodable {
        /// What the strap answered; left out when it did not.
        let strapClock: Int?
        let now: Int
        /// Whose clock it is. The store knows when that strap was first paired.
        let deviceId: String?
        /// When this strap was first paired, for a caller that knows better than the store.
        let firstPaired: Int?
        /// How often the strap was asked on this connection, the time at connect too.
        let timesAsked: Int?
    }

    private struct ClockAnswered: Encodable {
        let answer: String
        /// The phone's time less the strap's.
        var differenceSec: Int?
        /// With `notRead`: whether to ask the strap once more on this connection.
        var askAgain: Bool?
        /// With `askFirst`: what to show.
        var question: ClockQuestion?
    }

    private struct AskNothing: Decodable {
        let now: Int
        /// The strap's own newest record; left out when it did not say.
        let newest: Int?
        /// The strap said that it has no place in its memory to go on from (`HistorySyncAnswer.noFlashCursor`).
        let noFlashCursor: Bool
    }

    private struct ToldNothing: Encodable {
        let text: String
        /// For the strap log.
        let line: String?
    }

    /// `Backfiller.aboutNothing` for Android: what the page says when the strap keeps handing over nothing. It needs no store.
    static func aboutNothing(_ json: String) -> String {
        guard let asked = try? JSONDecoder().decode(AskNothing.self, from: Data(json.utf8)) else {
            return CoreRead.json(Refused(error: "invalidRequest"))
        }
        let told = Backfiller.aboutNothing(newestUnix: asked.newest, noFlashCursor: asked.noFlashCursor, now: asked.now)
        return CoreRead.json(ToldNothing(text: told.text, line: told.line))
    }

    /// `ClockPolicy.answer` for Android, whose paths that set the clock ask it as iOS's do: `notRead`, `leave`, `set`
    /// or `askFirst`. It answers without a store too. Then nobody knows the first pairing, so it asks the user where it
    /// could have called the clock lost.
    ///
    /// What the strap said is kept: its records are dated by all that its clock ever said (`ShadowSession.strapSaid`).
    static func clockAnswer(_ json: String, store: WhoopStore?) async -> String {
        guard let asked = try? JSONDecoder().decode(AskClock.self, from: Data(json.utf8)) else {
            return CoreRead.json(Refused(error: "invalidRequest"))
        }
        if let strap = asked.strapClock, let id = asked.deviceId, !id.isEmpty {
            await ShadowSession.strapSaid(ClockRef(device: strap, wall: asked.now), from: id)
        }
        var firstPaired = asked.firstPaired
        if firstPaired == nil, let id = asked.deviceId, let store { firstPaired = try? await store.firstPaired(id) }
        switch ClockPolicy.answer(deviceClock: asked.strapClock, wallNow: asked.now, firstPaired: firstPaired) {
        case .notRead:
            let again = ClockCorrelation.reading(nil, timesAsked: asked.timesAsked ?? 0) == .notReadYet
            return CoreRead.json(ClockAnswered(answer: "notRead", askAgain: again))
        case .leave: return CoreRead.json(ClockAnswered(answer: "leave"))
        case .set(let seconds): return CoreRead.json(ClockAnswered(answer: "set", differenceSec: seconds))
        case .askFirst(let seconds):
            return CoreRead.json(ClockAnswered(answer: "askFirst", differenceSec: seconds,
                                               question: ClockQuestion(differenceSec: seconds)))
        }
    }

    static func run(_ op: String, json: String, store: WhoopStore) async -> String {
        switch op {
        case "history.importFrames": return await importFrames(json, store: store)
        case "live.storeReadings": return await storeReadings(json, store: store)
        case "live.storeFrames": return await storeFrames(json, store: store)
        default: return CoreRead.json(Refused(error: "unknownOperation"))
        }
    }

    /// Stores live readings by the rule that the iPhone's collector goes by (`StandardHRMapping.rows`). The phone hands over
    /// each one as it came, with what the strap said about contact, and judges none. Asked for twice it stores nothing
    /// twice. When it answers with an error nothing was stored, and the phone has to ask again.
    private static func storeReadings(_ json: String, store: WhoopStore) async -> String {
        guard let asked = try? JSONDecoder().decode(StoreReadings.self, from: Data(json.utf8)),
              asked.readings.allSatisfy({ $0.recvMs > 0 }) else { return CoreRead.json(Refused(error: "invalidRequest")) }
        guard !asked.deviceId.isEmpty else { return CoreRead.json(Refused(error: "invalidRequest", field: "deviceId")) }
        let family = asked.family.flatMap(DeviceFamily.init(rawValue:))
        guard family != nil || asked.family == nil else {
            return CoreRead.json(Refused(error: "invalidRequest", field: "family"))
        }
        let readings = asked.readings.sorted { $0.recvMs < $1.recvMs }
        guard let first = readings.first, let newest = readings.last else { return CoreRead.json(Stored(readRows: [:], newRows: [:])) }
        // The strap's own live frames go another way into the store, and they do not say whether there was skin.
        if ShadowSession.activeDeviceId == asked.deviceId { ShadowSession.send(.standard(newest)) }
        var before: StandardHRContactSample?
        if asked.connected != true {
            do { before = try await store.lastStandardHRContact(deviceId: asked.deviceId, at: first.ts) } catch {
                return CoreRead.json(Refused(error: "readFailed"))
            }
        }
        let rows = StandardHRMapping.rows(of: readings, channel: StandardHRMapping.channel(family), before: before).streams
        return await keep(rows, deviceId: asked.deviceId, clock: .phoneReceipt, store: store)
    }

    /// Stores live frames by the rule of the session's collector, with the time each of them came: also every event that comes
    /// during a sync. Asked for twice it stores nothing twice, also when the frames come in other company the second time.
    private static func storeFrames(_ json: String, store: WhoopStore) async -> String {
        guard let asked = try? JSONDecoder().decode(StoreFrames.self, from: Data(json.utf8)) else {
            return CoreRead.json(Refused(error: "invalidRequest"))
        }
        guard !asked.deviceId.isEmpty else { return CoreRead.json(Refused(error: "invalidRequest", field: "deviceId")) }
        guard let family = DeviceFamily(rawValue: asked.family) else {
            return CoreRead.json(Refused(error: "invalidRequest", field: "family"))
        }
        let frames = asked.frames.compactMap { RawHistoryArchive.frame(hex: $0.hex) }
        guard frames.count == asked.frames.count else { return CoreRead.json(Refused(error: "invalidRequest", field: "frames")) }
        // Each frame is read by itself. `LiveClock.time` gives it its time, by what its own entry says and nothing else. A clock
        // that went on from frame to frame would give a reading another second after another neighbour (strap-96).
        var asTheStrapSaid = Streams(), corrected = Streams()
        for (frame, bytes) in zip(asked.frames, frames) {
            var clock = LiveClock(answered: frame.clockBehindSec)
            let rows = extractStreams([parseFrame(bytes, family: family)], receivedAt: [frame.receivedAtSec], clock: &clock,
                                      family: family, withoutSkin: SkinContact(frame.contact).hasHeart ? [] : [0])
            func add(to all: inout Streams) {
                all.hr += rows.hr
                all.rr += rows.rr
                all.events += rows.events
                all.battery += rows.battery
            }
            if clock.offset != 0 { add(to: &corrected) } else { add(to: &asTheStrapSaid) }
        }
        var readRows: [String: Int] = [:], newRows: [String: Int] = [:]
        for (rows, clock) in [(asTheStrapSaid, WriteClock.strapClockRaw), (corrected, .strapClockCorrected)] where !rows.isEmpty {
            guard let stored = await insert(rows, deviceId: asked.deviceId, clock: clock, store: store) else {
                return CoreRead.json(Refused(error: "writeFailed"))
            }
            readRows.merge(stored.readRows, uniquingKeysWith: +)
            newRows.merge(stored.newRows, uniquingKeysWith: +)
        }
        return CoreRead.json(Stored(readRows: readRows, newRows: newRows))
    }

    private static func keep(_ rows: Streams, deviceId: String, clock: WriteClock, store: WhoopStore) async -> String {
        guard let stored = await insert(rows, deviceId: deviceId, clock: clock, store: store) else {
            return CoreRead.json(Refused(error: "writeFailed"))
        }
        return CoreRead.json(stored)
    }

    /// Nil when the store refused. The phone keeps its own copy on the disk until long after this answered, so these rows are
    /// not the only copy (`Streams.isOnlyCopy`).
    private static func insert(_ rows: Streams, deviceId: String, clock: WriteClock, store: WhoopStore) async -> Stored? {
        guard let new = try? await store.insert(rows, deviceId: deviceId, clock: clock) else { return nil }
        return Stored(
            readRows: ["hr": rows.hr.count, "rr": rows.rr.count, "events": rows.events.count,
                       "battery": rows.battery.count].filter { $0.value > 0 },
            newRows: ["hr": new.hr, "rr": new.rr, "events": new.events, "battery": new.battery].filter { $0.value > 0 })
    }

    /// Reads the blocks by the rules of a sync: the rows go into the store, and what becomes no row into the strap's
    /// archive. No strap is told anything. Asked for twice it stores nothing twice: a row keeps its key, and a frame that
    /// the archive has is left where it is. The archive also knows more than the copy does. It has the records whose time
    /// the strap's own range ruled out, and that range is not in the copy.
    private static func importFrames(_ json: String, store: WhoopStore) async -> String {
        guard let asked = try? JSONDecoder().decode(ImportFrames.self, from: Data(json.utf8)) else {
            return CoreRead.json(Refused(error: "invalidRequest"))
        }
        guard !asked.deviceId.isEmpty else { return CoreRead.json(Refused(error: "invalidRequest", field: "deviceId")) }
        guard let family = DeviceFamily(rawValue: asked.family) else {
            return CoreRead.json(Refused(error: "invalidRequest", field: "family"))
        }
        let blocks = asked.blocks.map { $0.frames.compactMap(RawHistoryArchive.frame(hex:)) }
        // A block with a hole in it is refused, and all of them with it: a caller that heard "done" would let it go.
        guard zip(blocks, asked.blocks).allSatisfy({ $0.count == $1.frames.count }) else {
            return CoreRead.json(Refused(error: "invalidRequest", field: "frames"))
        }
        guard let archives = ShadowSession.archives else { return CoreRead.json(Refused(error: "noArchive")) }
        let archive = archives.archive(for: asked.deviceId)
        guard var archived = try? archive.marks() else { return CoreRead.json(Refused(error: "archiveNotRead")) }
        let times = try? await StrapTimes.of(asked.deviceId, in: store)
        var done = Imported()
        do {
            for (frames, from) in zip(blocks, asked.blocks) {
                var clock = ClockRef.unread(at: from.readAtSec)
                if let device = from.clockDevice, let wall = from.clockWall { clock = ClockRef(device: device, wall: wall) }
                let toRead = frames.filter { !archived.contains(RawHistoryArchive.mark($0)) }
                let block = HistoryBlock(toRead, family: family, clock: clock, oldestUnix: nil, newestUnix: nil,
                                         nowUnix: from.readAtSec, strapTimes: times)
                let new = try await block.keep(in: store, archive: archive, deviceId: asked.deviceId, family: family)
                archived.formUnion(block.setAside.map(RawHistoryArchive.mark))
                done.blocks += 1
                done.frames += frames.count
                done.inArchive += frames.count - toRead.count
                done.highRate += block.highRate
                done.leftOut.merge(block.leftOut)
                done.readRows.merge(block.readRows, uniquingKeysWith: +)
                done.newRows.merge(new, uniquingKeysWith: +)
            }
        } catch is RawHistoryArchive.Full {
            done.stopped = "archiveFull"
        } catch {
            done.stopped = "writeFailed"
        }
        return CoreRead.json(done)
    }
}
