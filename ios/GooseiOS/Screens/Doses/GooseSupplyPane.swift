import GooseAppState
import GooseBiohack
import SwiftUI

enum GooseVialBench {
    static func number(_ text: String) -> Double? {
        Double(text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: ",", with: "."))
    }

}

extension GooseVialBench {
    /// A vial by name. Where another open vial has the same name, what is left tells them apart: `Vial A (3.5 mg left)`.
    static func name(_ id: String, _ label: String, among vials: [InventoryLot]) -> String {
        guard let vial = vials.first(where: { $0.id == id }),
              vials.contains(where: { $0.id != id && $0.isActiveDraw && $0.label == label }) else { return label }
        return DoseUnit(code: vial.unitLabel).map { "\(label) (\(GooseFormatter.vialBalance(vial.remainingAmount, unit: $0).text) left)" } ?? label
    }

    /// `4 doses left, use by Sun 17 Jan`, or `Expired, use by Mon 14 Dec`: the last day itself, as the core checks it. The moment behind
    /// it is another day where the phone is in another zone.
    static func dosesAndLastDay(_ lot: InventoryLotStatus, today: PkLocalDate) -> String? {
        let lastDay = lot.lastDayIso.flatMap(PkLocalDate.init(iso:))
        return lot.remainingDoses.map { GooseFormatter.dosesLeft($0, useBy: lastDay, today: today) }
            ?? lastDay.map { "\($0 < today ? "Expired, use" : "Use") by \(GooseFormatter.shortDate($0, today: today))" }
    }
}

/// The list of vials over a page that has no way of its own to push one. The Doses page, a dose and a program open it.
struct GooseVialBenchSheet: View {
    var body: some View {
        VialsPage(isInSheet: true)
    }
}
