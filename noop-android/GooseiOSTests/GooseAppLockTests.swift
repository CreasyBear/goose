import Foundation
import SwiftUI
import Testing
@testable import GooseiOS

/// App lock: who left Goose is asked again, only a yes opens it, and nobody is shut out of their own data.
@MainActor
struct GooseAppLockTests {
    /// A phone that has a lock or none, and answers in turn.
    private final class Phone {
        var hasLock = true
        var answers: [Bool] = []
        private(set) var asked = 0

        func answer() -> Bool {
            asked += 1
            return answers.isEmpty ? false : answers.removeFirst()
        }
    }

    private func newSettings() throws -> UserDefaults {
        let name = "goose.tests.lock.\(UUID().uuidString)"
        return try #require(UserDefaults(suiteName: name))
    }

    private func newLock(_ phone: Phone, _ settings: UserDefaults) -> GooseAppLock {
        GooseAppLock(defaults: settings, phoneHasLock: { phone.hasLock }, ask: { phone.answer() })
    }

    @Test func itIsOffUntilTheUserTurnsItOnAndThenAsksAtEveryReturn() async throws {
        let phone = Phone(), settings = try newSettings()
        let lock = newLock(phone, settings)
        #expect(!lock.isOn && !lock.isLocked && !lock.isCovered)
        lock.phaseChanged(.background)
        lock.phaseChanged(.active)
        #expect(!lock.isLocked && phone.asked == 0)

        lock.turn(on: true)
        #expect(lock.isOn && !lock.isLocked, "whoever turns it on is in already")
        // The list of open apps has no picture of a page.
        lock.phaseChanged(.inactive)
        #expect(lock.isCovered && !lock.isLocked)
        lock.phaseChanged(.active)
        #expect(!lock.isCovered)

        lock.phaseChanged(.background)
        #expect(lock.isLocked && lock.isCovered)
        phone.answers = [true]
        await lock.unlock()
        #expect(!lock.isLocked && !lock.isCovered && phone.asked == 1)
        // The setting is kept, and a new start is shut.
        #expect(newLock(phone, settings).isLocked)
    }

    @Test func aNoLeavesTheCoverAndIsNotAskedAgainByItself() async throws {
        let phone = Phone(), settings = try newSettings()
        let lock = newLock(phone, settings)
        lock.turn(on: true)
        lock.phaseChanged(.background)
        phone.answers = [false, true]
        await lock.unlock()
        #expect(lock.isLocked && lock.isCovered)
        // The phone's own question makes Goose inactive and active again.
        lock.phaseChanged(.inactive)
        lock.phaseChanged(.active)
        await Task.yield()
        #expect(lock.isLocked && phone.asked == 1)
        // Shut, it cannot be turned off.
        lock.turn(on: false)
        #expect(lock.isOn)
        await lock.unlock()
        #expect(!lock.isLocked && phone.asked == 2)
        lock.turn(on: false)
        #expect(!lock.isOn && !newLock(phone, settings).isLocked)
    }

    @Test func aPhoneWithoutAScreenLockShutsNobodyOut() throws {
        let phone = Phone(), settings = try newSettings()
        let lock = newLock(phone, settings)
        lock.turn(on: true)
        lock.phaseChanged(.background)
        // The phone's lock was taken away while Goose was shut.
        phone.hasLock = false
        lock.phaseChanged(.active)
        #expect(!lock.isLocked && !lock.isCovered && !lock.isAvailable && lock.isOn)
        #expect(!newLock(phone, settings).isLocked)

        let other = newLock(phone, try newSettings())
        other.turn(on: true)
        #expect(!other.isOn, "there is nothing to ask for")
    }
}
