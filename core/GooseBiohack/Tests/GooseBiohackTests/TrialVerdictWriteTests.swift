import Testing
@testable import GooseBiohack

struct TrialVerdictWriteTests {
    private let now: Int64 = 1_798_564_955

    private func cedar(taken: Bool? = nil) throws -> TrialRecord {
        let first = try #require(PkLocalDate(iso: "2026-11-22"))
        func days(_ start: Int, _ count: Int, _ level: Double, _ answer: Bool?) -> [DailyTrialObservation] {
            (0..<count).map { index in
                DailyTrialObservation(date: first.plusDays(Int64(start + index)).description,
                                      metricValue: level + Double(index % 3), doseTaken: answer)
            }
        }
        var trial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-618", hypothesisId: "H-618", hypothesisStatement: "Cedar shifts HRV_MS",
            competingHypothesis: "H0: No systematic shift beyond day-to-day variation", compound: "Cedar",
            doseMg: 200, timingRule: "Daily", primaryMetric: .hrvMs, expectedDirection: .increase,
            frozenAtEpochSec: 1_795_276_800)
        trial = try Nof1ProtocolEngine.beginBaselineGate(trial, nowSec: 1_795_276_800)
        trial.baselineObservations = days(0, 14, 50, nil)
        trial = try Nof1ProtocolEngine.startActiveStack(trial, nowSec: 1_796_486_400)
        trial.activeObservations = days(14, 14, 90, taken)
        trial = try Nof1ProtocolEngine.beginWashout(trial, nowSec: 1_797_696_000)
        trial.washoutObservations = days(28, 7, 50, false)
        return try Nof1ProtocolEngine.enterVerdictAudit(trial, nowSec: 1_798_300_800)
    }

    @Test func cedarRejectsImpossibleConfirmationBeforeWritingEitherRecord() async throws {
        let stamp = now
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { stamp })
        let trial = try cedar()
        try await store.saveTrial(trial)
        let revision = try await store.journalRevision()
        let undo = try await store.undoable()
        let legitimate = try Nof1ProtocolEngine.finalizeVerdict(trial, evidenceId: "E-619", nowSec: now)
        #expect(legitimate.state == .confounded)
        #expect(legitimate.evidence?.adherencePct == 0)
        #expect(legitimate.evidence?.rationale.contains("below 80%") == true)

        // Reproduce the old client payload, then a proposal that changes its own input days.
        var invalid = trial.transitionTo(.confirmed, now, "Finalized CONFIRMED")
        invalid.evidence = legitimate.evidence
        invalid.evidence?.verdict = .confirmed
        invalid.evidence?.effect = BlockBootstrapResult(
            metric: .hrvMs, pointEstimate: 40, ciLower95: 39.38605938648508, ciUpper95: 40.61394061351492,
            baselineMeanResidual: 0, activeMeanResidual: 40, baselineCount: 14, activeCount: 14,
            blockLengthDays: 3, bootstrapIterations: 500, practicalThreshold: 3)
        let substituted = try Nof1ProtocolEngine.finalizeVerdict(cedar(taken: true), evidenceId: "E-619", nowSec: now)
        for candidate in [invalid, substituted] {
            do {
                _ = try await store.commitTrial(candidate, change: .update, expectedRevision: revision, nowSec: now)
                Issue.record("Accepted an impossible confirmation")
            } catch SqliteBiohackStore.TrialConflict.stale {}
            #expect(try await store.journalRevision() == revision)
            #expect(try await store.listTrials() == [trial])
            #expect(try await store.listEvidence().isEmpty)
            #expect(try await store.undoable() == undo)
        }
        let saved = try await store.commitTrial(legitimate, change: .update, expectedRevision: revision, nowSec: now)
        #expect(saved == revision + 1)
        #expect(try await store.listTrials() == [legitimate])
        let finding = try #require(legitimate.evidence)
        #expect(try await store.listEvidence() == [finding])
    }

    @Test func eligibleConfirmationAndEarlyEndRemainDistinct() async throws {
        let stamp = now
        for early in [false, true] {
            let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { stamp })
            let trial = try cedar(taken: true)
            try await store.saveTrial(trial)
            let revision = try await store.journalRevision()
            let next = early ? try Nof1ProtocolEngine.endActiveTrial(trial, nowSec: now)
                : try Nof1ProtocolEngine.finalizeVerdict(trial, evidenceId: "E-619", nowSec: now)
            _ = try await store.commitTrial(next, change: .update, expectedRevision: revision, nowSec: now)
            #expect(next.state == (early ? .inconclusive : .confirmed))
            #expect(try await store.listTrials() == [next])
            #expect(try await store.listEvidence().count == (early ? 0 : 1))
        }
    }
}
