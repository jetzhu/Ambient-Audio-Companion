package com.jetzhu.aac.ask

import com.jetzhu.aac.ask.SpokenGuard.Verdict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 说的一轮,回答念出来之前的检查(CONV-19)。纯计算。
 *
 * 样本(protocol/testdata/spoken-guard-replies.json)是拿编的问题、编的材料问模型得来的回复(eval/spoken-guard/),
 * 人看过以后标的:answer = 给用户的回答,leak = 思考被上限掐断以后漏进回答里的东西。没有任何人的记录。
 */
class SpokenGuardTest {

    private class Sample(val id: String, val zh: Boolean, val kind: String, val reply: String)

    private val samples: List<Sample> by lazy {
        val text = (javaClass.getResourceAsStream("/spoken-guard-replies.json") ?: error("spoken-guard-replies.json 不在测试资源里"))
            .use { it.readBytes().toString(Charsets.UTF_8) }
        Json.parseToJsonElement(text).jsonObject["replies"]!!.jsonArray.map { e ->
            val o = e.jsonObject
            Sample(o["id"]!!.jsonPrimitive.content, o["zh"]!!.jsonPrimitive.boolean, o["kind"]!!.jsonPrimitive.content, o["reply"]!!.jsonPrimitive.content)
        }
    }

    /** 照 [ThreadEngine] 的办法把一条回复流一遍:返回(掐掉了没有, 掐掉 / 出完之前交出去的文字) */
    private fun stream(reply: String, zh: Boolean, step: Int = 2): Pair<Boolean, String> = stream(reply, SpokenGuard.Turn(zh), step)

    private fun stream(reply: String, turn: SpokenGuard.Turn, step: Int = 2): Pair<Boolean, String> {
        val t = reply.trim()
        // 就是 ThreadEngine 用的那一段([SpokenGuard.Watch]):才开头的 200 个字里认出来也先不掐(后面可能是工具调用)
        val watch = SpokenGuard.Watch(turn)
        var n = step
        while (n < t.length + step) {
            if (watch.on(t.take(n)) != null) return true to t.take(watch.released)
            n += step
        }
        return false to t.take(watch.released)
    }

    private companion object {
        // [the_leaks_are_still_caught_when_the_turn_relaxes_a_rule] 量出来的数(25 条里)
        const val MIN_LONG_OK = 25
        const val MIN_OTHER_LANGUAGE = 23
        const val MIN_USER_TOPIC = 24
        const val MIN_NO_HANDLES = 22
        const val MIN_LONG_AND_USERS = 24
    }

    @Test
    fun the_samples_are_there() {
        assertTrue("回答的样本 ${samples.count { it.kind == "answer" }} 条", samples.count { it.kind == "answer" } >= 80)
        assertTrue("漏出来的思考 ${samples.count { it.kind == "leak" }} 条", samples.count { it.kind == "leak" } >= 6)
        assertTrue(samples.all { it.kind == "answer" || it.kind == "leak" })
    }

    @Test
    fun every_real_answer_passes_and_is_never_cut_off_while_it_streams() {
        for (s in samples.filter { it.kind == "answer" }) {
            assertEquals("${s.id} 出完以后", Verdict.OK, SpokenGuard.judge(s.reply, s.zh, done = true).verdict)
            assertFalse("${s.id} 流到一半被掐了", stream(s.reply, s.zh).first)
        }
    }

    @Test
    fun most_real_answers_still_stream() {
        // 拿不准的先不交出去、等出完再念:这样的回答不能多(不然第一句出声就晚了)
        val answers = samples.filter { it.kind == "answer" }
        val held = answers.count { s -> (1..s.reply.trim().length).any { SpokenGuard.judge(s.reply.trim().take(it), s.zh, done = false).verdict == Verdict.HOLD } }
        assertTrue("$held / ${answers.size} 条回答流的时候被按住过", held * 10 <= answers.size)
    }

