import GooseBiohack
import Testing

// Whatever a restore left behind, the card has a way on and a way to keep the files.

@Test(arguments: [true, false], [true, false])
func aStoppedRestoreAlwaysHasAWayOnAndKeepsTheFiles(backupIsInPlace: Bool, hasDataFromBefore: Bool) {
    for (needBytes, opensWithoutNights) in [(nil, false), (12_000_000, false), (nil, true)] as [(Int64?, Bool)] {
        let hold = RestoreHold(backupIsInPlace: backupIsInPlace, hasDataFromBefore: hasDataFromBefore, needBytes: needBytes,
                               opensWithoutNights: opensWithoutNights)
        let ways = hold.choices.map(\.way)
        #expect(ways.contains(.saveFiles))
        #expect(ways.first != .saveFiles)
        // Only what is there can be put back.
        #expect(hasDataFromBefore || ways == [.openAsItIs, .saveFiles])
        #expect(!hold.choices.contains { $0.label.isEmpty })
        // Whoever has to make room reads how much, also with the backup in place.
        #expect((needBytes != nil && hasDataFromBefore) == hold.message.contains("12 MB"))
        #expect(opensWithoutNights == hold.beforeOpening.message.contains("start empty"))
    }
}
