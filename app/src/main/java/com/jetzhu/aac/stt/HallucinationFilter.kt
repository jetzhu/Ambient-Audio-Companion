package com.jetzhu.aac.stt

import com.jetzhu.aac.core.Logger

/**
 * Whisper hallucination 过滤器 — 三层防御。
 *
 * 实测夜间静默环境 12h 录音,Whisper 产出大量幻想:
 * - 跨段重复"(我都想你去做)"x9 / "(對)"x5 / "(提問:你能知道嗎?)"x9
 * - 字幕样式占位:"[Inaudible]" / "中文字幕:J Chong"
 * - silence 上编对话:"你觉得排婆好吃还是养肉饿好吃?"
 *
 * 防御策略:
 * 1. **音量 gate**(在 Scheduler 调用前):batch.speechRms < AUDIO_RMS_GATE 直接不喂 Whisper
 * 2. **黑名单**:括号包内容 / Whisper 字幕训练数据特征短语 / 单段 token-loop 全段丢
 * 3. **跨段去重**:跨 batch 跨 recording 滚动 N 段记忆,同 text 连续重复 ≥ 2 段只留首段
 */
class HallucinationFilter {

    /** [accept] 返回 true = 段值得保留;false = hallucination 应丢弃 */
    fun accept(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false

        // L2.1 长度 1-2 字符 + 标点 = 噪音字幕
        if (t.length <= 2 && PUNCT_ONLY.matches(t)) return false

        // L2.2 全段被括号/方括号包(字幕样式):"(对)" "[Inaudible]" "(我都想你去做)"
        if (PAREN_WRAP.matches(t) || SQUARE_WRAP.matches(t)) {
            Logger.d(TAG, "丢弃 paren/square-wrap: $t")
            return false
        }

        // L2.3 已知字幕训练污染关键短语(部分匹配)
        for (kw in SUBTITLE_KEYPHRASES) {
            if (t.contains(kw)) {
                Logger.d(TAG, "丢弃 subtitle 关键短语 '$kw': $t")
                return false
            }
        }

        // L2.4 单段内 token-loop:同 N-gram 重复 ≥ 3 次
        if (SINGLE_LOOP.containsMatchIn(t)) {
            Logger.d(TAG, "丢弃单段 token-loop: ${t.take(60)}")
            return false
        }

        // L3 跨段重复:滚动比较最近 [DEDUP_WINDOW] 段
        synchronized(recentLock) {
            if (recent.contains(t)) {
                Logger.d(TAG, "丢弃跨段重复: $t")
                return false
            }
            recent.addLast(t)
            while (recent.size > DEDUP_WINDOW) recent.removeFirst()
        }
        return true
    }

    private val recent = ArrayDeque<String>()
    private val recentLock = Any()

    companion object {
        private const val TAG = "HallucinationFilter"

        /**
         * 音量 gate(纯语音段 RMS)。夜里实测:正常近距离说话 0.05+,环境噪声 0.005-0.02。
         *
         * 2026-05-30 由 0.025 下调到 0.012:0.025 会把"隔空播放的媒体/远距离人声"
         * (实测 YouTube 经扬声器跨房间到麦克风 RMS 0.004-0.02)整段当噪声丢掉。
         * 代价:夜间静默幻觉防御变弱,更依赖 L2 黑名单 + L3 跨段去重兜底。
         * TODO(v0.3):改成相对滚动噪声底的自适应 gate,或 Settings 可调。
         */
        const val AUDIO_RMS_GATE = 0.012f

        /** 跨段去重窗口 — 看最近这么多段是否出现过相同文本 */
        const val DEDUP_WINDOW = 20

        private val PUNCT_ONLY = Regex("^[\\s\\p{Punct}。，、？！.,!?]+$")
        private val PAREN_WRAP = Regex("^[(（][^)）]*[)）]$")
        private val SQUARE_WRAP = Regex("^\\[[^\\]]*\\]$")
        private val SINGLE_LOOP = Regex("(.{2,15})\\1{2,}")

        /** Whisper 训练数据(字幕)污染常见特征短语 */
        private val SUBTITLE_KEYPHRASES = listOf(
            "字幕由", "字幕组", "中文字幕", "本字幕", "翻译字幕",
            "Inaudible", "Subtitle by", "Subtitles by",
            "Subscribe", "请订阅", "请点赞", "感谢观看",
            "by Amara.org", "Thanks for watching",
        )
    }
}
