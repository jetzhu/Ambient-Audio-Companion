package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.link.DcHttp
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.link.LinkUnavailable
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * 到自己的模型的几条路,按顺序试(jet 2026-12-08 定):填的地址 → 直连 → 请 Tailscale 连接 → 交给下一家。
 * 这里不碰网络:地址探测、直连、Tailscale 都是假的,只看顺序和每一步之后该不该往下走。
 */
@RunWith(AndroidJUnit4::class)
class LinkPathTest {

    private val steps = mutableListOf<String>()

    private fun route(name: String, result: AacResult<String> = AacResult.Success("来自$name")) = object : LLMProvider {
        override val name = name
        override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
            steps += "调用 $name"
            return result
        }
    }

    private val notConnected = AacResult.Failure(AacError.Unknown("直连没连上:电脑端没有回应", LinkUnavailable("电脑端没有回应")))

    /**
     * @param quick 快速探测的结果(该用第几个地址;null = 都不通)
     * @param link 直连的结果;null = 没填直连码
     * @param later 之后那次"探测 + 叫 Tailscale"的结果
     */
    private fun guarded(
        routes: List<LLMProvider> = listOf(route("家里"), route("公网")),
        quick: Int? = null,
        link: AacResult<String>? = AacResult.Success("来自直连"),
        later: Recovery.Found = Recovery.Found(Outcome.HOST_DOWN),
        linkOpen: Boolean = false,
    ) = ReachabilityGuardedProvider(
        routes = routes,
        target = "192.168.1.20:11434、pc.example.com:443",
        link = link?.let { route("直连", it) },
        quick = { steps += "快速探测"; quick },
        linkReady = { linkOpen },
        check = { skipQuickProbe -> steps += if (skipQuickProbe) "叫 Tailscale(不再探测)" else "探测 + 叫 Tailscale"; later },
    )

    private fun ask(p: ReachabilityGuardedProvider) = runBlocking { p.ask("s", "u") }

    @Test
    fun an_address_that_answers_is_used_and_the_link_is_not_touched() {
        val p = guarded(quick = 1)
        assertEquals("来自公网", (ask(p) as AacResult.Success).value)
        assertEquals(listOf("快速探测", "调用 公网"), steps)
        assertFalse(p.usedLink)
    }

    @Test
    fun when_no_address_answers_the_link_is_used_before_tailscale_is_woken() {
        val p = guarded(quick = null)
        assertEquals("来自直连", (ask(p) as AacResult.Success).value)
        assertEquals(listOf("快速探测", "调用 直连"), steps)
        assertTrue(p.usedLink)
        assertNull(p.usedAddress)
    }

    @Test
    fun when_the_link_cannot_connect_tailscale_is_tried_next_without_probing_again() {
        val p = guarded(quick = null, link = notConnected, later = Recovery.Found(Outcome.RECOVERED, 0))
        assertEquals("来自家里", (ask(p) as AacResult.Success).value)
        assertEquals(listOf("快速探测", "调用 直连", "叫 Tailscale(不再探测)", "调用 家里"), steps)
        assertFalse(p.usedLink)
    }

    @Test
    fun when_nothing_works_the_failure_names_the_addresses_and_the_link() {
        val p = guarded(quick = null, link = notConnected, later = Recovery.Found(Outcome.HOST_DOWN))
        val message = (ask(p) as AacResult.Failure).error.message
        assertTrue(message, "192.168.1.20:11434" in message && "没有应答" in message)
        assertTrue(message, "直连没连上" in message)
        assertFalse(p.usedLink)
    }

    @Test
    fun a_model_error_over_a_connected_link_is_final_and_tailscale_is_not_woken() {
        val modelError = AacResult.Failure(AacError.Unknown("本地 LLM 500: out of memory"))
        val p = guarded(quick = null, link = modelError)
        assertEquals(modelError, ask(p))
        assertEquals("那台机器是通的,不该再去叫 Tailscale", listOf("快速探测", "调用 直连"), steps)
        assertTrue(p.usedLink)
    }

    @Test
    fun a_link_that_is_already_open_is_used_without_probing_the_addresses_first() {
        val p = guarded(quick = 0, linkOpen = true)
        assertEquals("来自直连", (ask(p) as AacResult.Success).value)
        assertEquals("人在外面连着问:不为家里的地址再等一遍", listOf("调用 直连"), steps)
    }

    @Test
    fun when_the_open_link_turns_out_dead_the_addresses_are_probed_after_all() {
        val p = guarded(link = notConnected, linkOpen = true, later = Recovery.Found(Outcome.REACHABLE, 1))
        assertEquals("来自公网", (ask(p) as AacResult.Success).value)
        assertEquals(listOf("调用 直连", "探测 + 叫 Tailscale", "调用 公网"), steps)
    }

    @Test
    fun a_link_code_alone_is_enough() {
        val p = guarded(routes = emptyList())
        assertEquals("来自直连", (ask(p) as AacResult.Success).value)
        assertEquals("没有地址可探测", listOf("调用 直连"), steps)
    }

    @Test
    fun a_link_code_alone_that_cannot_connect_fails_at_once() {
        val p = guarded(routes = emptyList(), link = notConnected)
        val error = (ask(p) as AacResult.Failure).error
        assertTrue(error.message, "直连没连上" in error.message)
        assertEquals(listOf("调用 直连"), steps)
    }

    @Test
    fun without_a_link_code_nothing_changes() {
        val p = guarded(link = null, later = Recovery.Found(Outcome.REACHABLE, 0))
        assertEquals("来自家里", (ask(p) as AacResult.Success).value)
        assertEquals(listOf("探测 + 叫 Tailscale", "调用 家里"), steps)
    }

    // ---- 探测那一半(Recovery):快速探测可以单独做,之后那次不再重复 ----

    private val probeTimeouts = mutableListOf<Int>()

    private fun recovery(reachable: Set<String> = emptySet()) = Recovery(
        probe = { host, _, timeoutMs ->
            probeTimeouts += timeoutMs
            host in reachable
        },
        tailnetUp = { false },
        sendBroadcast = { steps += "broadcast"; false },
        startActivity = { false },
        askUser = { steps += "notify" },
        pause = {},
        probeMs = 1_500,
        slowProbeMs = 3_000,
    )

    private val lan = listOf(Recovery.Target("192.168.1.20", 11434))

    @Test
    fun the_quick_probe_alone_only_probes() {
        assertEquals(0, runBlocking { recovery(setOf("192.168.1.20")).quick(lan) })
        assertNull(runBlocking { recovery().quick(lan) })
        assertNull(runBlocking { recovery().quick(emptyList()) })
        assertEquals(listOf(1_500, 1_500), probeTimeouts)
        assertTrue("不叫 Tailscale", steps.isEmpty())
    }

    @Test
    fun after_a_quick_probe_the_rest_starts_at_the_second_chance() {
        val found = runBlocking { recovery().recover(lan, skipQuickProbe = true) }
        assertEquals(Outcome.HOST_DOWN, found.outcome)
        assertEquals("只做时限长的那一次", listOf(3_000), probeTimeouts)
    }

    @Test
    fun after_a_quick_probe_a_tailnet_address_goes_straight_to_waking() {
        val tailnet = listOf(Recovery.Target("100.101.102.103", 11434))
        val found = runBlocking { recovery().recover(tailnet, skipQuickProbe = true) }
        // 这个假的 Tailscale 没装:发广播失败 → 再探测一次就下结论
        assertEquals(Outcome.NO_TAILSCALE, found.outcome)
        assertEquals(listOf("broadcast"), steps)
        assertEquals(listOf(3_000), probeTimeouts)
    }

    // ---- 经直连调用模型(LinkLlmProvider):说的是同一套 chat-completions ----

    private class Sent(val path: String, val headers: Map<String, String>, val body: String)

    private var sent: Sent? = null

    private fun viaLink(key: String? = "sk-own", via: LinkChannel.Via = LinkChannel.Via.UDP, respond: () -> DcHttp.Response) =
        LinkLlmProvider("qwen2.5:14b", key) { path, headers, body ->
            sent = Sent(path, headers, String(body))
            LinkReply(respond(), via)
        }

    private fun ok(json: String) = DcHttp.Response(200, mapOf("content-type" to "application/json"), json.toByteArray())

    @Test
    fun the_call_over_the_link_is_an_ordinary_chat_completion() {
        val p = viaLink { ok("""{"choices":[{"message":{"role":"assistant","content":"好"}}]}""") }
        assertEquals("好", (runBlocking { p.ask("你是测试。", "说:好") } as AacResult.Success).value)
        val s = sent!!
        assertEquals("/v1/chat/completions", s.path)
        assertEquals("application/json", s.headers["content-type"])
        assertEquals("Bearer sk-own", s.headers["authorization"])
        assertTrue(s.body, """"model":"qwen2.5:14b"""" in s.body)
        assertTrue(s.body, """{"role":"system","content":"你是测试。"}""" in s.body)
        assertTrue(s.body, """{"role":"user","content":"说:好"}""" in s.body)
    }

    @Test
    fun the_provider_and_the_guard_report_whether_the_relay_was_used() {
        val good = """{"choices":[{"message":{"role":"assistant","content":"好"}}]}"""
        for (via in LinkChannel.Via.values()) {
            val link = viaLink(via = via) { ok(good) }
            val guard = ReachabilityGuardedProvider(routes = emptyList(), target = "", link = link, check = { error("没有地址,不该探测") })
            assertTrue(runBlocking { guard.ask("s", "u") } is AacResult.Success)
            assertEquals(via, link.lastVia)
            assertTrue(guard.usedLink)
            assertEquals(via == LinkChannel.Via.RELAY, guard.usedRelay)
        }
        val down = viaLink { throw LinkUnavailable("打洞:不通;中继:电脑端没有在中继上等着") }
        val guard = ReachabilityGuardedProvider(routes = emptyList(), target = "", link = down, check = { error("不该探测") })
        val failure = runBlocking { guard.ask("s", "u") } as AacResult.Failure
        assertTrue(failure.error.message, "中继" in failure.error.message)
        assertNull(down.lastVia)
        assertFalse(guard.usedLink)
        assertFalse(guard.usedRelay)
    }

    @Test
    fun without_a_key_no_authorization_header_is_sent() {
        val p = viaLink(key = null) { ok("""{"choices":[{"message":{"content":"好"}}]}""") }
        runBlocking { p.ask("", "u") }
        assertFalse("authorization" in sent!!.headers)
        assertFalse("没有系统提示时不发空的 system 消息", "\"system\"" in sent!!.body)
    }

    @Test
    fun a_link_that_cannot_connect_is_told_apart_from_a_model_that_fails() {
        val down = runBlocking { viaLink { throw LinkUnavailable("电脑端没有回应") }.ask("s", "u") } as AacResult.Failure
        assertTrue(down.error.cause is LinkUnavailable)
        assertTrue(down.error.message, "直连没连上" in down.error.message)

        val broke = runBlocking { viaLink { throw IOException("直连中途断了") }.ask("s", "u") } as AacResult.Failure
        assertFalse(broke.error.cause is LinkUnavailable)

        val refused = runBlocking {
            viaLink { DcHttp.Response(500, emptyMap(), """{"error":"out of memory"}""".toByteArray()) }.ask("s", "u")
        } as AacResult.Failure
        assertTrue(refused.error.message, "500" in refused.error.message)
        assertNull(refused.error.cause)

        val empty = runBlocking { viaLink { ok("""{"choices":[]}""") }.ask("s", "u") } as AacResult.Failure
        assertNull(empty.error.cause)
        val garbage = runBlocking { viaLink { ok("<html>") }.ask("s", "u") } as AacResult.Failure
        assertFalse(garbage.error.cause is LinkUnavailable)
    }

    // ---- 写笔记经直连(NotesCall):思考上限、用完了 token 关掉思考重问、连不上照旧认得出 ----

    @Test
    fun notes_over_the_link_carry_the_thinking_budget_and_ask_again_with_thinking_off_when_tokens_run_out() {
        NotesCall.forgetRejected()
        val bodies = ArrayList<String>()
        val replies = ArrayDeque(listOf(
            """{"choices":[{"finish_reason":"length","message":{"content":"","reasoning":"想"}}]}""",
            """{"choices":[{"finish_reason":"stop","message":{"content":"笔记"}}]}""",
        ))
        val p = LinkLlmProvider("m", null) { _, _, body -> bodies += String(body); LinkReply(ok(replies.removeFirst()), LinkChannel.Via.UDP) }
        assertEquals(AacResult.Success("笔记"), runBlocking { p.askForNotes("s", "u") })
        assertTrue(bodies[0], "\"thinking_token_budget\":3000" in bodies[0] && "\"max_tokens\":8192" in bodies[0])
        assertTrue(bodies[1], "\"enable_thinking\":false" in bodies[1] && "thinking_token_budget" !in bodies[1])

        val down = runBlocking { viaLink { throw LinkUnavailable("电脑端没有回应") }.askForNotes("s", "u") } as AacResult.Failure
        assertTrue("直连没连上:调用方还能去试别的路", down.error.cause is LinkUnavailable)
    }

    @Test
    fun the_guard_passes_notes_calls_through_to_the_route() {
        val asked = ArrayList<String>()
        val r = object : LLMProvider {
            override val name = "家里"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
                asked += "ask"; return AacResult.Success("问答")
            }
            override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> {
                asked += "notes"; return AacResult.Success("笔记")
            }
        }
        val p = guarded(routes = listOf(r), link = null, later = Recovery.Found(Outcome.REACHABLE, 0))
        assertEquals(AacResult.Success("笔记"), runBlocking { p.askForNotes("s", "u") })
        assertEquals(listOf("notes"), asked)
    }

    // ---- 配置:只填直连码也算填好了 ----

    @Test
    fun a_config_is_usable_with_an_address_or_a_link_code() {
        val code = com.jetzhu.aac.link.LinkCode(
            "https://example.org/aac-mailbox", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", listOf("stun:example.org:3478"),
        ).encode()
        assertTrue(LocalLlmProvider.isUsable(LocalLlmConfig("http://192.168.1.20:11434", "m")))
        assertTrue(LocalLlmProvider.isUsable(LocalLlmConfig("", "m", linkCode = code)))
        assertFalse("没有模型名", LocalLlmProvider.isUsable(LocalLlmConfig("", "", linkCode = code)))
        assertFalse("直连码认不出来,也没有地址", LocalLlmProvider.isUsable(LocalLlmConfig("", "m", linkCode = "aaclink1.xxxx")))
        assertFalse(LocalLlmProvider.isUsable(LocalLlmConfig("", "m")))
        assertTrue("地址能用就行,直连码坏了不碍事", LocalLlmProvider.isUsable(LocalLlmConfig("http://192.168.1.20:11434", "m", linkCode = "坏的")))
    }
}
