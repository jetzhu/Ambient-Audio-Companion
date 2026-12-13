package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Test

/** 各家语音引擎报的语言、地区代码统一(第 11.4 节):三星报 eng / zho、USA / CHN,Google 报 en / zh,Java 留着 iw / in / ji */
class LangCodeTest {
    private fun lang(expected: String, vararg raw: String) {
        for (r in raw) assertEquals("「$r」", expected, LangCode.norm(r))
    }

    @Test fun twoLetterCodesStay() {
        lang("zh", "zh", "ZH")
        lang("en", "en", "En")
        lang("ja", "ja")
    }

    @Test fun threeLetterCodesLikeSamsung() {
        lang("en", "eng", "ENG")
        lang("zh", "zho", "chi", "cmn")
        lang("ja", "jpn")
        lang("ko", "kor")
        lang("es", "spa")
        lang("fr", "fra", "fre")
        lang("de", "deu", "ger")
        lang("nl", "nld", "dut")
        lang("ru", "rus")
    }

    @Test fun cantoneseStaysItsOwnLanguage() = lang("yue", "yue")

    @Test fun legacyJavaCodes() {
        lang("he", "iw", "he", "heb")
        lang("id", "in", "id", "ind")
        lang("yi", "ji", "yi")
    }

    @Test fun norwegianAndFilipino() {
        lang("nb", "no", "nor", "nob", "nb")
        lang("fil", "fil", "tl", "tgl")
    }

    @Test fun wholeTagsUseTheFirstPart() {
        lang("zh", "zh-Hans-CN", "zh_TW", "zho-CHN")
        lang("en", "en_US", "eng-USA")
    }

    @Test fun emptyStaysEmpty() = lang("", "", "  ")

    @Test fun regions() {
        assertEquals("CN", LangCode.region("CHN"))
        assertEquals("US", LangCode.region("USA"))
        assertEquals("HK", LangCode.region("HKG"))
        assertEquals("TW", LangCode.region("TWN"))
        assertEquals("US", LangCode.region("us"))
        assertEquals("419", LangCode.region("419"))
        assertEquals("", LangCode.region(""))
    }

    @Test fun partsFromSamsungAndGoogleLocales() {
        assertEquals(LangCode.Parts("zh", "CN", ""), LangCode.parts("zho", "CHN"))
        assertEquals(LangCode.Parts("en", "US", ""), LangCode.parts("eng", "USA"))
        assertEquals(LangCode.Parts("zh", "CN", ""), LangCode.parts("zh", "CN"))
        assertEquals(LangCode.Parts("zh", "HK", "Hant"), LangCode.parts("zh-Hant-HK"))
        assertEquals(LangCode.Parts("zh", "", "Hans"), LangCode.parts("zh", "", "hans"))
        assertEquals(LangCode.Parts("he", "IL", ""), LangCode.parts("iw", "ISR"))
    }

    @Test fun candidateLocalesForLegacyEngines() {
        assertEquals("zh-CN", LangCode.candidateLocales("zho").first().toLanguageTag())
        assertEquals("en-US", LangCode.candidateLocales("eng").first().toLanguageTag())
        assertEquals("yue-HK", LangCode.candidateLocales("yue").first().toLanguageTag())
    }
}
