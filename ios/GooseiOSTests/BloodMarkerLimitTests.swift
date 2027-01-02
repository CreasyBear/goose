import Foundation
import GooseAppState
import func GooseAppState.bloodMarkers
import GooseBiohack
import Testing
@testable import GooseiOS
@testable import GooseScreens

@MainActor
struct BloodMarkerLimitTests {
    private let zone = TimeZone(secondsFromGMT: 0)!

    private func panels(_ rows: String) throws -> [BiomarkerPanel] {
        try BiomarkerVault.parseCsv("date,marker,value,unit,lab\n" + rows).map {
            try BiohackJsonCodec.decodePanel(BiohackJsonCodec.encodePanel($0))
        }
    }

    private func row(_ draw: BiomarkerDrawPointV4) -> GooseScreens.MarkerRead.Draw {
        .init(key: draw.markerKey, name: draw.displayName, day: draw.date, unit: draw.unit,
              value: draw.value, text: draw.valueText, previousDay: draw.previousDate, change: draw.absoluteDelta)
    }

    @Test func storedLimitsKeepDirectionAndUnitWithoutAnExactPointOrComparison() async throws {
        for (symbol, words) in [("<", "Less than"), (">", "Greater than"),
                                ("<=", "Less than or equal to"), (">=", "Greater than or equal to")] {
            let source = try panels("""
            2026-09-10,hs-CRP,1.2,mg/L,Lab
            2026-10-15,hs-CRP,\(symbol)0.5,mg/L,Lab
            """)
            let read = try await bloodMarkers(.panels(primary: source, secondary: []))
            let limit = try #require(read.draws.last)
            #expect(row(limit).result == "\(symbol)0.5 mg/L")
            #expect(row(limit).spokenResult == "\(words) 0.5 mg/L")
            #expect(limit.value == nil && limit.band == .qualitative)
            #expect(limit.previousDate == nil && limit.absoluteDelta == nil && limit.percentDelta == nil)
            #expect(BloodworkVaultScreen.markerPlot(read.draws, zone: zone) == nil)
            let intervals = try BiomarkerBridge.computeIntervalDeltas(panels: source)
            #expect(intervals.isEmpty)
        }
    }

    @Test func mixedHistoryLeavesAGapAndRestartsComparisonOnlyWithTwoMeasurements() async throws {
        let source = try panels("""
        2026-09-10,hs-CRP,1.2,mg/L,Lab
        2026-10-15,hs-CRP,<0.5,mg/L,Lab
        2026-11-19,hs-CRP,0.8,mg/L,Lab
        """)
        let read = try await bloodMarkers(.panels(primary: source, secondary: []))
        #expect(read.draws.map { row($0).result } == ["1.2 mg/L", "<0.5 mg/L", "0.8 mg/L"])
        #expect(read.draws.allSatisfy { $0.absoluteDelta == nil && $0.percentDelta == nil })
        let plot = try #require(BloodworkVaultScreen.markerPlot(read.draws, zone: zone))
        let lane = try #require(plot.lanes.first)
        #expect(lane.samples.map(\.value) == [1.2, nil, 0.8])
        let intervals = try BiomarkerBridge.computeIntervalDeltas(panels: source)
        #expect(intervals.first?.previousValue == nil && intervals.first?.absoluteDelta == nil)

        let next = try panels("2026-12-17,hs-CRP,1.1,mg/L,Lab")
        let resumed = try await bloodMarkers(.panels(primary: source + next, secondary: []))
        let last = try #require(resumed.draws.last)
        #expect(last.value == 1.1 && last.absoluteDelta == 0.3)
        #expect(row(last).delta == "+0.3 mg/L vs 2026-11-19")
    }

    @Test func reportedTextAndLabBookMetadataSurviveWithoutInterpretingOrdinaryNotes() async throws {
        let mirrored = LabMarkerBridgeInput(id: "mirror", markerKey: "hs_crp", dayIso: "2026-10-15",
                                           value: 0.5, unit: "mg/L", note: "Lab · qualifier:<")
        let source = BiomarkerBridge.mergeUnitSafe(panels: [], labMarkers: [mirrored])
        let read = try await bloodMarkers(.panels(primary: [], secondary: source))
        #expect(read.draws.first?.valueText == "<0.5")
        #expect(BiomarkerBridge.labQualifier("fasting") == "")
        let textBound = LabMarkerBridgeInput(id: "text", markerKey: "hs_crp", dayIso: "2026-11-19",
                                            value: 1, unit: "mg/L", note: "fasting", valueText: ">=1.00")
        let intervals = try BiomarkerBridge.computeIntervalDeltas(panels: [], labMarkers: [textBound])
        #expect(intervals.isEmpty)

        let limit = BiomarkerDrawPointV4(markerKey: "hs_crp", displayName: "hs-CRP", date: "2026-10-15",
                                        value: 0.5, valueText: "<0.50", unit: "mg/L", band: .optimal,
                                        referenceText: nil, previousDate: "2026-09-10", absoluteDelta: -1, percentDelta: -50)
        let exact = BiomarkerDrawPointV4(markerKey: "hs_crp", displayName: "hs-CRP", date: "2026-11-19",
                                        value: 1, valueText: nil, unit: "mg/L", band: .standard, referenceText: nil,
                                        previousDate: limit.date, absoluteDelta: 0.5, percentDelta: 100)
        let qualitative = BiomarkerDrawPointV4(markerKey: "hla_b27", displayName: "HLA-B27", date: "2026-10-15",
                                              value: nil, valueText: "Negative", unit: "", band: .qualitative, referenceText: nil)
        let frozen = try await bloodMarkers(.snapshot([exact, qualitative, limit]))
        #expect(frozen.draws.map { row($0).result } == ["Negative", "<0.50 mg/L", "1 mg/L"])
        #expect(frozen.draws.allSatisfy { $0.absoluteDelta == nil && $0.percentDelta == nil })
    }
}