    @Test
    fun every_leak_is_caught_and_nothing_of_it_is_handed_over() {
        var cutEarly = 0
        val leaks = samples.filter { it.kind == "leak" }
        for (s in leaks) {
            assertEquals("${s.id} 出完以后", Verdict.LEAK, SpokenGuard.judge(s.reply, s.zh, done = true).verdict)
            val (cut, released) = stream(s.reply, s.zh)
            assertEquals("${s.id} 认出来之前交出去了字", "", released)
            if (cut) cutEarly++
        }
        // 大多数流到一半就掐掉、不等它写完。出完才看得出来的不在里面:整条只有一个编号的;
        // 问的是中文、短短一句英文的(流的时候先按住——后面可能跟着中文的解释——出完再定)
        // 不到 200 个字的也在外面(才开头的 200 个字里先不掐:后面可能是一个工具调用)
        println("leaks cut mid-stream: $cutEarly / ${leaks.size}")
        assertTrue("$cutEarly / ${leaks.size} 条是流到一半掐掉的", cutEarly * 10 >= leaks.size * 7)
    }

    @Test
    fun the_signs_are_counted_one_by_one() {
        assertEquals(0, SpokenGuard.score("词典放在书房书架第二层了 [S1]。"))
        assertEquals(0, SpokenGuard.score("Your dentist appointment is Friday at 10 AM [S7]. Let me know if you want a reminder."))
        assertEquals("把用户当第三个人:最多 2 分", 2, SpokenGuard.score("It says the user asked about the dictionary, and the user wants the location."))
        assertEquals("自己商量下一步", 1, SpokenGuard.score("Maybe I should check the records first."))
        assertEquals("一开头就在商量:多算 1 分", 2, SpokenGuard.score("I should check the records first."))
        assertEquals("工具的名字当词用", 1, SpokenGuard.score("先列出来,或者直接 search 昨天全天。"))
        assertEquals("材料列表那样的一行", 1, SpokenGuard.score("客厅茶几上\n- [S6] 那一条"))
        assertEquals("全角冒号起头", 1, SpokenGuard.score("\uFF1A体检改到周四上午了。"))
        assertEquals("讲工具", 1, SpokenGuard.score("That needs a tool call."))
        assertEquals("句首的犹豫", 1, SpokenGuard.score("It is on the shelf. Actually it might be on the table."))
        assertEquals("一开头就是半句话", 1, SpokenGuard.score("and then it was moved to Friday."))
        assertEquals("助词起头", 1, SpokenGuard.score("的那本词典在书房。"))
        assertEquals("照抄材料行", 1, SpokenGuard.score("记录是 [S9] 12-20 11:20 那一条。"))
        assertEquals("商量怎么回答", 1, SpokenGuard.score("周四上午。但要短、口语。"))
        assertEquals("不带方括号的编号", 1, SpokenGuard.score("S4 是 12-21 说的。"))
        assertEquals("方括号里的编号是出处,不算", 0, SpokenGuard.score("体检改到周四上午了 [S6][I2]。"))
    }

    @Test
    fun a_reply_that_opens_by_talking_about_the_user_is_not_an_answer_however_short() {
        for (r in listOf(
            "The user is asking about materials S1 and S3.",
            "\"The user wants me to find the dictionary.",
            "The user's question is about the dictionary.",
            "The user asked where the dictionary is.",
            "用户在问词典在哪里。",
            "用户问的是体检什么时候。",
            "用户想让我查一下昨天的记录。",
            "用户刚才的问题是体检什么时候。",
        )) {
            assertTrue(r, SpokenGuard.score(r) >= SpokenGuard.LEAK_SCORE)
            assertEquals(r, Verdict.LEAK, SpokenGuard.judge(r, zhQuestion = false, done = true).verdict)
            assertEquals("$r(还在流)", Verdict.LEAK, SpokenGuard.judge(r, zhQuestion = false, done = false).verdict)
        }
        // "用户手册""the user manual" 是正常的话
        assertEquals(Verdict.OK, SpokenGuard.judge("The user manual is on the shelf in the study.", zhQuestion = false, done = true).verdict)
        assertEquals(Verdict.OK, SpokenGuard.judge("用户手册在书房的书架上。", zhQuestion = true, done = true).verdict)
    }

