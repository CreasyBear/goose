import WhoopStore

/// Which figures of a stored workout the wearer gave. Goose writes over none of them: it fills what is missing, and replaces what it
/// worked out itself. Every pass that writes a figure on a stored workout asks this first.
///
/// The energy has a mark that says whose it is (`WorkoutEnergySource`). The strain and the average have none, and older builds
/// marked nothing, so the rest is told from how such a row came to be.
package struct GivenFigures: Equatable, Sendable {
    package let energy, strain, averageHR: Bool

    /// `recorded`: the store has the recording that this workout was finished from (`WhoopStore.workoutRecording`).
    package init(of row: WorkoutRow, mark: WorkoutEnergySource?, recorded: Bool) {
        let typed = row.energyKcal.map(Self.isTyped) ?? false
        energy = row.energyKcal != nil && (mark == .entered || (mark == nil && typed))
        // An older build finished a workout without a recording and without a mark, and worked its energy out with its strain.
        let finishedByAnOlderBuild = mark == .computed || (mark == nil && row.energyKcal != nil && !typed)
        strain = row.strain != nil && !recorded && !finishedByAnOlderBuild
        // Nobody can type a peak, so an average without one was typed.
        averageHR = row.avgHr != nil && row.maxHr == nil
    }

    /// Whether a person wrote this number. One that was worked out is stored with all its digits, fifteen or more. Fourteen are
    /// more than anybody types, with as many of them behind the point as they like.
    static func isTyped(_ figure: Double) -> Bool {
        "\(figure)".reduce(0) { $1.isNumber ? $0 + 1 : $0 } <= 14
    }
}
