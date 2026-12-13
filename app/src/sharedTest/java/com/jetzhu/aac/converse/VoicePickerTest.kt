package com.jetzhu.aac.converse

import com.jetzhu.aac.converse.VoicePicker.Engine
import com.jetzhu.aac.converse.VoicePicker.LegacyLang
import com.jetzhu.aac.converse.VoicePicker.VoiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 念回答挑语音(第 11.4 节)。引擎和语音照真手机量到的写:
 * - 三星 S21(Android 12):默认引擎 com.samsung.SMT,语言是三个字母(eng / zho,地区 USA / CHN);另有 Google 的引擎。
 * - Pixel 4(Android 13):只有 Google 的引擎,两个字母;有离线英文,中文只有联网的和没装好的。
 * 规矩:只选离线的;默认引擎先;系统替老引擎造的语音表,明说本机合成(或者引擎连不了网、用户信它)才用;列不出语音的引擎不用。
 */
class VoicePickerTest {
    private val samsungPkg = "com.samsung.SMT"
    private val googlePkg = "com.google.android.tts"

    private fun samsung(isDefault: Boolean = true, withChinese: Boolean = true) = Engine(
        pkg = samsungPkg, label = "Samsung TTS", isDefault = isDefault, defaultVoiceName = "en-US-SMTf00",
        voices = buildList {
            add(VoiceInfo("en-US-SMTf00", "eng", "USA"))
            add(VoiceInfo("en-US-SMTm00", "eng", "USA"))
            if (withChinese) {
                add(VoiceInfo("zh-CN-SMTf00", "zho", "CHN"))
                add(VoiceInfo("zh-CN-SMTm00", "zho", "CHN"))
            }
        },
    )

    /** Google 的引擎:同一个语音有 -local 和 -network 两份;没下载的带 notInstalled */
    private fun google(isDefault: Boolean = false, offlineChinese: Boolean = true) = Engine(
        pkg = googlePkg, label = "Speech Services by Google", isDefault = isDefault,
        voices = listOf(
            VoiceInfo("cmn-cn-x-ccc-local", "zh", "CN", quality = 400, notInstalled = !offlineChinese),
            VoiceInfo("cmn-cn-x-ccc-network", "zh", "CN", quality = 400, networkRequired = true),
            VoiceInfo("cmn-cn-x-ssa-local", "zh", "CN", quality = 400, notInstalled = !offlineChinese),
            VoiceInfo("cmn-tw-x-ctc-local", "zh", "TW", quality = 500, notInstalled = !offlineChinese),
            VoiceInfo("yue-hk-x-jar-local", "yue", "HK", quality = 400, notInstalled = true),
            VoiceInfo("yue-hk-x-jar-network", "yue", "HK", quality = 400, networkRequired = true),
            VoiceInfo("en-us-x-sfg-local", "en", "US", quality = 400),
            VoiceInfo("en-us-x-sfg-network", "en", "US", quality = 400, networkRequired = true),
            VoiceInfo("en-gb-x-gba-local", "en", "GB", quality = 500),
            VoiceInfo("ja-jp-x-htm-local", "ja", "JP", quality = 400, notInstalled = true),
            VoiceInfo("ja-jp-x-htm-network", "ja", "JP", quality = 400, networkRequired = true),
            VoiceInfo("de-de-x-deb-local", "de", "DE", quality = 400),
        ),
    )

    // ---- 三星 ----

    @Test fun samsungThreeLetterVoicesAreFound() {
        val engines = listOf(samsung(), google())
        val zh = VoicePicker.choose("zh", engines)!!
        assertEquals(samsungPkg, zh.engine)
        assertTrue(zh.voice.name.startsWith("zh-CN-SMT"))
        val en = VoicePicker.choose("en", engines)!!
        assertEquals(samsungPkg, en.engine)
        // 同样合适时用引擎自己的默认语音
        assertEquals("en-US-SMTf00", en.voice.name)
        // setLanguage 退路用引擎报的原样 locale
        assertEquals(Locale("eng", "USA"), en.locale)
    }

    @Test fun samsungAloneWithoutGoogleStillSpeaks() {
        val engines = listOf(samsung())
        assertEquals(samsungPkg, VoicePicker.choose("zh", engines)!!.engine)
        assertEquals(samsungPkg, VoicePicker.choose("en", engines)!!.engine)
    }

    @Test fun languageMissingInDefaultEngineComesFromAnotherEngine() {
        val engines = listOf(samsung(), google())
        // 三星没有德语:用 Google 的离线德语
        val de = VoicePicker.choose("de", engines)!!
        assertEquals(googlePkg, de.engine)
        assertEquals("de-de-x-deb-local", de.voice.name)
        // 三星的中文语音包没装:用 Google 的离线中文(大陆的先)
        val zh = VoicePicker.choose("zh", listOf(samsung(withChinese = false), google()))!!
        assertEquals(googlePkg, zh.engine)
        assertTrue(zh.voice.name.startsWith("cmn-cn-") && zh.voice.name.endsWith("-local"))
    }