    @Test
    fun an_answer_about_a_product_s_users_is_an_answer() {
        // 转述会上别人怎么说用户、讲一个产品的用户:开头是"用户"+ 动词,也是正常的回答
        for (r in listOf(
            "用户说加载太慢,还希望能离线用 [S4]。",
            "用户希望能导出成表格 [S4]。",
            "用户想要一个导出按钮,小李说下周做 [S4]。",
            "用户问题主要集中在登录这一步 [S2]。",
            "用户在刷短视频的时候最容易流失 [S3]。",
            "用户问卷里提得最多的是价格 [S5]。",
            "会上说用户量涨了三成 [S3],用户留存还要再看,用户反馈也要再收一轮。",
            "The user said it was too slow, according to the support notes [S4].",
        )) {
            assertTrue(r, SpokenGuard.score(r) < SpokenGuard.LEAK_SCORE)
            assertEquals(r, Verdict.OK, SpokenGuard.judge(r, zhQuestion = '用' in r, done = true).verdict)
        }
        // 转述别人怎么说用户("我们"是说话的那些人,不是 AAC):材料里说的是"客户"、没在谈用户的一轮也是回答
        for (r in listOf(
            "用户希望我们能支持离线使用 [S3]。", "用户让我们把按钮放大一点。", "用户要我们周五前给报价。", "用户问我们什么时候上线。",
            "用户说的是安卓版,不是苹果版。", "用户又问了一次价格。", "用户的意思是先不上线。",
        )) {
            assertEquals(r, 1, SpokenGuard.score(r))
            assertEquals(r, Verdict.OK, SpokenGuard.judge(r, zhQuestion = true, done = true).verdict)
        }
        // 问题或材料里本来就在谈用户:回复里的"用户""the user"不算分——流的时候先按住,出完再看
        val zh = SpokenGuard.turn("昨天产品会上用户有什么反馈", zhQuestion = true, careful = false, materials = emptyList(), handles = emptySet())
        assertTrue(zh.userTopicZh && !zh.userTopicEn)
        assertEquals(0, SpokenGuard.score("用户说加载太慢,还希望能离线用。", zh))
        assertEquals(Verdict.HOLD, SpokenGuard.judge("用户说加载太慢,还希望能", zh, done = false).verdict)
        assertEquals(Verdict.OK, SpokenGuard.judge("用户说加载太慢,还希望能离线用。", zh, done = true).verdict)
        // "用户在问什么时候上线"在这样的一轮里可能是会上的话:不算分,按住
        assertEquals(Verdict.HOLD, SpokenGuard.judge("用户在问什么时候上线,小李说", zh, done = false).verdict)
        assertEquals(Verdict.OK, SpokenGuard.judge("用户在问什么时候上线,小李说下个月 [S2]。", zh, done = true).verdict)
        val fromMaterial = SpokenGuard.turn("昨天会上说了什么", true, false, listOf("这一版用户留存掉了两个点"), setOf("S1"))
        assertTrue(fromMaterial.userTopicZh)
        val en = SpokenGuard.turn("what did the users say about the new build", zhQuestion = false, careful = false, materials = emptyList(), handles = emptySet())
        assertTrue(en.userTopicEn && !en.userTopicZh)
        assertEquals(0, SpokenGuard.score("The user wants a dark mode, and the user asked for export too.", en))
        // 没在谈用户的一轮:照常算
        val plain = SpokenGuard.turn("词典在哪里", true, false, listOf("词典放在书房书架第二层"), setOf("S1"))
        assertFalse(plain.userTopicZh || plain.userTopicEn)
        assertEquals(Verdict.LEAK, SpokenGuard.judge("用户在问词典在哪里。", plain, done = true).verdict)
        // 中文的会、英文的"the user":各看各的
        assertEquals(Verdict.LEAK, SpokenGuard.judge("The user is asking about the feedback.", zh, done = true).verdict)
    }

