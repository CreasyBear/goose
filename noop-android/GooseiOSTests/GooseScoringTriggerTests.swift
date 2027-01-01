import Testing
@testable import GooseiOS

/// The scoring trigger rule: a store commit alone never starts a 21-day scoring pass; a launch, a finished history batch,
/// a source switch and a return to the foreground do.
struct GooseScoringTriggerTests {
    @Test func aStoreCommitAloneNeverStartsScoring() {
        #expect(!GooseScoringTrigger.storeCommit.startsScoring)
    }

    @Test func launchHistoryBatchesSourceSwitchAndForegroundStartScoring() {
        let starting: [GooseScoringTrigger] = [.launch, .strapHistoryBatch, .healthSync, .archiveImport, .sourceChanged, .foreground]
        for trigger in starting { #expect(trigger.startsScoring, "\(trigger)") }
    }

    @Test func theCommitIsTheOnlyTriggerThatIsRefused() {
        #expect(GooseScoringTrigger.allCases.filter { !$0.startsScoring } == [.storeCommit])
    }
}
