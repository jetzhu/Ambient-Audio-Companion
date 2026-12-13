package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.ApiKeyStore.LlmProviderId
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 兜底链:一档连不上 / 出错就试顺序里的下一档,下一档可以是另一台自己的模型。
 * 这里不读设置(设置存在加密的 SharedPreferences 里,JVM 上没有 Keystore),直接把链和各档的 provider 交给 [LlmRouter.runChain]。
 */
@RunWith(AndroidJUnit4::class)
class LlmChainTest {

    private val asked = mutableListOf<String>()

    private fun fake(name: String, result: AacResult<String>) = object : LLMProvider {
        override val name = name
        override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
            asked += name
            return result
        }
    }

    private fun down(what: String) = AacResult.Failure(AacError.Unknown("连不上自己的模型:$what"))

    private fun run(chain: List<LlmProviderId>, providers: Map<LlmProviderId, LLMProvider?>) = runBlocking {
        LlmRouter.runChain(chain, "s", "u", bulk = false, rpmOf = { 0.0 }, build = { providers[it] })
    }

    @Test
    fun when_the_first_own_model_is_down_the_second_own_model_answers_before_any_cloud_provider() {
        val r = run(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE),
            mapOf(
                LlmProviderId.LOCAL to fake("own-1", down("没有应答")),
                LlmProviderId.LOCAL_2 to fake("own-2", AacResult.Success("来自第二台")),
                LlmProviderId.CLAUDE to fake("cloud", AacResult.Success("来自云端")),
            ),
        )
        assertEquals("来自第二台", (r as AacResult.Success).value)
        assertEquals("云端不该被问到", listOf("own-1", "own-2"), asked)
    }

    @Test
    fun when_both_own_models_are_down_the_next_provider_in_the_order_answers() {
        val r = run(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.GEMINI),
            mapOf(
                LlmProviderId.LOCAL to fake("own-1", down("Tailscale 没有连接")),
                LlmProviderId.LOCAL_2 to fake("own-2", down("Tailscale 没有连接")),
                LlmProviderId.GEMINI to fake("cloud", AacResult.Success("来自云端")),
            ),
        )
        assertEquals("来自云端", (r as AacResult.Success).value)
        assertEquals(listOf("own-1", "own-2", "cloud"), asked)
    }

    @Test
    fun when_every_provider_fails_the_last_error_comes_back() {
        val r = run(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2),
            mapOf(
                LlmProviderId.LOCAL to fake("own-1", down("一号没有应答")),
                LlmProviderId.LOCAL_2 to fake("own-2", down("二号没有应答")),
            ),
        )
        assertTrue((r as AacResult.Failure).error.message!!.contains("二号"))
        assertEquals(listOf("own-1", "own-2"), asked)
    }

    @Test
    fun a_provider_that_is_not_configured_is_passed_over() {
        val r = run(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2),
            mapOf(LlmProviderId.LOCAL to null, LlmProviderId.LOCAL_2 to fake("own-2", AacResult.Success("好"))),
        )
        assertTrue(r is AacResult.Success)
        assertEquals(listOf("own-2"), asked)
    }

    @Test
    fun a_real_connection_failure_moves_on_to_the_second_server() {
        // 第一台:端口上没人听(连接被拒)。第二台:真的在应答。
        val dead = MockWebServer().apply { start() }
        val deadUrl = "http://127.0.0.1:${dead.port}"
        dead.shutdown()
        val alive = MockWebServer().apply {
            enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"第二台在"}}]}"""))
            start()
        }
        try {
            val r = run(
                listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2),
                mapOf(
                    LlmProviderId.LOCAL to LocalLlmProvider.from(LocalLlmConfig(deadUrl, "m", null)),
                    LlmProviderId.LOCAL_2 to LocalLlmProvider.from(LocalLlmConfig("http://127.0.0.1:${alive.port}", "m", null)),
                ),
            )
            assertEquals("第二台在", (r as AacResult.Success).value)
            assertEquals(1, alive.requestCount)
        } finally {
            alive.shutdown()
        }
    }

    // ── 顺序:旧存档里没有新增的档时怎么补 ──

    @Test
    fun the_second_own_model_is_placed_right_after_the_first_in_an_order_saved_before_it_existed() {
        assertEquals(
            listOf(LlmProviderId.GEMINI, LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE, LlmProviderId.OPENROUTER),
            ApiKeyStore.normalizeLlmOrder(
                listOf(LlmProviderId.GEMINI, LlmProviderId.LOCAL, LlmProviderId.CLAUDE, LlmProviderId.OPENROUTER)
            ),
        )
    }

    @Test
    fun an_order_saved_before_own_models_existed_gets_both_at_the_front() {
        assertEquals(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE, LlmProviderId.GEMINI, LlmProviderId.OPENROUTER),
            ApiKeyStore.normalizeLlmOrder(listOf(LlmProviderId.CLAUDE, LlmProviderId.GEMINI, LlmProviderId.OPENROUTER)),
        )
    }

    @Test
    fun an_order_the_user_arranged_is_kept_as_it_is() {
        val mine = listOf(
            LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE, LlmProviderId.LOCAL, LlmProviderId.OPENROUTER, LlmProviderId.GEMINI,
        )
        assertEquals(mine, ApiKeyStore.normalizeLlmOrder(mine))
        assertEquals("每一档都在,且只出现一次", LlmProviderId.entries.toSet(), ApiKeyStore.normalizeLlmOrder(emptyList()).toSet())
    }

    @Test
    fun the_caller_can_learn_which_provider_answered() = runBlocking {
        // 写笔记要记下是谁写的:第一档连不上时,记的应该是真正作答的那一档
        val r = LlmRouter.runChainDetailed(
            listOf(LlmProviderId.LOCAL, LlmProviderId.GEMINI), "s", "u", bulk = true, rpmOf = { 0.0 },
            build = {
                mapOf(
                    LlmProviderId.LOCAL to fake("own-1", down("没有应答")),
                    LlmProviderId.GEMINI to fake("cloud", AacResult.Success("云端写的")),
                )[it]
            },
        )
        assertEquals(LlmRouter.Answered("云端写的", LlmProviderId.GEMINI), (r as AacResult.Success).value)
    }

    @Test
    fun notes_go_through_each_providers_notes_call() = runBlocking {
        val notes = object : LLMProvider {
            override val name = "own"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = AacResult.Success("问答")
            override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> = AacResult.Success("笔记")
        }
        val r = LlmRouter.runChainDetailed(listOf(LlmProviderId.LOCAL), "s", "u", bulk = true, rpmOf = { 0.0 }, build = { notes }, forNotes = true)
        assertEquals("笔记", (r as AacResult.Success).value.text)
        val q = LlmRouter.runChainDetailed(listOf(LlmProviderId.LOCAL), "s", "u", bulk = true, rpmOf = { 0.0 }, build = { notes })
        assertEquals("问答", (q as AacResult.Success).value.text)
    }

    /** COST-1:写笔记时自己的模型一次发了几个请求(关了思考重问)就记几笔;云端几家(照 ask)记一笔 */
    @Test
    fun every_request_of_a_notes_call_is_reported_for_the_cost_log() = runBlocking {
        val own = object : LLMProvider {
            override val name = "own"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = AacResult.Success("问答")
            override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> {
                onSent(false, 0, 1L, 10L)          // 用完了 token
                onSent(true, 2, 2L, 3L)            // 关了思考重问
                return AacResult.Success("笔记")
            }
        }
        val seen = ArrayList<Triple<LlmProviderId, Boolean, Int>>()
        LlmRouter.runChainDetailed(
            listOf(LlmProviderId.LOCAL), "s", "u", bulk = true, rpmOf = { 0.0 }, build = { own }, forNotes = true,
            onAttempt = { id, ok, chars, _, _ -> seen += Triple(id, ok, chars) },
        )
        assertEquals(listOf(Triple(LlmProviderId.LOCAL, false, 0), Triple(LlmProviderId.LOCAL, true, 2)), seen)

        seen.clear()
        LlmRouter.runChainDetailed(
            listOf(LlmProviderId.GEMINI), "s", "u", bulk = true, rpmOf = { 0.0 }, build = { fake("cloud", AacResult.Success("三个字")) },
            forNotes = true, onAttempt = { id, ok, chars, _, _ -> seen += Triple(id, ok, chars) },
        )
        assertEquals(listOf(Triple(LlmProviderId.GEMINI, true, 3)), seen)
    }

    /** COST-1:真正发出去的每一次都报给记账,失败的也算;没配的那一档什么都没发,不算 */
    @Test
    fun every_attempt_that_was_sent_is_reported_for_the_cost_log() = runBlocking {
        val seen = ArrayList<Triple<LlmProviderId, Boolean, Int>>()
        LlmRouter.runChainDetailed(
            listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.GEMINI), "s", "u", bulk = false, rpmOf = { 0.0 },
            build = {
                mapOf(
                    LlmProviderId.LOCAL to fake("own-1", down("超时")),
                    LlmProviderId.LOCAL_2 to null,                       // 没配
                    LlmProviderId.GEMINI to fake("cloud", AacResult.Success("五个字的答")),
                )[it]
            },
            onAttempt = { id, ok, replyChars, _, elapsed -> assertTrue(elapsed >= 0); seen += Triple(id, ok, replyChars) },
        )
        assertEquals(listOf(Triple(LlmProviderId.LOCAL, false, 0), Triple(LlmProviderId.GEMINI, true, 5)), seen)
    }
}
