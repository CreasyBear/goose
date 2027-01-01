import Combine
import Foundation
import Testing
import WhoopProtocol
import WhoopStore
@testable import GooseiOS

/// The list of devices and the link, from the pick to the strap that takes the place of a forgotten one.
@Suite(.serialized)
@MainActor
struct StrapPairingTests {
    @Test func theStrapThatIsPickedIsTheOneInUseAndAForgottenOneIsNotLookedFor() async throws {
        let store = try await WhoopStore.inMemory(), list = store.deviceRegistry
        let first = UUID().uuidString, second = UUID().uuidString
        let link = CurrentValueSubject<String?, Never>(nil)
        var said: [String] = []
        let source = SourceCoordinator(live: LiveState(), storeHandle: { store }, admission: GooseWriterAdmission(),
                                       startWhoop: { said.append("connect") }, stopWhoop: { said.append("let go") },
                                       pickWhoop: { said.append("pick \($0.id)") },
                                       setWhoopPreferredPeripheral: { said.append("pin \($0 ?? "none")") },
                                       setWhoopActiveDeviceId: { said.append("id \($0)") },
                                       connectedPeripheralUUID: link.eraseToAnyPublisher())
        source.start()
        func entries() throws -> [String] { try list.all().map { "\($0.id) \($0.peripheralId ?? "-") \($0.status.rawValue)" } }
        func eventually(_ holds: () throws -> Bool) async throws -> Bool {
            for _ in 0..<200 {
                if try holds() { return true }
                try await Task.sleep(for: .milliseconds(10))
            }
            return false
        }

        source.refreshRouting()
        #expect(try await eventually { said == ["pin none"] }, "a new store names no strap")

        said = []
        try await source.pair(NearbyStrap(HeardStrap(address: first, name: "WHOOP", rssi: -50), model: .whoop4), replaces: true)
        #expect(said == ["pick \(first)", "pin \(first)", "connect"])
        #expect(try entries() == ["my-whoop \(first) active"])

        said = []
        try list.archive("my-whoop")
        source.refreshRouting()
        #expect(try await eventually { said.contains("pin none") })
        #expect(!said.contains("connect"), "nothing is looked for by itself")

        // The user taps Connect, and the one strap that is near answers.
        link.send(second)
        #expect(try await eventually { try entries() == ["my-whoop \(second) active"] })
        #expect(try await eventually { said.contains("pin \(second)") })
    }
}
