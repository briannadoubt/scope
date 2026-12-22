import SwiftUI

/// A main view with details beside it once something is selected.
///
/// iPhone Duo folds down the middle, so it uses an arrangement view, which
/// keeps each half clear of the fold and stacks them when held upright. Other
/// wide screens and older systems get a plain side panel.
struct SideBySide<Primary: View, Secondary: View>: View {
    let showsSecondary: Bool
    @ViewBuilder let primary: Primary
    @ViewBuilder let secondary: Secondary

    var body: some View {
        #if os(iOS)
        if #available(iOS 27.1, *) {
            ArrangementView {
                primary
                    .splitArrangementLayoutRatio(showsSecondary ? nil : 1)
            } secondary: {
                if showsSecondary { secondary }
            }
            .arrangementViewStyle(.split)
        } else {
            panel
        }
        #else
        panel
        #endif
    }

    private var panel: some View {
        HStack(spacing: 0) {
            primary.frame(maxWidth: .infinity)
            if showsSecondary {
                Divider()
                secondary.frame(width: 400)
                    .transition(.move(edge: .trailing))
            }
        }
    }
}