    @Test fun defaultEngineWinsEvenIfAnotherHasBetterQuality() {
        // Google 的 en-GB 音质 500,三星的 300:三星是默认,用三星的
        val en = VoicePicker.choose("en", listOf(google(), samsung()))!!
        assertEquals(samsungPkg, en.engine)
        // 换成 Google 是默认:用 Google 的,美国的先于英国的
        val en2 = VoicePicker.choose("en", listOf(samsung(isDefault = false), google(isDefault = true)))!!
        assertEquals("en-us-x-sfg-local", en2.voice.name)
    }

    @Test fun cantoneseFallsBackToMandarinWhenOnlyNotInstalled() {
        // Google 的粤语没下载、联网的不能用:退回普通话,用默认引擎(三星)的
        val yue = VoicePicker.choose("yue", listOf(samsung(), google()))!!
        assertEquals(samsungPkg, yue.engine)
        assertTrue(yue.voice.name.startsWith("zh-CN-"))
    }

    @Test fun cantoneseUsesHongKongChineseVoice() {
        val e = Engine("x.tts", isDefault = true, voices = listOf(
            VoiceInfo("zh-CN-a", "zho", "CHN"), VoiceInfo("zh-HK-a", "zho", "HKG"),
        ))
        assertEquals("zh-HK-a", VoicePicker.choose("yue", listOf(e))!!.voice.name)
        // 普通话不选香港的
        assertEquals("zh-CN-a", VoicePicker.choose("zh", listOf(e))!!.voice.name)
    }

    @Test fun chineseRegionOrder() {
        val e = Engine("x.tts", isDefault = true, voices = listOf(
            VoiceInfo("hk", "zh", "HK", quality = 500), VoiceInfo("tw", "zh", "TW", quality = 500), VoiceInfo("cn", "zh", "CN", quality = 100),
        ))
        assertEquals("cn", VoicePicker.choose("zh", listOf(e))!!.voice.name)
        val noCn = e.copy(voices = e.voices!!.filter { it.name != "cn" })
        assertEquals("tw", VoicePicker.choose("zh", listOf(noCn))!!.voice.name)
    }

    // ---- Pixel ----

    @Test fun pixelHasOfflineEnglishButNoOfflineChinese() {
        val engines = listOf(google(isDefault = true, offlineChinese = false))
        assertEquals("en-us-x-sfg-local", VoicePicker.choose("en", engines)!!.voice.name)
        // 中文只有联网的和没装好的:不选
        assertNull(VoicePicker.choose("zh", engines))
        assertNull(VoicePicker.choose("ja", engines))
        // 去 Google 的引擎装(它列着没装好的中文)
        assertEquals(googlePkg, VoicePicker.installTarget("zh", engines))
    }

    @Test fun installTargetPrefersEngineThatListsTheLanguageNotInstalled() {
        val engines = listOf(samsung(), google())
        assertEquals(googlePkg, VoicePicker.installTarget("ja", engines))
        // 谁都没列的语言:默认引擎
        assertEquals(samsungPkg, VoicePicker.installTarget("th", engines))
        assertNull(VoicePicker.installTarget("zh", emptyList()))
    }

    // ---- 只有联网语音的手机 ----

    @Test fun networkOnlyVoiceIsNeverChosen() {
        val e = Engine("cloud.tts", isDefault = true, voices = listOf(
            VoiceInfo("en-US-cloud", "en", "US", quality = 500, networkRequired = true),
            VoiceInfo("zh-CN-cloud", "zh", "CN", quality = 500, networkRequired = true),
        ))
        assertNull(VoicePicker.choose("en", listOf(e)))
        assertNull(VoicePicker.choose("zh", listOf(e)))
        assertTrue(VoicePicker.offlineLangs(listOf(e)).isEmpty())
        assertEquals("cloud.tts", VoicePicker.installTarget("en", listOf(e)))
    }

    // ---- 系统替老引擎造的语音表 ----

    /**
     * 引擎没实现 onGetVoices:AOSP 的 TextToSpeechService 按 isLanguageAvailable 每种语言造一个语音,
     * 名字是 locale 的标签,音质、延迟 300,一律标不用联网,特性是 onGetFeaturesForLanguage 给的。
     */
    private fun frameworkEngine(pkg: String, features: Set<String>, noInternet: Boolean = false) = Engine(
        pkg = pkg, isDefault = true, cannotReachNetwork = noInternet,
        voices = listOf(
            VoiceInfo("en-US", "en", "US", features = features),
            VoiceInfo("zh-CN", "zh", "CN", script = "Hans", features = features),
            VoiceInfo("de", "de", "DE", features = features),
        ),
    )

