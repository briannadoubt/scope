#if !os(tvOS) && !os(watchOS)
import CoreImage.CIFilterBuiltins
import SwiftUI

/// The dots of a QR code. A third of it can be covered or dirty and it still scans,
/// which leaves room for the logo.
struct QRCode: Equatable {
    let size: Int
    private let dots: [Bool]

    init?(_ text: String) {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "H"
        guard let image = filter.outputImage else { return nil }
        // Core Image leaves one light dot on each side.
        let area = image.extent.insetBy(dx: 1, dy: 1)
        let size = Int(area.width)
        var pixels = [UInt8](repeating: 0, count: size * size * 4)
        CIContext().render(
            image, toBitmap: &pixels, rowBytes: size * 4, bounds: area, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB()
        )
        self.size = size
        dots = (0..<size * size).map { pixels[$0 * 4] < 128 }
    }

    func isDark(_ x: Int, _ y: Int) -> Bool { dots[y * size + x] }

    /// The three big squares scanners look for first.
    var corners: [(x: Int, y: Int)] { [(0, 0), (size - 7, 0), (0, size - 7)] }

    func isInCorner(_ x: Int, _ y: Int) -> Bool {
        corners.contains { (0..<7).contains(x - $0.x) && (0..<7).contains(y - $0.y) }
    }
}

/// A friendly QR code: round dots, soft corners and Scope's logo. It is always dark on
/// white, because many scanners don't read light codes on dark.
struct QRCodeView: View {
    let code: QRCode
    /// Lets the dots fly off when a device joins.
    var isLeaving = false

    var body: some View {
        QRDots(code: code, leaving: isLeaving ? 1 : 0)
            .padding(20)
            .background(.white, in: RoundedRectangle(cornerRadius: 32, style: .continuous))
            .aspectRatio(1, contentMode: .fit)
            .accessibilityElement()
            .accessibilityLabel("QR code for your other device")
            .accessibilityAddTraits(.isImage)
    }
}

@Animatable
private struct QRDots: View {
    static let accent = Color(red: 0.23, green: 0.25, blue: 0.78)
    private static let ink = Color(red: 0.09, green: 0.10, blue: 0.24)

    @AnimatableIgnored let code: QRCode
    var leaving: Double

    var body: some View {
        Canvas { context, size in
            let dot = min(size.width, size.height) / Double(code.size)
            let middle = Double(code.size) / 2
            for y in 0..<code.size {
                for x in 0..<code.size where code.isDark(x, y) && !code.isInCorner(x, y) {
                    let (dx, dy) = (Double(x) + 0.5 - middle, Double(y) + 0.5 - middle)
                    let distance = (dx * dx + dy * dy).squareRoot()
                    // The logo's place, small enough for the rest to make up for it.
                    if max(abs(dx), abs(dy)) < Double(code.size) * 0.11 { continue }
                    let gone = min(max(leaving * 2 - distance / middle * 0.7, 0), 1)
                    let width = dot * 0.92 * (1 - gone)
                    let push = 1 + gone * 0.5
                    let center = CGPoint(x: (middle + dx * push) * dot, y: (middle + dy * push) * dot)
                    context.fill(
                        Path(ellipseIn: CGRect(x: center.x - width / 2, y: center.y - width / 2, width: width, height: width)),
                        with: .color(Self.ink)
                    )
                }
            }
            context.opacity = 1 - leaving
            for corner in code.corners {
                let square = CGRect(x: Double(corner.x) * dot, y: Double(corner.y) * dot, width: 7 * dot, height: 7 * dot)
                let ring = Path(roundedRect: square.insetBy(dx: dot / 2, dy: dot / 2), cornerRadius: 1.8 * dot, style: .continuous)
                context.stroke(ring, with: .color(Self.ink), lineWidth: dot)
                let inside = Path(roundedRect: square.insetBy(dx: 2 * dot, dy: 2 * dot), cornerRadius: dot, style: .continuous)
                context.fill(inside, with: .color(Self.accent))
            }
            var logo = context.resolve(Image(systemName: "square.3.layers.3d"))
            logo.shading = .color(Self.accent)
            let width = Double(code.size) * 0.18 * dot
            let height = width * logo.size.height / logo.size.width
            context.draw(logo, in: CGRect(x: middle * dot - width / 2, y: middle * dot - height / 2, width: width, height: height))
        }
    }
}

#Preview {
    @Previewable @State var isLeaving = false
    QRCodeView(code: QRCode("scope://add-device?r=share&s=0123456789012345678901&k=01234567890123456789012345678901234567890123")!, isLeaving: isLeaving)
        .frame(width: 300)
        .onTapGesture { withAnimation(.easeIn(duration: 0.7)) { isLeaving.toggle() } }
}
#endif
