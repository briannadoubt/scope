import Foundation
#if canImport(LocalAuthentication) && !os(tvOS) && !os(watchOS)
import LocalAuthentication
#endif

/// Makes sure the device's owner is the one adding or removing devices.
enum Owner {
    /// Asks for a face, a fingerprint or the passcode. A device without a passcode has
    /// nothing to ask for.
    @MainActor
    static func check() async throws {
        #if canImport(LocalAuthentication) && !os(tvOS) && !os(watchOS)
        #if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.environment["UITEST_OWNER"] == "here" { return }
        #endif
        let context = LAContext()
        var problem: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &problem) else {
            if problem?.code == LAError.passcodeNotSet.rawValue { return }
            throw problem ?? LAError(.authenticationFailed)
        }
        _ = try await context.evaluatePolicy(
            .deviceOwnerAuthentication, localizedReason: String(localized: "Choose which devices can open your boards.")
        )
        #endif
    }
}
