package com.briannadoubt.scope.ui.markdown

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.entities.EntityConverter
import org.intellij.markdown.parser.MarkdownParser

sealed interface Block {
    data class Heading(val level: Int, val text: AnnotatedString) : Block
    data class Paragraph(val text: AnnotatedString) : Block
    data class Code(val text: String) : Block
    data class Mermaid(val source: String) : Block
    data class Quote(val blocks: List<Block>) : Block
    data class Items(val items: List<Item>) : Block
    data class Table(val rows: List<List<AnnotatedString>>) : Block
    data object Rule : Block

    /** [marker] is a bullet or a number. [checked] is set for a task list. */
    data class Item(val marker: String, val checked: Boolean?, val blocks: List<Block>)
}

data class InlineStyles(
    val code: SpanStyle = SpanStyle(fontFamily = FontFamily.Monospace),
    val link: SpanStyle = SpanStyle(textDecoration = TextDecoration.Underline),
)

/** Reads GitHub-flavored Markdown into blocks the app can draw. HTML is shown as text and never run. */
fun parseMarkdown(text: String, styles: InlineStyles = InlineStyles()): List<Block> {
    val source = text.replace("\r\n", "\n")
    val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source)
    return Reader(source, styles, tree).blocks(tree)
}

/** Only addresses a browser or mail app opens. Tickets can come from other people. */
internal fun isSafeLink(url: String): Boolean =
    listOf("https://", "http://", "mailto:").any { url.startsWith(it, ignoreCase = true) }

private val htmlEscapes = mapOf("&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&amp;" to "&")
private val htmlEscape = Regex(htmlEscapes.keys.joinToString("|"))

/** Resolves entities and backslash escapes. The converter writes HTML, so its own escaping is undone. */
private fun plain(text: String) =
    EntityConverter.replaceEntities(text, true, true).replace(htmlEscape) { htmlEscapes.getValue(it.value) }

private class Reader(private val source: String, private val styles: InlineStyles, tree: ASTNode) {
    private val references = tree.children.filter { it.type == MarkdownElementTypes.LINK_DEFINITION }.associate {
        it.textOf(MarkdownElementTypes.LINK_LABEL).lowercase() to it.textOf(MarkdownElementTypes.LINK_DESTINATION)
    }

    private val ASTNode.text get() = getTextInNode(source).toString()
    private fun ASTNode.textOf(type: IElementType) = findChildOfType(type)?.text.orEmpty()

    fun blocks(parent: ASTNode): List<Block> = parent.children.mapNotNull(::block)

