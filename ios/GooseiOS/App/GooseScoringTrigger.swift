import Foundation

/// Why a scoring pass is asked for. A pass runs `CoreAnalysis` over 21 days (`GooseAnalysisRunner`), so only an event
/// that can change a score starts one:
/// - the launch;
/// - a finished history batch: a strap offload (`GooseStrapLink`'s `onSync`, when a backfill ends or a
///   `HISTORY_COMPLETE` stamps `lastSyncedAt`), an Apple Health sync that wrote rows, or an archive import;
/// - a switch of data source (sample data on or off);
/// - the wearer leaves a page that holds their body details (the runner scores only if one of them changed);
/// - a return to the foreground (the runner scores only if the offload ledger is dirty).
///
/// A store commit on its own never starts one. The strap's live heart-rate stream flushes a commit about every 30 s
/// while it is connected (`Collector`, 64 frames or 30 s), and the commit carries no sign of whether it held history or
/// live samples. Its data stays queued in the ledger and is scored with the next batch, or on the next foreground at
/// the latest, so a newly offloaded night is always scored without the owner doing anything.
enum GooseScoringTrigger: Equatable, Sendable, CaseIterable {
    case launch
    case strapHistoryBatch
    case healthSync
    case archiveImport
    case sourceChanged
    case bodyDetails
    case foreground
    /// Named so the refusal is written down: no store commit path asks for scoring, and one that did would be refused.
    case storeCommit

    var startsScoring: Bool {
        switch self {
        case .launch, .strapHistoryBatch, .healthSync, .archiveImport, .sourceChanged, .bodyDetails, .foreground: true
        case .storeCommit: false
        }
    }
}
