package com.jetzhu.aac.ask

/**
 * 对话那条线的系统提示(CONV-10):protocol/prompts/aac-conv-N.txt,打包进 APK 的 Java 资源。
 * 改了规则要改 [VERSION](连同文件名)。
 */
object ConversePrompts {
    const val VERSION = "conv-1"

    val SYSTEM: String by lazy {
        (ConversePrompts::class.java.getResourceAsStream("/aac-$VERSION.txt") ?: error("提示词文件不在包里:aac-$VERSION.txt"))
            .use { it.readBytes().toString(Charsets.UTF_8) }.trim()
    }
}
