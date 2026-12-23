package com.jetzhu.aac.query

/**
 * 提问和对话问**自己的模型**时的答复上限:max_tokens、思考上限、等多久;问题分"普通"和"难"两档(2026-12-13,jet 定的)。
 *
 * 和电脑上的 companion/aac_companion/replylimits.py 是同一套规则:两端的测试读同一份例子
 * (protocol/testdata/question-tiers.json),结果必须一样;词表和阈值也核对它们和那份文件一样。
 * 设计和理由在 docs/conversation-design.md 第 10.9 节;计时测试在 reports/Reply limit timing.md。
 *
 * - **三条路**:手机上打字提问([Path.TYPED])、网页提问([Path.WEB],只在电脑上)、说话的对话([Path.CONVERSATION])。
 *   网页 = 手机打字的两倍;难 > 普通;对话思考最少(要快)。
 * - **说话的对话平时不思考**([Call.thinking] = false,2026-12-23,jet 定的):思考被上限掐断时,模型有时把没想完的
 *   接着写进回答里(一大段英文,被念出来)。用户说了"仔细找找""好好想想"一类的话才思考,那时用对话难档的数。
 *   这是手机上才有的开关;表里对话那两档的思考上限只在思考的时候用。
 * - **分档**([isHard]):只看问题本身、问的天数和这一轮给模型的材料,纯函数、不问模型。
 * - **收一收**([clamp]):提示估计(每个字 1 个 token 再加 512)+ max_tokens + 1024 不超过模型的上下文长度。
 * - 手机上的数是定的(电脑上网页那两档可以用环境变量改)。云端的几家(Claude、Gemini、OpenRouter)不用这张表,还是 4096。
 *
 * 这里没有日志、不碰内容;只是数。
 */
object ReplyLimits {

    enum class Path(val label: String) {
        /** 手机上打字提问(手机自己问模型) */
        TYPED("打字提问"),

        /** 网页提问(电脑的 /v1/ask;手机上没有这一路,表里留着是为了两端对得上) */
        WEB("网页提问"),

        /** 说话的对话 */
        CONVERSATION("对话"),
    }

    /**
     * 一条路一档的上限。
     * @param thinkingBudget 思考最多多少 token(请求里的 thinking_token_budget);null = 不带
     * @param firstTokenS 等第一个 token 最多多久(含模型服务上的排队)
     * @param callS 一次调用最多多久
     * @param questionS 一次提问(最多 5 轮调用)一共最多多久
     */
    data class Limits(val maxTokens: Int, val thinkingBudget: Int?, val firstTokenS: Int, val callS: Int, val questionS: Int)

    /**
     * 一次调用是哪一路、哪一档,这次提问还剩多少时间。由提问的循环([com.jetzhu.aac.ask.ThreadEngine])每一轮算好,
     * 经兜底链交给自己的模型([LLMProvider.askQuestion])。
     * @param questionLeftMs 这次提问还剩多少毫秒(按出现过的最高一档的 [Limits.questionS] 算);null = 不限
     * @param thinking 让不让模型思考。false = 请求里关掉思考(不带思考上限;模型服务关不了时照平常带上限);
     *   说话的对话平时是 false
     */
    data class Call(val path: Path, val hard: Boolean, val questionLeftMs: Long? = null, val thinking: Boolean = true) {
        val limits: Limits get() = limits(path, hard)
        val tierName: String get() = "${path.label}·${if (hard) "难" else "普通"}${if (thinking) "" else "·不思考"}"
    }

    // 计时测试(reports/Reply limit timing.md)定的数。改的时候电脑那边(replylimits.py 的 TABLE)和
    // 测试例子(question-tiers.json 的 limits)一起改
    private val TABLE: Map<Pair<Path, Boolean>, Limits> = mapOf(
        (Path.TYPED to false) to Limits(16384, 2000, 60, 180, 300),
        (Path.TYPED to true) to Limits(32768, 6000, 60, 300, 600),
        (Path.WEB to false) to Limits(32768, 4000, 60, 300, 600),
        (Path.WEB to true) to Limits(65536, 12000, 60, 480, 900),
        (Path.CONVERSATION to false) to Limits(8192, 500, 45, 90, 120),
        (Path.CONVERSATION to true) to Limits(16384, 1500, 45, 120, 180),
    )

    fun limits(path: Path, hard: Boolean): Limits = TABLE.getValue(path to hard)

    // ---- 收一收 ----
    /**
     * 不知道上下文长度时(手机平时不列模型)。模型服务因为放不下回 400 时从报错里读出真的长度,
     * 记住(按模型服务),按它收一收再问一次([contextLimitIn]、[QuestionCall])
     */
    const val DEFAULT_MAX_MODEL_LEN = 131_072
    /** 提示估计:每个字 1 个 token(实测 0.70~0.76,偏保守)再加 512 给聊天模板 */
    const val PROMPT_OVERHEAD = 512
    /** 提示估计 + max_tokens 之外再留的 */
    const val CLAMP_MARGIN = 1024
    /** max_tokens 最少这么多(再少也答不出什么;真放不下让模型服务回 400) */
    const val MIN_MAX_TOKENS = 1024
    /** 思考上限之外至少给答复留这么多,留不出就把思考上限降到剩下的一半 */
    const val ANSWER_ROOM = 2000
    /** 思考上限不起作用(模型服务不收或者不理)时:max_tokens 收到"思考上限 + 这么多" */
    const val NO_BUDGET_ANSWER_ROOM = 4096

