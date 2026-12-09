package com.jetzhu.aac.notes

/**
 * 日摘要正文用到的那一点点 Markdown:`## 小标题`、`- 列表项`、`**加粗**`,其余都是普通段落。
 * 只负责把文字分成块,怎么画由界面决定。模型写出别的语法时原样当文字显示,不会出错。
 */
object MiniMarkdown {
    sealed interface Block {
        val text: String

        data class Heading(override val text: String) : Block
        data class Bullet(override val text: String) : Block
        data class Paragraph(override val text: String) : Block
    }

    fun blocks(body: String): List<Block> = body.lines().mapNotNull { raw ->
        val line = raw.trim()
        when {
            line.isEmpty() || line == "-" || line == "*" || line == "•" -> null   // 空行、空的列表项
            line.startsWith("#") -> line.trimStart('#').trim().takeIf { it.isNotEmpty() }?.let { Block.Heading(it) }
            (line.startsWith("- ") || line.startsWith("* ") || line.startsWith("• ")) ->
                line.drop(2).trim().takeIf { it.isNotEmpty() }?.let { Block.Bullet(it) }
            else -> Block.Paragraph(line)
        }
    }

    /** 一行文字拆成(文字, 是否加粗)的几截。`**` 不成对时,多出来的那个原样显示。 */
    fun spans(text: String): List<Pair<String, Boolean>> {
        val parts = text.split("**")
        val out = ArrayList<Pair<String, Boolean>>()
        parts.forEachIndexed { i, part ->
            val inside = i % 2 == 1
            when {
                inside && i < parts.lastIndex -> if (part.isNotEmpty()) out += part to true
                inside -> out += "**$part" to false
                part.isNotEmpty() -> out += part to false
            }
        }
        return out
    }
}
