// `JournalCovariateBalance.kt`: prior-day covariate balance (standardised mean difference) between a habit's Yes and No
// days. Date-only journal rows cannot establish same-day pre-exposure stress, so each day joins the previous day's value.

package enum JournalCovariate: String, Sendable, Hashable, CaseIterable {
    case hrv = "Hrv", restingHr = "RestingHr", sleepMinutes = "SleepMinutes"

    package var label: String {
        switch self {
        case .hrv: "prior-morning HRV"
        case .restingHr: "prior-morning resting HR"
        case .sleepMinutes: "prior-night sleep duration"
        }
    }
}

package struct JournalCovariateMeasure: Sendable, Hashable {
    package var covariate: JournalCovariate
    package var yesCovered: Int
    package var noCovered: Int
    package var smd: Double?

    package init(covariate: JournalCovariate, yesCovered: Int, noCovered: Int, smd: Double?) {
        self.covariate = covariate
        self.yesCovered = yesCovered
        self.noCovered = noCovered
        self.smd = smd
    }
}

package struct JournalCovariateBalance: Sendable, Hashable {
    package var measures: [JournalCovariateMeasure]
    package var driver: JournalCovariateMeasure?

    package init(measures: [JournalCovariateMeasure], driver: JournalCovariateMeasure?) {
        self.measures = measures
        self.driver = driver
    }

    static func evaluate(
        yesDates: [PkLocalDate],
        noDates: [PkLocalDate],
        series: [JournalCovariate: [PkLocalDate: Double]],
        threshold: Double
    ) -> JournalCovariateBalance {
        let measures = JournalCovariate.allCases.map { covariate -> JournalCovariateMeasure in
            let values = series[covariate] ?? [:]
            func covered(_ dates: [PkLocalDate]) -> [Double] {
                dates.compactMap { day in values[day.plusDays(-1)].flatMap { $0.isFinite ? $0 : nil } }
            }
            let yes = covered(yesDates)
            let no = covered(noDates)
            var smd: Double?
            if Swift.min(yes.count, no.count) >= JournalImpactEngine.minGroupSize,
               yes.contains(where: { $0 != yes[0] }) || no.contains(where: { $0 != no[0] }) {
                let y = kotlinAverage(yes)
                let n = kotlinAverage(no)
                var yesSs = 0.0
                for v in yes { yesSs += (v - y) * (v - y) }
                var noSs = 0.0
                for v in no { noSs += (v - n) * (v - n) }
                let pooled = ((yesSs + noSs) / Double(yes.count + no.count - 2)).squareRoot()
                if pooled > 0, pooled.isFinite {
                    let d = (y - n) / pooled
                    smd = d.isFinite ? d : nil
                }
            }
            return JournalCovariateMeasure(covariate: covariate, yesCovered: yes.count, noCovered: no.count, smd: smd)
        }
        // `filter { |smd| > threshold }.maxByOrNull { |smd| }`: the first of equal maxima wins.
        var driver: JournalCovariateMeasure?
        for m in measures {
            guard let smd = m.smd, Swift.abs(smd) > threshold else { continue }
            if let best = driver?.smd, !(Swift.abs(smd) > Swift.abs(best)) { continue }
            driver = m
        }
        return JournalCovariateBalance(measures: measures, driver: driver)
    }
}