    // ---- 分档 ----
    /** 问题长度(汉字数 + 2 × 英文词数)到这么多:强信号 */
    const val LONG_UNITS = 60
    /** 到这么多:弱信号 */
    const val MEDIUM_UNITS = 30
    /** 一个英文词顶两个汉字 */
    const val LATIN_WORD_WEIGHT = 2
    /** 这一轮给模型的材料到这么多字:强信号(实测 9k token 的材料就是难题) */
    const val BIG_CONTEXT_CHARS = 8000
    /** 问的时间超过这么多天:强信号;2 到这么多天:弱信号 */
    const val WIDE_RANGE_DAYS = 7
    /** 顿号"、"到这么多个:算一句里问了几件事 */
    const val ENUM_COMMAS = 2
    /** 问号(半角 ? 和全角 U+FF1F)到这么多个:同上 */
    const val QUESTION_MARKS = 2

    // 中文的词:出现就算(子串)。英文的词:在词的开头出现才算(前面不是字母或数字),只把 A-Z 变小写
    val CUES_ZH = listOf(
        "总结", "概括", "归纳", "汇总", "梳理", "回顾", "复盘", "比较", "对比", "区别", "异同", "分析", "评估",
        "计划", "规划", "列出", "所有", "全部", "每一", "为什么", "为何", "原因", "如何", "怎么样", "怎么变",
        "变化", "趋势", "进展", "建议",
    )
    val CUES_EN = listOf(
        "summar", "overview", "recap", "review", "compar", "contrast", "differen", "analy", "evaluat", "assess",
        "plan", "list all", "list every", "all the", "every", "why", "how did", "how do", "how does", "how has",
        "how have", "how should", "how come", "explain", "trend", "progress", "pros and cons", "suggest", "recommend",
    )
    val MULTI_ZH = listOf("以及", "并且", "另外", "此外", "分别", "同时")
    val MULTI_EN = listOf(
        "and also", "as well as", "in addition", "and what", "and who", "and when", "and where", "and why",
        "and how", "and which",
    )

    /** 信号的名字和次序(测试例子里按这个次序写) */
    val SIGNALS = listOf("long", "context", "wide_range", "medium", "multi", "cue", "range")
    val STRONG = listOf("long", "context", "wide_range")
    const val WEAK_NEEDED = 2

    /** 汉字(含扩展 A、兼容)、日文假名、韩文音节。都在 BMP 里,按 UTF-16 一个一个看和电脑按码点看结果一样 */
    private fun cjk(o: Int): Boolean =
        o in 0x3400..0x4DBF || o in 0x4E00..0x9FFF || o in 0xF900..0xFAFF || o in 0x3040..0x30FF || o in 0xAC00..0xD7AF

    /** 英文词里的字:ASCII 字母、数字,带附加符号的拉丁字母(À–ɏ,除了 × ÷)。表情的代理对两半都不是 */
    private fun wordChar(o: Int): Boolean =
        o in 0x30..0x39 || o in 0x41..0x5A || o in 0x61..0x7A || (o in 0xC0..0x24F && o != 0xD7 && o != 0xF7)

    /** 问题有多长:汉字数 + 2 × 英文词数(连着的字母数字算一个词)。表情、标点、空格不算。 */
    fun lengthUnits(question: String): Int {
        var cjk = 0
        var words = 0
        var inWord = false
        for (ch in question) {
            val o = ch.code
            if (cjk(o)) cjk++
            if (wordChar(o)) {
                if (!inWord) words++
                inWord = true
            } else {
                inWord = false
            }
        }
        return cjk + LATIN_WORD_WEIGHT * words
    }

    private fun asciiLower(s: String): String = buildString(s.length) { for (c in s) append(if (c in 'A'..'Z') c + 32 else c) }

    /** [cue] 在 [text] 里某个词的开头出现(前面是开头,或者不是 ASCII 小写字母、数字) */
    private fun hasEn(text: String, cue: String): Boolean {
        var i = text.indexOf(cue)
        while (i >= 0) {
            if (i == 0 || !(text[i - 1] in 'a'..'z' || text[i - 1] in '0'..'9')) return true
            i = text.indexOf(cue, i + 1)
        }
        return false
    }

