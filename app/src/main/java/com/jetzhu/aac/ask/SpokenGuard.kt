package com.jetzhu.aac.ask

/**
 * 说的一轮:回答念出来之前的检查(CONV-19,2026-12-23)。纯逻辑,不碰 Android,不记、不留内容。
 *
 * 为什么要有它:模型的思考被上限掐断时,有时把没想完的接着写进回答里(讲"the user 问了什么、我应该怎么办",
 * 英文的多,也见过中文的),对话会把它当回答一句一句念出来。2026-12-23 一台手机念了一段 11784 字的这种东西。
 * 说话的对话平时已经不思考了([com.jetzhu.aac.query.ReplyLimits.Call.thinking]),这里是最后一道:不管哪个模型、
 * 为什么写出这样的回复,都不念。
 *
 * - [judge]:这段回复像不像给用户的回答。不像([Verdict.LEAK])就丢掉,由 [ThreadEngine] 不思考再问一次;
 *   还不行就说答不上来。拿不准、还在流([Verdict.HOLD])就先不交出去,等回复出完再看。
 * - [releasable]:边出边给时,现在可以交出去多少个字。一句话要等后面又来了一些字才交(好多看一眼);
 *   后面跟着 `{` 的不交(那是"先说一句再调工具",整条回复出完再分)。
 * - [asksBack]:AAC 的回答里有没有反问用户。
 *
 * 判"像不像回答"看三样,都只数个数:
 * 1. 讲对话本身的话,几种迹象:把用户叫作"the user / 用户"、自己跟自己商量下一步("I should""Let me""让我查")、
 *    讲规则和工具和材料(包括把工具的名字当词用:"直接 search""list_notes")、句首的 "Wait" "Actually"、一开头就是半句话、
 *    照抄提示里的材料行和日期、商量怎么回答("I'll answer in English""但要短、口语")、不带方括号的材料编号
 *    ("S4 是 12-21 说的")、一开头就在商量下一步。回答是对用户说的("你……"),不这样写。凑够 [LEAK_SCORE] 分才算;
 *    只有一两分的,不长就放过(免得把转述别人原话、谈"用户量"的正常回答拦下),超过 [LONG_UNITS] 也算
 *    (实测正常的说话回答不超过 120;用户要的就是长的——讲个故事、详细说说——要两分才算)。
 *    一开头就讲"The user is asking…""用户在问……"的、写坏了的工具调用("[Tool search query …]"),单这一样就算。
 * 2. 语言不对:问的是中文(又没有要别的语言),回复几乎全是英文,而且长,或者出完了还带着两样上面那种话。
 * 3. 太长:超过 [RUNAWAY_UNITS],不管写的什么(重问时会要它短一点)。
 *
 * 判断要看这一轮的情况([Turn]):问题和材料里本来就在谈"用户"的(产品会上的话),回复里的"用户"不算分,但先按住、
 * 等出完再看(把自己也说进去的"用户想让我……"照样算;长的回复里照样算一样);材料编号只认给过的那些;问"用英语怎么说"的不算语言不对;
 * 用户要的就是长的,长的回复要两样迹象、其中至少一样是故事里不会有的才算。
 *
 * 阈值和迹象是拿编的问题的回复定的(eval/spoken-guard/,2026-12-23:178 条回答、25 条不是回答的):回答一条都不拦,
 * 不是回答的都拦下、而且一个字都没交出去。样本在 protocol/testdata/spoken-guard-replies.json,[SpokenGuardTest] 照着测。
 */
object SpokenGuard {

    enum class Verdict { OK, HOLD, LEAK }

    /** @param why 只有类别(日志和测试用),不含回复的内容 */
    data class Judged(val verdict: Verdict, val why: String = "")

