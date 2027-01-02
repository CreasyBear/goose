import GooseBiohack
import Testing

// Swift Testing, not XCTest: XCTest ships only with Xcode, and the host gate runs on Command Line Tools.
@Test func schemaVersionMatchesAndroidStore() {
    #expect(GooseBiohack.schemaVersion == 6)
}

@Test func anchorCrossesConcurrencyDomains() async {
    let version = await Task.detached { GooseBiohack.schemaVersion }.value
    #expect(version == 6)
}
