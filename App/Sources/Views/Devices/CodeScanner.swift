#if os(iOS)
import AVFoundation
import SwiftUI

/// The camera, looking for one of Scope's QR codes.
struct CodeScanner: View {
    let found: (MeetingCode) -> Void
    @Environment(\.openURL) private var openURL
    @State private var access = AVCaptureDevice.authorizationStatus(for: .video)
    @State private var isOther = false

    var body: some View {
        content
            .clipShape(.rect(cornerRadius: 32, style: .continuous))
            .task { if access == .notDetermined { access = await AVCaptureDevice.requestAccess(for: .video) ? .authorized : .denied } }
    }

    @ViewBuilder
    private var content: some View {
        if AVCaptureDevice.default(for: .video) == nil {
            ContentUnavailableView(
                "No Camera", systemImage: "camera", description: Text("Show a code here instead, and scan it with your other device.")
            )
        } else if access == .authorized {
            CameraView { text in
                if let code = MeetingCode(text: text) { found(code) } else { isOther = true }
            }
            .overlay(alignment: .bottom) {
                if isOther {
                    Text("That code isn't from Scope.")
                        .padding(.horizontal, 16)
                        .padding(.vertical, 10)
                        .background(.regularMaterial, in: Capsule())
                        .padding()
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel("Camera. Point it at the code on your other device.")
        } else if access == .notDetermined {
            Color.panel
        } else {
            ContentUnavailableView {
                Label("Scope Can't Use the Camera", systemImage: "camera")
            } description: {
                Text("Allow it in Settings, or show a code here instead.")
            } actions: {
                Button("Open Settings") { openURL(URL(string: UIApplication.openSettingsURLString)!) }
            }
        }
    }
}

private struct CameraView: UIViewRepresentable {
    let found: (String) -> Void

    func makeCoordinator() -> Finder { Finder(found) }

    func makeUIView(context: Context) -> Preview {
        let view = Preview()
        let session = context.coordinator.session
        if let camera = AVCaptureDevice.default(for: .video), let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input) {
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            if session.canAddOutput(output) {
                session.addOutput(output)
                output.setMetadataObjectsDelegate(context.coordinator, queue: .main)
                output.metadataObjectTypes = [.qr]
            }
            view.follow(camera)
        }
        view.preview.session = session
        view.preview.videoGravity = .resizeAspectFill
        context.coordinator.start()
        return view
    }

    func updateUIView(_ view: Preview, context: Context) { context.coordinator.found = found }
    static func dismantleUIView(_ view: Preview, coordinator: Finder) { coordinator.stop() }

    @MainActor
    final class Finder: NSObject, @preconcurrency AVCaptureMetadataOutputObjectsDelegate {
        nonisolated(unsafe) let session = AVCaptureSession()
        private let queue = DispatchQueue(label: "camera")
        private var last: String?
        var found: (String) -> Void

        init(_ found: @escaping (String) -> Void) { self.found = found }

        // Starting and stopping take a while, so not on the main thread.
        func start() { queue.async { [self] in session.startRunning() } }
        func stop() { queue.async { [self] in session.stopRunning() } }

        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
            guard let text = objects.lazy.compactMap({ ($0 as? AVMetadataMachineReadableCodeObject)?.stringValue }).first, text != last
            else { return }
            last = text
            found(text)
        }
    }

    final class Preview: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
        private var rotation: AVCaptureDevice.RotationCoordinator?
        private var watching: NSKeyValueObservation?

        /// Keeps the picture upright however the device is held.
        func follow(_ camera: AVCaptureDevice) {
            let rotation = AVCaptureDevice.RotationCoordinator(device: camera, previewLayer: preview)
            self.rotation = rotation
            watching = rotation.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.initial, .new]) { [weak self] _, _ in
                Task { @MainActor in self?.turn() }
            }
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            turn()
        }

        private func turn() {
            guard let angle = rotation?.videoRotationAngleForHorizonLevelPreview, let connection = preview.connection,
                  connection.isVideoRotationAngleSupported(angle) else { return }
            connection.videoRotationAngle = angle
        }
    }
}
#endif