    private fun block(node: ASTNode): Block? = when (node.type) {
        MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> heading(node, 1)
        MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> heading(node, 2)
        MarkdownElementTypes.ATX_3 -> heading(node, 3)
        MarkdownElementTypes.ATX_4 -> heading(node, 4)
        MarkdownElementTypes.ATX_5 -> heading(node, 5)
        MarkdownElementTypes.ATX_6 -> heading(node, 6)
        MarkdownElementTypes.PARAGRAPH -> Block.Paragraph(inline(node.children))
        MarkdownElementTypes.UNORDERED_LIST -> list(node) { "•" }
        MarkdownElementTypes.ORDERED_LIST -> list(node) { it.textOf(MarkdownTokenTypes.LIST_NUMBER).trim() }
        MarkdownElementTypes.BLOCK_QUOTE -> Block.Quote(blocks(node))
        MarkdownElementTypes.CODE_FENCE -> fence(node)
        MarkdownElementTypes.CODE_BLOCK ->
            Block.Code(node.text.lines().joinToString("\n") { it.removePrefix("    ") }.trimEnd())
        MarkdownElementTypes.HTML_BLOCK -> Block.Paragraph(AnnotatedString(node.text))
        GFMElementTypes.TABLE -> Block.Table(
            node.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }.map { row ->
                row.children.filter { it.type == GFMTokenTypes.CELL }.map { inline(it.children) }
            },
        )
        MarkdownTokenTypes.HORIZONTAL_RULE -> Block.Rule
        else -> null
    }

    private fun heading(node: ASTNode, level: Int): Block {
        val content = node.findChildOfType(MarkdownTokenTypes.ATX_CONTENT) ?: node.findChildOfType(MarkdownTokenTypes.SETEXT_CONTENT)
        return Block.Heading(level, inline(content?.children.orEmpty()))
    }

    private fun list(node: ASTNode, marker: (ASTNode) -> String) = Block.Items(
        node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }.map { item ->
            val box = item.findChildOfType(GFMTokenTypes.CHECK_BOX)?.text
            Block.Item(marker(item), box?.contains('x', ignoreCase = true), blocks(item))
        },
    )

    private fun fence(node: ASTNode): Block {
        val language = node.textOf(MarkdownTokenTypes.FENCE_LANG).trim().substringBefore(' ')
        val lines = StringBuilder()
        var inBody = false
        for (child in node.children) when (child.type) {
            MarkdownTokenTypes.CODE_FENCE_CONTENT -> lines.append(child.text)
            MarkdownTokenTypes.EOL -> if (inBody) lines.append('\n') else inBody = true
        }
        val body = lines.toString().trimEnd('\n')
        // A diagram whose fence isn't closed is still being written, so show its source.
        val closed = node.findChildOfType(MarkdownTokenTypes.CODE_FENCE_END) != null
        return if (closed && language.equals("mermaid", ignoreCase = true) && body.isNotBlank()) Block.Mermaid(body) else Block.Code(body)
    }

    private fun inline(nodes: List<ASTNode>): AnnotatedString = buildAnnotatedString { nodes.forEach { append(it) } }.trimmed()

    private fun AnnotatedString.Builder.append(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.EMPH -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inside(node, MarkdownTokenTypes.EMPH) }
            MarkdownElementTypes.STRONG -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { inside(node, MarkdownTokenTypes.EMPH) }
            GFMElementTypes.STRIKETHROUGH ->
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { inside(node, GFMTokenTypes.TILDE) }
            MarkdownElementTypes.CODE_SPAN -> withStyle(styles.code) { append(node.text.trim('`').trim().replace('\n', ' ')) }
            MarkdownElementTypes.INLINE_LINK -> link(node, node.textOf(MarkdownElementTypes.LINK_DESTINATION))
            MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK ->
                link(node, references[node.textOf(MarkdownElementTypes.LINK_LABEL).lowercase()].orEmpty())
            // Pictures aren't loaded: that would tell another server who is reading.
            MarkdownElementTypes.IMAGE -> node.children.lastOrNull()?.let { append(it) }
            MarkdownElementTypes.AUTOLINK -> node.text.trim('<', '>').let { address(it, it) }
            GFMTokenTypes.GFM_AUTOLINK -> address(node.text, if (node.text.startsWith("www.")) "https://${node.text}" else node.text)
            MarkdownTokenTypes.HARD_LINE_BREAK -> append("\n")
            MarkdownTokenTypes.EOL, MarkdownTokenTypes.WHITE_SPACE ->
                if (toAnnotatedString().lastOrNull()?.isWhitespace() != true) append(" ")
            // The mark at the start of each line of a quote, not part of its text.
            MarkdownTokenTypes.BLOCK_QUOTE -> Unit
            else -> if (node.children.isEmpty()) append(plain(node.text)) else node.children.forEach { append(it) }
        }
    }

    private fun AnnotatedString.Builder.inside(node: ASTNode, mark: IElementType) =
        node.children.filter { it.type != mark }.forEach { append(it) }

    private fun AnnotatedString.Builder.link(node: ASTNode, destination: String) {
        val label = node.findChildOfType(MarkdownElementTypes.LINK_TEXT) ?: node.findChildOfType(MarkdownElementTypes.LINK_LABEL)
        val content = buildAnnotatedString {
            label?.children.orEmpty().drop(1).dropLast(1).forEach { append(it) }
        }
        val url = plain(destination.trim('<', '>'))
        linked(content, url)
    }

    private fun AnnotatedString.Builder.address(text: String, url: String) =
        linked(AnnotatedString(text), if ('@' in url && ':' !in url) "mailto:$url" else url)

    private fun AnnotatedString.Builder.linked(content: AnnotatedString, url: String) {
        if (!isSafeLink(url)) {
            append(content)
            return
        }
        pushLink(LinkAnnotation.Url(url, TextLinkStyles(styles.link)))
        append(content)
        pop()
    }

    private fun AnnotatedString.trimmed(): AnnotatedString {
        val start = indexOfFirst { !it.isWhitespace() }
        return if (start < 0) AnnotatedString("") else subSequence(start, indexOfLast { !it.isWhitespace() } + 1)
    }
}
