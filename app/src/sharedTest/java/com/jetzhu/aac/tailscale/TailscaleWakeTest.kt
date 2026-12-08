package com.jetzhu.aac.tailscale

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.LLMProvider
import com.jetzhu.aac.query.ReachabilityGuardedProvider
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery
import com.jetzhu.aac.tailscale.TailscaleWake.Recovery.Outcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 调用自己的模型之前那一步的规则和时限:探测、叫醒 Tailscale、到点放弃。
 * Android 那一半(发广播、起 Activity、发通知、查 VPN)在这里用假的代替;
 * 真的那一半要在装了 Tailscale 的设备上用 `dev.sh action tailscale_wake` 看。
 *
 * 时间是假的:暂停和探测都会把钟往前拨 —— 连不上的探测要花满它的时限,和真的一样。
 */
@RunWith(AndroidJUnit4::class)
class TailscaleWakeTest {

    private val steps = mutableListOf<String>()
    private var clock = 0L

    /** 从哪个时刻起那台机器连得上;null = 一直连不上 */
    private var reachableFrom: Long? = null

    /** 从哪个时刻起 Tailscale 的 VPN 连着;null = 一直没连 */
    private var tailnetUpFrom: Long? = null
    private var installed = true
    private var canStartActivity = false
    private var probes = 0

    private val recovery = Recovery(
        probe = { _, _, timeoutMs ->
            probes++
            val from = reachableFrom
            if (from != null && from <= clock + timeoutMs) {
                clock = maxOf(clock, from) + 10 // 在时限内等到了
                true
            } else {
                clock += timeoutMs // 连不上:等满时限
                false
            }
        },
        tailnetUp = { tailnetUpFrom?.let { clock >= it } ?: false },
        sendBroadcast = { steps += "broadcast"; installed },
        startActivity = { steps += "activity"; canStartActivity },
        askUser = { steps += "notify" },
        pause = { clock += it },
        now = { clock },
        probeMs = 1_500,
        slowProbeMs = 3_000,
        broadcastWaitMs = 10_000,
        activityWaitMs = 10_000,
        pollMs = 1_000,
        interactiveQuietMs = 60_000,
        backgroundQuietMs = 300_000,
    )

    private val tailnetHost = "100.101.102.103"

    private fun run(host: String = tailnetHost, interactive: Boolean = true, wake: Boolean = true) =
        runBlocking { recovery.recover(host, 11434, interactive, wake) }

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

    // ── 连得上 / 那台机器没应答 ──

    @Test
    fun a_server_that_answers_costs_one_quick_probe_and_nothing_else() {
        reachableFrom = 0
        assertEquals(Outcome.REACHABLE, run())
        assertEquals(emptyList<String>(), steps)
        assertEquals(1, probes)
        assertTrue("连得上时几乎不花时间", clock < 100)
    }

    @Test
    fun a_machine_outside_tailscale_that_does_not_answer_is_given_up_within_seconds() {
        assertEquals(Outcome.HOST_DOWN, run(host = "192.168.1.20"))
        assertEquals("不是 Tailscale 的事,不该去叫它", emptyList<String>(), steps)
        assertEquals("一次快的、一次慢的,然后放弃", 4_500L, clock)
    }

    @Test
    fun a_slow_first_packet_gets_a_second_chance() {
        reachableFrom = 2_000 // 第一次探测(1.5 秒)没等到,第二次等到了
        assertEquals(Outcome.REACHABLE, run(host = "192.168.1.20"))
        assertEquals(2, probes)
    }

    @Test
    fun when_tailscale_is_already_connected_a_silent_machine_is_not_tailscales_fault() {
        tailnetUpFrom = 0
        assertEquals(Outcome.HOST_DOWN, run())
        assertEquals("Tailscale 连着,叫它没用,也不该发'Tailscale 没连接'的通知", emptyList<String>(), steps)
        assertEquals(4_500L, clock)
    }

    @Test
    fun with_the_switch_off_tailscale_is_never_asked() {
        assertEquals(Outcome.HOST_DOWN, run(wake = false))
        assertEquals(emptyList<String>(), steps)
        assertEquals(4_500L, clock)
    }

    @Test
    fun without_the_tailscale_app_the_address_is_given_up_within_seconds() {
        installed = false
        assertEquals(Outcome.NO_TAILSCALE, run())
        assertEquals(listOf("broadcast"), steps)
        assertEquals(4_500L, clock)
    }

    // ── 叫醒 Tailscale:每一步都有时限 ──

    @Test
    fun the_broadcast_is_enough_when_tailscale_comes_up() {
        reachableFrom = 5_000
        assertEquals(Outcome.RECOVERED, run())
        assertEquals(listOf("broadcast"), steps)
        assertTrue("连上之后马上返回,不把 10 秒等完(用了 $clock ms)", clock < 1_500 + 6_000)
    }

