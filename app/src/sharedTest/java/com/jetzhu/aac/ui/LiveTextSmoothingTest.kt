package com.jetzhu.aac.ui

import com.jetzhu.aac.audio.TimelineFeedDebug
import com.jetzhu.aac.ui.screen.LiveDensity
import com.jetzhu.aac.ui.screen.LiveText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 时间线实时行 → 定稿段的平滑过渡:认出定稿、接住影子、字距估计(2026-12-12) */
class LiveTextSmoothingTest {

    // ---------- 认出"前面一截定稿出去了" ----------

    @Test fun wholeLineFinalizedWhenInterimClears() {
        assertEquals("今天天气不错", LiveText.finalizedPrefix("今天天气不错", ""))
        assertNull(LiveText.finalizedPrefix("", ""))
        assertNull(LiveText.finalizedPrefix("   ", ""))
    }

    @Test fun punctModeKeepsLastSentenceInInterim() {
        // 标点模式:前一句定稿,最后一句去标点留在实时行(实时行里两截之间是空格)
        assertEquals("我们今天去公园散步 ", LiveText.finalizedPrefix("我们今天去公园散步 然后去超市", "然后去超市"))
        // 留下的那句已经又长出几个字(中间少看了一次更新)也认得
        assertEquals("我们今天去公园散步 ", LiveText.finalizedPrefix("我们今天去公园散步 然后去超市", "然后去超市买菜"))
        // 英文:不管大小写和标点
        assertEquals("we went to the park ", LiveText.finalizedPrefix("we went to the park and then", "And then"))
    }

    @Test fun growthAndTailRevisionAreNotFinalize() {
        assertNull(LiveText.finalizedPrefix("我们今天", "我们今天去"))          // 生长
        assertNull(LiveText.finalizedPrefix("我们今天去公园", "我们今天去公"))  // 末尾改短
        assertNull(LiveText.finalizedPrefix("we went to the park", "we want to"))  // 改尾巴
        assertNull(LiveText.finalizedPrefix("他说好的", "她说好的"))            // 改开头一个字,没变短
        assertNull(LiveText.finalizedPrefix("ab", "b"))                         // 太短,不算一截定稿
    }

    @Test fun prefersLongestRemainingTail() {
        // 留下的一个字在前面也出现过:取最长的尾巴(定稿那截最短),不在前面那个字切
        assertEquals("去公园然后 ", LiveText.finalizedPrefix("去公园然后 去", "去"))
    }

    @Test fun ghostCoveredBySegments() {
        val ghost = "我们今天去公园散步 "
        assertTrue(LiveText.coveredBy(ghost, listOf("我们今天去公园散步。")))
        assertTrue(LiveText.coveredBy(ghost, listOf("我们今天，", "去公园散步。")))
        assertFalse(LiveText.coveredBy(ghost, listOf("我们。")))
        assertFalse(LiveText.coveredBy(ghost, emptyList()))
        assertTrue(LiveText.coveredBy("  ", emptyList()))
    }

    @Test fun joinAddsSpaceOnlyBetweenLatinWords() {
        // 整行定稿的英文影子没有尾空格:接下一句不能粘成 "worldhow"
        assertEquals("hello world how", LiveText.join("hello world", "how"))
        assertEquals("we went to the park and then", LiveText.join("we went to the park ", "and then"))
        assertEquals("今天天气不错我们", LiveText.join("今天天气不错", "我们"))
        assertEquals("和 Bob 说好了", LiveText.join("和 Bob 说", "好了"))
        assertEquals("见了 Bob", LiveText.join("见了 ", "Bob"))   // 接缝挨着汉字或空白时不补
        assertEquals("abc", LiveText.join("", "abc"))
        assertEquals("abc", LiveText.join("abc", ""))
    }

    @Test fun sameWordsIgnoresPunctuationOnly() {
        assertTrue(LiveText.sameWords("我们今天去公园散步 然后去超市 ", listOf("我们今天去公园散步。", "然后去超市。")))
        assertTrue(LiveText.sameWords("we went to the park", listOf("We went to the park.")))
        assertFalse(LiveText.sameWords("我们今天去公园散步", listOf("我们今天去公园。")))          // 回声剪了字
        assertFalse(LiveText.sameWords("we went to the park", listOf("We walked to the park.")))  // 云端换了说法
        assertFalse(LiveText.sameWords("  ", emptyList()))
    }

