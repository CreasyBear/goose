import XCTest
import WhoopProtocol
@testable import WhoopStore

final class StandardHRMappingTests: XCTestCase {
    func testStandardHRMapsToStreams() throws {
        let s = StandardHRMapping.samples(fromHR: 72, rr: [820, 815], at: 1_750_000_000)
        XCTAssertEqual(s.hr.map { $0.bpm }, [72])
        XCTAssertEqual(s.hr.map { $0.ts }, [1_750_000_000])
        XCTAssertEqual(s.rr.map { $0.rrMs }, [820, 815])
        XCTAssertEqual(s.rr.map { $0.ts }, [1_749_999_999, 1_750_000_000])
        XCTAssertEqual(s.rr.map { $0.transport }, [.standardHeartRate, .standardHeartRate])
    }

    func testStandardHRWithNoRRLeavesRREmpty() throws {
        let s = StandardHRMapping.samples(fromHR: 60, rr: [], at: 1_000)
        XCTAssertEqual(s.hr.map { $0.bpm }, [60])
        XCTAssertTrue(s.rr.isEmpty)
    }

    func testStandardHRContactIsMappedAsAStableEvent() throws {
        let s = StandardHRMapping.samples(
            fromHR: 72,
            rr: [],
            contact: .supportedDetected,
            at: 1_750_000_000
        )
        XCTAssertEqual(s.events, [
            WhoopEvent(
                ts: 1_750_000_000,
                kind: StandardHRMapping.contactEventKind,
                payload: ["contact": .string("supported_detected")]
            )
        ])
    }

    func testLegacyMappingDoesNotFabricateContact() throws {
        let s = StandardHRMapping.samples(fromHR: 72, rr: [], at: 1_750_000_000)
        XCTAssertTrue(s.events.isEmpty)
    }

    func testContactSurvivesInsertAndReadWhileLegacyRowsStayAbsent() async throws {
        let store = try await WhoopStore.inMemory()
        try await store.upsertDevice(id: "standard-strap", mac: nil, name: nil)
        _ = try await store.insert(
            StandardHRMapping.samples(fromHR: 72, rr: [], contact: .supportedNotDetected, at: 100),
            deviceId: "standard-strap"
        )
        _ = try await store.insert(
            StandardHRMapping.samples(fromHR: 73, rr: [], at: 101),
            deviceId: "standard-strap"
        )

        let contacts = try await store.standardHRContacts(
            deviceId: "standard-strap", from: 0, to: 200, limit: 10
        )
        XCTAssertEqual(contacts, [
            StandardHRContactSample(ts: 100, contact: .supportedNotDetected)
        ])
    }

    func testOnlyHRandRRStreamsArePopulated() throws {
        // A chest strap reports nothing else — every other stream must stay empty.
        let s = StandardHRMapping.samples(fromHR: 88, rr: [700], at: 42)
        XCTAssertTrue(s.spo2.isEmpty)
        XCTAssertTrue(s.skinTemp.isEmpty)
        XCTAssertTrue(s.resp.isEmpty)
        XCTAssertTrue(s.gravity.isEmpty)
        XCTAssertTrue(s.steps.isEmpty)
        XCTAssertTrue(s.ppgHr.isEmpty)
        XCTAssertTrue(s.events.isEmpty)
        XCTAssertTrue(s.battery.isEmpty)
    }

    func testContactSampleParsesPayloadJSONAndDoesNotTreatParseFailureAsAbsence() throws {
        let detected = try StandardHRMapping.contactSample(
            ts: 100,
            payloadJSON: #"{"extra":true,"contact":"supported_detected"}"#
        )
        XCTAssertEqual(detected, StandardHRContactSample(ts: 100, contact: .supportedDetected))

        XCTAssertThrowsError(try StandardHRMapping.contactSample(ts: 101, payloadJSON: "not-json"))
        XCTAssertThrowsError(try StandardHRMapping.contactSample(ts: 102, payloadJSON: "{}"))
    }