    /**
     * 这个问题有哪些信号(按 [SIGNALS] 的次序)。
     * @param contextChars 这一轮给模型的材料有多少字(材料正文的码点数,[textChars];不含系统提示和问题本身);不知道写 0
     * @param rangeDays 问题里的时间算出来一共几天(含头尾);没有时间说法写 null
     */
    fun signals(question: String, contextChars: Int = 0, rangeDays: Int? = null): List<String> {
        val q = question
        val low = asciiLower(q)
        val units = lengthUnits(q)
        val out = HashSet<String>()
        if (units >= LONG_UNITS) out += "long" else if (units >= MEDIUM_UNITS) out += "medium"
        if (contextChars >= BIG_CONTEXT_CHARS) out += "context"
        if (rangeDays != null) {
            if (rangeDays > WIDE_RANGE_DAYS) out += "wide_range" else if (rangeDays >= 2) out += "range"
        }
        if (q.count { it == '?' || it == '？' } >= QUESTION_MARKS || q.count { it == '、' } >= ENUM_COMMAS ||
            MULTI_ZH.any { it in q } || MULTI_EN.any { hasEn(low, it) }
        ) out += "multi"
        if (CUES_ZH.any { it in q } || CUES_EN.any { hasEn(low, it) }) out += "cue"
        return SIGNALS.filter { it in out }
    }

    /** 难不难:强信号有一个,或者信号一共有 [WEAK_NEEDED] 个以上 */
    fun isHard(question: String, contextChars: Int = 0, rangeDays: Int? = null): Boolean {
        val sig = signals(question, contextChars, rangeDays)
        return sig.any { it in STRONG } || sig.size >= WEAK_NEEDED
    }

    // ---- 收一收 ----

    /**
     * 字数:按 Unicode 码点数,和电脑上 Python 的 len() 一样(表情、扩展 B 的汉字算一个;String.length 按 UTF-16 会算两个)。
     * 分档的材料字数、收一收的提示字数都用它,两端才对得上。
     */
    fun textChars(s: String): Int = s.codePointCount(0, s.length)

    fun estimatePromptTokens(promptChars: Int): Int = maxOf(0, promptChars) + PROMPT_OVERHEAD

    /**
     * 慢的模型服务读提示的速度(每秒这么多 token)。流式的第一块要等模型服务读完整个提示才来:jet 的 vLLM 每秒读约 1 万个
     * (21k token 2.1 秒),小显卡、Mac 上的几百。按这个慢的速度给读提示留出时间,不然长材料的问题在慢机器上一律等不到第一块。
     */
    const val SLOW_PROMPT_TOKENS_PER_S = 200

    /**
     * 等第一个 token 最多多久(毫秒):表里的 [Limits.firstTokenS](排队的余量)+ 按 [SLOW_PROMPT_TOKENS_PER_S] 读完提示的时间
     * (提示按每个字 1 个 token 估计)。不超过这一次调用的时限由调用方管。只有手机用(电脑上不流式)。
     */
    fun firstTokenMs(limits: Limits, promptChars: Int): Long =
        limits.firstTokenS * 1000L + maxOf(0, promptChars).toLong() * 1000L / SLOW_PROMPT_TOKENS_PER_S

    private val CONTEXT_IN_ERROR = listOf(
        Regex("""maximum context length is (\d{3,9})"""),      // vLLM、OpenAI 一类:提示 + max_tokens 放不下
        Regex("""max_model_len=(?:[a-z_]+=)?(\d{3,9})"""),     // vLLM:max_tokens 本身就比上下文长度大
        Regex(""""n_ctx"\s*:\s*(\d{3,9})"""),                // llama.cpp 的 exceed_context_size_error
    )

    /**
     * 模型服务回 400 说"放不下"时,报错正文里的上下文长度;没有返回 null。只取这个数,报错的正文不留、不记。
     * 和电脑上的 `context_limit_in` 一样。jet 的 vLLM 实际回的(2026-12-14 用编的提示试过):提示 + max_tokens 太多时
     * "This model's maximum context length is 131072 tokens. However, you requested …";max_tokens 本身就太大时
     * "max_tokens=… cannot be greater than max_model_len=max_total_tokens=131072";llama.cpp:"n_ctx": N。
     */
    fun contextLimitIn(errorBody: String): Int? =
        CONTEXT_IN_ERROR.firstNotNullOfOrNull { it.find(errorBody)?.groupValues?.get(1)?.toIntOrNull() }?.takeIf { it > 0 }

    /**
     * 按模型的上下文长度收一下:返回(max_tokens, 思考上限)。
     * max_tokens = min(档位值, max_model_len − 提示估计 − 1024),不少于 1024;
     * 剩下的不到"思考上限 + 2000"时,思考上限降到 max_tokens 的一半。
     * @param maxModelLen 不知道(null)或者不像话(≤ 0)用 [DEFAULT_MAX_MODEL_LEN]
     */
    fun clamp(maxTokens: Int, budget: Int?, promptChars: Int, maxModelLen: Int? = null): Pair<Int, Int?> {
        val mml = maxModelLen?.takeIf { it > 0 } ?: DEFAULT_MAX_MODEL_LEN
        val room = mml.toLong() - estimatePromptTokens(promptChars) - CLAMP_MARGIN
        val mt = maxOf(MIN_MAX_TOKENS.toLong(), minOf(maxTokens.toLong(), room)).toInt()
        val b = if (budget != null && mt < budget + ANSWER_ROOM) maxOf(1, mt / 2) else budget
        return mt to b
    }
}
