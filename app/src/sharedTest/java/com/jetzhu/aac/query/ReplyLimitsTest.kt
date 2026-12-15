package com.jetzhu.aac.query

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 答复上限的分档、表、收一收(2026-12-13)。两端共用的例子(protocol/testdata/question-tiers.json,
 * 电脑的 companion/tests/replylimits_test.py 读同一份):结果必须一样;词表和阈值也核对和那份文件一样。纯计算。
 */
class ReplyLimitsTest {

    private val data: JsonObject by lazy {
        val text = (javaClass.getResourceAsStream("/question-tiers.json") ?: error("question-tiers.json 不在测试资源里"))
            .use { it.readBytes().toString(Charsets.UTF_8) }
        Json.parseToJsonElement(text).jsonObject
    }

    private val rules get() = data["rules"]!!.jsonObject

    private fun strings(o: JsonObject, key: String) = o[key]!!.jsonArray.map { it.jsonPrimitive.content }

    private fun int(o: JsonObject, key: String) = o[key]!!.jsonPrimitive.int

    private fun intOrNull(o: JsonObject, key: String) = (o[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

    @Test
    fun the_shared_classifier_cases_give_the_same_tier_and_signals() {
        val cases = data["cases"]!!.jsonArray
        assertTrue("至少 30 个例子", cases.size >= 30)
        for (c in cases) {
            val o = c.jsonObject
            val name = o["name"]!!.jsonPrimitive.content
            val q = o["question"]!!.jsonPrimitive.content
            val ctx = int(o, "contextChars")
            val days = intOrNull(o, "rangeDays")
            val expect = o["expect"]!!.jsonObject
            assertEquals(name, strings(expect, "signals"), ReplyLimits.signals(q, ctx, days))
            assertEquals(name, expect["hard"]!!.jsonPrimitive.boolean, ReplyLimits.isHard(q, ctx, days))
        }
    }

    @Test
    fun the_word_lists_and_thresholds_match_the_shared_file() {
        val r = rules
        assertEquals(ReplyLimits.LONG_UNITS, int(r, "longUnits"))
        assertEquals(ReplyLimits.MEDIUM_UNITS, int(r, "mediumUnits"))
        assertEquals(ReplyLimits.LATIN_WORD_WEIGHT, int(r, "latinWordWeight"))
        assertEquals(ReplyLimits.BIG_CONTEXT_CHARS, int(r, "bigContextChars"))
        assertEquals(ReplyLimits.WIDE_RANGE_DAYS, int(r, "wideRangeDays"))
        assertEquals(ReplyLimits.ENUM_COMMAS, int(r, "enumCommas"))
        assertEquals(ReplyLimits.QUESTION_MARKS, int(r, "questionMarks"))
        assertEquals(ReplyLimits.CUES_ZH, strings(r, "cuesZh"))
        assertEquals(ReplyLimits.CUES_EN, strings(r, "cuesEn"))
        assertEquals(ReplyLimits.MULTI_ZH, strings(r, "multiZh"))
        assertEquals(ReplyLimits.MULTI_EN, strings(r, "multiEn"))
        assertEquals(ReplyLimits.SIGNALS, strings(r, "signals"))
        assertEquals(ReplyLimits.STRONG, strings(r, "strong"))
        assertEquals(ReplyLimits.WEAK_NEEDED, int(r, "weakNeeded"))
        val c = r["clamp"]!!.jsonObject
        assertEquals(ReplyLimits.DEFAULT_MAX_MODEL_LEN, int(c, "defaultMaxModelLen"))
        assertEquals(ReplyLimits.PROMPT_OVERHEAD, int(c, "promptOverhead"))
        assertEquals(ReplyLimits.CLAMP_MARGIN, int(c, "margin"))
        assertEquals(ReplyLimits.MIN_MAX_TOKENS, int(c, "minMaxTokens"))
        assertEquals(ReplyLimits.ANSWER_ROOM, int(c, "answerRoom"))
    }

    @Test
    fun the_limits_table_matches_the_shared_file() {
        val limits = data["limits"]!!.jsonObject
        val paths = mapOf("typed" to ReplyLimits.Path.TYPED, "web" to ReplyLimits.Path.WEB, "conversation" to ReplyLimits.Path.CONVERSATION)
        assertEquals(paths.keys, limits.keys)
        for ((key, path) in paths) for ((tier, hard) in listOf("normal" to false, "hard" to true)) {
            val o = limits[key]!!.jsonObject[tier]!!.jsonObject
            val l = ReplyLimits.limits(path, hard)
            assertEquals("$key/$tier", ReplyLimits.Limits(int(o, "maxTokens"), intOrNull(o, "thinkingBudget"),
                int(o, "firstTokenS"), int(o, "callS"), int(o, "questionS")), l)
        }
    }

    @Test
    fun web_is_twice_typed_hard_is_above_normal_and_conversation_thinks_least() {
        for (hard in listOf(false, true)) {
            val typed = ReplyLimits.limits(ReplyLimits.Path.TYPED, hard)
            val web = ReplyLimits.limits(ReplyLimits.Path.WEB, hard)
            assertEquals("网页 = 打字 × 2", typed.maxTokens * 2, web.maxTokens)
            assertEquals("网页 = 打字 × 2", typed.thinkingBudget!! * 2, web.thinkingBudget)
            val conv = ReplyLimits.limits(ReplyLimits.Path.CONVERSATION, hard)
            assertTrue("对话思考最少", conv.thinkingBudget!! < typed.thinkingBudget!!)
            assertTrue("对话最快", conv.callS <= typed.callS && conv.firstTokenS <= typed.firstTokenS)
        }
        for (path in ReplyLimits.Path.entries) {
            val n = ReplyLimits.limits(path, false)
            val h = ReplyLimits.limits(path, true)
            assertTrue("$path:难 > 普通", h.maxTokens > n.maxTokens && h.thinkingBudget!! > n.thinkingBudget!!)
            assertTrue("$path:难档等得不比普通档短", h.callS >= n.callS && h.questionS >= n.questionS)
            for (l in listOf(n, h)) {
                assertTrue("$path:一次提问不比一次调用短", l.questionS >= l.callS && l.callS > l.firstTokenS)
                // 按思考上限算的时间:(思考上限 + 一次答复 1000)÷ 每秒 30 个 + 30 秒;表里的都不小于它
                val scaled = Math.ceil((l.thinkingBudget!! + 1000) / 30.0).toInt() + 30
                assertTrue("$path:${l.callS} 秒够思考 ${l.thinkingBudget}", l.callS >= scaled)
                assertTrue("$path:思考上限 + 2000 放得下", l.maxTokens >= l.thinkingBudget!! + ReplyLimits.ANSWER_ROOM)
            }
        }
        // 电脑转发手机的模型调用最多等 330 秒(server.py MODEL_TIMEOUT_S):手机上最长的一次调用 + 30 秒不能超过它
        val longest = listOf(ReplyLimits.Path.TYPED, ReplyLimits.Path.CONVERSATION).flatMap { p -> listOf(false, true).map { ReplyLimits.limits(p, it).callS } }.max()
        assertTrue(longest + 30 <= 330)
    }

    @Test
    fun the_shared_clamp_cases_give_the_same_numbers() {
        val cases = data["clamp"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (c in cases) {
            val o = c.jsonObject
            val name = o["name"]!!.jsonPrimitive.content
            val expect = o["expect"]!!.jsonObject
            val got = ReplyLimits.clamp(int(o, "maxTokens"), intOrNull(o, "thinkingBudget"), int(o, "promptChars"), intOrNull(o, "maxModelLen"))
            assertEquals(name, int(expect, "maxTokens") to intOrNull(expect, "thinkingBudget"), got)
        }
    }

    @Test
    fun length_counts_chinese_characters_and_latin_words_only() {
        assertEquals(0, ReplyLimits.lengthUnits(""))
        assertEquals(0, ReplyLimits.lengthUnits("😀?!,。 "))
        assertEquals(4, ReplyLimits.lengthUnits("预算多少"))
        assertEquals("一个词 2,一个汉字 1", 2 + 1, ReplyLimits.lengthUnits("budget 好"))
        assertEquals("表情的代理对把词断开", 4, ReplyLimits.lengthUnits("ab😀cd"))
        assertEquals("带附加符号的拉丁字母在词里", 2, ReplyLimits.lengthUnits("Zoé"))
        assertEquals("× 把词断开", 4, ReplyLimits.lengthUnits("a×b"))
    }

    @Test
    fun clamp_never_goes_below_the_floor_and_a_bad_context_length_means_the_default() {
        assertEquals(1024 to 512, ReplyLimits.clamp(16384, 2000, Int.MAX_VALUE / 2, 131_072))
        assertEquals(16384 to 2000, ReplyLimits.clamp(16384, 2000, 0, -5))
        assertEquals(16384 to null, ReplyLimits.clamp(16384, null, 0, null))
    }

    @Test
    fun characters_are_counted_as_code_points_like_python_len() {
        // 两端的材料字数、提示字数都按码点数:表情和扩展 B 的汉字算一个(String.length 会算两个)
        assertEquals(1, ReplyLimits.textChars("😀"))
        assertEquals(1, ReplyLimits.textChars("𠀀"))
        assertEquals(5, ReplyLimits.textChars("预算😀ab"))
        val material = "字".repeat(7995) + "😀".repeat(5)
        assertEquals(8000, ReplyLimits.textChars(material))
        assertEquals(8005, material.length)
        assertTrue("正好 8000 个码点:材料多,算难", ReplyLimits.isHard("几点", ReplyLimits.textChars(material)))
        assertFalse("7995 个码点不够", ReplyLimits.isHard("几点", ReplyLimits.textChars("字".repeat(7990) + "😀".repeat(5))))
    }

    @Test
    fun the_context_length_is_read_from_a_too_long_error_and_nothing_else() {
        // jet 的 vLLM 实际回的两种(2026-12-14,编的提示)和 llama.cpp 的;和电脑上的 context_limit_in 一样
        assertEquals(32768, ReplyLimits.contextLimitIn(
            """{"error":{"message":"This model's maximum context length is 32768 tokens. However, you requested 32768 output tokens and your prompt contains at least 73 input tokens, for a total of at least 32841 tokens.","code":400}}""",
        ))
        assertEquals(16384, ReplyLimits.contextLimitIn(
            """{"error":{"message":"max_tokens=65536 cannot be greater than max_model_len=max_total_tokens=16384. Please request fewer output tokens.","code":400}}""",
        ))
        assertEquals(8192, ReplyLimits.contextLimitIn("""{"error":{"type":"exceed_context_size_error","n_prompt_tokens":9000,"n_ctx": 8192}}"""))
        assertNull(ReplyLimits.contextLimitIn("""{"error":{"message":"unknown field thinking_token_budget"}}"""))
        assertNull(ReplyLimits.contextLimitIn(""))
    }
}
