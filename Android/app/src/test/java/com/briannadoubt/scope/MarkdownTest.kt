package com.briannadoubt.scope

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontWeight
import com.briannadoubt.scope.ui.markdown.Block
import com.briannadoubt.scope.ui.markdown.page
import com.briannadoubt.scope.ui.markdown.parseMarkdown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    private fun paragraph(text: String) = (parseMarkdown(text).single() as Block.Paragraph).text
    private fun links(text: String) = paragraph(text).run { getLinkAnnotations(0, length) }.map { (it.item as LinkAnnotation.Url).url }

    @Test fun `reads headings, paragraphs and emphasis`() {
        val (heading, paragraph) = parseMarkdown("## Plan\n\nBeds **first**\nthen `the shed` &amp; \\*gate\\*")
        assertEquals("Plan", (heading as Block.Heading).text.text)
        assertEquals(2, heading.level)
        val text = (paragraph as Block.Paragraph).text
        assertEquals("Beds first then the shed & *gate*", text.text)
        assertEquals("first", text.spanStyles.first { it.item.fontWeight == FontWeight.Bold }.let { text.text.substring(it.start, it.end) })
    }

    @Test fun `reads nested and task lists`() {
        val list = parseMarkdown("- [x] seeds\n- [ ] gate\n  1. hinge\n  2. latch").single() as Block.Items
        assertEquals(listOf(true, false), list.items.map { it.checked })
        assertEquals("seeds", (list.items[0].blocks.single() as Block.Paragraph).text.text)
        assertEquals(listOf("1.", "2."), (list.items[1].blocks[1] as Block.Items).items.map { it.marker })
    }

    @Test fun `reads code, quotes, tables and rules`() {
        val blocks = parseMarkdown("```js\nlet a = 1\n\n  b()\n```\n\n> one\n> two\n\n| a | b |\n|---|---|\n| 1 | **2** |\n\n---")
        assertEquals(Block.Code("let a = 1\n\n  b()"), blocks[0])
        assertEquals("one two", ((blocks[1] as Block.Quote).blocks.single() as Block.Paragraph).text.text)
        assertEquals(listOf(listOf("a", "b"), listOf("1", "2")), (blocks[2] as Block.Table).rows.map { row -> row.map { it.text } })
        assertEquals(Block.Rule, blocks[3])
    }

    @Test fun `only a closed fence becomes a diagram`() {
        assertEquals(listOf(Block.Mermaid("graph TD\nA-->B")), parseMarkdown("```mermaid\ngraph TD\nA-->B\n```"))
        assertEquals(listOf(Block.Mermaid("graph TD")), parseMarkdown("~~~mermaid\ngraph TD\n~~~"))
        assertEquals(listOf(Block.Code("graph TD")), parseMarkdown("```mermaid\ngraph TD"))
        assertEquals(listOf(Block.Code("graph TD")), parseMarkdown("```text\ngraph TD\n```"))
    }

    @Test fun `links open only web and mail addresses`() {
        assertEquals(listOf("https://example.com"), links("[map](https://example.com)"))
        assertEquals(listOf("https://example.com/a"), links("See https://example.com/a now"))
        assertEquals(emptyList<String>(), links("[bad](javascript:alert(1)) and [app](intent://x)"))
        assertEquals("bad and app", paragraph("[bad](javascript:alert(1)) and [app](intent://x)").text)
    }

    @Test fun `html stays text`() {
        assertEquals("a <b>c</b>", paragraph("a <b>c</b>").text)
    }

    @Test fun `diagram source cannot leave its script`() {
        val html = page("A</script><script>alert(1)</script>\"", dark = false)
        assertFalse(html.contains("A</script>"))
        assertTrue(html.contains("A\\u003c/script>"))
    }
}