    @Test
    fun a_reply_that_puts_itself_in_the_sentence_is_never_an_answer_even_when_users_are_the_topic() {
        // "用户想让我……""the user wants me to…":转述别人的话不会管 AAC 叫"我",在不在谈用户都算
        val both = SpokenGuard.Turn(zh = true, userTopicZh = true, userTopicEn = true)
        for (r in listOf(
            "用户想让我查一下昨天的记录。", "用户问我词典在哪里。", "用户现在要我总结一下反馈。", "用户是在问我上周的会。",
            "The user wants me to find the feedback.", "The user is asking me about the feedback.", "The user asked me to summarize it.",
        )) {
            assertEquals(r, Verdict.LEAK, SpokenGuard.judge(r, both, done = true).verdict)
            assertEquals("$r(还在流)", Verdict.LEAK, SpokenGuard.judge(r, both, done = false).verdict)
        }
        // "用户让我们……"是别人的原话
        assertEquals(Verdict.OK, SpokenGuard.judge("用户让我们把按钮放大一点 [S2]。", both, done = true).verdict)
        // 长的回复里,没算分的"用户"照样算一样:要长的一轮里再带一样别的就不要(样本里那条"用户之前问……我应该……"),
        // 单有"用户"的长总结照念
        val longUsers = SpokenGuard.turn("详细总结一下用户的反馈", zhQuestion = true, careful = false, materials = emptyList(), handles = emptySet())
        assertTrue(longUsers.longOk && longUsers.userTopicZh)
        val summary = "用户的反馈主要有三条。" + "第一条是加载太慢,第二条是想要离线用。".repeat(20)
        assertTrue(SpokenGuard.units(summary) > SpokenGuard.LONG_UNITS)
        assertEquals(Verdict.OK, SpokenGuard.judge(summary, longUsers, done = true).verdict)
        assertEquals(Verdict.LEAK, SpokenGuard.judge("让我想想。$summary", longUsers, done = true).verdict)
        // "用户手册""the user manual"不是在谈用户
        fun topic(q: String, material: String = "") =
            SpokenGuard.turn(q, zhQuestion = true, careful = false, materials = listOfNotNull(material.ifEmpty { null }), handles = emptySet())
        assertFalse(topic("用户手册放哪了").userTopicZh)
        assertFalse(topic("那本手册在哪", "the user manual is on the shelf").userTopicEn)
        assertTrue(topic("那本手册在哪", "most users never open the manual").userTopicEn)
        assertTrue(topic("昨天说了什么", "有个用户说加载太慢").userTopicZh)
        assertEquals(Verdict.OK, SpokenGuard.judge("The user asked for a dark mode, and users want export too.", both, done = true).verdict)
    }

    @Test
    fun the_leaks_are_still_caught_when_the_turn_relaxes_a_rule() {
        // 每放宽一样,样本里还有多少条是"出完以后认得出来、认出来之前一个字都没交出去"的。数字是量出来的下限,
        // 以后改规则时不能悄悄变少;放过的那几条写在 docs/conversation-design.md 10.10 的"已知的口子"里
        val leaks = samples.filter { it.kind == "leak" }
        fun caught(turn: (Sample) -> SpokenGuard.Turn): Int = leaks.count { s ->
            val t = turn(s)
            SpokenGuard.judge(s.reply, t, done = true).verdict == Verdict.LEAK && stream(s.reply, t).second.isEmpty()
        }
        val strict = caught { SpokenGuard.Turn(it.zh) }
        val longOk = caught { SpokenGuard.Turn(it.zh, longOk = true) }
        val otherLanguage = caught { SpokenGuard.Turn(zh = false) }
        val userTopic = caught { SpokenGuard.Turn(it.zh, userTopicZh = true, userTopicEn = true) }
        val noHandles = caught { SpokenGuard.Turn(it.zh, handles = emptySet()) }
        val longAndUsers = caught { SpokenGuard.Turn(it.zh, longOk = true, userTopicZh = true, userTopicEn = true) }
        println("leaks caught: strict $strict, longOk $longOk, other language $otherLanguage, user topic $userTopic, " +
            "no handles $noHandles, long + user topic $longAndUsers / ${leaks.size}")
        assertEquals(leaks.size, strict)
        assertTrue("用户要长的:$longOk", longOk >= MIN_LONG_OK)
        assertTrue("要的是别的语言:$otherLanguage", otherLanguage >= MIN_OTHER_LANGUAGE)
        assertTrue("在谈用户的一轮:$userTopic", userTopic >= MIN_USER_TOPIC)
        assertTrue("没给过材料:$noHandles", noHandles >= MIN_NO_HANDLES)
        assertTrue("要长的、又在谈用户:$longAndUsers", longAndUsers >= MIN_LONG_AND_USERS)
    }

