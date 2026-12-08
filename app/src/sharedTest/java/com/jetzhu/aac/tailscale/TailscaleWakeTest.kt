package com.jetzhu.aac.tailscale

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.LLMProvider
import com.jetzhu.aac.query.TailnetGuardedProvider
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 叫醒 Tailscale 的规则和时序。Android 那一半(发广播、起 Activity、发通知)在这里用假的代替;
 * 真的那一半要在装了 Tailscale 的设备上用 `dev.sh action tailscale_wake` 看。
 */
@RunWith(AndroidJUnit4::class)
class TailscaleWakeTest {

    private val steps = mutableListOf<String>()
    private var waited = 0L

    /** 第几次探测开始连得上(从 1 数);0 = 永远连不上 */
    private var reachableFromProbe = 0
    private var probes = 0
    private var installed = true
    private var canStartActivity = false

    private fun recovery() = Recovery(
        probe = { _, _ -> probes++; reachableFromProbe in 1..probes },
        sendBroadcast = { steps += "broadcast"; installed },
        startActivity = { steps += "activity"; canStartActivity },
        askUser = { steps += "notify" },
        pause = { waited += it },
        waitMs = 5_000,
        pollMs = 1_000,
    )

    private fun run(host: String = "100.101.102.103") = runBlocking { recovery().recover(host, 11434) }

    @Test
    fun tailnet_addresses_are_recognised() {
        for (h in listOf("100.64.0.1", "100.101.102.103", "100.127.255.254", "box.tail1234.ts.net", "BOX.Tail1234.TS.NET",
            "fd7a:115c:a1e0::1", "[fd7a:115c:a1e0:ab12::5]")) {
            assertTrue(h, TailscaleWake.isTailnetHost(h))
        }
        for (h in listOf("192.168.1.20", "10.0.0.5", "100.63.255.255", "100.128.0.1", "127.0.0.1", "localhost",
            "mypc", "mypc.local", "llm.example.com", "ts.net.example.com", "fd00::1", "999.64.0.1", "")) {
            assertFalse(h, TailscaleWake.isTailnetHost(h))
        }
    }

    @Test
    fun a_server_that_answers_the_probe_is_left_alone() {
        reachableFromProbe = 1
        assertEquals(Outcome.REACHABLE, run())
        assertEquals("连得上就不该动 Tailscale", emptyList<String>(), steps)
    }

    @Test
    fun an_unreachable_address_outside_tailscale_is_not_tailscales_business() {
        assertEquals(Outcome.NOT_TAILNET, run(host = "192.168.1.20"))
        assertEquals(emptyList<String>(), steps)
    }

    @Test
    fun without_the_tailscale_app_nothing_more_is_tried() {
        installed = false
        assertEquals(Outcome.NO_TAILSCALE, run())
        assertEquals(listOf("broadcast"), steps)
        assertEquals(0L, waited)
    }

    @Test
    fun the_broadcast_is_enough_when_tailscale_comes_up() {
        reachableFromProbe = 4 // 第 1 次是开头的探测,之后每秒一次:第 3 秒连上
        assertEquals(Outcome.RECOVERED, run())
        assertEquals(listOf("broadcast"), steps)
        assertEquals(3_000L, waited)
    }

    @Test
    fun in_the_foreground_the_activity_is_tried_after_the_broadcast_fails() {
        canStartActivity = true
        reachableFromProbe = 8 // 广播后 5 秒都不通,起 Activity 后第 2 秒连上
        assertEquals(Outcome.RECOVERED, run())
        assertEquals(listOf("broadcast", "activity"), steps)
        assertEquals(7_000L, waited)
    }

    @Test
    fun in_the_background_the_user_is_asked_without_waiting_twice() {
        canStartActivity = false
        assertEquals(Outcome.STILL_DOWN, run())
        assertEquals(listOf("broadcast", "activity", "notify"), steps)
        assertEquals("起不了 Activity 就不该再等一轮", 5_000L, waited)
    }

    @Test
    fun when_nothing_works_the_user_is_asked_once_and_the_wait_is_bounded() {
        canStartActivity = true
        assertEquals(Outcome.STILL_DOWN, run())
        assertEquals(listOf("broadcast", "activity", "notify"), steps)
        assertEquals(10_000L, waited)
    }

    // ── 调用前的那一层 ──

    private var asked = 0
    private val model = object : LLMProvider {
        override val name = "local"
        override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
            asked++
            return AacResult.Success("好")
        }
    }

    private fun askThrough(outcome: Outcome) =
        runBlocking { TailnetGuardedProvider(model) { outcome }.ask("s", "u") }

    @Test
    fun the_model_is_called_when_the_address_is_reachable_or_was_just_woken() {
        for (o in listOf(Outcome.REACHABLE, Outcome.RECOVERED, Outcome.NO_TAILSCALE, Outcome.NOT_TAILNET)) {
            asked = 0
            assertTrue(o.name, askThrough(o) is AacResult.Success)
            assertEquals(o.name, 1, asked)
        }
    }

    @Test
    fun a_confirmed_dead_link_fails_at_once_so_the_next_provider_can_answer() {
        for (o in listOf(Outcome.STILL_DOWN, Outcome.SKIPPED)) {
            asked = 0
            val r = askThrough(o)
            assertTrue(o.name, r is AacResult.Failure)
            assertEquals("确认连不上就不该再等一次连接超时", 0, asked)
            assertTrue((r as AacResult.Failure).error.message!!.contains("Tailscale"))
        }
    }
}
