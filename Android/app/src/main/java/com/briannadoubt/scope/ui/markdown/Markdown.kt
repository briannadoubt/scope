package com.briannadoubt.scope.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

@Composable
fun Markdown(text: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val blocks = remember(text, colors) {
        parseMarkdown(
            text,
            InlineStyles(
                code = SpanStyle(fontFamily = FontFamily.Monospace, background = colors.surfaceVariant),
                link = SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline),
            ),
        )
    }
    SelectionContainer(modifier) { Blocks(blocks) }
}

@Composable
private fun Blocks(blocks: List<Block>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { blocks.forEach { BlockView(it) } }
}

@Composable
private fun BlockView(block: Block) {
    val type = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    when (block) {
        is Block.Heading -> Text(
            block.text, Modifier.padding(top = 6.dp).semantics { heading() }, fontWeight = FontWeight.SemiBold,
            style = when (block.level) { 1 -> type.titleLarge; 2 -> type.titleMedium; else -> type.titleSmall },
        )
        is Block.Paragraph -> Text(block.text, style = type.bodyLarge)
        is Block.Code -> CodeBlock(block.text)
        is Block.Mermaid -> MermaidDiagram(block.source)
        is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(colors.outline, RoundedCornerShape(2.dp)))
            Blocks(block.blocks)
        }
        is Block.Items -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            block.items.forEach { item ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (item.checked) {
                        null -> Text(item.marker, Modifier.widthIn(min = 14.dp), color = colors.onSurfaceVariant)
                        true -> Icon(Icons.Outlined.CheckBox, "Done", Modifier.padding(top = 2.dp).size(20.dp), colors.primary)
                        false -> Icon(Icons.Outlined.CheckBoxOutlineBlank, "Not done", Modifier.padding(top = 2.dp).size(20.dp), colors.outline)
                    }
                    Blocks(item.blocks)
                }
            }
        }
        is Block.Table -> Column(
            Modifier.horizontalScroll(rememberScrollState()).border(1.dp, colors.outlineVariant, RoundedCornerShape(8.dp)),
        ) {
            block.rows.forEachIndexed { index, row ->
                if (index > 0) HorizontalDivider(Modifier.width(CELL_WIDTH * row.size), color = colors.outlineVariant)
                Row {
                    row.forEach { cell ->
                        Text(
                            cell, Modifier.width(CELL_WIDTH).padding(8.dp), style = type.bodyMedium,
                            fontWeight = if (index == 0) FontWeight.SemiBold else null,
                        )
                    }
                }
            }
        }
        Block.Rule -> HorizontalDivider(color = colors.outlineVariant)
    }
}

private val CELL_WIDTH = 150.dp

@Composable
internal fun CodeBlock(text: String) {
    Box(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
            .horizontalScroll(rememberScrollState()).padding(12.dp),
    ) {
        Text(text, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace, softWrap = false)
    }
}
