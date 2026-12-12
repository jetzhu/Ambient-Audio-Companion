package com.jetzhu.aac.converse

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** 蓝牙音箱也报成"耳机"(第 8.5 节):自己打断自己时,这次对话按外放算 */
@RunWith(AndroidJUnit4::class)
class OutputRouteTest {
    @Before
    fun setUp() {
        OutputRoute.newConversation(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        OutputRoute.debugForcePhones = true
    }

    @After
    fun tearDown() { OutputRoute.debugForcePhones = false; OutputRoute.suspectSpeaker = false }

    @Test
    fun two_interruptions_right_at_the_start_mean_a_speaker() {
        assertTrue(OutputRoute.private)
        assertFalse(OutputRoute.onInterruptedOnPhones(400, ownWords = false))
        assertTrue(OutputRoute.private)
        assertTrue(OutputRoute.onInterruptedOnPhones(300, ownWords = false))
        assertFalse(OutputRoute.private)
    }

    @Test
    fun hearing_its_own_words_means_a_speaker_at_once() {
        assertTrue(OutputRoute.onInterruptedOnPhones(0, ownWords = true))
        assertFalse(OutputRoute.private)
    }

    @Test
    fun real_interruptions_later_in_a_sentence_keep_headphones() {
        repeat(5) { assertFalse(OutputRoute.onInterruptedOnPhones(3_000, ownWords = false)) }
        assertTrue(OutputRoute.private)
    }
}
