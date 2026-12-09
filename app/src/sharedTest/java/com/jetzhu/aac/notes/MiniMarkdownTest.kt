package com.jetzhu.aac.notes

import com.jetzhu.aac.notes.MiniMarkdown.Block
import org.junit.Assert.assertEquals
import org.junit.Test

/** 日摘要正文的分块。纯计算。 */
class MiniMarkdownTest {
    @Test
    fun headings_bullets_and_paragraphs_are_told_apart() {
        val body = "今天开了预算会。\n\n## 做了什么\n- 09:30 预算会\n* 11:00 和 Bob 通话\n   \n### 待办\n• 发表格\n普通的一行"
        assertEquals(
            listOf(
                Block.Paragraph("今天开了预算会。"),
                Block.Heading("做了什么"),
                Block.Bullet("09:30 预算会"),
                Block.Bullet("11:00 和 Bob 通话"),
                Block.Heading("待办"),
                Block.Bullet("发表格"),
                Block.Paragraph("普通的一行"),
            ),
            MiniMarkdown.blocks(body),
        )
    }

    @Test
    fun things_that_only_look_like_markup_stay_text() {
        assertEquals(listOf(Block.Paragraph("-5 度"), Block.Paragraph("1. 第一")), MiniMarkdown.blocks("-5 度\n1. 第一\n#\n- "))
        assertEquals(emptyList<Block>(), MiniMarkdown.blocks(" \n\n"))
    }

    @Test
    fun bold_needs_a_closing_marker() {
        assertEquals(listOf("和 " to false, "Alice" to true, " 开会" to false), MiniMarkdown.spans("和 **Alice** 开会"))
        assertEquals(listOf("全加粗" to true), MiniMarkdown.spans("**全加粗**"))
        assertEquals(listOf("没有标记" to false), MiniMarkdown.spans("没有标记"))
        assertEquals("不成对的原样显示", listOf("a " to false, "**b" to false), MiniMarkdown.spans("a **b"))
        assertEquals(listOf("a" to true, " " to false, "**c" to false), MiniMarkdown.spans("**a** **c"))
        assertEquals(emptyList<Pair<String, Boolean>>(), MiniMarkdown.spans(""))
    }
}
