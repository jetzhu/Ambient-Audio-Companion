package com.jetzhu.aac.converse

import java.util.Locale

/**
 * 语音引擎报的语言、地区代码换成 AAC 用的(念回答选语音用,设计第 11.4 节)。
 *
 * 各家引擎报法不一样:Google 的是两个字母(zh、en),三星的是三个字母(eng、zho,地区 USA、CHN),
 * 有的写 cmn(普通话)、chi(老的书目代码),Java 还留着 iw / in / ji 这几个老代码。
 * 这里统一成:有两个字母的就用两个字母(he、id、yi),没有的留三个字母(yue、fil);普通话 = zh,粤语 = yue。
 *
 * 纯 Kotlin(只用 java.util.Locale 的表),不碰 Android,可以单元测试。
 */
object LangCode {
    /** 手写的:Java 的表里没有、或者和我们要的不一样的 */
    private val MANUAL: Map<String, String> = mapOf(
        // Java 的老代码
        "iw" to "he", "in" to "id", "ji" to "yi", "jw" to "jv", "mo" to "ro",
        // 中文:普通话、书目代码、宏语言;粤语单独留着
        "zho" to "zh", "chi" to "zh", "cmn" to "zh", "yue" to "yue", "cnt" to "yue",
        // ISO 639-2 的书目代码(B)和术语代码(T)不一样的那几个
        "fre" to "fr", "ger" to "de", "dut" to "nl", "gre" to "el", "per" to "fa", "cze" to "cs", "slo" to "sk",
        "rum" to "ro", "arm" to "hy", "geo" to "ka", "baq" to "eu", "ice" to "is", "mac" to "mk", "may" to "ms",
        "bur" to "my", "tib" to "bo", "wel" to "cy", "alb" to "sq", "mao" to "mi", "scc" to "sr", "scr" to "hr",
        // 宏语言里的具体语言:标准阿拉伯语、书面挪威语、标准马来语、波斯语(伊朗)
        "arb" to "ar", "nob" to "nb", "nor" to "nb", "no" to "nb", "zsm" to "ms", "pes" to "fa",
        // 菲律宾语:没有两个字母的,留 fil;tl / tgl 算同一种
        "tl" to "fil", "tgl" to "fil",
    )

    /** 三个字母的语言代码 → 两个字母(Java 自己的表反过来) */
    private val ISO3_LANG: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (l in Locale.getISOLanguages()) {
            val three = try { Locale(l).isO3Language } catch (_: Exception) { "" }
            if (three.length == 3) m.putIfAbsent(three, l)
        }
        m
    }

    /** 三个字母的地区代码 → 两个字母(CHN → CN、USA → US) */
    private val ISO3_REGION: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (c in Locale.getISOCountries()) {
            val three = try { Locale("", c).isO3Country } catch (_: Exception) { "" }
            if (three.length == 3) m.putIfAbsent(three, c)
        }
        m
    }

    /**
     * 语言代码统一:大小写、两个 / 三个字母、老代码都认。也接受整个标签(zh-Hans-CN、eng_USA,只看第一段)。
     * 空的返回空串。
     */
    fun norm(language: String): String {
        val l = language.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        if (l.isEmpty()) return ""
        MANUAL[l]?.let { return it }
        if (l.length == 3) ISO3_LANG[l]?.let { two -> return MANUAL[two] ?: two }
        return l
    }

    /** 地区代码统一成两个字母的大写(CHN → CN);数字的(419)、认不出的原样大写 */
    fun region(country: String): String {
        val c = country.trim().uppercase(Locale.ROOT)
        if (c.length == 3 && c.all { it.isLetter() }) return ISO3_REGION[c] ?: c
        return c
    }

    /**
     * 一个 locale(引擎报的)→ (语言, 地区, 文字)。
     * Java 的 Locale 遇到 "zho-CHN" 这样的整个标签放在 language 里时也拆开;
     * zh-Hant 没写地区的当 TW,zh-Hans 当 CN(只用来排先后,见 [VoicePicker])。
     */
    data class Parts(val lang: String, val region: String, val script: String)

    fun parts(language: String, country: String = "", script: String = ""): Parts {
        val raw = language.trim().replace('_', '-')
        val bits = raw.split('-').filter { it.isNotEmpty() }
        val lang = norm(bits.firstOrNull().orEmpty())
        var reg = region(country)
        var scr = script.trim()
        // language 里带了整个标签:zh-Hant-HK、eng-USA
        for (b in bits.drop(1)) {
            when {
                b.length == 4 && b.all { it.isLetter() } && scr.isEmpty() -> scr = b
                (b.length == 2 || b.length == 3) && reg.isEmpty() -> reg = region(b)
            }
        }
        scr = scr.lowercase(Locale.ROOT).replaceFirstChar { it.uppercase() }
        return Parts(lang, reg, scr)
    }

    /** 给老引擎 setLanguage / isLanguageAvailable 试的 locale(先带地区的,再不带的) */
    fun candidateLocales(lang: String): List<Locale> = when (norm(lang)) {
        "zh" -> listOf(Locale("zh", "CN"), Locale("zh", "TW"), Locale("zh"))
        "yue" -> listOf(Locale("yue", "HK"), Locale("zh", "HK"), Locale("yue"))
        "en" -> listOf(Locale("en", "US"), Locale("en", "GB"), Locale("en"))
        "nb" -> listOf(Locale("nb", "NO"), Locale("no", "NO"), Locale("nb"))
        "fil" -> listOf(Locale("fil", "PH"), Locale("tl", "PH"), Locale("fil"))
        else -> listOf(Locale(norm(lang)))
    }
}
