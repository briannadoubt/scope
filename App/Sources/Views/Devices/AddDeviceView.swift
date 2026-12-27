#if !os(tvOS) && !os(watchOS)
import SwiftUI
import UniformTypeIdentifiers

/// Adds a device to the person's own, or this one to theirs. Each side shows a code or
/// scans one, and both show the same emoji before anything is shared.
struct AddDeviceView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var adding: AddingDevice
    @State private var isScanning: Bool
    private let scanned: MeetingCode?

    /// `scanned` is a code the system's camera already read.
    init(letsIn: Bool, sync: DeviceSync, scanned: MeetingCode? = nil) {
        _adding = State(initialValue: AddingDevice(letsIn: letsIn, sync: sync))
        #if os(iOS)
        // The new device is usually the one in the hand.
        _isScanning = State(initialValue: !letsIn && scanned == nil)
        #else
        _isScanning = State(initialValue: false)
        #endif
        self.scanned = scanned
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 24) { content }
                    .multilineTextAlignment(.center)
                    .padding(24)
                    .frame(maxWidth: 460)
                    .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
            .navigationTitle(adding.letsIn ? "Add a Device" : "Join Your Devices")
            .inlineTitle()
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    if !isDone { Button("Cancel") { dismiss() } }
                }
            }
            .animation(reduceMotion ? nil : .smooth, value: adding.step)
        }
        .onAppear {
            if let scanned { adding.answer(scanned) } else if !isScanning { adding.show() }
        }
        .onDisappear { adding.stop() }
        .feelsSuccess(when: isDone)
    }

    private var isDone: Bool { if case .done = adding.step { true } else { false } }

    @ViewBuilder
    private var content: some View {
        if isScanning {
            ScanStep(letsIn: adding.letsIn, found: answer) {
                isScanning = false
                adding.show()
            }
        } else {
            switch adding.step {
            case .preparing: Waiting("Getting ready…")
            case .showing(let code):
                ShowStep(code: code, letsIn: adding.letsIn, again: adding.show, found: answer) {
                    adding.stop()
                    isScanning = true
                }
            case .meeting: Waiting("Connecting to your other device…")
            case .comparing(let emoji, let asking):
                CompareStep(emoji: emoji, letsIn: adding.letsIn, asking: asking, letIn: adding.letIn) { dismiss() }
            case .finishing: Waiting("Sharing your boards…")
            case .done(let name): DoneStep(name: name) { dismiss() }
            case .failed(let problem): FailedStep(problem: problem, again: adding.show)
            }
        }
    }

    private func answer(_ code: MeetingCode) {
        isScanning = false
        adding.answer(code)
    }
}

private struct Waiting: View {
    let text: LocalizedStringKey
    init(_ text: LocalizedStringKey) { self.text = text }

    var body: some View {
        ProgressView { Text(text) }
            .controlSize(.large)
            .padding(.vertical, 120)
    }
}

private struct ShowStep: View {
    let code: MeetingCode
    let letsIn: Bool
    let again: () -> Void
    let found: (MeetingCode) -> Void
    let scan: () -> Void
    @State private var hasExpired = false

    var body: some View {
        if let picture = QRCode(code.url.absoluteString) {
            QRCodeView(code: picture)
                .frame(maxWidth: 320)
                .opacity(hasExpired ? 0.15 : 1)
                .overlay {
                    if hasExpired { Button("Show a New Code", action: again).buttonStyle(.borderedProminent).controlSize(.large) }
                }
                .task(id: code.url) {
                    hasExpired = false
                    try? await Task.sleep(for: .seconds(5 * 60))
                    if !Task.isCancelled { hasExpired = true }
                }
        }
        VStack(spacing: 8) {
            Text("Scan this with your other device").font(.title3.weight(.semibold))
            Text(letsIn
                ? "Open the camera there, or choose “I Have Scope on Another Device” in Scope."
                : "On the device that has your boards, open Scope's settings and choose Add a Device.")
                .foregroundStyle(.secondary)
        }
        VStack(spacing: 12) {
            #if os(iOS)
            Button("Scan a Code Instead", systemImage: "qrcode.viewfinder", action: scan).buttonStyle(.bordered)
            #endif
            NoCamera(code: code, found: found)
        }
        .controlSize(.large)
    }
}

/// For two devices without a camera between them.
private struct NoCamera: View {
    let code: MeetingCode
    let found: (MeetingCode) -> Void
    @State private var isCopied = false
    @State private var isWrong = false

