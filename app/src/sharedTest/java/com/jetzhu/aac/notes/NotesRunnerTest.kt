package com.jetzhu.aac.notes

import com.jetzhu.aac.notes.NotesRunner.Blocker
import com.jetzhu.aac.query.ApiKeyStore.LlmProviderId
import org.junit.Assert.assertEquals
import org.junit.Test

/** 「允许云端模型写笔记」开关(NOTE-13)决定哪几档能拿来写笔记。纯计算。 */
class NotesRunnerTest {
    private val mixed = listOf(LlmProviderId.GEMINI, LlmProviderId.LOCAL, LlmProviderId.CLAUDE, LlmProviderId.LOCAL_2, LlmProviderId.OPENROUTER)

    @Test
    fun with_the_switch_off_only_the_users_own_models_are_used_in_their_order() {
        assertEquals(listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2), NotesRunner.allowed(mixed, remoteAllowed = false))
        assertEquals(Blocker.NONE, NotesRunner.blockerOf(mixed, remoteAllowed = false))
    }

    @Test
    fun with_the_switch_on_the_whole_chain_is_used() {
        assertEquals(mixed, NotesRunner.allowed(mixed, remoteAllowed = true))
        assertEquals(Blocker.NONE, NotesRunner.blockerOf(mixed, remoteAllowed = true))
    }

    @Test
    fun with_the_switch_off_and_only_cloud_providers_no_notes_are_written_and_the_setting_is_named() {
        val cloudOnly = listOf(LlmProviderId.CLAUDE, LlmProviderId.GEMINI, LlmProviderId.OPENROUTER)
        assertEquals(emptyList<LlmProviderId>(), NotesRunner.allowed(cloudOnly, remoteAllowed = false))
        assertEquals(Blocker.REMOTE_OFF, NotesRunner.blockerOf(cloudOnly, remoteAllowed = false))
        assertEquals(Blocker.NONE, NotesRunner.blockerOf(cloudOnly, remoteAllowed = true))
    }

    @Test
    fun with_nothing_configured_the_reason_is_no_model_whatever_the_switch_says() {
        assertEquals(Blocker.NO_MODEL, NotesRunner.blockerOf(emptyList(), remoteAllowed = true))
        assertEquals(Blocker.NO_MODEL, NotesRunner.blockerOf(emptyList(), remoteAllowed = false))
    }
}
