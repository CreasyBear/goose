import Foundation
import os

/// Whether this is the sample: the pages show the sample person, or are on the way to or from them. The twin of `InSample.kt`.
///
/// `GooseSourcesController.inSample` is the one answer, and `GooseAppModel.inSample` hands it to the pages. It is the question to ask
/// before something leaves the app or reaches a part of the phone (the strap, Apple Health, a widget, a file the user chose, the
/// camera, the network, the phone's Settings), and before a page offers it. It is yes from the tap that asks for the sample until the
/// user's own data shows again, so what was asked for on one side never ends on the other.
///
/// It is not a question before a page reads or writes. `GooseAppModel.store` is the store that shows, whoever it belongs to.
enum GooseInSample {
    /// What a row says when what it offers is off in the sample.
    static let note = "Not in sample data"

    /// The answer, from what shows, what was asked for last, and whether the one is on its way to the other. They change one after
    /// another, so each of them alone says "no" for a moment in which something could still leave.
    static func isSample(shows mode: GooseDataMode, isRequested: Bool, isSwitching: Bool) -> Bool {
        mode == .demo || isRequested || isSwitching
    }

    /// Whose the files are that the app keeps beside its stores and settings: a dose that is not saved yet, lab reports, crash logs.
    enum Files: Equatable, Sendable {
        case users
        /// While the sample opens or closes: nothing is kept.
        case nobodys
        /// The sample's, which goes with it, or a gate's launch over stores of its own.
        case folder(URL)
    }

    /// For code that has no model to ask. Only `GooseSourcesController` sets it, in the same step as the stores that show.
    static var files: Files {
        get { box.withLock { $0 } }
        set { box.withLock { $0 = newValue } }
    }
    private static let box = OSAllocatedUnfairLock(initialState: Files.users)

    /// The folder those files lie in. Every one of them asks here, and none names Application Support by itself. For a backup or a
    /// restore, which are of one pair of stores and not of what shows, `whose` says whose.
    static func folder(of whose: Files = GooseInSample.files) throws -> URL {
        switch whose {
        case .users:
            return try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        case .nobodys: throw CocoaError(.fileNoSuchFile)
        case .folder(let own): return own
        }
    }
}

extension GooseSourcesController {
    var inSample: Bool {
        GooseInSample.isSample(shows: mode, isRequested: prefsStore.prefs.demoMode, isSwitching: isSwitchingSample)
    }
}

extension GooseAppModel {
    /// Also in a gate's launch on the sample person. Its stores are its own and live, so the sources do not call it the sample. Its
    /// pages show the sample person all the same, and what is outside the app is as little theirs.
    var inSample: Bool { sources.inSample || patientSeed == .sample }

    /// The three older names of the same answer, for pages that are not rebuilt yet.
    var liveSourcesAllowed: Bool { !inSample }
    var liveStrapControlsAllowed: Bool { !inSample }
    var isSampleActive: Bool { inSample }

    /// The user's strap, for a page. There is none in the sample: it goes on recording into the user's own store
    /// (`GooseSourcesController.strap`), and no page says how it is or tells it anything.
    var strap: GooseStrapLink? { inSample ? nil : sources.strap }
}

extension GooseRoute {
    /// A page that is about nothing but what is outside the app: a backup is made of the user's own data and goes back into it,
    /// Apple Health is theirs, and Diagnostics reports on their strap and their phone. In the sample no row leads there, and each
    /// says so before the tap. The twin of `isOffInSample` in `GooseRouter.kt`.
    var isOffInSample: Bool {
        switch self {
        case .backupRestore, .privacyHealthData, .hardwareTelemetry, .hardwareTelemetryTab(.diagnostics): true
        default: false
        }
    }
}
