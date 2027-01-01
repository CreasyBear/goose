import Foundation
import WhoopProtocol

/// Pure, testable mapping from a single standard-BLE Heart-Rate reading (0x2A37) onto the
/// datastore's `Streams` shape, so an isolated generic-strap source (`StandardHRSource` in the
/// app target) can persist its samples through the SAME `StreamStore.insert` path the WHOOP
/// pipeline uses — without duplicating the row-construction logic in the app target where it
/// can't be unit-tested.
///
/// A chest strap (Polar / Wahoo / Coospo / Garmin HRM / Amazfit Helio broadcast) only ever
/// reports HR, (optionally) R-R intervals, and its standard contact flags over 0x2A37; every other
/// stream (spo2, skin temp, resp, gravity, steps, ppgHr, battery) is left empty.
public enum StandardHRMapping {
    /// `event.kind` used for a standard BLE sensor-contact reading. The generic event table is the
    /// established durable stream for additive decoded signals, so this needs no schema migration.
    public static let contactEventKind = "STANDARD_HR_CONTACT"

    /// Should this reading record a contact event, given the last one recorded?
    ///
    /// Contact is a STATE, not a measurement: it changes when the strap goes on or comes off, a handful
    /// of times a day, while the standard 0x2A37 stream arrives at ~1 Hz. Writing one row per reading
    /// stored ~86,400 rows a day per device to say the same thing 86,390 times, into a local-first
    /// database, for a read side that reconstructs "the value at or before ts" and therefore only ever
    /// needed the changes.
    ///
    /// `previous == nil` records, so every session opens with its starting state and a reader never has
    /// to assume one. Twin of Kotlin `StandardHrMapping.shouldRecordContact`.
    public static func shouldRecordContact(previous: StandardHRContact?,
                                           current: StandardHRContact) -> Bool {
        previous != current
    }

    /// Whether a standard heart-rate reading is one, for what is stored and for what is shown live. What the word about
    /// contact is worth is `SkinContact`'s to say.
    public static func isHeartRate(_ bpm: Int, contact: StandardHRContact?) -> Bool {
        (30...220).contains(bpm) && SkinContact(contact).hasHeart
    }

    /// The lengths a beat can have, in ms. Any other is no beat.
    public static let beatMs = 250...3_000

    /// The label of the beats that this service of a WHOOP gives. Another strap's have none.
    public static func channel(_ family: DeviceFamily?) -> RRSourceChannel? {
        switch family {
        case .whoop5: .whoop5Standard
        case .whoop4: .whoop4Standard
        case nil: nil
        }
    }

    /// The rows of `readings`, which are given as they came and with the oldest first. `before` is what the store has, or
    /// will get, about contact from before them; nil when the strap has just been connected. Returns what that is now.
    ///
    /// A reading without skin contact leaves only the word about it. That word is written when it changes, and not in a
    /// second that has one already: there is one place for it per second, so the next reading says it again.
    public static func rows(of readings: [StandardHRReading], channel: RRSourceChannel?, before: StandardHRContactSample?)
        -> (streams: Streams, contact: StandardHRContactSample?) {
        var rows = Streams(), last = before
        for reading in readings {
            let ts = reading.ts
            if isHeartRate(reading.bpm, contact: reading.contact) {
                rows.hr.append(HRSample(ts: ts, bpm: reading.bpm, recvMs: reading.recvMs))
            }
            if SkinContact(reading.contact).hasHeart {
                rows.rr += RrBatchTimestamps.spread(frameTs: ts, rrMs: reading.rr.filter(beatMs.contains)).map {
                    RRInterval(ts: $0.ts, rrMs: $0.rrMs, srcChannel: channel, transport: .standardHeartRate,
                               recvMs: reading.recvMs)
                }
            }
            if let said = reading.contact, last?.ts != ts, shouldRecordContact(previous: last?.contact, current: said) {
                last = StandardHRContactSample(ts: ts, contact: said)
                rows.events.append(contactEvent(ts: ts, contact: said))
            }
        }
        return (rows, last)
    }