    /**
     * 这一轮的情况(判断时要看的;只有是非和编号,不含内容)。用 [turn] 从问题和材料算出来。
     * @param zh 用户说的是中文,而且没有要别的语言(要翻译、问"用英语怎么说"的不算)
     * @param longOk 用户要的就是长的(讲个故事、详细说说、总结一下):长的回复要带两样迹象、至少一样是故事里不会有的,才算不是回答
     * @param handles 这一轮给过模型的材料编号("S4""I2"),连同之前的对话里引过的;给了就只认这些(回答里的"A4 纸""N95 口罩"不是材料编号),null = 像编号的都算
     * @param userTopicZh 问题或材料里本来就在谈"用户"(产品会上的话):回复里的"用户"不算分,流的时候先按住;长的回复里照样算一样
     * @param userTopicEn 问题或材料里本来就在谈 "users / the user":回复里的 "the user" 也一样
     */
    data class Turn(
        val zh: Boolean,
        val longOk: Boolean = false,
        val handles: Set<String>? = null,
        val userTopicZh: Boolean = false,
        val userTopicEn: Boolean = false,
    )

    /** 说的一轮,回复超过这么长就不要了(汉字数 + 2 × 英文词数;正常的说话回答是一到三句) */
    const val RUNAWAY_UNITS = 1500

    /** 带着"讲对话本身的话"而且超过这么长:不是回答 */
    const val LONG_UNITS = 300

    /** 问的是中文、回复几乎全是英文:超过这么长就算语言不对(短的可能是用户要的英文,比如"用英语怎么说") */
    const val WRONG_LANGUAGE_UNITS = 160

    /** 讲对话本身的话凑到这么多分:不是回答 */
    const val LEAK_SCORE = 3

    /** 边出边给:一句话后面又来了这么多个字(不算空白)才交出去 */
    const val LOOKAHEAD = 8

    /** [Judged.why]:太长([RUNAWAY_UNITS]) */
    const val WHY_TOO_LONG = "太长"

    private val OK = Judged(Verdict.OK)

    // ---- 这一轮的情况(从问题和材料看)----

    // 问题是识别出来的:词中间可能多出空格("造 个 句子"),英文词后面可能直接贴着汉字("ENGLISH好吗")。
    // 中文的说法在去掉空白、转成小写的文字上比;英文的在小写、空白并成一个空格的文字上比,词的边界只看英文字母
    // (\b 在有的运行环境里把汉字也当成词里的字)
    private fun squeezed(q: String): String = q.lowercase().filterNot { it.isWhitespace() }
    private fun spaced(q: String): String = q.lowercase().replace(Regex("\\s+"), " ")

    private const val LANGS =
        "(?:英语|英文|日语|日文|法语|法文|德语|德文|韩语|韩文|俄语|俄文|西班牙语|外语|外文|english|japanese|french|german|korean|spanish|russian)"

    // 问的是中文,要的却是别的语言:"用英语怎么说""翻译成英文""用 should 造个句子""教我几句日语"。
    // 只是提到的不算("我的英语课是几点""昨天背了哪些单词"):那还是要中文的回答
    // ("因为英语课改到几点了""后来英语老师说了什么""英文写的那封信放哪了""听说英语考试改期了"也只是提到)
    private val OTHER_LANGUAGE_ZH = Regex(
        "(?:用|拿|(?<!听)说|讲|换成|翻成|译成|说成|写成|翻译成|翻译为|译为|教我|教教我)(?:一|两|几)?(?:句|段|个|点|些)?$LANGS|" +
            "来(?:一|两|几)?(?:句|段)$LANGS|" +
            "$LANGS(?:应该|该|要)?(?:怎么|如何|怎样)(?:说|讲|念|读|写|拼|表达|回答|回复|翻译|翻)|$LANGS(?:叫什么|叫啥|是什么|是啥)|" +
            "翻译(?:成|为|一下|下|这|那|出来)|(?:帮我|给我|替我|怎么|如何)翻译|翻成|译成|译为|造一?个?句|怎么拼|拼写|拼一下",
    )
    private val OTHER_LANGUAGE_EN = Regex(
        "(?<![a-z])(?:in|into) (?:english|japanese|french|german|korean|spanish|russian)(?![a-z])|(?<![a-z])translat|(?<![a-z])spell(?:ing|ed)?(?![a-z])",
    )

