package com.jetzhu.aac.converse

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 中文唤醒词按音节比 + 80% 规则(CONV-18,第 7.1 节;jet 2026-12-12 定的)。
 * 起因:Pixel 上电视剧里的「……忽略了一些细节」按英文读音键对上了 "xiaojia xiaojia"。
 */
class PinyinMatchTest {
    /** 测试里给一个小表代替系统的 ICU(Han-Latin; Latin-ASCII 写出来的样子:不带声调,ü 写成 u) */
    private val table = mapOf(
        '确' to "que", '实' to "shi", '是' to "shi", '忽' to "hu", '略' to "lue", '了' to "le", '一' to "yi", '些' to "xie",
        '细' to "xi", '节' to "jie", '老' to "lao", '李' to "li", '平' to "ping", '常' to "chang", '出' to "chu", '门' to "men",
        '小' to "xiao", '佳' to "jia", '晓' to "xiao", '家' to "jia", '加' to "jia", '谢' to "xie", '姐' to "jie", '学' to "xue",
        '习' to "xi", '嗯' to "en", '明' to "ming", '天' to "tian", '几' to "ji", '点' to "dian", '开' to "kai", '会' to "hui",
        '大' to "da", '附' to "fu", '近' to "jin", '分' to "fen", '店' to "dian", '福' to "fu", '建' to "jian", '行' to "hang",
    )

    @Before fun setUp() { SoundKey.hanToLatin = { s -> s.map { table[it] ?: "" }.joinToString(" ") } }
    @After fun reset() { SoundKey.hanToLatin = null }

    private val incident = "确实是忽略了一些细节。老李平常出门"

    @Test
    fun incident_text_no_longer_matches_but_did_with_the_old_rules() {
        // 回归测试:老的按读音比(英文读音键)确实把它算成了叫唤醒词
        val legacy = HotWord(listOf("xiaojia xiaojia"), legacy = true)
        assertNotNull(legacy.match(incident))
        assertTrue(legacy.match(incident)!!.bySound)
        // 新的:按音节比,不算
        assertNull(HotWord(listOf("xiaojia xiaojia")).match(incident))
        assertNull(HotWord(listOf("小佳小佳")).match(incident))
        // 在途的每一段也不算(实时看的就是这些)
        val hw = HotWord(listOf("xiaojia xiaojia"))
        for (k in 1..incident.length) assertNull(incident.take(k), hw.match(incident.take(k)))
    }

    @Test
    fun same_sounding_chinese_counts() {
        for (spelling in listOf("xiaojia xiaojia", "小佳小佳", "xiao jia xiao jia")) {
            val hw = HotWord(listOf(spelling))
            for (t in listOf("小佳小佳", "晓家晓家", "小加小加", "xiao jia xiao jia", "xiaojia xiaojia", "XIAOJIA XIAOJIA", "嗯,晓家,晓家,明天几点开会")) {
                assertNotNull("$spelling / $t", hw.match(t))
            }
        }
        // 默认的唤醒词(jet 2026-12-17):识别器写成汉字也算;读音相近关着时只认拼音写法
        assertTrue(HotWord(HotWord.DEFAULT).match("嗯,小佳小佳,明天几点开会")!!.bySound)
        assertNull(HotWord(HotWord.DEFAULT).match("小佳明天几点开会"))
        assertNull(HotWord(HotWord.DEFAULT, soundAlike = false).match("小佳小佳"))
        assertNotNull(HotWord(HotWord.DEFAULT, soundAlike = false).match("xiao jia xiao jia"))
        // 写法一样的不算"读音相近"
        assertFalse(HotWord(listOf("xiaojia xiaojia")).match("xiao jia xiao jia")!!.bySound)
        assertTrue(HotWord(listOf("xiaojia xiaojia")).match("晓家晓家")!!.bySound)
        assertEquals("明天几点开会", HotWord(listOf("xiaojia xiaojia")).stripLeading("嗯,晓家,晓家,明天几点开会"))
    }

    @Test
    fun everyday_chinese_does_not_count() {
        val hw = HotWord(listOf("xiaojia xiaojia"))
        for (t in listOf("一些细节", "谢谢", "谢谢谢谢", "小姐", "小姐小姐", "学习", "学习学习", "谢谢小姐", "小家", "小佳小", "细节细节")) {
            assertNull(t, hw.match(t))
        }
    }

