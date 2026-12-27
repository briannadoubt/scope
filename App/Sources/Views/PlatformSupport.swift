import SwiftUI
import UniformTypeIdentifiers
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

// The few places where SwiftUI differs between iPhone, iPad, Mac, Vision Pro,
// Apple TV and Apple Watch. Views use these instead of checking the platform.

extension Color {
    /// The fill behind columns, graph nodes and code blocks.
    static var panel: Color {
        #if os(iOS)
        Color(uiColor: .secondarySystemBackground)
        #elseif os(macOS)
        Color(nsColor: .underPageBackgroundColor)
        #else
        Color.gray.opacity(0.18)
        #endif
    }

    /// The fill of a card that sits on a panel.
    static var card: Color {
        #if os(iOS)
        Color(uiColor: .systemBackground)
        #elseif os(macOS)
        Color(nsColor: .controlBackgroundColor)
        #else
        Color.gray.opacity(0.3)
        #endif
    }
}

extension ToolbarItemPlacement {
    static var leadingBar: ToolbarItemPlacement {
        #if os(macOS)
        .navigation
        #else
        .topBarLeading
        #endif
    }

    static var trailingBar: ToolbarItemPlacement {
        #if os(macOS)
        .primaryAction
        #else
        .topBarTrailing
        #endif
    }
}

extension View {
    @ViewBuilder
    func inlineTitle() -> some View {
        #if os(macOS) || os(tvOS)
        self
        #else
        navigationBarTitleDisplayMode(.inline)
        #endif
    }

    /// Text that can be selected and copied, where the platform allows it.
    @ViewBuilder
    func selectableText() -> some View {
        #if os(tvOS) || os(watchOS)
        self
        #else
        textSelection(.enabled)
        #endif
    }

    /// An address, code or key: nothing should be capitalized or corrected.
    @ViewBuilder
    func exactInput(_ kind: ExactInput = .text) -> some View {
        #if os(macOS)
        autocorrectionDisabled()
        #elseif os(watchOS)
        autocorrectionDisabled().textInputAutocapitalization(.never)
        #else
        autocorrectionDisabled()
            .textInputAutocapitalization(.never)
            .keyboardType(kind.keyboard)
        #endif
    }

    /// Forms and sheets need a size of their own on the Mac.
    @ViewBuilder
    func sheetSize() -> some View {
        #if os(macOS)
        frame(minWidth: 480, idealWidth: 520, minHeight: 440, idealHeight: 560)
        #else
        self
        #endif
    }

    /// A tap in the hand or on the wrist once something worked.
    @ViewBuilder
    func feelsSuccess(when isDone: Bool) -> some View {
        #if os(visionOS)
        self
        #else
        sensoryFeedback(.success, trigger: isDone) { _, isDone in isDone }
        #endif
    }

    /// The outline of a view while it is held or dragged.
    @ViewBuilder
    func liftShape(_ shape: some Shape) -> some View {
        #if os(iOS) || os(visionOS)
        contentShape([.contextMenuPreview, .dragPreview], shape)
        #else
        self
        #endif
    }

    /// Text the Apple TV remote can move to. A TV screen scrolls only by moving
    /// the focus, so text nobody can focus on can't be scrolled to.
    @ViewBuilder
    func remoteReadable() -> some View {
        #if os(tvOS)
        modifier(RemoteReadable())
        #else
        self
        #endif
    }

    @ViewBuilder
    func groupedForm() -> some View {
        #if os(tvOS) || os(watchOS)
        self
        #else
        formStyle(.grouped)
        #endif
    }
}

#if os(tvOS)
private struct RemoteReadable: ViewModifier {
    @FocusState private var isFocused: Bool

    func body(content: Content) -> some View {
        content
            .frame(maxWidth: .infinity, alignment: .leading)
            .background {
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .fill(.white.opacity(isFocused ? 0.18 : 0))
                    .padding(-10)
            }
            .focusable()
            .focused($isFocused)
    }
}
#endif

enum ExactInput {
    case text, address, digits

    #if canImport(UIKit) && !os(watchOS)
    var keyboard: UIKeyboardType {
        switch self {
        case .text: .default
        case .address: .URL
        case .digits: .numberPad
        }
    }
    #endif
}

/// A text box for several lines. Apple TV has no multi-line editor.
struct LongTextField: View {
    let prompt: LocalizedStringKey
    @Binding var text: String

    var body: some View {
        #if os(tvOS) || os(watchOS)
        TextField(prompt, text: $text, axis: .vertical)
        #else
        TextEditor(text: $text)
            .frame(minHeight: 120)
            .accessibilityLabel(prompt)
        #endif
    }
}

@MainActor
enum Device {
    /// What the person's other devices call this one.
    static var name: String {
        get { UserDefaults.standard.string(forKey: "deviceName") ?? usualName }
        set {
            let name = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
            UserDefaults.standard.set(name.isEmpty ? nil : String(name.prefix(60)), forKey: "deviceName")
        }
    }

    private static var usualName: String {
        #if os(macOS)
        Host.current().localizedName ?? "Mac"
        #elseif os(watchOS)
        "Apple Watch"
        #else
        UIDevice.current.name
        #endif
    }

    /// What this is, such as iPhone. The history of a board on this device says who
    /// made a change, and with no account that is all there is to say.
    static var kind: String {
        #if os(macOS)
        "Mac"
        #elseif os(watchOS)
        "Apple Watch"
        #else
        UIDevice.current.model
        #endif
    }

    /// Apple TV and Apple Watch have no clipboard.
    static let canCopy: Bool = {
        #if os(tvOS) || os(watchOS)
        false
        #else
        true
        #endif
    }()

    /// For something that shouldn't stay on the clipboard, or reach other devices through it.
    static func copySecret(_ text: String) {
        #if os(macOS)
        copy(text)
        NSPasteboard.general.setData(Data(), forType: .init("org.nspasteboard.ConcealedType"))
        #elseif !os(tvOS) && !os(watchOS)
        UIPasteboard.general.setItems(
            [[UTType.utf8PlainText.identifier: text]], options: [.localOnly: true, .expirationDate: Date(timeIntervalSinceNow: 10 * 60)]
        )
        #endif
    }

    static func copy(_ text: String) {
        #if os(macOS)
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(text, forType: .string)
        #elseif !os(tvOS) && !os(watchOS)
        UIPasteboard.general.string = text
        #endif
    }
}
