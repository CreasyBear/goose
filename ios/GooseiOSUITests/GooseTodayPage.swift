import XCTest

/// Today as a UI test finds it. The names of its parts stand here once, so a changed name is changed in one place.
@MainActor
struct GooseTodayPage {
    let app: XCUIApplication

    private func any(_ format: String, _ arguments: Any...) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: format, argumentArray: arguments)).firstMatch
    }

    /// The Recovery figure on the dial, as VoiceOver reads it: "Recovery, 82 percent, High recovery". It is there once the day was read, and
    /// never while it loads.
    var recovery: XCUIElement { any("label BEGINSWITH 'Recovery, ' AND NOT (label CONTAINS 'Loading')") }
    var title: XCUIElement { any("identifier == 'header.title'") }
    /// The strap chip of the header.
    var strap: XCUIElement { any("identifier == 'strap.chip'") }

    var dial: XCUIElement { any("identifier == 'today.dial'") }
    var goose: XCUIElement { app.buttons["today.dial.twin"] }
    /// The buttons in the lower corners of the dial.
    var timeline: XCUIElement { dial.buttons["Timeline"] }
    var pond: XCUIElement { dial.buttons["Pond"] }
    /// The way to Recovery, over the figure.
    var openRecovery: XCUIElement { app.buttons["today.vital.recovery"] }
    /// The rows under the dial, in their order. Each is a button that says its name, its value and its note.
    static let rows = ["sleep", "strain", "hrv", "caffeineAtBed"]
    func row(_ name: String) -> XCUIElement { app.buttons["today.vital.\(name)"] }

    /// The one card of what is due. It is not there when nothing is.
    var dueCard: XCUIElement { any("identifier == 'today.due'") }
    /// "Take 250 µg", "Take 2 doses". While a vial has to be chosen the button says so and is no Take.
    var take: XCUIElement { dueCard.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Take '")).firstMatch }
    /// The doses on the card, from its title: "2 doses due".
    var dosesDue: Int {
        let title = dueCard.descendants(matching: .any).matching(NSPredicate(format: "label MATCHES %@", "[0-9]+ doses? due")).firstMatch
        return title.exists ? title.label.split(separator: " ").first.flatMap { Int($0) } ?? 0 : 0
    }
    /// The row that says what was taken and what comes next.
    var doses: XCUIElement { app.buttons["today.row.doses"] }
    /// The Undo of the notice after a tap: "Undo, Took 1 dose at 21:35".
    var undo: XCUIElement { app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Undo, '")).firstMatch }

    /// Moves the page up until `element` can be tapped. A row far down is not made before it comes near.
    func reveal(_ element: XCUIElement) {
        for _ in 0..<8 where !(element.exists && element.isHittable) { app.swipeUp(velocity: .slow) }
    }
}

/// Sample data has one mark, the chip in a page's header, and one switch, on More.
extension XCUIApplication {
    /// The chip "Sample data". Today has it. A page whose header is not rebuilt yet has none.
    @MainActor var sampleMark: XCUIElement {
        buttons.matching(NSPredicate(format: "identifier == 'strap.chip' AND label == 'Sample data'")).firstMatch
    }

    /// Opens the sheet Data sources. More has to be open.
    @MainActor func openDataSources() {
        let more = descendants(matching: .any).matching(identifier: "screen.more").firstMatch
        guard more.waitForExistence(timeout: 10) else { return XCTFail("More did not open") }
        let row = buttons["more.dataSources"]
        // More creates the Your data section lazily, below Body and Lab.
        GooseTodayPage(app: self).reveal(row)
        guard row.exists && row.isHittable else { return XCTFail("More has no tappable Data sources row") }
        row.tap()
        XCTAssertTrue(buttons["more.source.archive"].waitForExistence(timeout: 10), "Data sources did not open")
    }

    /// Turns sample data on or off with the switch. More has to be open.
    @MainActor func setSample(_ on: Bool) {
        let more = descendants(matching: .any).matching(identifier: "screen.more").firstMatch
        guard more.waitForExistence(timeout: 10) else { return XCTFail("More did not open") }
        let toggle = switches["more.demo"]
        // At large text the lazy Your data section may not have mounted even its first row.
        if !toggle.exists { GooseTodayPage(app: self).reveal(toggle) }
        guard toggle.exists, let value = toggle.value as? String, value == "0" || value == "1" else {
            return XCTFail("More has no readable Sample data switch")
        }
        guard (value == "1") != on else { return }
        let dock = buttons["tab.today"]
        let receipt = GooseTodayPage(app: self).undo
        for _ in 0..<8 {
            if toggle.exists, dock.exists, toggle.frame.maxY <= dock.frame.minY - 8,
               toggle.isHittable || receipt.exists { break }
            swipeUp(velocity: .slow)
        }
        // A floating receipt can cover the trailing switch even when XCTest reports
        // the row as hittable. Let the actual receipt expire without touching Undo.
        guard !receipt.exists || receipt.waitForNonExistence(timeout: 8) else {
            return XCTFail("The floating Undo receipt is still covering More")
        }
        guard toggle.exists, toggle.isEnabled, toggle.isHittable, dock.exists,
              toggle.frame.maxY <= dock.frame.minY - 8, toggle.value as? String == value else {
            return XCTFail("Sample data switch changed or is not clear of the dock")
        }
        guard !receipt.exists else { return XCTFail("A new receipt appeared over More") }
        // GooseRowToggleStyle makes the whole row a control. Target the element once.
        toggle.tap()
        guard !toggle.exists || toggle.waitForNonExistence(timeout: 5) else {
            return XCTFail("Sample data switch stayed at \(String(describing: toggle.value)) after requesting \(on)")
        }
        if on {
            XCTAssertTrue(sampleMark.waitForExistence(timeout: 20), "Sample data did not open")
        } else {
            // Exit can lead to Today, Setup or a locked store. Start checking for
            // stale actions as soon as the Sample shell comes down, before live opens.
            XCTAssertTrue(!sampleMark.exists || sampleMark.waitForNonExistence(timeout: 5), "Sample data stayed open")
        }
    }

    /// Leaves sample data from a page with the mark: the mark opens More, where the switch stands.
    @MainActor func leaveSample() {
        XCTAssertTrue(sampleMark.waitForExistence(timeout: 10), "no way out of sample data")
        sampleMark.tap()
        setSample(false)
    }
}

extension String {
    /// Whether the date line says this day. `day` is the short form, "Fri 20 Nov". The header of a rebuilt page is read in full, "Friday 20
    /// November 2026", and the date bar of an older one is read as it is written.
    func names(_ day: String) -> Bool {
        let short = day.split(separator: " "), said = split(separator: " ")
        if self == day { return true }
        return said.count == 4 && short.count >= 3 && said[0].hasPrefix(short[0]) && said[1] == short[1] && said[2].hasPrefix(short[2])
            && (short.count == 3 || said[3] == short[3])
    }
}