    @Test
    fun eighty_percent_rule() {
        val six = HotWord(listOf("xiaojia xiaojia xiaojia"))
        // 6 个音节:少头或尾的 1 个也算("xiaojia xiaojia xiao" 算叫了)
        assertTrue(six.match("小佳小佳小")!!.bySound)
        // 少的那一段写法都一样:不算"读音相近"
        assertFalse(six.match("xiaojia xiaojia xiao")!!.bySound)
        assertFalse(HotWord(listOf("小佳小佳小佳")).match("小佳小佳小")!!.bySound)
        assertNotNull(six.match("佳小佳小佳,几点了"))
        // 少 2 个不算
        assertNull(six.match("小佳小佳"))
        // 中间少一个不算(要按顺序连着)
        assertNull(six.match("小佳小小佳"))
        // 6 个都在时,剥掉的是整个唤醒词
        assertEquals("明天", six.stripLeading("小佳小佳小佳,明天"))
        // 4 个音节:一个都不能少
        val four = HotWord(listOf("xiaojia xiaojia"))
        assertNull(four.match("小佳小"))
        assertNull(four.match("佳小佳"))
        assertEquals(4, PinyinMatch.need(4))
        assertEquals(5, PinyinMatch.need(6))
        assertEquals(4, PinyinMatch.need(5))
        assertEquals(2, PinyinMatch.need(2))
    }

    @Test
    fun eighty_percent_rule_for_english() {
        val hw = HotWord(listOf("open the pod bay doors"))
        // 5 个词:少头的 1 个也算
        assertFalse(hw.match("THE POD BAY DOORS PLEASE")!!.bySound)
        assertTrue(hw.match("THE POD BAY DOOR PLEASE")!!.bySound)
        // 少 2 个不算
        assertNull(hw.match("POD BAY DOORS"))
        assertNull(hw.match("OPEN THE POD"))
        // "Vision Vision":两个词都要听到,单独一个(哪怕读音相近)不算
        val vv = HotWord(listOf("Vision Vision"))
        assertNull(vv.match("VISION WHAT TIME IS IT"))
        assertTrue(vv.match("VISIONS VISION")!!.bySound)
        assertNull(vv.match("VISIONSVISION"))
        assertNotNull(HotWord(listOf("Vision Vision"), legacy = true).match("VISIONSVISION"))
    }

    @Test
    fun mixed_chinese_and_english_text() {
        val both = HotWord(listOf("Vision Vision", "xiaojia xiaojia"))
        assertEquals("what time is it", both.stripLeading("OK 小佳小佳 what time is it"))
        assertTrue(both.match("嗯 VISION FISSION 明天几点")!!.bySound)
        assertNull(both.match("我们的愿景 vision 很重要,一些细节"))
        // 英文词把音节隔开了:不算
        assertNull(HotWord(listOf("xiaojia xiaojia")).match("小佳 OK 小佳"))
        // 对上的那几个字(界面上显示)
        val t = "嗯,晓家晓家,明天"
        val m = both.match(t)!!
        assertEquals("晓家晓家", m.heard(t))
        val t2 = "嗯 VISIONS VISION 明天"
        assertEquals("VISIONS VISION", both.match(t2)!!.heard(t2))
    }

    @Test
    fun which_hot_words_are_chinese() {
        assertEquals(listOf("xiao", "jia", "xiao", "jia"), PinyinMatch.hotWordSyllables("xiaojia xiaojia"))
        assertEquals(listOf("xiao", "jia", "xiao", "jia"), PinyinMatch.hotWordSyllables("小佳小佳"))
        assertEquals(listOf("xiao", "jia"), PinyinMatch.hotWordSyllables("小 jia"))
        assertNull(PinyinMatch.hotWordSyllables("Vision Vision"))
        assertNull(PinyinMatch.hotWordSyllables("EA Vision"))
        assertNull(PinyinMatch.hotWordSyllables("小佳 Vision"))
    }

    @Test
    fun syllable_splitting() {
        assertEquals(listOf(4, 7), PinyinMatch.split("xiaojia"))
        assertEquals(listOf(4), PinyinMatch.split("xian"))
        assertEquals(listOf(6, 12), PinyinMatch.split("zhuangzhuang"))
        assertEquals(listOf(2, 5), PinyinMatch.split("nihao"))
        assertNull(PinyinMatch.split("vision"))
        assertNull(PinyinMatch.split("ok"))
        assertNull(PinyinMatch.split(""))
    }

    @Test
    fun near_sounds() {
        for ((a, b) in listOf("zhi" to "zi", "chi" to "ci", "shi" to "si", "nan" to "lan", "jia" to "xia", "jia" to "qia",
            "fang" to "fan", "feng" to "fen", "xing" to "xin", "lv" to "lu", "zhang" to "zan")) assertTrue("$a/$b", PinyinMatch.near(a, b))
        for ((a, b) in listOf("fu" to "hu", "xian" to "xiang", "xie" to "xia", "xiao" to "xie", "jie" to "jia", "xue" to "xiao",
            "ri" to "li", "yi" to "xi", "佳" to "家")) assertFalse("$a/$b", PinyinMatch.near(a, b))
        assertTrue(PinyinMatch.near("佳", "佳"))
    }