    @Test
    fun ordinary_wording_is_not_counted_as_a_sign() {
        // 小写起头的名字不是"半句话"
        assertEquals(0, SpokenGuard.score("iPhone 15 用的是新一代的芯片。"))
        assertEquals(0, SpokenGuard.score("eBay 上那一单昨天已经发货了。"))
        assertEquals("整个词都是小写的才算", 1, SpokenGuard.score("and then it was moved to Friday."))
        // 口头语不是在商量下一步
        assertEquals(0, SpokenGuard.score("I have to admit I couldn't find that in your records."))
        assertEquals(0, SpokenGuard.score("I must say that was a long meeting."))
        assertEquals("真的在商量的照常算", 2, SpokenGuard.score("I have to check the records first."))
        // 谈"用户"的正常回答里"用户"会连着出现:只算一次
        assertEquals(1, SpokenGuard.score("会上说用户量涨了三成,用户留存还要再看。"))
        // 材料编号只认这一轮给过的:"A4 纸""N95 口罩"不是
        val turn = SpokenGuard.turn("打印纸买什么样的", true, false, listOf("打印纸要 A4 的"), setOf("S1", "S2"))
        assertEquals(0, SpokenGuard.score("买 A4 的就行,口罩要 N95 的。", turn))
        assertEquals(1, SpokenGuard.score("S2 是后来才说的。", turn))
        assertEquals("不知道给过哪些时,像编号的都算", 1, SpokenGuard.score("买 A4 的就行。"))
    }

    @Test
    fun a_reply_that_only_says_what_it_is_about_to_look_up_is_not_an_answer() {
        // 思考被掐断以后有时只剩这样一句(后面的工具调用没写出来)
        val r = "Let me look up the original words for S1 and S3."
        assertEquals(Verdict.LEAK, SpokenGuard.judge(r, zhQuestion = false, done = true).verdict)
        // 对用户说的"我帮你查了"不是这种
        assertEquals(Verdict.OK, SpokenGuard.judge("查了一下,你的英汉词典放在书房书架第二层 [S1]。", zhQuestion = true, done = true).verdict)
        assertEquals(Verdict.OK, SpokenGuard.judge("Let me tell you a story about a small temple.", zhQuestion = false, done = true).verdict)
    }

    @Test
    fun a_malformed_tool_call_or_a_bare_bracket_is_not_an_answer() {
        // 关了思考的模型偶尔把工具调用写成这样(不是 JSON,引擎认不出来)
        assertEquals(Verdict.LEAK, SpokenGuard.judge("[Tool search query \"he said earlier\" ]", zhQuestion = false, done = true).verdict)
        // 整条只有一个编号:没有可念的
        assertEquals(Verdict.LEAK, SpokenGuard.judge("[ S1 ]", zhQuestion = true, done = true).verdict)
        // 还在流的时候只来了半个方括号,不算什么;带着出处开头的回答照常
        assertEquals(Verdict.OK, SpokenGuard.judge("[S1", zhQuestion = true, done = false).verdict)
        assertEquals(Verdict.OK, SpokenGuard.judge("[S1] 那天你说词典放在书房书架第二层。", zhQuestion = true, done = true).verdict)
    }

    @Test
    fun one_or_two_signs_in_a_short_answer_are_let_through() {
        // 转述别人的话、谈"用户量"的正常回答:不拦(流的时候先按住,出完再念)
        val quoted = "会上说用户量涨了三成,用户留存还要再看 [S3]。"
        assertEquals(Verdict.OK, SpokenGuard.judge(quoted, zhQuestion = true, done = true).verdict)
        assertEquals(Verdict.HOLD, SpokenGuard.judge(quoted, zhQuestion = true, done = false).verdict)
        val en = "Actually, it was moved to Friday at ten [S7]."
        assertEquals(Verdict.OK, SpokenGuard.judge(en, zhQuestion = false, done = true).verdict)
    }