    @Test fun cjkClass() {
        assertTrue(LiveText.isCjk("今天开会"))
        assertTrue(LiveText.isCjk("今天和 Alice 开会"))
        assertFalse(LiveText.isCjk("we met Alice today"))
        assertFalse(LiveText.isCjk("123 ..."))
    }

    // ---------- 字距估计 ----------

    @Test fun seedsAreUsedBeforeAnyMeasurement() {
        val d = LiveDensity()
        assertEquals(LiveDensity.SEED_CJK_EM, d.spacingEm(cjk = true), 1e-6f)
        assertEquals(LiveDensity.SEED_LATIN_EM, d.spacingEm(cjk = false), 1e-6f)
    }

    @Test fun sampleIsWidthDifferenceSpreadOverChars() {
        val d = LiveDensity(seedCjkEm = 0f, alpha = 1f)
        // 20 个字、字号 40px:定稿多出 2 个全角标点 = 80px → 每字多 0.1 em
        val s = d.record(cjk = true, interimWidthPx = 800f, finalWidthPx = 880f, chars = 20, fontPx = 40f)
        assertEquals(0.1f, s!!, 1e-6f)
        assertEquals(0.1f, d.spacingEm(cjk = true), 1e-6f)
        // 另一类不受影响
        assertEquals(LiveDensity.SEED_LATIN_EM, d.spacingEm(cjk = false), 1e-6f)
    }

    @Test fun runningAverageMovesTowardSamples() {
        val d = LiveDensity(seedCjkEm = 0.1f, alpha = 0.5f)
        d.record(cjk = true, interimWidthPx = 1000f, finalWidthPx = 1200f, chars = 25, fontPx = 40f)  // 样本 0.2
        assertEquals(0.15f, d.spacingEm(cjk = true), 1e-6f)
        d.record(cjk = true, interimWidthPx = 1000f, finalWidthPx = 1200f, chars = 25, fontPx = 40f)
        assertEquals(0.175f, d.spacingEm(cjk = true), 1e-6f)
    }

    @Test fun spacingIsClampedPerClass() {
        val d = LiveDensity(alpha = 1f)
        // 离群的大样本:单次夹到 0.4,显示再夹到各自上限
        d.record(cjk = true, interimWidthPx = 100f, finalWidthPx = 1000f, chars = 10, fontPx = 40f)
        assertEquals(LiveDensity.MAX_CJK_EM, d.spacingEm(cjk = true), 1e-6f)
        d.record(cjk = false, interimWidthPx = 100f, finalWidthPx = 1000f, chars = 10, fontPx = 40f)
        assertEquals(LiveDensity.MAX_LATIN_EM, d.spacingEm(cjk = false), 1e-6f)
        // 定稿反而更窄(去掉了空格):字距不会变成负的
        d.record(cjk = true, interimWidthPx = 1000f, finalWidthPx = 500f, chars = 10, fontPx = 40f)
        assertEquals(0f, d.spacingEm(cjk = true), 1e-6f)
    }

    @Test fun unusableMeasurementsAreIgnored() {
        val d = LiveDensity()
        assertNull(d.record(cjk = true, interimWidthPx = 100f, finalWidthPx = 120f, chars = 3, fontPx = 40f))   // 太短
        assertNull(d.record(cjk = true, interimWidthPx = 0f, finalWidthPx = 120f, chars = 10, fontPx = 40f))
        assertNull(d.record(cjk = true, interimWidthPx = 100f, finalWidthPx = 120f, chars = 10, fontPx = 0f))
        assertEquals(LiveDensity.SEED_CJK_EM, d.spacingEm(cjk = true), 1e-6f)
    }

    // ---------- 调试动作 ui_feed 造话的切法 ----------

    @Test fun feedSplitsAtPausesAndGrowsByCharOrWord() {
        assertEquals(listOf("今天天气不错", "我们去公园"), TimelineFeedDebug.splitAtPauses("今天天气不错，我们去公园。"))
        assertEquals(listOf("hello there", "how are you"), TimelineFeedDebug.splitAtPauses("hello  there, how are you?"))
        assertEquals(listOf("今", "今天", "今天好"), TimelineFeedDebug.growth("今天好"))
        assertEquals(listOf("we", "we met", "we met Alice"), TimelineFeedDebug.growth("we met Alice"))
        assertEquals(listOf("和", "和 Bob", "和 Bob 说"), TimelineFeedDebug.growth("和 Bob 说"))
    }
}