    @Test
    fun without_pinyin_han_chars_compare_as_themselves() {
        SoundKey.hanToLatin = null
        assertNull(HotWord(listOf("小佳小佳")).match("晓家晓家"))
        assertFalse(HotWord(listOf("小佳小佳")).match("小佳,小佳")!!.bySound)
    }

    @Test
    fun hot_word_typed_with_tone_marks_is_still_chinese() {
        // 带声调写的拼音不能退回英文读音键(不然「一些细节」的误触发又回来了)
        for (sp in listOf("xiǎojiā xiǎojiā", "XIǍOJIĀ XIǍOJIĀ", "xiao3jia1 xiao3jia1", "xia\u030Cojia\u0304 xiaojia")) {
            assertEquals(sp, listOf("xiao", "jia", "xiao", "jia"), PinyinMatch.hotWordSyllables(sp))
            val hw = HotWord(listOf(sp))
            assertNull(sp, hw.match("忽略了一些细节"))
            assertNull(sp, hw.match(incident))
            assertNotNull(sp, hw.match("晓家晓家,明天几点开会"))
            assertFalse(sp, hw.match("xiaojia xiaojia")!!.bySound)
        }
        assertEquals(listOf("nv", "hai"), PinyinMatch.hotWordSyllables("nǚhái"))
        assertEquals(listOf("lv"), PinyinMatch.hotWordSyllables("lü"))
        // 听到的字里带声调的拼音也照样切
        val t = "嗯 xiǎo jiā xiǎo jiā。明天"
        val m = HotWord(listOf("xiaojia xiaojia")).match(t)!!
        assertEquals("xiǎo jiā xiǎo jiā", m.heard(t))
        assertEquals("明天", HotWord(listOf("xiaojia xiaojia")).stripLeading(t))
    }

    @Test
    fun english_hot_words_ignore_han_characters() {
        val vv = HotWord(listOf("Vision Vision"))
        // 老的把汉字也转成英文读音键:「附近分」= "f"+"xn"+"fn",和 "fxnfxn" 只差一步
        assertNotNull(HotWord(listOf("Vision Vision"), legacy = true).match("附近分店"))
        for (t in listOf("附近分店", "福建分行", "去附近分店看看", "附近 VISION")) assertNull(t, vv.match(t))
        // 英文的照样算,夹在中文里也算
        assertTrue(vv.match("附近 VISIONS VISION 分店")!!.bySound)
        // 跨过汉字不算
        assertNull(vv.match("VISIONS 附 VISION"))
        // 汉字和英文词夹着写的唤醒词只认一模一样的写法
        val mixed = HotWord(listOf("小佳 Vision"))
        assertNotNull(mixed.match("嗯,小佳vision,明天"))
        assertNull(mixed.match("晓家 vision"))
        assertNull(mixed.match("小佳 fission"))
    }

    @Test
    fun overlapping_matches_strip_the_whole_hot_word() {
        val six = HotWord(listOf("xiaojia xiaojia xiaojia"))
        // 「家小佳小佳」(少头 1 个)和「小佳小佳小佳」都对得上:取对上多的
        assertEquals("明天", six.stripLeading("大家小佳小佳小佳,明天"))
        val t = "大家小佳小佳小佳,明天几点开会"
        assertEquals("小佳小佳小佳", six.match(t)!!.heard(t))
        // 没有重叠时照旧取先开始的
        val t2 = "小佳小佳小,明天,小佳小佳小佳"
        assertEquals("小佳小佳小", six.match(t2)!!.heard(t2))
    }

    @Test
    fun eighty_percent_rule_with_sound_alike_off() {
        // 读音相近关着时 80% 规则也算,但每个音节 / 词写法都要一样
        val six = HotWord(listOf("xiaojia xiaojia xiaojia"), soundAlike = false)
        assertFalse(six.match("xiaojia xiaojia xiao")!!.bySound)
        assertNull(six.match("小佳小佳小"))
        assertNull(six.match("晓家晓家晓家"))
        assertNull(six.match("xiaojia xiaojia"))
        val han = HotWord(listOf("小佳小佳小佳"), soundAlike = false)
        assertFalse(han.match("小佳小佳小,明天")!!.bySound)
        assertEquals("明天", han.stripLeading("小佳小佳小,明天"))
        assertNull(han.match("晓家晓家晓"))
        val en = HotWord(listOf("open the pod bay doors"), soundAlike = false)
        assertFalse(en.match("THE POD BAY DOORS PLEASE")!!.bySound)
        assertNull(en.match("THE POD BAY DOOR PLEASE"))
        assertNull(en.match("POD BAY DOORS"))
    }
}