    /// Contact is a state, not a measurement. A ~1 Hz stream that recorded every reading wrote ~86,400
    /// rows a day per device to say the same thing, for a read side that only ever needed the changes.
    ///
    /// Asserted over a SEQUENCE rather than on the predicate alone: the number that matters is how many
    /// rows a run of readings produces, and a predicate test would pass just as happily if the caller
    /// stopped consulting it. Kotlin twin: "a run of identical readings records one row, and each change
    /// records one more".
    func testARunOfIdenticalReadingsRecordsOneRowAndEachChangeRecordsOneMore() {
        let readings = Array(repeating: StandardHRContact.supportedDetected, count: 600)
            + Array(repeating: StandardHRContact.supportedNotDetected, count: 300)
            + Array(repeating: StandardHRContact.supportedDetected, count: 600)

        var previous: StandardHRContact?
        var recorded = 0
        for c in readings where StandardHRMapping.shouldRecordContact(previous: previous, current: c) {
            recorded += 1
            previous = c
        }
        // 1500 readings — a full session — become three rows: the opening state and two transitions.
        XCTAssertEqual(recorded, 3)
    }

    private func reading(_ second: Int, _ contact: StandardHRContact, afterMs: Int64 = 0) -> StandardHRReading {
        StandardHRReading(recvMs: Int64(second) * 1000 + afterMs, bpm: 64, rr: [900, 940], contact: contact)
    }

    /// The numbers go on while the strap lies on the table. None of them is a heart rate or a beat.
    func testAStrapOnATableLeavesOnlyTheWordAboutContact() {
        let worn = (100..<103).map { reading($0, .supportedDetected) }
        let table = (103..<200).map { reading($0, .supportedNotDetected) }
        let again = (200..<203).map { reading($0, .supportedDetected) }
        let (rows, last) = StandardHRMapping.rows(of: worn + table + again, channel: .whoop5Standard, before: nil)
        XCTAssertEqual(rows.hr.map(\.ts), [100, 101, 102, 200, 201, 202])
        XCTAssertEqual(rows.rr.count, 12)
        XCTAssertEqual(rows.events.map(\.ts), [100, 103, 200])
        XCTAssertEqual(rows.events.map(StandardHRMapping.contact(of:)),
                       [.supportedDetected, .supportedNotDetected, .supportedDetected])
        XCTAssertEqual(last, StandardHRContactSample(ts: 200, contact: .supportedDetected))
    }

    /// The store has one place per second for the word about contact. A second word in it would be lost, and the strap
    /// would count as off the wrist from then on.
    func testAWordThatChangesTwiceInOneSecondIsSaidAgainInTheNext() {
        let (rows, last) = StandardHRMapping.rows(
            of: [reading(100, .supportedNotDetected), reading(100, .supportedDetected, afterMs: 900),
                 reading(101, .supportedDetected, afterMs: 900)], channel: nil, before: nil)
        XCTAssertEqual(rows.events.map(\.ts), [100, 101])
        XCTAssertEqual(last?.contact, .supportedDetected)
    }

    func testTheStoreKnowsTheLastWordAboutContact() async throws {
        let store = try await WhoopStore.inMemory()
        let rows = StandardHRMapping.rows(of: [reading(100, .supportedNotDetected), reading(150, .supportedDetected)],
                                          channel: nil, before: nil).streams
        _ = try await store.insert(rows, deviceId: "strap", clock: .phoneReceipt)
        let before = try await store.lastStandardHRContact(deviceId: "strap", at: 99)
        let between = try await store.lastStandardHRContact(deviceId: "strap", at: 149)
        let after = try await store.lastStandardHRContact(deviceId: "strap", at: 900)
        XCTAssertNil(before)
        XCTAssertEqual(between, StandardHRContactSample(ts: 100, contact: .supportedNotDetected))
        XCTAssertEqual(after, StandardHRContactSample(ts: 150, contact: .supportedDetected))
    }

    /// The first reading always records, so a session never opens with an assumed state.
    func testTheFirstReadingAlwaysRecords() {
        XCTAssertTrue(StandardHRMapping.shouldRecordContact(previous: nil, current: .unsupported))
        XCTAssertTrue(StandardHRMapping.shouldRecordContact(previous: nil, current: .supportedDetected))
        XCTAssertFalse(StandardHRMapping.shouldRecordContact(previous: .supportedDetected,
                                                             current: .supportedDetected))
    }
}
