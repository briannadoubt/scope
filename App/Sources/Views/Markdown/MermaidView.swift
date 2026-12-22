import SwiftUI
#if canImport(WebKit)
import WebKit
#endif

/// Renders a single Mermaid diagram inside a `WKWebView`, with the same
/// pinned `mermaid@11` build the web UI uses (jsdelivr CDN, strict security,
/// light or dark to match the device).
///
/// The view auto-sizes vertically to its rendered content: a small JS shim
/// inside the page measures the SVG's bounding box after `mermaid.render`
/// completes and posts the height back via `WKScriptMessageHandler`. The
/// SwiftUI side then drives a `@State` height that the surrounding layout
/// uses, so the diagram never gets clipped or stretched.
///
/// If mermaid fails to load (offline, CDN flake, bad source) the parent
/// `MarkdownView` keeps the source in a fallback code block — this view just
/// stays at its placeholder height until either render or timeout.
struct MermaidView: View {
    let source: String

    @State private var measuredHeight: CGFloat = 60
    @State private var didFail: Bool = false

    var body: some View {
        #if canImport(WebKit)
        if didFail {
            FallbackCodeBlock(source: source, note: "mermaid (offline — showing source)")
        } else {
            MermaidWebView(
                source: source,
                onHeight: { h in measuredHeight = max(60, h) },
                onFail:   { didFail = true }
            )
            .frame(height: measuredHeight)
            .background(Color.panel,
                        in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            .accessibilityLabel("Mermaid diagram")
        }
        #else
        // Apple TV and Apple Watch have no web view to draw the diagram in.
        FallbackCodeBlock(source: source, note: "mermaid").remoteReadable()
        #endif
    }
}

// MARK: - Web view

#if canImport(WebKit)
#if os(macOS)
private typealias PlatformViewRepresentable = NSViewRepresentable
#else
private typealias PlatformViewRepresentable = UIViewRepresentable
#endif

private struct MermaidWebView: PlatformViewRepresentable {
    let source: String
    let onHeight: (CGFloat) -> Void
    let onFail: () -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onHeight: onHeight, onFail: onFail)
    }

    #if os(macOS)
    func makeNSView(context: Context) -> WKWebView { makeWebView(context) }
    func updateNSView(_ web: WKWebView, context: Context) { load(web, context.coordinator) }
    static func dismantleNSView(_ web: WKWebView, coordinator: Coordinator) { stopListening(web) }
    #else
    func makeUIView(context: Context) -> WKWebView { makeWebView(context) }
    func updateUIView(_ web: WKWebView, context: Context) { load(web, context.coordinator) }
    static func dismantleUIView(_ web: WKWebView, coordinator: Coordinator) { stopListening(web) }
    #endif

    private func makeWebView(_ context: Context) -> WKWebView {
        let userContent = WKUserContentController()
        // Two message channels: one carries the rendered SVG's height
        // (success path), the other tells us mermaid couldn't load (failure
        // path → SwiftUI flips to the code-block fallback).
        userContent.add(context.coordinator, name: "height")
        userContent.add(context.coordinator, name: "fail")

        let cfg = WKWebViewConfiguration()
        cfg.userContentController = userContent
        cfg.defaultWebpagePreferences.allowsContentJavaScript = true

        let web = WKWebView(frame: .zero, configuration: cfg)
        #if os(macOS)
        web.underPageBackgroundColor = .clear
        #else
        web.scrollView.isScrollEnabled = false
        web.isOpaque = false
        web.backgroundColor = .clear
        web.scrollView.backgroundColor = .clear
        web.scrollView.bounces = false
        #endif
        // The first render happens in load(_:) so we can rebuild the HTML
        // whenever `source` changes (e.g. user edits the description).
        return web
    }

    /// Loads the page once per source. SwiftUI also updates the view when its
    /// size or surroundings change, and a reload then would cut off a page
    /// that is still loading, which reports that as a failure.
    private func load(_ web: WKWebView, _ coordinator: Coordinator) {
        guard coordinator.loadedSource != source else { return }
        coordinator.loadedSource = source
        web.loadHTMLString(html(for: source), baseURL: URL(string: "https://localhost/"))
    }

    private static func stopListening(_ web: WKWebView) {
        web.configuration.userContentController.removeScriptMessageHandler(forName: "height")
        web.configuration.userContentController.removeScriptMessageHandler(forName: "fail")
    }

    // MARK: HTML template

    /// A Mac web view can't be made see-through, so its page is filled in.
    private static let pageBackground: String = {
        #if os(macOS)
        "light-dark(#f2f2f2, #282828)"
        #else
        "transparent"
        #endif
    }()

    private func html(for src: String) -> String {
        // JSON-encode the diagram source to dodge quoting/newline pitfalls —
        // mermaid grammars include both `"` and `\n` happily.
        let encoded = (try? String(
            data: JSONSerialization.data(withJSONObject: [src]),
            encoding: .utf8
        )) ?? "[\"\"]"
        // Strip the JSON array wrapping back to a single quoted string literal.
        let literal = String(encoded.dropFirst().dropLast())

        return """
        <!doctype html>
        <html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <style>
          :root { color-scheme: light dark; }
          html, body { margin: 0; padding: 0; background: \(Self.pageBackground); }
          body { font-family: -apple-system, system-ui, sans-serif; }
          #d { padding: 8px; }
          #d svg { max-width: 100%; height: auto; display: block; }
          #fallback { padding: 10px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
                      font-size: 12px; white-space: pre-wrap; color: #aaa; }
        </style>
        </head><body>
          <div id="d"></div>
          <script type="module">
            const post = (name, body) => {
              try { window.webkit.messageHandlers[name].postMessage(body); } catch {}
            };
            const src = \(literal);
            const reportHeight = () => {
              const r = document.getElementById('d').getBoundingClientRect();
              post('height', Math.ceil(r.height) + 8);
            };
            try {
              const mod = await import('https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs');
              const mermaid = mod.default;
              mermaid.initialize({ startOnLoad: false, theme: matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'default', securityLevel: 'strict' });
              const { svg } = await mermaid.render('mmd', src);
              document.getElementById('d').innerHTML = svg;
              // SVG layout is sync once injected, but give Safari a tick.
              requestAnimationFrame(reportHeight);
              new ResizeObserver(reportHeight).observe(document.getElementById('d'));
            } catch (err) {
              post('fail', String(err && err.message || err));
            }
            // Failsafe: if mermaid never loads (CDN unreachable) within 8s,
            // fall back. Mirrors the web UI's 8-second timeout.
            setTimeout(() => {
              if (!document.querySelector('#d svg')) post('fail', 'mermaid load timeout');
            }, 8000);
          </script>
        </body></html>
        """
    }

    // MARK: Coordinator

    final class Coordinator: NSObject, WKScriptMessageHandler {
        var loadedSource: String?
        let onHeight: (CGFloat) -> Void
        let onFail: () -> Void

        init(onHeight: @escaping (CGFloat) -> Void, onFail: @escaping () -> Void) {
            self.onHeight = onHeight
            self.onFail = onFail
        }

        func userContentController(_ uc: WKUserContentController, didReceive msg: WKScriptMessage) {
            switch msg.name {
            case "height":
                let value: CGFloat
                if let n = msg.body as? NSNumber { value = CGFloat(truncating: n) }
                else if let s = msg.body as? String, let d = Double(s) { value = CGFloat(d) }
                else { return }
                DispatchQueue.main.async { self.onHeight(value) }
            case "fail":
                DispatchQueue.main.async { self.onFail() }
            default:
                break
            }
        }
    }
}

#endif

// MARK: - Fallback code block (used when mermaid can't render)

struct FallbackCodeBlock: View {
    let source: String
    let note: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let note {
                Text(note)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            Text(source)
                .font(.system(.footnote, design: .monospaced))
                .foregroundStyle(.primary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(10)
                .background(Color.panel,
                            in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                .selectableText()
        }
    }
}

#Preview("Mermaid diagram") {
    MermaidView(source: """
        graph TD
          A[Start] --> B{Decision?}
          B -- Yes --> C[Do thing]
          B -- No  --> D[Don't]
        """)
    .padding()
}
