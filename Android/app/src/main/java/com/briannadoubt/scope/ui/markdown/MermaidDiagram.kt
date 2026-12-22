package com.briannadoubt.scope.ui.markdown

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonPrimitive

private sealed interface Drawing {
    data object Loading : Drawing
    data object Failed : Drawing
    data class Ready(val height: Int) : Drawing
}

/** Draws a diagram with Mermaid from its public CDN, as the web and iOS apps do. Shows the source if it can't. */
@Composable
fun MermaidDiagram(source: String) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    key(source, dark) {
        var drawing by remember { mutableStateOf<Drawing>(Drawing.Loading) }
        LaunchedEffect(Unit) {
            delay(8_000)
            if (drawing == Drawing.Loading) drawing = Drawing.Failed
        }
        if (drawing == Drawing.Failed) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "This diagram can't be drawn right now. Here is its source.",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CodeBlock(source)
        } else {
            val height = (drawing as? Drawing.Ready)?.height ?: 120
            Box(Modifier.fillMaxWidth().height(height.dp).semantics { contentDescription = "Diagram" }, Alignment.Center) {
                AndroidView(
                    factory = { context -> diagramView(context, page(source, dark)) { drawing = it } },
                    onRelease = WebView::destroy,
                    modifier = Modifier.fillMaxWidth().height(height.dp),
                )
                if (drawing == Drawing.Loading) CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled") // Mermaid needs it. The page has no access to the app or its files.
private fun diagramView(context: android.content.Context, html: String, onChange: (Drawing) -> Unit) = WebView(context).apply {
    settings.javaScriptEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    isVerticalScrollBarEnabled = false
    setBackgroundColor(Color.TRANSPARENT)
    webViewClient = object : WebViewClient() {
        // Nothing in a diagram may lead the view anywhere else.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        // A diagram can be too big for the page's process. Without this, Android closes the whole app too.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onChange(Drawing.Failed)
            return true
        }
    }
    // The page reports through its title, so no app code is exposed to it.
    webChromeClient = object : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String) {
            if (title == "failed") onChange(Drawing.Failed)
            title.removePrefix("height:").takeIf { it != title }?.toIntOrNull()?.let { onChange(Drawing.Ready(it.coerceIn(24, 4000))) }
        }
    }
    loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
}

internal fun page(source: String, dark: Boolean): String {
    // Escaping "<" keeps the source from closing the script element.
    val literal = JsonPrimitive(source).toString().replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    return """
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0}svg{display:block;max-width:100%;height:auto;margin:auto}</style></head>
        <body><div id="d"></div><script type="module">
        try {
          const { default: mermaid } = await import("https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.esm.min.mjs");
          mermaid.initialize({ startOnLoad: false, securityLevel: "strict", theme: "${if (dark) "dark" else "default"}" });
          const { svg } = await mermaid.render("m", $literal);
          const box = document.getElementById("d");
          box.innerHTML = svg;
          new ResizeObserver(() => { document.title = "height:" + Math.ceil(box.getBoundingClientRect().height); }).observe(box);
        } catch (e) { document.title = "failed"; }
        </script></body></html>
    """.trimIndent()
}