    @Test
    fun in_the_foreground_the_activity_is_tried_after_the_broadcast_times_out() {
        canStartActivity = true
        reachableFrom = 14_000 // 广播那 10 秒里没通,启动 Activity 之后通了
        assertEquals(Outcome.RECOVERED, run())
        assertEquals(listOf("broadcast", "activity"), steps)
    }

    @Test
    fun in_the_background_the_user_is_asked_without_a_second_wait() {
        canStartActivity = false
        assertEquals(Outcome.STILL_DOWN, run())
        assertEquals(listOf("broadcast", "activity", "notify"), steps)
        assertTrue("起不了 Activity 就不该再等一轮(用了 $clock ms)", clock <= 1_500 + 10_000)
    }

    @Test
    fun when_nothing_works_every_step_stops_at_its_limit_and_the_user_is_asked_once() {
        canStartActivity = true
        assertEquals(Outcome.STILL_DOWN, run())
        assertEquals(listOf("broadcast", "activity", "notify"), steps)
        // 探测 1.5 秒 + 广播后最多 10 秒 + Activity 后最多 10 秒;探测本身花的时间也算在这 10 秒里
        assertTrue("总共不超过 21.5 秒(用了 $clock ms)", clock <= 1_500 + 10_000 + 10_000)
        assertTrue("也确实把该等的等了(用了 $clock ms)", clock >= 1_500 + 9_000 + 9_000)
    }

    @Test
    fun once_tailscale_is_up_a_machine_that_stays_silent_ends_the_wait_early() {
        canStartActivity = true
        tailnetUpFrom = 3_000 // Tailscale 叫起来了,但那台机器是关着的
        assertEquals(Outcome.HOST_DOWN, run())
        assertEquals("不该再起 Activity,也不该发'Tailscale 没连接'的通知", listOf("broadcast"), steps)
        assertTrue("不把 10 秒等完(用了 $clock ms)", clock < 1_500 + 10_000)
    }

    // ── 没叫起来之后:下一个也在 Tailscale 里的模型不必再等一遍 ──

    @Test
    fun after_a_failed_wake_the_next_tailnet_model_is_only_probed() {
        assertEquals(Outcome.STILL_DOWN, run())
        steps.clear()
        val before = clock
        assertEquals(Outcome.SKIPPED, run(host = "100.64.0.9"))
        assertEquals("不再发广播、不再发通知", emptyList<String>(), steps)
        assertEquals("只花一次探测的时间", 1_500L, clock - before)
    }

    @Test
    fun after_a_failed_wake_a_model_that_is_reachable_is_still_used() {
        assertEquals(Outcome.STILL_DOWN, run())
        reachableFrom = clock // 用户点了通知,连上了
        assertEquals(Outcome.REACHABLE, run())
    }

    @Test
    fun waking_is_tried_again_after_the_quiet_period_which_is_longer_in_the_background() {
        assertEquals(Outcome.STILL_DOWN, run())
        val failedAt = clock

        clock = failedAt + 61_000
        steps.clear()
        assertEquals("后台:5 分钟内不再叫", Outcome.SKIPPED, run(interactive = false))
        assertEquals(emptyList<String>(), steps)

        steps.clear()
        assertEquals("用户等着:过了 1 分钟就再叫一次", Outcome.STILL_DOWN, run(interactive = true))
        assertEquals(listOf("broadcast", "activity", "notify"), steps)
    }

    // ── 包在模型外面的那一层 ──

    private var asked = 0
    private val model = object : LLMProvider {
        override val name = "local"
        override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
            asked++
            return AacResult.Success("好")
        }
    }

    private fun askThrough(outcome: Outcome) =
        runBlocking { ReachabilityGuardedProvider(model, "100.101.102.103:11434") { outcome }.ask("s", "u") }

    @Test
    fun the_model_is_called_only_when_the_address_answers() {
        for (o in Outcome.entries) {
            asked = 0
            val r = askThrough(o)
            if (o == Outcome.REACHABLE || o == Outcome.RECOVERED) {
                assertTrue(o.name, r is AacResult.Success)
                assertEquals(o.name, 1, asked)
            } else {
                assertTrue(o.name, r is AacResult.Failure)
                assertEquals("${o.name}: 确认连不上就不该再等一次连接超时", 0, asked)
            }
            assertEquals(o.name, o == Outcome.REACHABLE || o == Outcome.RECOVERED, o.canCall)
        }
    }

    @Test
    fun the_failure_says_whether_tailscale_or_the_machine_is_the_problem() {
        fun message(o: Outcome) = (askThrough(o) as AacResult.Failure).error.message!!
        assertTrue(message(Outcome.STILL_DOWN).contains("Tailscale 没有连接"))
        assertTrue(message(Outcome.SKIPPED).contains("Tailscale 没有连接"))
        assertTrue(message(Outcome.HOST_DOWN).contains("100.101.102.103:11434 没有应答"))
        assertFalse(message(Outcome.HOST_DOWN).contains("Tailscale"))
        assertTrue(message(Outcome.NO_TAILSCALE).contains("没有装 Tailscale"))
    }
}