    @Test fun frameworkMadeListIsRecognised() {
        assertTrue(frameworkEngine("old.tts", emptySet()).frameworkList)
        // 三星、Google 自己列的不算
        assertTrue(!samsung().frameworkList)
        assertTrue(!google().frameworkList)
        // 三星的名字 en-US-SMTf00 也像个标签(SMTf00 像变体),但它的 locale 里没有这个变体
        assertTrue(!VoiceInfo("en-US-SMTf00", "eng", "USA").frameworkMade)
        // Google 的名字带私用段
        assertTrue(!VoiceInfo("en-us-x-sfg-local", "en", "US").frameworkMade)
        // 音质不是 300 的不是系统造的
        assertTrue(!VoiceInfo("en-US", "en", "US", quality = 400).frameworkMade)
        // 三个字母的 locale、两个字母的名字(系统造名字前先换成两个字母)
        assertTrue(VoiceInfo("en-US", "eng", "USA").frameworkMade)
    }

    @Test fun frameworkMadeListUsedOnlyWhenItSaysEmbedded() {
        // 什么都没说:系统替它标的"不用联网"不可信,不用
        val silent = frameworkEngine("old.tts", emptySet())
        assertNull(VoicePicker.choose("en", listOf(silent)))
        assertTrue(VoicePicker.offlineLangs(listOf(silent)).isEmpty())
        // 用户信它、或者它没有联网权限:用
        assertEquals("old.tts", VoicePicker.choose("en", listOf(silent), trustUnknown = setOf("old.tts"))!!.engine)
        assertEquals("en-US", VoicePicker.choose("en", listOf(frameworkEngine("old.tts", emptySet(), noInternet = true)))!!.voice.name)
        // 明说本机合成:用
        val embedded = frameworkEngine("old.tts", setOf(VoicePicker.FEATURE_EMBEDDED))
        assertEquals("zh-CN", VoicePicker.choose("zh", listOf(embedded))!!.voice.name)
        // 只说联网合成:信也不用、没有联网权限也不用
        val cloud = frameworkEngine("cloud.tts", setOf(VoicePicker.FEATURE_NETWORK), noInternet = true)
        assertNull(VoicePicker.choose("en", listOf(cloud), trustUnknown = setOf("cloud.tts")))
        // 两个都说(引擎能本机也能联网):当本机的
        assertEquals("old.tts", VoicePicker.choose("de", listOf(frameworkEngine("old.tts", setOf(VoicePicker.FEATURE_EMBEDDED, VoicePicker.FEATURE_NETWORK))))!!.engine)
    }

    @Test fun cloudFrameworkDefaultDoesNotHideOfflineVoiceElsewhere() {
        // 默认引擎是只会联网的老引擎(系统造的表、特性说 networkTts):中文、英文都用 Google 的离线语音
        val cloud = frameworkEngine("cloud.tts", setOf(VoicePicker.FEATURE_NETWORK))
        val engines = listOf(cloud, google())
        assertEquals(googlePkg, VoicePicker.choose("zh", engines)!!.engine)
        assertEquals(googlePkg, VoicePicker.choose("en", engines)!!.engine)
        // 装日语:Google 列着没装好的日语
        assertEquals(googlePkg, VoicePicker.installTarget("ja", engines))
    }

    @Test fun voiceThatOnlySaysNetworkIsNotOffline() {
        // 引擎自己列的语音,isNetworkConnectionRequired 是 false,特性却只说 networkTts:不用
        val e = Engine("x.tts", isDefault = true, voices = listOf(
            VoiceInfo("x-en-cloud", "en", "US", quality = 400, features = setOf(VoicePicker.FEATURE_NETWORK)),
            VoiceInfo("x-en-local", "en", "GB", quality = 400, features = setOf("networkTimeoutMs")),
        ))
        assertEquals("x-en-local", VoicePicker.choose("en", listOf(e))!!.voice.name)
        // Google 的 -local 语音常带 networkTimeoutMs / networkRetriesCount 这样的特性:不算联网
        val g = VoiceInfo("en-us-x-sfg-local", "en", "US", quality = 400, features = setOf("networkTimeoutMs", "networkRetriesCount"))
        assertTrue(g.offline)
        // 特性里写着 notInstalled 也不用
        assertTrue(!VoiceInfo("a", "en", features = setOf(VoicePicker.FEATURE_NOT_INSTALLED)).offline)
    }

    // ---- 一个语音也列不出的引擎 ----

