import GooseAppState
import SwiftUI

extension Color {
    /// Compose `Color(0xAARRGGBB)` is sRGB with straight alpha; so is this. Shared with the widget extension, so both
    /// processes draw the generated `GooseColorRoles` and neither carries a colour literal.
    init(goose rgba: RGBA8) {
        self.init(.sRGB, red: Double(rgba.red) / 255, green: Double(rgba.green) / 255, blue: Double(rgba.blue) / 255,
                  opacity: Double(rgba.alpha) / 255)
    }
}
