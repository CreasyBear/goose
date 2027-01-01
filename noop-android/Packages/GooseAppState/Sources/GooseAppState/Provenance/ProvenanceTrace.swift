package enum ProvenanceReliability: Sendable, Codable, Equatable {
    case calibrated
    case derived
    case lowLock
    case insufficientEvidence(minRequired: Int, observed: Int)
    case unavailable
}

/// Uncertainty of a sample mean (JCGM 100:2008 §4.2, Annex G.3). The confidence interval
/// assumes independent observations and, for small samples, normally distributed errors.
package struct TypeAUncertainty: Sendable, Codable, Equatable {
    package let sampleCount: Int
    package let mean: Double
    package let sampleStdDev: Double?
    package let standardError: Double?
    package let degreesOfFreedom: Int
    package let ci95HalfWidth: Double?
}

/// Evidence for a Type B evaluation (JCGM 100:2008 §4.3), not a numerical uncertainty budget.
package struct TypeBProvenance: Sendable, Codable, Equatable {
    package let originKind: String
    package let sourceId: String
    package let metrologyEpochId: String?
    package let firmwareVersion: String?
    package let algorithmVersion: String?
    package let sensorLockFraction: Double?
    package let quarantinedBeatCount: Int
    package let acceptedBeatCount: Int

    package init(originKind: String, sourceId: String, metrologyEpochId: String? = nil,
                firmwareVersion: String? = nil, algorithmVersion: String? = nil,
                sensorLockFraction: Double? = nil, quarantinedBeatCount: Int, acceptedBeatCount: Int) {
        self.originKind = originKind
        self.sourceId = sourceId
        self.metrologyEpochId = metrologyEpochId
        self.firmwareVersion = firmwareVersion
        self.algorithmVersion = algorithmVersion
        self.sensorLockFraction = sensorLockFraction
        self.quarantinedBeatCount = quarantinedBeatCount
        self.acceptedBeatCount = acceptedBeatCount
    }
}

package struct ProvenanceTrace: Sendable, Codable, Equatable {
    package let metricKey: String
    package let logicalDay: String
    package let nightRef: NightRef?
    package let reliability: ProvenanceReliability
    package let typeA: TypeAUncertainty?
    package let typeB: TypeBProvenance
    package let changepointDays: [String]
    package let notes: [String]
}

package enum ProvenanceTraceBuilder {
    /// Use only finite observations. Like the unstable-reading indication in EBU Tech 3341 §2.4,
    /// report insufficient evidence below the metric's minimum instead of presenting a confidence interval.
    /// At least two observations are required even if the requested minimum is lower.
    package static func build(metricKey: String, logicalDay: String, nightRef: NightRef? = nil,
                             reliability: ProvenanceReliability, samples: [Double], minRequired: Int,
                             typeB: TypeBProvenance, changepointDays: [String] = [],
                             notes: [String] = []) -> ProvenanceTrace {
        let minimum = max(2, minRequired)
        var count = 0
        var mean = 0.0
        var squaredDeviations = 0.0
        for sample in samples where sample.isFinite {
            count += 1
            let delta = sample - mean
            mean += delta / Double(count)
            squaredDeviations += delta * (sample - mean)
        }

        let df = count - 1
        let enough = count >= minimum
        let typeA: TypeAUncertainty?
        if count > 0, mean.isFinite, squaredDeviations.isFinite {
            let sd = df > 0 ? (squaredDeviations / Double(df)).squareRoot() : nil
            let se = enough ? sd.map { $0 / Double(count).squareRoot() } : nil
            let halfWidth = se.map { $0 * (df <= t95.count ? t95[df - 1] : 1.96) }
            typeA = TypeAUncertainty(sampleCount: count, mean: mean, sampleStdDev: sd,
                                     standardError: se, degreesOfFreedom: df, ci95HalfWidth: halfWidth)
        } else {
            typeA = nil
        }
        return ProvenanceTrace(metricKey: metricKey, logicalDay: logicalDay, nightRef: nightRef,
                               reliability: enough ? reliability : .insufficientEvidence(minRequired: minimum, observed: count),
                               typeA: typeA, typeB: typeB, changepointDays: changepointDays, notes: notes)
    }

    // Student-t quantiles t_(0.975, df), for two-sided 95% intervals at df = 1...30.
    private static let t95 = [
        12.7062047364, 4.3026527297, 3.1824463053, 2.7764451052, 2.5705818356,
        2.4469118511, 2.3646242516, 2.3060041352, 2.2621571629, 2.2281388520,
        2.2009851601, 2.1788128297, 2.1603686565, 2.1447866879, 2.1314495456,
        2.1199052992, 2.1098155778, 2.1009220402, 2.0930240544, 2.0859634473,
        2.0796138447, 2.0738730679, 2.0686576104, 2.0638985616, 2.0595385528,
        2.0555294386, 2.0518305165, 2.0484071418, 2.0452296421, 2.0422724563,
    ]
}