    @Test fun engineThatListsNoVoicesIsNeverUsed() {
        // Android 5 起 setLanguage 要在语音表里找到语音才算设上:列不出语音的引擎设不上,问到"本机合成"也不用
        val legacy = Engine("old.tts", isDefault = true, voices = emptyList(), legacy = { l ->
            if (l == "zh") LegacyLang(Locale("zh", "CN"), offline = true) else null
        })
        assertNull(VoicePicker.choose("zh", listOf(legacy)))
        assertNull(VoicePicker.choose("zh", listOf(legacy), trustUnknown = setOf("old.tts")))
        assertTrue(VoicePicker.offlineLangs(listOf(legacy)).isEmpty())
        // 它在前面也不挡别的引擎的离线语音
        assertEquals(googlePkg, VoicePicker.choose("zh", listOf(legacy, google()))!!.engine)
    }

    @Test fun legacyEngineWithNullVoicesAndThrowingProbe() {
        val broken = Engine("broken.tts", isDefault = true, voices = null, legacy = { throw IllegalStateException("dead") })
        assertNull(VoicePicker.choose("en", listOf(broken)))
        // 坏的默认引擎不挡别的引擎
        assertEquals(googlePkg, VoicePicker.choose("en", listOf(broken, google()))!!.engine)
    }

    @Test fun engineThatListsVoicesIsNotAskedForOthers() {
        var asked = false
        val e = Engine("x.tts", isDefault = true, voices = listOf(VoiceInfo("en", "en", "US")), legacy = { asked = true; LegacyLang(Locale("ja"), true) })
        assertNull(VoicePicker.choose("ja", listOf(e)))
        assertTrue(!asked)
    }

    // ---- 设不上、连不上:换下一个 ----

    @Test fun excludedVoiceOrEngineFallsThroughToNext() {
        val engines = listOf(samsung(), google())
        // 三星的默认中文语音设不上:同一个引擎里的下一个
        val first = VoicePicker.choose("zh", engines)!!
        val second = VoicePicker.choose("zh", engines, excluded = setOf(VoicePicker.voiceKey(samsungPkg, first.voice.name)))!!
        assertEquals(samsungPkg, second.engine)
        assertTrue(second.voice.name != first.voice.name)
        // 三星的两个中文语音都不行:Google 的
        val both = setOf(VoicePicker.voiceKey(samsungPkg, "zh-CN-SMTf00"), VoicePicker.voiceKey(samsungPkg, "zh-CN-SMTm00"))
        assertEquals(googlePkg, VoicePicker.choose("zh", engines, excluded = both)!!.engine)
        // 整个三星引擎连不上:Google 的
        assertEquals(googlePkg, VoicePicker.choose("en", engines, excluded = setOf(samsungPkg))!!.engine)
        // 都不行:没有
        assertNull(VoicePicker.choose("en", engines, excluded = setOf(samsungPkg, googlePkg)))
    }

    // ---- 普通话不念成粤语 ----

    @Test fun mandarinPrefersMainlandVoiceOnAnotherEngineOverDefaultsHongKongVoice() {
        // 默认引擎只有香港的中文语音(多半是粤语),Google 有大陆的:普通话用 Google 的
        val hkOnly = Engine("oem.tts", isDefault = true, voices = listOf(VoiceInfo("zh-HK-oem", "zho", "HKG"), VoiceInfo("en-US-oem", "eng", "USA")))
        val engines = listOf(hkOnly, google())
        val zh = VoicePicker.choose("zh", engines)!!
        assertEquals(googlePkg, zh.engine)
        assertTrue(zh.voice.name.startsWith("cmn-cn-"))
        // 粤语用默认引擎的香港语音
        assertEquals("zh-HK-oem", VoicePicker.choose("yue", engines)!!.voice.name)
        // 哪儿都没有大陆、台湾的:才用香港的
        assertEquals("zh-HK-oem", VoicePicker.choose("zh", listOf(hkOnly, google(offlineChinese = false)))!!.voice.name)
        assertEquals(listOf("zh" to googlePkg), VoicePicker.offlineLangs(engines).filter { it.first == "zh" })
    }

    // ---- 设置页的列表 ----

    @Test fun offlineLangsListEngineForEachLanguage() {
        val langs = VoicePicker.offlineLangs(listOf(samsung(), google()))
        assertEquals(listOf("zh" to samsungPkg, "en" to samsungPkg, "de" to googlePkg), langs)
        val pixel = VoicePicker.offlineLangs(listOf(google(isDefault = true, offlineChinese = false)))
        assertEquals(listOf("en" to googlePkg, "de" to googlePkg), pixel)
    }

    @Test fun unknownOrEmptyLanguageGivesNothing() {
        assertNull(VoicePicker.choose("", listOf(samsung())))
        assertNull(VoicePicker.choose("xx", listOf(samsung(), google())))
    }
}
