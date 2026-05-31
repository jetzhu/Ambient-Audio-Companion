package com.jetzhu.aac.stt

/**
 * 文本语言判定的共享小工具。
 *
 * [TranscriptionScheduler](给入库段定 language)与 [LanguageRouter](双跑择优)
 * 共用,避免两份重复的汉字占比实现各自漂移。
 */
object LangText {

    /** 双跑后判定阈值:primary 输出汉字占比 ≥ 此值 → 选 primary;否则选 secondary。 */
    const val HAN_RATIO_PRIMARY_KEEP = 0.05f

    /**
     * 文本中"汉字字符占比"。排除空白、标点、数字;只在汉字 vs 拉丁字母之间算比例。
     */
    fun chineseCharRatio(text: String): Float {
        if (text.isEmpty()) return 0f
        var hanCount = 0
        var latinCount = 0
        for (c in text) {
            when {
                c in '一'..'鿿' || c in '㐀'..'䶿' -> hanCount++
                c in 'a'..'z' || c in 'A'..'Z' -> latinCount++
            }
        }
        val total = hanCount + latinCount
        return if (total > 0) hanCount.toFloat() / total else 0f
    }
}
