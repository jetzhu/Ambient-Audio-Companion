package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * 重转的两条规则(S4):
 * - 只用电脑时,电脑答 503(没有引擎)、429(忙)或者 200 却不是真的转写(老版本电脑的占位引擎)就停掉这一轮;
 *   连不上、别的错只跳过那一段。
 * - 电脑答了(不是 2xx,或者占位引擎的应答)不重新找电脑;连不上才重新找。
 * - 写进 qwenEngine 的"谁转的":电脑答的 `pc/<引擎名>`,云端答的 `cloud-chain`。
 */
class QwenReprocessorRulesTest {

    private fun pcSaid(code: Int, reason: String? = null) =
        AacResult.Failure(AacError.SttError("companion $code", CompanionHttpStatus(code, reason)))

    private fun notReal(what: String) =
        AacResult.Failure(AacError.SttError("电脑回的不是真的转写(引擎$what),不写", PcNotRealTranscript(what)))

    @Test
    fun a_round_stops_when_the_pc_has_no_engine_or_is_busy() {
        assertTrue(QwenReprocessor.stopRoundOn(pcSaid(503, "no_engine")))
        assertTrue(QwenReprocessor.stopRoundOn(pcSaid(503)))
        assertTrue(QwenReprocessor.stopRoundOn(pcSaid(429, "busy")))
    }

    @Test
    fun a_round_stops_when_an_old_pc_answers_with_its_stub_engine() {
        // 手机先升级、电脑还是老版本:每段都是占位引擎的应答,别一轮问 20 遍
        assertTrue(QwenReprocessor.stopRoundOn(notReal("stub")))
        assertTrue(QwenReprocessor.stopRoundOn(notReal("没说")))
    }

    @Test
    fun a_round_goes_on_after_other_failures() {
        assertFalse(QwenReprocessor.stopRoundOn(pcSaid(500)))
        assertFalse(QwenReprocessor.stopRoundOn(pcSaid(415, "bad_wav")))
        assertFalse(QwenReprocessor.stopRoundOn(AacResult.Failure(AacError.Unknown("companion 异常", IOException("timeout")))))
        assertFalse(QwenReprocessor.stopRoundOn(AacResult.Failure(AacError.SttError("电脑的应答读不懂"))))
        assertFalse(QwenReprocessor.stopRoundOn(AacResult.Failure(AacError.Unknown("近端 PC 未配对/未启用"))))
    }

    @Test
    fun only_a_pc_answer_skips_the_re_resolve() {
        assertTrue(CloudSttRouter.pcAnswered(pcSaid(503)))
        assertFalse(CloudSttRouter.pcAnswered(AacResult.Failure(AacError.Unknown("companion 异常", IOException("refused")))))
        assertTrue("占位引擎的应答也是对的那台电脑答的:不重新找、不再传一遍", CloudSttRouter.pcAnswered(notReal("stub")))
        assertFalse(CloudSttRouter.pcAnswered(AacResult.Failure(AacError.SttError("电脑的应答读不懂"))))
    }

    @Test
    fun who_transcribed_is_written_as_pc_engine_or_cloud_chain() {
        assertEquals("pc/sensevoice-small", PcTranscript("x", "zh", "sensevoice-small", null).qwenEngine)
        assertEquals("pc/sensevoice-small", QwenReprocessor.engineFor(CloudSttRouter.SttText("x", "sensevoice-small")))
        assertEquals("cloud-chain", QwenReprocessor.engineFor(CloudSttRouter.SttText("x", null)))
    }
}
