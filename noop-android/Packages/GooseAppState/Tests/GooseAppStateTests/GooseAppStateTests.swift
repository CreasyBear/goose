import GooseAppState
import Testing

// Swift Testing, not XCTest: XCTest ships only with Xcode, and the host gate runs on Command Line Tools.
@Test func linksGooseBiohack() {
    #expect(GooseAppState.biohackSchemaVersion == 6)
}

@Test func anchorCrossesConcurrencyDomains() async {
    let version = await Task.detached { GooseAppState.biohackSchemaVersion }.value
    #expect(version == 6)
}