    var body: some View {
        DisclosureGroup("No camera?") {
            VStack(spacing: 12) {
                Text("Copy the code on one device and paste it on the other. It works once, for five minutes.")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                ViewThatFits {
                    HStack { buttons }
                    VStack { buttons }
                }
                .controlSize(.regular)
                if isWrong { Text("That isn't a code from Scope.").foregroundStyle(.red) }
            }
            .padding(.top, 12)
        }
        .frame(maxWidth: 340)
    }

    @ViewBuilder
    private var buttons: some View {
        Button(isCopied ? "Copied" : "Copy Code", systemImage: isCopied ? "checkmark" : "doc.on.doc") {
            Device.copy(code.url.absoluteString)
            isCopied = true
        }
        .buttonStyle(.bordered)
        PasteButton(payloadType: String.self) { texts in
            let pasted = texts.lazy.compactMap(MeetingCode.init(text:)).first
            Task { @MainActor in if let pasted { found(pasted) } else { isWrong = true } }
        }
    }
}

private struct ScanStep: View {
    let letsIn: Bool
    let found: (MeetingCode) -> Void
    let show: () -> Void

    var body: some View {
        #if os(iOS)
        CodeScanner(found: found)
            .aspectRatio(1, contentMode: .fit)
            .frame(maxWidth: 360)
        VStack(spacing: 8) {
            Text("Point the camera at the code").font(.title3.weight(.semibold))
            Text(letsIn
                ? "On the new device, open Scope and choose “I Have Scope on Another Device”."
                : "On the device that has your boards, open Scope's settings and choose Add a Device.")
                .foregroundStyle(.secondary)
        }
        Button("Show a Code Instead", systemImage: "qrcode", action: show)
            .buttonStyle(.bordered)
            .controlSize(.large)
        #endif
    }
}

private struct CompareStep: View {
    let emoji: [String]
    let letsIn: Bool
    let asking: String?
    let letIn: () -> Void
    let decline: () -> Void

    var body: some View {
        VStack(spacing: 8) {
            Text("Do both devices show these?").font(.title2.weight(.semibold))
            Text("The same five, in the same order.").foregroundStyle(.secondary)
        }
        .padding(.top, 24)
        HStack(spacing: 10) {
            // They can repeat, and never change while they are on screen.
            ForEach(Array(emoji.enumerated()), id: \.offset) { _, picture in
                Text(picture)
                    .font(.system(size: 34))
                    .minimumScaleFactor(0.5)
                    .frame(minWidth: 40, maxWidth: 58, minHeight: 58, maxHeight: 58)
                    .background(Color.panel, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            }
        }
        .transition(.scale(scale: 0.8).combined(with: .opacity))
        if letsIn {
            VStack(spacing: 12) {
                Button(action: letIn) {
                    Text(asking.map { "They Match, Add \($0)" } ?? "Waiting for the other device…").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .disabled(asking == nil)
                Button("They're Different", role: .destructive, action: decline)
            }
            .controlSize(.large)
            Text("It will get all your boards, now and later. If the emoji differ, somebody may be trying to get in between.")
                .font(.footnote)
                .foregroundStyle(.secondary)
        } else {
            Label("If they match, tap Add on the other device.", systemImage: "hand.tap")
            ProgressView()
        }
    }
}

private struct DoneStep: View {
    let name: String?
    let close: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var hasLanded = false

    var body: some View {
        VStack(spacing: 24) {
            ZStack {
                if !reduceMotion, let code = QRCode("Welcome to Scope, on every device you have.") {
                    QRCodeView(code: code, isLeaving: hasLanded).opacity(hasLanded ? 0 : 1)
                }
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 96))
                    .foregroundStyle(.white, .green)
                    .scaleEffect(hasLanded ? 1 : 0.2)
                    .opacity(hasLanded ? 1 : 0)
                    .accessibilityHidden(true)
            }
            .frame(width: 220, height: 220)
            VStack(spacing: 8) {
                Text(name.map { "\($0) Is Added" } ?? "You're In").font(.title2.weight(.semibold))
                Text(name == nil
                    ? "Your boards are on their way. They stay on this device, also without a connection."
                    : "It's getting your boards now. You can remove it in Settings.")
                    .foregroundStyle(.secondary)
            }
            Button(action: close) { Text("Done").frame(maxWidth: 280) }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
        }
        .onAppear { withAnimation(reduceMotion ? nil : .spring(duration: 0.9, bounce: 0.35)) { hasLanded = true } }
    }
}

private struct FailedStep: View {
    let problem: String
    let again: () -> Void

    var body: some View {
        ContentUnavailableView {
            Label("Couldn't Add the Device", systemImage: "exclamationmark.triangle")
        } description: {
            Text(problem)
        } actions: {
            Button("Start Again", action: again).buttonStyle(.borderedProminent)
        }
        .padding(.vertical, 60)
    }
}
#endif
