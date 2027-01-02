import SwiftUI
import WidgetKit

/// The widget extension entry point, wired like upstream `NOOPWidgetBundle`
/// (`up:StrandiOSWidgets/NOOPWidgetBundle.swift`): Goose's dose widget, whose AppIntents run in this process, and the
/// `GooseDoseActivityAttributes` Live Activity (iOS only: ActivityKit is unavailable on macOS and Mac Catalyst). One
/// extension for both; no coach, watch, HR, stress, lift or sync.
@main
struct GooseWidgetBundle: WidgetBundle {
    var body: some Widget {
        GooseDoseWidget()
        #if canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst)
        GooseDoseLiveActivity()
        #endif
    }
}