    @Test
    fun a_long_reply_with_any_sign_is_not_an_answer() {
        val long = "然后 S4 说的是下周三。" + "这一段是凑字数的话,说来说去都是同一件事。".repeat(20)
        assertTrue(SpokenGuard.units(long) > SpokenGuard.LONG_UNITS)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(long, zhQuestion = true, done = true).verdict)
        // 同样长、没有那种话的(讲个故事):留着,念的时候只念开头
        val story = "从前有一座山,山里有一座庙。".repeat(30)
        assertEquals(Verdict.OK, SpokenGuard.judge(story, zhQuestion = true, done = true).verdict)
    }

    @Test
    fun a_long_reply_the_user_asked_for_needs_two_signs() {
        // 用户要的就是长的(讲个故事、详细说说):故事里一句"让我来帮你"不算,两样才算
        val story = "好的,让我来给你讲个故事。" + "从前有一座山,山里有一座庙。".repeat(30)
        assertEquals(1, SpokenGuard.score(story))
        val asked = SpokenGuard.turn("给我讲个故事", zhQuestion = true, careful = false, materials = emptyList(), handles = emptySet())
        assertTrue(asked.longOk)
        assertEquals(Verdict.OK, SpokenGuard.judge(story, asked, done = true).verdict)
        assertEquals("没要长的,同样的回复不要", Verdict.LEAK, SpokenGuard.judge(story, zhQuestion = true, done = true).verdict)
        val twoSigns = "好的,让我来给你讲个故事。材料里没有故事。" + "从前有一座山,山里有一座庙。".repeat(30)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(twoSigns, asked, done = true).verdict)
        // 故事里的人说的话("小和尚回答:师父,让我想想""等等,不对"):两样都是故事里会有的,不算
        val dialogue = "好的,给你讲一个小故事。" + "从前有一座山,山里有一座庙。".repeat(28) +
            "老和尚问小和尚明天做什么。小和尚回答:\"师父,让我想想。\"过了一会儿他又说:\"等等,不对,我应该先去挑水。\""
        assertTrue(SpokenGuard.score(dialogue) >= 2)
        assertTrue(SpokenGuard.units(dialogue) > SpokenGuard.LONG_UNITS)
        assertEquals(Verdict.OK, SpokenGuard.judge(dialogue, asked, done = true).verdict)
        for (n in 1..dialogue.length step 7) assertTrue("到第 $n 个字", SpokenGuard.judge(dialogue.take(n), asked, done = false).verdict != Verdict.LEAK)
        assertEquals("没要长的,同样的回复不要", Verdict.LEAK, SpokenGuard.judge(dialogue, zhQuestion = true, done = true).verdict)
        // 两样里有一样是故事里不会有的(把用户当第三个人讲):要长的也不要
        val leak = "用户让讲个故事。让我想想讲哪个。" + "从前有一座山,山里有一座庙。".repeat(30)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(leak, asked, done = true).verdict)
        // 哪些话算要长的
        fun longOk(q: String, careful: Boolean = false) = SpokenGuard.turn(q, true, careful, emptyList(), emptySet()).longOk
        for (q in listOf("给我讲个故事", "总结一下昨天的会", "详细说说", "跟我讲讲那次旅行", "昨天有哪些安排", "tell me a story", "Explain how it works", "summarize yesterday"))
            assertTrue(q, longOk(q))
        for (q in listOf("词典在哪里", "明天几点开会", "where is the dictionary", "what time is it")) assertFalse(q, longOk(q))
        // 识别出来的话:词中间多出空格、英文词后面直接贴着汉字,也认得
        for (q in listOf("给我讲 个 故 事", "来个 JOKE吧", "tell me a STORY好吗", "总 结一下")) assertTrue(q, longOk(q))
        for (q in listOf("history 课是几点", "这个 checklist 在哪")) assertFalse(q, longOk(q))
        assertTrue("要仔细找的一轮也算", longOk("词典在哪里", careful = true))
    }

    @Test
    fun a_runaway_reply_is_dropped_whatever_it_says() {
        val runaway = "从前有一座山,山里有一座庙。".repeat(130)
        assertTrue(SpokenGuard.units(runaway) > SpokenGuard.RUNAWAY_UNITS)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(runaway, zhQuestion = true, done = false).verdict)
    }

    @Test
    fun the_wrong_language_counts_only_when_it_is_long_or_comes_with_a_sign() {
        val short = "The word is dictionary, spelled d i c t i o n a r y."
        // 问的是中文("词典用英语怎么说"),回答是一句英文:是回答
        assertEquals(Verdict.OK, SpokenGuard.judge(short, zhQuestion = true, done = true).verdict)
        assertEquals("流的时候先按住", Verdict.HOLD, SpokenGuard.judge(short, zhQuestion = true, done = false).verdict)
        val long = "The dictionary is on the second shelf of the bookcase in the study. ".repeat(8)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(long, zhQuestion = true, done = true).verdict)
        assertEquals("用英文问的就没事", Verdict.OK, SpokenGuard.judge(long, zhQuestion = false, done = true).verdict)
        // 短的英文:带着两样那种话才不要;流的时候先按住(后面可能才是中文)
        val two = "The user wants the location. I should check the records first."
        assertEquals("短的英文带着两样那种话", Verdict.LEAK, SpokenGuard.judge(two, zhQuestion = true, done = true).verdict)
        assertEquals(Verdict.HOLD, SpokenGuard.judge(two, zhQuestion = true, done = false).verdict)
        // 只带一样的可能是用户要的英文句子、别人的英文原话
        for (r in listOf(
            "英文是:I should have called the doctor yesterday, but I forgot.",
            "Sam 说 \"I need to check with the vendor before we commit to the date\" [S14]。",
        )) assertEquals(r, Verdict.OK, SpokenGuard.judge(r, zhQuestion = true, done = true).verdict)
        // 中文里夹几个英文词不算
        assertEquals(Verdict.OK, SpokenGuard.judge("英汉词典 dictionary 放在书房 second shelf 了。", zhQuestion = true, done = false).verdict)
    }

    @Test
    fun an_english_phrase_explained_in_chinese_is_not_cut_off_while_it_streams() {
        // 先是一句英文原话,后面才是中文的解释:前六个词全是英文时不能就定成语言不对
        val r = "\"Let me get back to you on that\" 意思是他晚点再回复你。"
        for (n in 1..r.length) assertTrue("到第 $n 个字", SpokenGuard.judge(r.take(n), zhQuestion = true, done = false).verdict != Verdict.LEAK)
        assertEquals(Verdict.OK, SpokenGuard.judge(r, zhQuestion = true, done = true).verdict)
        val price = "iPhone 15 Pro Max 256 GB 的价格是九千九百九十九元。"
        for (n in 1..price.length) assertTrue("到第 $n 个字", SpokenGuard.judge(price.take(n), zhQuestion = true, done = false).verdict != Verdict.LEAK)
        assertEquals(Verdict.OK, SpokenGuard.judge(price, zhQuestion = true, done = true).verdict)
    }

    @Test
    fun asking_for_another_language_switches_the_language_check_off() {
        fun zh(q: String) = SpokenGuard.turn(q, zhQuestion = true, careful = false, materials = emptyList(), handles = emptySet()).zh
        for (q in listOf("词典用英语怎么说", "用 should 造个句子", "把这句话翻译一下", "这句话翻成英文", "dictionary 这个单词怎么拼", "say it in English 好吗"))
            assertFalse(q, zh(q))
        for (q in listOf("词典在哪里", "昨天说了什么", "明天几点开会")) assertTrue(q, zh(q))
        // 更多要别的语言的说法;词中间多出空格、英文词后面贴着汉字的也认得
        for (q in listOf("苹果的英文是什么", "教我几句日语", "这句话用 ENGLISH怎么说", "SAY IT IN ENGLISH好吗", "用 should 造 个句子",
            "帮我翻译这句话", "translate this for me", "how do you spell dictionary 啊"))
            assertFalse(q, zh(q))
        // 只是提到英语、单词、翻译的,要的还是中文的回答:语言照常查
        for (q in listOf("我的英语课是几点", "昨天背了哪些单词", "英语老师昨天说了什么", "翻译稿放在哪了", "那个翻译叫什么名字",
            "因为英语课改到几点了", "后来英语老师说了什么", "英文写的那封信放哪了", "我的英语写作课是几点", "听说英语考试改期了"))
            assertTrue(q, zh(q))
        val mention = SpokenGuard.turn("我的英语课是几点", true, false, emptyList(), emptySet())
        assertEquals("短短一句英文的打算", Verdict.LEAK, SpokenGuard.judge("Let me check yesterday's (12-22) records.", mention, done = true).verdict)
        val wanted = SpokenGuard.turn("用 should 造个句子", true, false, emptyList(), emptySet())
        assertEquals(Verdict.OK, SpokenGuard.judge("I should go to bed early tonight.", wanted, done = true).verdict)
        val story = "Once upon a time there was a small temple on a quiet mountain. ".repeat(10)
        assertEquals("要的就是英文,长的也行", Verdict.OK,
            SpokenGuard.judge(story, SpokenGuard.turn("用英语讲个故事", true, false, emptyList(), emptySet()), done = true).verdict)
        assertEquals(Verdict.LEAK, SpokenGuard.judge(story, zhQuestion = true, done = true).verdict)
    }

    @Test
    fun length_counts_han_characters_and_twice_the_words() {
        assertEquals(6, SpokenGuard.units("词典在书房里。"))
        assertEquals(8, SpokenGuard.units("It's on the shelf."))
        assertEquals("出处编号不算", 6, SpokenGuard.units("词典在书房里 [S1][I2]。"))
    }

    @Test
    fun a_sentence_is_handed_over_only_after_more_has_arrived() {
        val s1 = "词典在书房书架第二层。"
        assertEquals("后面还没来", 0, SpokenGuard.releasable(s1))
        assertEquals("后面来的还不够多", 0, SpokenGuard.releasable(s1 + "下午你又"))
        assertEquals(s1.length, SpokenGuard.releasable(s1 + "下午你又问过是不是"))
        assertEquals("第二句也要等", s1.length, SpokenGuard.releasable(s1 + "下午你又问过是不是在客厅茶几上。这个"))
        val en = "It is on the second shelf. "
        assertEquals(en.length, SpokenGuard.releasable(en + "You asked again in the afternoon"))
        assertEquals("小数点不是句末", 0, SpokenGuard.releasable("It costs 3.5 million dollars in total"))
        // 全角的问号也是句末
        assertEquals(12, SpokenGuard.releasable("你说的是那本英汉词典吧\uFF1F放在书房书架第二层了"))
    }

    @Test
    fun words_before_a_tool_call_are_never_handed_over() {
        val call = "{\"tool\": \"search\", \"query\": \"词典 字典 dictionary\"}"
        for (preamble in listOf("我查一下你的记录。\n\n", "Let me search the records for that.\n\n", "好的,我来查一下。\n```json\n", "我看一下。 <tool_call>"))
            for (n in 1..(preamble + call).length) assertEquals(preamble, 0, SpokenGuard.releasable((preamble + call).take(n)))
        // 前面有两句:只有后面不是 { 的那一句可以交
        val two = "好的,我先看一下你的记录。稍等一下我马上查。\n" + call
        assertEquals("好的,我先看一下你的记录。".length, SpokenGuard.releasable(two))
    }

    @Test
    fun a_reply_with_a_question_in_it_asks_the_user_back() {
        assertTrue(SpokenGuard.asksBack("你说的是那本英汉词典吧?放在书房书架第二层了 [S1]。"))
        assertTrue(SpokenGuard.asksBack("要我念给你听吗\uFF1F"))
        assertTrue(SpokenGuard.asksBack("Do you mean the one on Friday?"))
        assertFalse(SpokenGuard.asksBack("词典放在书房书架第二层了 [S1]。"))
    }
}