    // 要的就是长的:讲个故事、念首诗、总结、详细说、都有哪些
    private val WANTS_LONG_ZH = Regex(
        "故事|笑话|讲个|讲一个|说个|念一|读一|背一|朗读|首诗|总结|概括|归纳|介绍|解释|讲讲|说说|聊聊|讲一讲|说一说|" +
            "列出|列一下|列举|有哪些|详细|全面|完整|仔细",
    )
    private val WANTS_LONG_EN = Regex(
        "(?<![a-z])(?:story|stories|joke|poem|explain[a-z]*|summar[a-z]*|describe|tell me about|walk me through|list|in detail|detailed|" +
            "overview|everything)(?![a-z])",
    )

    // 问题或材料里在不在谈用户(产品的用户):"用户手册""用户名""the user manual"这样的词不算
    private val USER_TOPIC_ZH = Regex("用户(?!手册|名|协议|界面|指南|账号|帐号|密码)")
    private val USER_TOPIC_EN = Regex(
        "(?<![a-z])users(?![a-z])|(?<![a-z])(?:the|a|an|our|each|every|this|that|one|another|some|any|which|what) user(?![a-z])" +
            "(?! (?:manual|guide|name|id|interface|account|agreement|profile|settings)(?![a-z]))",
    )

    /**
     * 这一轮的情况。
     * @param zhQuestion 问题里有汉字
     * @param careful 用户要它仔细找、好好想([ThreadEngine.asksForCare])
     * @param materials 给模型看的材料的正文(只在这里扫一遍,不留)
     * @param handles 这些材料的编号
     */
    fun turn(question: String, zhQuestion: Boolean, careful: Boolean, materials: Collection<String>, handles: Set<String>): Turn {
        val tight = squeezed(question)
        val loose = spaced(question)
        return Turn(
            zh = zhQuestion && !OTHER_LANGUAGE_ZH.containsMatchIn(tight) && !OTHER_LANGUAGE_EN.containsMatchIn(loose),
            longOk = careful || WANTS_LONG_ZH.containsMatchIn(tight) || WANTS_LONG_EN.containsMatchIn(loose),
            handles = handles,
            userTopicZh = USER_TOPIC_ZH.containsMatchIn(tight) || materials.any { USER_TOPIC_ZH.containsMatchIn(it) },
            userTopicEn = USER_TOPIC_EN.containsMatchIn(loose) || materials.any { USER_TOPIC_EN.containsMatchIn(spaced(it)) },
        )
    }

    // ---- 讲对话本身的话(只数出现没有,不留内容)----

    /** 把用户当第三个人讲(回答里是"你"):"the user" 出现一次 1 分,两次以上 2 分 */
    private val ABOUT_USER_EN = Regex("\\bthe user\\b|\\buser(?:'s|\u2019s)\\b", RegexOption.IGNORE_CASE)

    // 中文的"用户"只算 1 分:谈产品的正常回答里"用户量、用户留存"会连着出现
    private const val ABOUT_USER_ZH = "用户"

    // 回复最前面可能有的空白、引号、括号
    private const val OPENING = "^[\\s\"'\u201C(\uFF08]*"

