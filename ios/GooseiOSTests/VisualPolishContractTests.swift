import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import GooseScreenInterfaces
import SwiftUI
import Testing
import UIKit
@testable import GooseiOS

/// Visual polish (D55, D54): the touch rules behind the scrubbers and the Silly Goose poke, the honest floors and the one
/// "eaten" source the jury's fixes rest on.
struct VisualPolishContractTests {
    @Test func quickNotePartialSaveRetriesOnlyUnsavedPreviewRows() {
        let preview = QuickNoteState(
            generation: 2, sourceRevision: 30, dayISO: "2026-12-22", zoneID: "Australia/Perth",
            source: "text", missingReasons: [], draftId: "preview", note: "Lunch and coffee",
            canSubmit: true, itemIds: ["note-meal-1", "removed", "note-dose-2"],
            itemKinds: ["meal", "meal", "dose"], evidenceLabels: ["Lunch", "Snack", "Coffee"]
        )
        let submitted = preview.excluding(["removed"])
        #expect(submitted.itemIds == ["note-meal-1", "note-dose-2"])
        let partial = GooseCore.NoteReceipt(
            generation: 2, operationId: "first", revision: 31, undoToken: nil,
            actionReceiptIds: ["note-meal-1"], failedItemIds: ["note-dose-2"]
        )
        let retry = submitted.remaining(after: partial)
        #expect(retry.canSubmit && retry.sourceRevision == 31)
        #expect(retry.draftId == preview.draftId && retry.dayISO == preview.dayISO)
        #expect(retry.itemIds == ["note-dose-2"])
        #expect(retry.itemKinds == ["dose"] && retry.evidenceLabels == ["Coffee"])
        let complete = retry.remaining(after: GooseCore.NoteReceipt(
            generation: 2, operationId: "retry", revision: 32, undoToken: nil, actionReceiptIds: retry.itemIds
        ))
        #expect(complete.itemIds.isEmpty && !complete.canSubmit)
    }


    // MARK: D54 N3: Thermal Flux touch

    @Test func fluxTapTogglesAndASecondTapNearbyClears() {
        var touch = FluxScrubTouch()
        #expect(touch.moved(to: CGPoint(x: 100, y: 50), width: 200) == nil)
        let first = touch.ended(cancelled: false, width: 200, current: nil)
        #expect(first == 0.5)
        // Within 4% of the cursor: the tap clears it.
        _ = touch.moved(to: CGPoint(x: 106, y: 50), width: 200)
        #expect(touch.ended(cancelled: false, width: 200, current: first) == nil)
        // Farther than 4%: the tap moves it.
        _ = touch.moved(to: CGPoint(x: 150, y: 50), width: 200)
        #expect(touch.ended(cancelled: false, width: 200, current: first) == 0.75)
    }

    @Test func fluxScrubsOnlyAfterATenPointHorizontalDrag() {
        var touch = FluxScrubTouch()
        _ = touch.moved(to: CGPoint(x: 50, y: 50), width: 200)
        #expect(touch.moved(to: CGPoint(x: 59, y: 50), width: 200) == nil) // 9 pt: still a tap
        #expect(touch.moved(to: CGPoint(x: 60, y: 50), width: 200) == 0.3) // 10 pt across: a scrub
        #expect(touch.moved(to: CGPoint(x: 60, y: 90), width: 200) == 0.3) // once dragging, it stays a scrub
        // A drag's lift keeps the cursor where the drag left it, and resets the touch.
        #expect(touch.ended(cancelled: false, width: 200, current: 0.3) == 0.3)
        #expect(touch.start == nil && !touch.dragged)
    }

    @Test func fluxVerticalStrokeAndCancelLeaveTheCursorAlone() {
        var touch = FluxScrubTouch()
        _ = touch.moved(to: CGPoint(x: 50, y: 50), width: 200)
        #expect(touch.moved(to: CGPoint(x: 52, y: 80), width: 200) == nil) // vertical: the page's
        #expect(touch.ended(cancelled: true, width: 200, current: 0.8) == 0.8)
        _ = touch.moved(to: CGPoint(x: 50, y: 50), width: 200)
        #expect(touch.ended(cancelled: true, width: 200, current: nil) == nil) // a cancelled tap places nothing
    }

    // MARK: D54 N3: Silly Goose cancelled press

    @Test func pressTrackerCancelEndsWithoutTapOrPoke() {
        var t = GooseTwinPressTracker(hasLongPress: true)
        t.down()
        #expect(t.held(elapsedMs: 120) == [.crouch(true)])
        #expect(t.cancel() == [.crouch(false)]) // un-crouches, and nothing else
        #expect(!t.isDown && !t.crouched)
        #expect(t.up().isEmpty && t.held(elapsedMs: 500).isEmpty && t.cancel().isEmpty)
        t.down()
        #expect(t.cancel().isEmpty) // a bare press the scroll took: no tap, no long press
        #expect(t.up().isEmpty)
    }

