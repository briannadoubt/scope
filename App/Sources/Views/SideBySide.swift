import SwiftUI

/// A main view with an inspector beside it where there's room, and in a sheet
/// where there isn't.
///
/// - iPad and Mac use the system inspector, whose edge can be dragged.
/// - Vision Pro has no system inspector, so it gets a panel that works alike.
/// - iPhone Duo folds down the middle, so it uses an arrangement view, which
///   keeps each half clear of the fold and stacks them when held upright.
/// - Apple TV has no pointer to drag with, so it shows details full screen.
struct SideBySide<Primary: View, Inspector: View>: View {
    @Binding var isPresented: Bool
    @ViewBuilder let primary: Primary
    @ViewBuilder let inspector: Inspector

    @Environment(\.horizontalSizeClass) private var width
    #if os(iOS)
    @State private var showsSheet = false
    #endif

    var body: some View {
        #if os(tvOS)
        primary.fullScreenCover(isPresented: $isPresented) {
            inspector.presentationBackground(.ultraThickMaterial)
        }
        #elseif os(visionOS)
        ResizablePanel(isPresented: isPresented) { primary } panel: { inspector }
        #elseif os(iOS)
        if #available(iOS 27.1, *), UIDevice.current.userInterfaceIdiom == .phone {
            // Not a guess at the screen size: only an iPhone can have a fold.
            foldable
        } else {
            systemInspector
        }
        #else
        systemInspector
        #endif
    }

    #if os(iOS) || os(macOS)
    private var systemInspector: some View {
        primary.inspector(isPresented: $isPresented) {
            inspectorContent.inspectorColumnWidth(
                min: InspectorWidth.min, ideal: InspectorWidth.ideal, max: InspectorWidth.max
            )
        }
    }
    #endif

    #if os(macOS)
    /// The Mac keeps a hidden inspector's buttons in the window's toolbar, so
    /// its content goes away with it.
    @ViewBuilder
    private var inspectorContent: some View {
        if isPresented { inspector } else { Color.clear }
    }
    #else
    private var inspectorContent: Inspector { inspector }
    #endif

    #if os(iOS)
    @available(iOS 27.1, *)
    private var foldable: some View {
        let isBeside = isPresented && width == .regular
        return ArrangementView {
            primary.splitArrangementLayoutRatio(isBeside ? nil : 1)
        } secondary: {
            if isBeside { inspector }
        }
        .arrangementViewStyle(.split)
        .sheet(isPresented: $showsSheet) { inspector }
        .onChange(of: isPresented && !isBeside, initial: true) { showsSheet = $1 }
        .onChange(of: showsSheet) {
            // Opening the phone also ends the sheet. The ticket stays open then,
            // and moves beside the board.
            if !showsSheet, width != .regular { isPresented = false }
        }
    }
    #endif
}

enum InspectorWidth {
    static let min: CGFloat = 300
    static let ideal: CGFloat = 380
    static let max: CGFloat = 640
}

#if os(visionOS)
/// A trailing panel with a handle to drag. It remembers its width, and
/// double-tapping the handle resets it, as with a system inspector.
private struct ResizablePanel<Content: View, Panel: View>: View {
    let isPresented: Bool
    @ViewBuilder let content: Content
    @ViewBuilder let panel: Panel

    @SceneStorage("inspectorWidth") private var savedWidth = Double(InspectorWidth.ideal)
    @GestureState private var drag: CGFloat = 0

    var body: some View {
        GeometryReader { window in
            let width = clamp(savedWidth - drag, in: window.size.width)
            HStack(spacing: 0) {
                content.frame(maxWidth: .infinity)
                if isPresented {
                    handle(in: window.size.width)
                    panel.frame(width: width)
                }
            }
        }
        .coordinateSpace(.named("panel"))
    }

    private func clamp(_ width: CGFloat, in total: CGFloat) -> CGFloat {
        // The board keeps at least half of a small window.
        min(max(width, InspectorWidth.min), max(InspectorWidth.min, min(InspectorWidth.max, total / 2)))
    }

    private func handle(in total: CGFloat) -> some View {
        Capsule()
            .fill(.secondary)
            .frame(width: 6, height: 60)
            .frame(width: 28)
            .frame(maxHeight: .infinity)
            .contentShape(.rect)
            .hoverEffect()
            .gesture(
                DragGesture(minimumDistance: 1, coordinateSpace: .named("panel"))
                    .updating($drag) { value, drag, _ in drag = value.translation.width }
                    .onEnded { savedWidth = clamp(savedWidth - $0.translation.width, in: total) }
            )
            .onTapGesture(count: 2) { savedWidth = InspectorWidth.ideal }
            .accessibilityElement()
            .accessibilityLabel("Inspector width")
            .accessibilityValue("\(Int(clamp(savedWidth, in: total))) points")
            .accessibilityAdjustableAction { direction in
                savedWidth = clamp(savedWidth + (direction == .increment ? 40 : -40), in: total)
            }
    }
}
#endif