    static func contactEvent(ts: Int, contact: StandardHRContact) -> WhoopEvent {
        WhoopEvent(ts: ts, kind: contactEventKind, payload: ["contact": .string(contact.rawValue)])
    }

    /// What `event` says about contact; nil when it is of another kind.
    public static func contact(of event: WhoopEvent) -> StandardHRContact? {
        guard event.kind == contactEventKind, case let .string(said)? = event.payload["contact"] else { return nil }
        return StandardHRContact(rawValue: said)
    }

    /// Build a `Streams` carrying one HR sample and zero-or-more R-R intervals. A 0x2A37 notification
    /// timestamps the end of its R-R batch, so each interval is placed on the beat it describes rather
    /// than collapsing the whole batch onto one second. A reading that is no heart rate (`isHeartRate`) leaves only
    /// what it says about skin contact.
    public static func samples(fromHR hr: Int, rr: [Int], contact: StandardHRContact? = nil,
                               at ts: Int, recvMs: Int64? = nil) -> Streams {
        let events = contact.map { [contactEvent(ts: ts, contact: $0)] } ?? []
        guard isHeartRate(hr, contact: contact) else { return Streams(events: events) }
        return Streams(
            hr: [HRSample(ts: ts, bpm: hr, recvMs: recvMs)],
            rr: RrBatchTimestamps.spread(frameTs: ts, rrMs: rr).map {
                RRInterval(ts: $0.ts, rrMs: $0.rrMs, transport: .standardHeartRate, recvMs: recvMs)
            },
            events: events
        )
    }

    public static func samples(fromHR hr: Int, rr: [Int], contact: StandardHRContact? = nil,
                               atRecvMs recvMs: Int64) -> Streams {
        samples(fromHR: hr, rr: rr, contact: contact, at: Int(recvMs / 1000), recvMs: recvMs)
    }

    /// Parse a persisted `STANDARD_HR_CONTACT` `payloadJSON`. Throws on malformed JSON or a missing /
    /// unknown `contact` field so a parse failure is not the same as "no contact event".
    public static func contactSample(ts: Int, payloadJSON: String) throws -> StandardHRContactSample {
        let payload = try JSONDecoder().decode([String: ParsedValue].self, from: Data(payloadJSON.utf8))
        guard case let .string(raw)? = payload["contact"] else {
            throw ContactSampleError.missingContact
        }
        guard let contact = StandardHRContact(rawValue: raw) else {
            throw ContactSampleError.unknownContact(raw)
        }
        return StandardHRContactSample(ts: ts, contact: contact)
    }

    public enum ContactSampleError: Error, Equatable {
        case missingContact
        case unknownContact(String)
    }
}

/// One reading of the standard service as it came: nothing left out, and nothing judged.
public struct StandardHRReading: Codable, Equatable, Sendable {
    /// When the phone got it, in milliseconds. The reading itself says no time.
    public let recvMs: Int64
    public let bpm: Int
    /// The beats in milliseconds, the oldest first.
    public let rr: [Int]
    /// Nil only when nobody read the flags.
    public let contact: StandardHRContact?

    public init(recvMs: Int64, bpm: Int, rr: [Int], contact: StandardHRContact?) {
        self.recvMs = recvMs; self.bpm = bpm; self.rr = rr; self.contact = contact
    }

    public var ts: Int { Int(recvMs / 1000) }
}

/// One persisted standard-BLE sensor-contact reading. Legacy HR rows have no companion event and are
/// therefore absent from this stream instead of being guessed as any contact state.
public struct StandardHRContactSample: Equatable, Sendable {
    public let ts: Int
    public let contact: StandardHRContact
    public init(ts: Int, contact: StandardHRContact) {
        self.ts = ts
        self.contact = contact
    }
}