    // MARK: D55 A1: tap-to-pin reticle

    @Test func scrubPinKeepsATapAndClearsDragsAndCancels() {
        var pin = GooseScrubPin()
        pin.moved(to: CGPoint(x: 100, y: 40))
        #expect(pin.ended(cancelled: false, width: 400) == CGPoint(x: 100, y: 40))
        pin.moved(to: CGPoint(x: 110, y: 40)) // within 4% of 400 pt: clears
        #expect(pin.ended(cancelled: false, width: 400) == nil)
        pin.moved(to: CGPoint(x: 100, y: 40))
        pin.moved(to: CGPoint(x: 200, y: 40)) // a drag
        #expect(pin.ended(cancelled: false, width: 400) == nil)
        pin.moved(to: CGPoint(x: 100, y: 40))
        #expect(pin.ended(cancelled: true, width: 400) == nil)
        #expect(pin.pinned == nil)
    }

    // MARK: D55 A7 / A8: honest floor

    @Test func shortfallNamesTheShortArmAndNeverContradictsItself() {
        #expect(InterferometerSnapshot.shortfall(nWith: 21, nWithout: 0, compound: "L-Tyrosine")
            == "Need 14 nights without L-Tyrosine to compare (0 of 14 so far)")
        #expect(InterferometerSnapshot.shortfall(nWith: 5, nWithout: 30, compound: "Caffeine")
            == "Need 14 nights after Caffeine to compare (5 of 14 so far)")
        #expect(InterferometerSnapshot.shortfall(nWith: 10, nWithout: 12, compound: "Caffeine")
            == "Need 14 nights after and 14 without Caffeine to compare (10 and 12 of 14 so far)")
        #expect(InterferometerSnapshot.shortfall(nWith: 14, nWithout: 14, compound: "Caffeine") == nil)
        let floor = InterferometerSnapshot(with: (0..<21).map { 50 + Float($0 % 4) }, without: [], polarity: .higherIsFavorable,
                                           adjusted: nil)
        let caption = floor.caption(metricLabel: "HRV", unit: "ms", compound: "L-Tyrosine")
        #expect(caption.contains("0 of 14 so far") && !caption.contains("CI") && !caption.contains("0.0"))
    }

    // MARK: D55 B3: no signed zero

    @Test func signedNeverPrintsANegativeZero() {
        #expect(GooseFormat.signed(-0.2, digits: 0) == "±0")
        #expect(GooseFormat.signed(0, digits: 1) == "±0.0")
        #expect(GooseFormat.signed(-1.4, digits: 0) == "\u{2212}1")
        #expect(GooseFormat.signed(2, digits: 1) == "+2.0")
        #expect(GooseFormat.signed(.nan) == nil)
    }

    // MARK: D55 A3 / A5 / A9 / A12 on the sample person

    /// The day's stream and the river name each of their compounds once, without a parenthesis.
    @Test func fieldsUseShortDistinctNames() async throws {
        let bundle = try await SamplePerson.bundle()
        let groups = [("today", bundle.today.channels.prefix(GooseSnapshotBuilder.heroChannelLimit).map(\.compoundId)),
                      ("river", GooseSnapshotBuilder.riverHeroChannels(bundle.substances).map(\.compoundId))]
        for (kind, ids) in groups {
            #expect(!ids.isEmpty)
            let labels = ids.map { GooseAppModel.compoundShortName($0) }
            #expect(Set(labels).count == labels.count, "\(kind): two series share a name")
            for label in labels { #expect(!label.contains("("), "\(label)") }
        }
        #expect(GooseAppModel.compoundShortName("melatonin_ir") != GooseAppModel.compoundShortName("melatonin_er"))
    }

    // MARK: D55-R2 A5: one colour per compound everywhere

    @Test func everyCompoundHasOneColourAcrossTodayDosesAndTrends() async throws {
        let bundle = try await SamplePerson.bundle()
        // No slot names two compounds.
        #expect(Set(bundle.compoundSlots.values).count == bundle.compoundSlots.count)
        // Both hero groups have a slot for every compound, so a legend dot, a curve and a Stack row dot agree.
        let heroIds = bundle.today.channels.prefix(GooseSnapshotBuilder.heroChannelLimit).map(\.compoundId)
            + GooseSnapshotBuilder.riverHeroChannels(bundle.substances).map(\.compoundId)
        for id in heroIds {
            #expect(bundle.compoundSlots[id] != nil, "\(id) plotted without a slot")
        }
        // Every logged compound with a curve has a place, and one without a curve has none.
        for id in Set(bundle.inputs.today.doses.map(\.compoundId)) {
            // With the wearer's own: BPC-157 is in no catalogue.
            let spec = try #require(bundle.compounds.spec(id), "\(id)")
            #expect((bundle.compoundSlots[spec.id] != nil) == GooseCompoundPlaces.hasCurve(spec), "\(id)")
        }
        // Trends draws every compound that has a curve, each in the bundle's own slot.
        let shades = Array(Set(bundle.trends.overlays.map { GooseCompoundPalette.key($0.compoundId) }))
        let drawn = Set(bundle.inputs.trends.doses.compactMap { bundle.compounds.spec($0.compoundId) }
            .filter(GooseCompoundPlaces.hasCurve).map { GooseCompoundPalette.key($0.id) })
        #expect(Set(shades) == drawn && drawn.count > 4)
        let tints = TrendsCompoundColors.assign(shades, slots: bundle.compoundSlots)
        #expect(Set(shades.compactMap { tints[$0]?.compoundSlot }).count == shades.count)
        for id in shades { #expect(tints[id]?.compoundSlot == bundle.compoundSlots[id], "\(id)") }
        // Deterministic: the same bundle inputs give the same map.
        let again = try await SamplePerson.stores().bundle()
        #expect(again.compoundSlots == bundle.compoundSlots)
    }

    // MARK: D55-R2 A3: Trends' last day is Today's day

    @Test func trendsLastDayCarriesTodaysNumbers() async throws {
        let bundle = try await SamplePerson.bundle()
        let m = bundle.today.metrics
        for (metric, value) in [(GooseTrendMetric.strain, m.dayStrain), (.hrv, m.hrvMs), (.restingHr, m.restingHrBpm), (.sleep, m.sleepMinutes)] {
            let lane = try #require(bundle.trends.series.first { $0.metric == metric && $0.days == 21 })
            let last = try #require(lane.values.values.last)
            #expect(abs(Double(last) - (value ?? .nan)) < 0.01, "\(metric): Trends \(last) vs Today \(value ?? .nan)")
        }
    }

    // MARK: review-R6-04d F1: the morph follows the target across a short tab

    @MainActor
    @Test func interferometerRetargetsAfterAShortTab() async throws {
        func snap(_ with: Int, _ without: Int, _ base: Float) -> InterferometerSnapshot {
            InterferometerSnapshot(with: (0..<with).map { base + Float($0 % 5) }, without: (0..<without).map { 50 + Float($0 % 3) },
                                   polarity: .higherIsFavorable, adjusted: nil)
        }
        let short = snap(21, 0, 60), comparedA = snap(20, 20, 60), comparedB = snap(16, 18, 70)
        #expect(!InterferometerSnapshot.isCompared(nWith: 21, nWithout: 0) && InterferometerSnapshot.isCompared(nWith: 20, nWithout: 20))
        let box = InterferometerTargetBox(target: short)
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 390, height: 400)
        defer { window.isHidden = true }
        window.rootViewController = UIHostingController(rootView: InterferometerHost(box: box))
        window.isHidden = false
        func settle() async {
            for _ in 0..<20 {
                window.layoutIfNeeded()
                try? await Task.sleep(for: .milliseconds(20))
            }
        }
        await settle()
        // Short -> compared: the floor was showing, and the morph must still land on the compared snapshot.
        box.target = comparedA
        await settle()
        #expect(box.morphs.last?.to == comparedA)
        // Compared A -> short -> compared B: B's ridges, never A's, under B's caption.
        box.target = short
        await settle()
        box.target = comparedB
        await settle()
        #expect(box.morphs.last?.to == comparedB)
        #expect(box.morphs.map(\.to) == [comparedA, short, comparedB])
    }

    @Test func foodEatenIsOneSourceUpToNow() async throws {
        let bundle = try await SamplePerson.bundle()
        let foodDay = bundle.foodDay
        let eaten = bundle.food.macroRows.filter { $0.loggedAtEpochSec <= bundle.today.nowEpochSec }
        #expect(!eaten.isEmpty && foodDay.mealTimesSec.compactMap { $0 }.allSatisfy { $0 <= bundle.today.nowEpochSec })
        let expectedKcal = eaten.reduce(0) { $0 + $1.kcal }
        let projectedKcal = foodDay.energyKcal ?? 0
        let curveTotalKcal = foodDay.eatenKcal.compactMap { $0 }.last ?? 0
        #expect(abs(projectedKcal - expectedKcal) < 0.5)
        #expect(abs(curveTotalKcal - projectedKcal) < 0.5)
        #expect(abs((foodDay.proteinG ?? 0) - eaten.reduce(0) { $0 + $1.proteinG }) < 0.001)
    }
}

/// What the F1 test drives: the interferometer's target, and every morph it retargets to.
@Observable
@MainActor
final class InterferometerTargetBox {
    var target: InterferometerSnapshot
    var morphs: [InterferometerMorph] = []

    init(target: InterferometerSnapshot) { self.target = target }
}

private struct InterferometerHost: View {
    let box: InterferometerTargetBox

    var body: some View {
        var view = CausalInterferometerView(metricLabel: "HRV", unit: "ms", compoundName: "Caffeine", snapshot: box.target,
                                            compoundColor: GooseColorRoles.dark.compoundPalette[0])
        view.onRetarget = { box.morphs.append($0) }
        return view
    }
}