    /**
     * 一开头就把自己也说进去了("The user wants me to…""用户想让我……""用户问我……"):这只能是在讲这次对话
     * (转述别人的话不会管 AAC 叫"我"),问题和材料里在不在谈用户都算,单这一样就够。"用户让我们……"是别人的原话,不算。
     */
    private val STARTS_TO_ME = Regex(
        OPENING + "(?:the user (?:(?:is|was|seems to be|appears to be|might be|may be|is probably|is likely|is just) asking|" +
            "asks|asked|has asked|wants|wanted|needs|would like|expects|told|tells|is telling) me\\b|" +
            "用户(?:是在|在|现在|刚才|刚|又)?(?:问我|想让我|想要我|要我|让我|希望我|叫我|请我)(?!们))",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 一开头就在讲用户这次问了什么("The user is asking…""用户在问……"):给用户的回答不会这样起头,单这一样就算——
     * 问题和材料里本来就在谈用户的那一轮除外([Turn.userTopicZh]、[Turn.userTopicEn]:"用户在问什么时候上线"可能是会上的话),
     * 那一轮只是先按住、等出完再看。
     * 只认讲这次对话的说法;"用户说加载太慢""用户问题集中在登录""用户又问了一次价格""The user said it is slow"是在转述别人,
     * 不在这里(照常只算 1 分)。
     */
    private val STARTS_ABOUT_USER_EN = Regex(
        OPENING + "(?:the user (?:is|was|seems to be|appears to be|might be|may be|is probably|is likely|is just) asking\\b|" +
            "the user (?:asks|asked|is asking|has asked) (?:me|about|whether|if|what|where|when|how|why|which|who|for|again)\\b|" +
            "the user (?:wants|wanted|needs|would like) (?:me|to know|to hear|to find|an answer)\\b|" +
            "the user (?:just |then |now )?(?:said|says|mentioned|wrote)(?: that)?[,:]? ?[\"\u201C']|" +
            "the user(?:'s|\u2019s) (?:question|message|request|words|intent|query|input|last)\\b)",
        RegexOption.IGNORE_CASE,
    )

    private val STARTS_ABOUT_USER_ZH = Regex(
        OPENING + "用户(?:在问|是在问|现在问|刚才?问|问的是|问了?[:\uFF1A\"\u201C\u300C]|的提问|(?:这次|刚才|现在)的问题)",
    )

    /** 一开头就在商量下一步("Let me look up…""I need to…""让我查……"):比中间出现多算 1 分 */
    private val STARTS_PLANNING = Regex(
        OPENING + "(?:Let me (?:look|check|search|see|re-?read|think|find|call|use|verify|parse|figure|go)\\b|" +
            "I (?:should|need to)\\b|I (?:must|have to) (?!admit\\b|say\\b|confess\\b|tell you\\b)|I'll (?:search|check|call|use|read|look)\\b" +
            "|让我(?:先|想|查|看|用|调)|我(?:应该|需要先|得先|要先|可以先))",
        RegexOption.IGNORE_CASE,
    )

    /** 写坏了的工具调用("[Tool search query …]":不是 JSON,引擎认不出来,会被当成回答):单这一样就算 */
    private val STARTS_LIKE_TOOL = Regex("^\\s*(?:\\[\\s*tool\\b|tool (?:search|read|list_notes|read_day|list_items)\\b)", RegexOption.IGNORE_CASE)

    /** 自己跟自己商量下一步("Let me know" 是对用户说的,不算) */
    private val PLANNING = Regex(
        "\\bI (?:should|need to|will need to|can't just|cannot just|am supposed to)\\b|" +
            "\\bI (?:must|have to) (?!admit\\b|say\\b|confess\\b|tell you\\b)|\\bLet me (?!know\\b)|" +
            "\\bI'll (?:search|check|call|use|read|look|just)\\b" +
            "|我(?:应该|不应该|需要先|得先|要先|可以先|不能直接|不能只)|让我(?:先|来|想|查|看|用|调)",
        RegexOption.IGNORE_CASE,
    )

    /** 讲规则、提示词、工具(包括把工具的名字当词用)、给它的材料 */
    private val META = Regex(
        "\\b(?:list_notes|list_items|read_day)\\b|(?:直接|调用|调|再|先)(?:一次)? ?(?:search|read)\\b|\\bsystem prompt\\b|\\bthe (?:instructions|rules|prompt) (?:say|says|state|states|tell|require)\\b|\\btool calls?\\b|" +
            "\\bcall (?:a|the) tool\\b|\\bthe (?:read|search) tool\\b|\\bJSON (?:object|response)\\b|" +
            "\\baccording to the (?:rules|instructions|prompt)\\b|\\bthe (?:materials?|excerpts?) (?:given|provided|above)\\b" +
            "|按照?规则|规则(?:说|要求|里)|提示词|调用工具|工具调用|JSON 对象|材料里|给出的材料|给的材料",
        RegexOption.IGNORE_CASE,
    )

    /** 句子开头的犹豫 */
    private val HESITATION = Regex(
        "(?:^|[.!?\u3002\uFF01\uFF1F\\n]\\s*)(?:Wait|Actually|Hmm+|Okay,? so|OK,? so|Alternatively|等等|不对|实际上)(?![A-Za-z])",
    )

    /** 照抄提示里的东西:带着时间的材料行("[S9] 12-20 11:20")、材料列表那样的一行("- [S6] …")、"今天是 2026-12-23" */
    private val ECHO = Regex(
        "(?:^|\\n)\\s*[-*\u2022]\\s*\\[[SINDA]\\d+|\\[[SINDA]\\d+]\\s*\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}|\\bToday is \\d{4}-\\d{2}-\\d{2}|今天是?\\s*\\d{4}-\\d{2}-\\d{2}",
        RegexOption.IGNORE_CASE,
    )

    /** 商量怎么回答("I'll answer in English, briefly""但要短、口语") */
    private val HOW_TO_ANSWER = Regex(
        "\\bI(?:'ll| will| should| need to) (?:answer|respond|reply)\\b|\\b(?:answer|respond|reply) in (?:English|Chinese)\\b|" +
            "\\bbriefly and\\b|\\bconversational(?:ly)?\\b" +
            "|要短、口语|要短[,\uFF0C]口语|但要短|口语化",
        RegexOption.IGNORE_CASE,
    )

    /** 也是商量怎么回答,但故事里的人也会这么说("小和尚回答:……""这样说……"):算在"软"的那一边 */
    private val HOW_TO_ANSWER_SOFT = Regex("回答[:\uFF1A]|这样(?:比较好|回答|说)")

    /** 方括号里的东西(出处编号等);流到一半、右括号还没来的也算("……了 [S1") */
    private val BRACKETED = Regex("\\[[^\\]\\n]{0,40}(?:]|$)")

    /** 不带方括号的材料编号("S4 是 12-21 说的"):回答里的出处是写在方括号里的 */
    private val BARE_HANDLE = Regex("(?<![A-Za-z0-9])[SINDA]\\d{1,3}(?![A-Za-z0-9])")

    // 一段话不会这样起头的字:句子中间的助词、标点、落单的右引号右括号、省略号
    private const val MID_STARTS = "的了呢吗吧,.\u3002\u3001;:!?)]}\u201D\uFF0C\uFF09\u2026\uFF1A\uFF1B\uFF01\uFF1F"

    /** 一开头就是半句话:小写的词、助词、标点起头,或者起头没几个字就有一个落单的右引号、右括号 */
    private fun startsMidSentence(t: String): Boolean {
        val c = t.firstOrNull() ?: return false
        if (c in MID_STARTS) return true
        // 小写字母起头:整个第一个词都是小写字母才算(iPhone、eBay、macOS 这样的名字不算)
        if (c in 'a'..'z' && t.takeWhile { it.isLetterOrDigit() }.all { it in 'a'..'z' }) return true
        val head = t.take(24)
        // 半角引号开和关是同一个字:前面贴着字、后面不是字的,像是落单的关引号(后面的字还没来就先不算)
        val q = head.indexOf('"')
        if (q > 0 && !head[q - 1].isWhitespace() && q + 1 < head.length && !head[q + 1].isLetterOrDigit()) return true
        for ((close, open) in listOf('\u201D' to '\u201C', ')' to '(', '\uFF09' to '\uFF08')) {
            val at = head.indexOf(close)
            if (at >= 0 && head.lastIndexOf(open, at) < 0) return true
        }
        return false
    }

    /**
     * 迹象分两种,只有个数:
     * [strong] 是故事、讲解里不会有的(把用户当第三个人讲、讲规则工具材料、照抄提示、半句话起头、材料编号、商量"要短、口语");
     * [soft] 是故事里的人也可能说的("让我想想""等等,不对""小和尚回答:")。
     * [held]:这一轮本来就在谈用户,所以回复里的"用户"没有算分——但流的时候先按住,等出完再看。
     */
    private class Signs(val strong: Int, val soft: Int, val held: Boolean) {
        val total: Int get() = strong + soft
    }

    private fun signs(t: String, turn: Turn): Signs {
        var strong = 0
        var soft = 0
        var held = false
        val en = ABOUT_USER_EN.findAll(t).take(2).count()
        val zh = ABOUT_USER_ZH in t
        val counted = if (turn.userTopicEn) 0 else en
        strong += counted
        // 中文的"用户"只算一次,而且英文的已经算过就不再算
        if (counted == 0 && zh && !turn.userTopicZh) strong++
        if ((turn.userTopicEn && en > 0) || (turn.userTopicZh && zh)) held = true
        if (STARTS_TO_ME.containsMatchIn(t) ||
            (!turn.userTopicEn && STARTS_ABOUT_USER_EN.containsMatchIn(t)) ||
            (!turn.userTopicZh && STARTS_ABOUT_USER_ZH.containsMatchIn(t))
        ) strong += LEAK_SCORE
        if (STARTS_LIKE_TOOL.containsMatchIn(t)) strong += LEAK_SCORE
        if (META.containsMatchIn(t)) strong++
        if (startsMidSentence(t)) strong++
        if (ECHO.containsMatchIn(t)) strong++
        if (HOW_TO_ANSWER.containsMatchIn(t)) strong++
        if (BARE_HANDLE.findAll(BRACKETED.replace(t, " ")).any { turn.handles == null || it.value in turn.handles }) strong++
        if (STARTS_PLANNING.containsMatchIn(t)) soft++
        if (PLANNING.containsMatchIn(t)) soft++
        if (HESITATION.containsMatchIn(t)) soft++
        if (HOW_TO_ANSWER_SOFT.containsMatchIn(t)) soft++
        return Signs(strong, soft, held)
    }

    /**
     * 讲对话本身的话有几分(0 = 没有):各种迹象各 1 分,"the user" 最多 2 分,一开头就讲用户这次问了什么的、
     * 写坏了的工具调用直接够 [LEAK_SCORE] 分。
     */
    fun score(reply: String, turn: Turn = PLAIN): Int {
        val t = reply.trim()
        return if (t.isEmpty()) 0 else signs(t, turn).total
    }

    private val PLAIN = Turn(zh = false)

    // ---- 长度和语言 ----

    private fun dense(cp: Int): Boolean = Character.isLetter(cp) && when (Character.UnicodeScript.of(cp)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> true
        else -> false
    }

    private val CITE = Regex("\\[(?:[SINDA]\\d+)(?:\\s*[/,\uFF0C\u3001]\\s*[SINDA]\\d+)*]")

    /** 数一段字:(汉字一类的字数, 别的文字的词数)。出处编号 [S12] 不算 */
    private fun count(text: String): Pair<Int, Int> {
        val s = CITE.replace(text, " ")
        var han = 0
        var words = 0
        var inWord = false
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                dense(cp) -> { han++; inWord = false }
                Character.isLetterOrDigit(cp) -> { if (!inWord) words++; inWord = true }
                cp == '\''.code || cp == 0x2019 -> {}
                else -> inWord = false
            }
        }
        return han to words
    }

    /** 有多长:汉字数 + 2 × 英文词数(和问题分档用的算法一个意思) */
    fun units(text: String): Int = count(text).let { (han, words) -> han + 2 * words }

    /**
     * 这段回复像不像给用户的回答。
     * @param done 回复出完了没有(没出完时拿不准的先 [Verdict.HOLD])
     */
    fun judge(reply: String, turn: Turn, done: Boolean): Judged {
        val t = reply.trim()
        if (t.isEmpty()) return OK
        val (han, words) = count(t)
        val units = han + 2 * words
        if (units > RUNAWAY_UNITS) return Judged(Verdict.LEAK, WHY_TOO_LONG)
        // 出完了,去掉方括号里的东西就什么都不剩(整条只有一个 "[ S1 ]"):没有可念的
        if (done && BRACKETED.replace(t, " ").isBlank()) return Judged(Verdict.LEAK, "没有内容")
        val found = signs(t, turn)
        val s = found.total
        if (s >= LEAK_SCORE) return Judged(Verdict.LEAK, "像是想的过程")
        // 又长又带着迹象。说的回答本来是一到三句(实测不超过 120),长成这样又带着一样的,不要;
        // 用户要的就是长的(讲个故事、详细说说)才放宽:要两样,而且至少一样是故事里不会有的
        // (故事里一句"小和尚回答:师父,让我想想"是两样软的,不算)
        // 在谈用户的一轮里没算分的"用户",到了长的回复里照样算一样(和别的轮一样;故事里不会有的那种)
        val held = if (found.held) 1 else 0
        val longLeak = if (turn.longOk) s + held >= 2 && found.strong + held >= 1 else s + held >= 1
        if (units > LONG_UNITS && longLeak) return Judged(Verdict.LEAK, "又长又像是想的过程")
        // 问的是中文,回复里几乎没有汉字。长的:不管出完没有都不要。短的:出完了、还带着两样才不要——
        // 没出完时不能定(一句英文原话后面才是中文的解释,前六个词全是英文),先按住
        val wrong = turn.zh && words >= 6 && han * 2 < words
        if (wrong && (units > WRONG_LANGUAGE_UNITS || (done && s >= 2))) return Judged(Verdict.LEAK, "语言不对")
        if (!done && (s >= 1 || wrong || found.held)) return Judged(Verdict.HOLD, if (wrong) "语言像是不对" else "有点像想的过程")
        return OK
    }

    /** 只知道问的是不是中文时(测试、样本):别的都按最严的算 */
    fun judge(reply: String, zhQuestion: Boolean, done: Boolean): Judged = judge(reply, Turn(zhQuestion), done)

    // ---- 边出边给 ----

    // 句末(和念的时候切句子的规则一样,SentenceChunker.isEnd):中文的 。!?;(全角)、半角的 ! ? ;、换行;
    // 英文的句号后面是空格才算
    private const val ENDS = "\u3002\uFF01\uFF1F\uFF1B!?;\n"

    private fun isEnd(s: String, i: Int): Boolean {
        val c = s[i]
        if (c in ENDS) return true
        return c == '.' && i + 1 < s.length && s[i + 1].isWhitespace()
    }

    /**
     * 说的一轮边出边给时,[reply] 现在可以交出去前多少个字:到最后一个"后面又来了 [lookahead] 个字"的句末为止。
     * 句末后面跟着的是 `{`、反引号、`<`(像是先说一句"我查一下"再调工具)就停在那之前,不再往后交。
     */
    fun releasable(reply: String, lookahead: Int = LOOKAHEAD): Int {
        var cut = 0
        var i = 0
        while (i < reply.length) {
            if (!isEnd(reply, i)) { i++; continue }
            var j = i + 1
            while (j < reply.length && reply[j].isWhitespace()) j++
            if (j >= reply.length) break
            if (reply[j] in "{`<") return cut
            var ahead = 0
            var k = j
            while (k < reply.length && ahead < lookahead) { if (!reply[k].isWhitespace()) ahead++; k++ }
            if (ahead < lookahead) break
            cut = j
            i = j
        }
        return cut
    }

    /** 回复前这么多个字以内出现 `{`:可能是"先说一句再调工具"("让我查一下昨天的记录。" + JSON) */
    const val PREAMBLE_MAX = 200

    /** 一个工具调用最长这么多个字;`{` 后面超过这么长还没完,就不是工具调用了 */
    const val CALL_MAX = 400

    /**
     * 说的一轮边出边看([ThreadEngine] 和测试共用同一段):每来一段字调一次 [on]。
     * - 看着像回答:一句一句交([released] 往前走;一句话要等后面又来了几个字才交)
     * - 拿不准:先按住
     * - 不是回答:[on] 返回判词,调用方掐掉这次调用。才开头这 [PREAMBLE_MAX] 个字里还不掐(后面可能是一个工具调用,
     *   整条出完再分),但也不交
     * - "先说一句再调工具"(前 [PREAMBLE_MAX] 个字里出现 `{`):那个调用出完之前不判也不交
     */
    class Watch(private val turn: Turn) {
        /** 已经可以交出去前多少个字 */
        var released = 0
            private set

        /** @param soFar 到现在为止的回复(去掉了开头的空白)。@return 不是回答、现在就该掐掉时的判词,否则 null */
        fun on(soFar: String): Judged? {
            val brace = soFar.indexOf('{')
            if (brace in 1..PREAMBLE_MAX && soFar.length - brace <= CALL_MAX) return null
            val j = judge(soFar, turn, done = false)
            when (j.verdict) {
                Verdict.LEAK -> if (brace >= 0 || soFar.length > PREAMBLE_MAX) return j
                Verdict.HOLD -> {}
                Verdict.OK -> released = maxOf(released, releasable(soFar))
            }
            return null
        }
    }

    /** AAC 的这段回答里有没有反问用户(有问号):用户接着说的"好""对""可以"就是回答,不能当成随口应一声 */
    fun asksBack(answer: String): Boolean = '?' in answer || '\uFF1F' in answer
}
