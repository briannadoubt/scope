import SwiftUI

/// Thin top-of-screen banner that appears when the network, or the hub, has gone
/// away. Mirrors the web UI's grey live-dot indicator —
/// every screen that shows the banner makes it obvious why writes are
/// failing and why the board isn't updating in realtime.
///
/// It takes its own space above the content, and slides away when the
/// connection returns.
struct OfflineBanner: View {
    @Environment(AppStore.self) private var store

    var body: some View {
        // Don't flash "Offline" during the ~100ms NWPathMonitor takes to
        // produce its first reading on a cold launch.
        if isShown {
            HStack(spacing: 8) {
                Image(systemName: "wifi.slash")
                    .imageScale(.small)
                Text(message)
                    .font(.footnote.weight(.medium))
                Spacer(minLength: 0)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .frame(maxWidth: .infinity)
            .background(Color.orange.opacity(0.92))
            .foregroundStyle(.white)
            .transition(.move(edge: .top).combined(with: .opacity))
        }
    }

    private var isShown: Bool {
        guard store.client != nil, store.selectedWorkspace?.isOnThisDevice != true else { return false }
        if store.savedCopyDate != nil, store.error != nil { return true }
        return store.netMonitor.hasInitialState && !store.isOnline
    }

    private var message: String {
        if store.isOnline, let problem = store.error { return problem }
        guard let saved = store.savedCopyDate else { return "Offline. Reconnecting…" }
        let day: Date.FormatStyle.DateStyle = Calendar.current.isDateInToday(saved) ? .omitted : .abbreviated
        return "Offline. Read-only copy from \(saved.formatted(date: day, time: .shortened))."
    }
}

#Preview("Offline") {
    let store = AppStore()
    return VStack(spacing: 0) {
        OfflineBanner()
        Spacer()
    }
    .environment(store)
}
