import Foundation
import StrandAnalytics

extension String {
    package var localizedCatalogValue: String {
        #if os(Android)
        CoreLocalization.lookup(self) ?? self
        #else
        Bundle.main.localizedString(forKey: self, value: self, table: nil)
        #endif
    }
}
