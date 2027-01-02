import Foundation
import GooseAppState
import SwiftUI
import Testing
import WidgetKit
@testable import GooseiOS

@MainActor
struct GooseDoseWidgetContrastTests {
    private let roles = GooseColorRoles.dark

    /// A redacted timeline entry with a due and a later dose, without any action tokens.
    private func scheduled() throws -> GooseDoseWidgetSnapshot {
        let entry = """
        {
          "dayIso": "2026-11-20", "hideCompoundNames": true,
          "due": [{"scheduleId":"a","compoundId":"","name":"Scheduled","atSec":1795166100,"overdue":false}],
          "next": {"scheduleId":"b","compoundId":"","name":"Scheduled","atSec":1795169700,"overdue":false}
        }
        """
        return try JSONDecoder().decode(GooseDoseWidgetSnapshot.self, from: Data(entry.utf8))
    }

    @Test func setupInstructionUsesLightInkAcrossHomeScreenAppearances() throws {
        for family: WidgetFamily in [.systemSmall, .systemMedium] {
            for scheme: ColorScheme in [.light, .dark] {
                for size: DynamicTypeSize in [.large, .accessibility3] {
                    let image = try render(nil, family: family, scheme: scheme, size: size)
                    #expect(image.contains(roles.contentPrimary), "Setup missing on \(family), \(scheme), \(size)")
                }
            }
        }
    }

    @Test func mediumNextTimeRemainsReadableAlongsideDueTime() throws {
        let snapshot = try scheduled()
        for scheme: ColorScheme in [.light, .dark] {
            for size: DynamicTypeSize in [.large, .accessibility3] {
                let image = try render(snapshot, family: .systemMedium, scheme: scheme, size: size)
                #expect(image.contains(roles.signalAmber))
                #expect(image.contains(roles.contentSecondary))
                // Only the Next line uses primary in this fixture. The same entry on small omits it.
                #expect(image.contains(roles.contentPrimary), "Next missing on \(scheme), \(size)")
                let small = try render(snapshot, family: .systemSmall, scheme: scheme, size: size)
                #expect(!small.contains(roles.contentPrimary))
                #expect(small.contains(roles.signalAmber))
            }
        }
    }

    @Test func placeholderWithASnapshotRendersOnlyTheSetupPlaceholder() throws {
        let snapshot = try scheduled()
        for scheme: ColorScheme in [.light, .dark] {
            let empty = try render(nil, family: .systemMedium, scheme: scheme, size: .large, redaction: .placeholder)
            let held = try render(snapshot, family: .systemMedium, scheme: scheme, size: .large, redaction: .placeholder)
            #expect(held == empty)
            #expect(held.count > 1)
        }
    }

    @Test func hostSurfacesFollowTheHostForeground() throws {
        let snapshot = try scheduled()
        let surfaces: [(WidgetFamily, WidgetRenderingMode, Bool)] = [
            (.systemSmall, .accented, true), (.systemMedium, .fullColor, false),
            (.accessoryRectangular, .vibrant, false), (.accessoryCircular, .fullColor, true)
        ]
        for (family, mode, background) in surfaces {
            for state in [nil, snapshot] {
                let image = try render(state, family: family, scheme: .light, size: .large,
                                       mode: mode, showsBackground: background, surface: .white)
                let hasDarkInk = image.contains { $0.red < 50 && $0.green < 50 && $0.blue < 50 }
                #expect(hasDarkInk, "No host ink for \(family), \(mode)")
                #expect(!image.contains(roles.signalAmber))
                #expect(!image.contains(roles.contentSecondary))
            }
        }
    }

    private func render(_ snapshot: GooseDoseWidgetSnapshot?, family: WidgetFamily, scheme: ColorScheme,
                        size: DynamicTypeSize, mode: WidgetRenderingMode = .fullColor,
                        showsBackground: Bool = true, surface: Color? = nil,
                        redaction: RedactionReasons = []) throws -> Set<RGBA8> {
        let view = DoseWidgetContent(snapshot: snapshot, family: family, unavailableLabel: "Open Goose to finish setup",
                                     showsBackground: showsBackground)
            .padding(16)
            .frame(width: family == .systemMedium ? 350 : 164, height: 164)
            .background(surface ?? Color(goose: roles.surfaceVoid))
            .environment(\.colorScheme, scheme)
            .environment(\.dynamicTypeSize, size)
            .environment(\.widgetRenderingMode, mode)
            .redacted(reason: redaction)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 3
        let image = try #require(renderer.cgImage)
        let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
        let context = try #require(CGContext(data: nil, width: image.width, height: image.height,
            bitsPerComponent: 8, bytesPerRow: image.width * 4, space: space,
            bitmapInfo: CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue))
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        let pixels = try #require(context.data).assumingMemoryBound(to: UInt32.self)
        var colors = Set<RGBA8>()
        for i in 0..<(image.width * image.height) {
            colors.insert(RGBA8(rasterPixel: UInt32(bigEndian: pixels[i])))
        }
        return colors
    }
}
