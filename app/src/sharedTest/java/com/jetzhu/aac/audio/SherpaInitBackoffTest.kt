package com.jetzhu.aac.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** sherpa 加载失败以后的冷却:不在每个切片边界都换过去、重载模型、再落回 Google。 */
class SherpaInitBackoffTest {
    @Test
    fun after_a_failed_load_no_retry_until_the_backoff_passes_or_the_model_changes() {
        val b = SherpaInitBackoff(backoffMs = 1_000)
        assertTrue("没失败过", b.allowed(0, modelStamp = 7))
        b.onFailed(nowMs = 100, modelStamp = 7)
        assertFalse("同一份模型,冷却中", b.allowed(500, 7))
        assertFalse(b.allowed(1_099, 7))
        assertTrue("冷却过了", b.allowed(1_100, 7))
        assertTrue("模型重下了(样子变了)马上能试", b.allowed(500, 8))
    }

    @Test
    fun a_successful_load_clears_the_backoff() {
        val b = SherpaInitBackoff(backoffMs = 1_000)
        b.onFailed(0, 7)
        b.onLoaded()
        assertTrue(b.allowed(1, 7))
    }
}
