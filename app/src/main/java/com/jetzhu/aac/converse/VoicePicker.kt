package com.jetzhu.aac.converse

import java.util.Locale

/**
 * 一种语言用哪个引擎的哪个语音念(设计第 11.4 节)。纯 Kotlin:引擎、语音都是这里的数据类,
 * Android 那一层([SystemVoices])把 TextToSpeech 报的东西抄进来,所以各家手机的情况都能写成单元测试。
 *
 * 规矩:
 * - **只要离线的**:要联网的(isNetworkConnectionRequired,或者特性里只说 networkTts 没说 embeddedTts)、
 *   没装好的(notInstalled)一概不选。
 * - 语言代码先统一([LangCode]):三星报的 eng / zho、Google 报的 en / zh、cmn、iw 都认。
 * - 引擎的先后:默认引擎先(用户在系统里选的),它没有这种语言的离线语音,再按顺序看别的引擎。
 * - 同一个引擎里:先挑地区(中文 大陆 > 台湾等 > 香港澳门;英文 美国),再挑引擎自己的默认语音,再按音质,最后按名字(结果固定)。
 *   普通话先在所有引擎里找不是香港 / 澳门的,找不到才用香港 / 澳门的(那多半是粤语)。
 * - 粤语:yue 的语音、或者香港 / 澳门的中文语音;哪个引擎都没有,退回普通话。
 * - **系统替老引擎造的语音表**([Engine.frameworkList]):引擎没实现 onGetVoices,系统按 isLanguageAvailable 每种语言造一个语音、
 *   一律标"不用联网"。这个标记不可信:语音的特性里明说本机合成(embeddedTts)才用;
 *   什么都没说的,只有引擎连不了网([Engine.cannotReachNetwork])或者用户明说信它([trustUnknown])才用。
 * - 一个语音也列不出的引擎(getVoices 空或出错)不用:Android 5 起 setLanguage 要从语音表里找到语音才算设上,这种引擎设不上。
 *   [Engine.legacy] 只给诊断看。
 * - [excluded]:这次不要的引擎(包名)或语音([voiceKey]),比如设上以后发现不对、引擎连不上。
 */
object VoicePicker {
    /** TextToSpeech.Engine 的特性名字(这里不碰 Android) */
    const val FEATURE_EMBEDDED = "embeddedTts"
    const val FEATURE_NETWORK = "networkTts"
    const val FEATURE_NOT_INSTALLED = "notInstalled"
    /** Voice.QUALITY_NORMAL、Voice.LATENCY_NORMAL:系统替老引擎造的语音都是这个 */
    const val NORMAL = 300

    /** 一个语音(引擎报的原样:语言可能是 eng / zho,地区可能是 USA / CHN);[handle] 是 Android 的 Voice,这里不看 */
    data class VoiceInfo(
        val name: String,
        val language: String,
        val country: String = "",
        val script: String = "",
        val quality: Int = 300,
        val networkRequired: Boolean = false,
        val notInstalled: Boolean = false,
        val features: Set<String> = emptySet(),
        val latency: Int = 300,
        val variant: String = "",
        val handle: Any? = null,
    ) {
        val parts: LangCode.Parts by lazy { LangCode.parts(language, country, script) }
        /** 特性里只说联网合成、没说本机合成:当要联网 */
        val saysNetwork: Boolean get() = FEATURE_NETWORK in features && FEATURE_EMBEDDED !in features
        val needsNetwork: Boolean get() = networkRequired || saysNetwork
        val offline: Boolean get() = !needsNetwork && !notInstalled && FEATURE_NOT_INSTALLED !in features
        /** 明说本机合成 */
        val saysEmbedded: Boolean get() = FEATURE_EMBEDDED in features

        /**
         * 像是系统替老引擎造的:名字就是它自己 locale 的语言标签(en-US、zh-CN、或者只有语言 en),音质、延迟都是 300,不用联网。
         * 系统造的名字是把 locale 换成两个字母以后的标签,所以按统一后的语言和地区比;不带文字、扩展、私用段
         * (Google 的 en-us-x-sfg-local 带私用段,三星的 en-US-SMTf00 的 SMTf00 是它 locale 里没有的变体,都不算)。
         */
        val frameworkMade: Boolean get() {
            if (quality != NORMAL || latency != NORMAL || networkRequired) return false
            if (name.isEmpty()) return true
            val tag = try { Locale.forLanguageTag(name) } catch (_: Exception) { return false }
            if (tag.language.isEmpty() || !tag.toLanguageTag().equals(name, ignoreCase = true)) return false
            if (tag.script.isNotEmpty() || tag.extensionKeys.isNotEmpty() || !tag.variant.equals(variant, ignoreCase = true)) return false
            val p = parts
            if (LangCode.norm(tag.language) != p.lang) return false
            return tag.country.isEmpty() || LangCode.region(tag.country) == p.region
        }
    }

    /** 老引擎(没列出语音)对一种语言的回答(只给诊断看):[locale] 是它说有的那个;[offline]:true 本机合成、false 要联网或没装、null 说不清 */
    data class LegacyLang(val locale: Locale, val offline: Boolean?)

    /**
     * 一个引擎。[voices]:它列出的语音;null 或空 = 没列(引擎坏了、或者没有任何语言),这种引擎不用。
     * [defaultVoiceName]:引擎自己的默认语音(用户在系统里选的那个),同样合适时先用它。
     * [cannotReachNetwork]:引擎的应用没有联网权限(INTERNET),系统替它标的"不用联网"可以信。
     */
    data class Engine(
        val pkg: String,
        val label: String = pkg,
        val isDefault: Boolean = false,
        val voices: List<VoiceInfo>?,
        val defaultVoiceName: String? = null,
        val cannotReachNetwork: Boolean = false,
        val legacy: (String) -> LegacyLang? = { null },
    ) {
        val listsVoices: Boolean get() = !voices.isNullOrEmpty()
        /** 语音表是系统替它造的(每个语音都像系统造的) */
        val frameworkList: Boolean get() = listsVoices && voices!!.all { it.frameworkMade }
    }

    /** 选出来的:哪个引擎的哪个语音;[locale] 是这个语音引擎报的原样 locale(setVoice 不认时 setLanguage 它) */
    data class Choice(val engine: String, val voice: VoiceInfo, val locale: Locale)

    /** [excluded] 里一个语音的写法 */
    fun voiceKey(pkg: String, voiceName: String): String = "$pkg#$voiceName"

    /** 默认引擎先,其余保持原来的顺序 */
    private fun ordered(engines: List<Engine>): List<Engine> = engines.sortedBy { if (it.isDefault) 0 else 1 }

    /** 这种语言([lang],BCP-47 或别的写法)念的时候用哪个;没有离线的返回 null */
    fun choose(
        lang: String, engines: List<Engine>, trustUnknown: Set<String> = emptySet(), excluded: Set<String> = emptySet(),
    ): Choice? {
        val want = LangCode.norm(lang)
        if (want.isEmpty()) return null
        if (want == "yue") return chooseExact("yue", engines, trustUnknown, excluded) ?: chooseZh(engines, trustUnknown, excluded)
        if (want == "zh") return chooseZh(engines, trustUnknown, excluded)
        return chooseExact(want, engines, trustUnknown, excluded)
    }

    /** 普通话:先所有引擎里不是香港 / 澳门的,再允许香港 / 澳门的 */
    private fun chooseZh(engines: List<Engine>, trust: Set<String>, excluded: Set<String>): Choice? =
        chooseExact("zh", engines, trust, excluded, allowCantoneseRegions = false)
            ?: chooseExact("zh", engines, trust, excluded, allowCantoneseRegions = true)

    /** 这个引擎的这个语音能不能拿来念(离线、不在排除里;系统造的表还要明说本机合成或者可信) */
    fun usable(e: Engine, v: VoiceInfo, trustUnknown: Set<String> = emptySet(), excluded: Set<String> = emptySet()): Boolean {
        if (!v.offline || voiceKey(e.pkg, v.name) in excluded) return false
        if (e.frameworkList && !v.saysEmbedded && !(e.cannotReachNetwork || e.pkg in trustUnknown)) return false
        return true
    }

    private fun chooseExact(
        want: String, engines: List<Engine>, trust: Set<String>, excluded: Set<String>, allowCantoneseRegions: Boolean = true,
    ): Choice? {
        for (e in ordered(engines)) {
            if (!e.listsVoices || e.pkg in excluded) continue
            val best = e.voices.orEmpty()
                .filter { matches(it, want) && usable(e, it, trust, excluded) }
                .filter { allowCantoneseRegions || it.parts.region !in CANTONESE_REGIONS }
                .sortedWith(compareByDescending<VoiceInfo> { preferredRegion(it, want) }
                    .thenByDescending { it.name == e.defaultVoiceName }
                    .thenByDescending { it.quality }
                    .thenBy { it.name })
                .firstOrNull()
            if (best != null) return Choice(e.pkg, best, Locale(best.language, best.country, best.variant))
        }
        return null
    }

    private fun matches(v: VoiceInfo, want: String): Boolean {
        val p = v.parts
        return if (want == "yue") p.lang == "yue" || (p.lang == "zh" && p.region in CANTONESE_REGIONS)
        else p.lang == want
    }

    private val CANTONESE_REGIONS = setOf("HK", "MO")

    /** 同一语言里先挑哪个地区的:中文 大陆 > 台湾等 > 香港(香港的多半是粤语);英文 美国 */
    private fun preferredRegion(v: VoiceInfo, want: String): Int {
        val p = v.parts
        return when (want) {
            "zh" -> when {
                p.region == "CN" || (p.region.isEmpty() && p.script == "Hans") -> 3
                p.region.isEmpty() && p.script.isEmpty() -> 2
                p.region in CANTONESE_REGIONS -> 0
                else -> 1
            }
            "yue" -> if (p.lang == "yue") 1 else 0
            "en" -> if (p.region == "US") 1 else 0
            else -> 0
        }
    }

    /** 有离线语音的语言 → 念它用的引擎(和 [choose] 选的一样)。中文、英文在前,其余按代码 */
    fun offlineLangs(engines: List<Engine>, trustUnknown: Set<String> = emptySet()): List<Pair<String, String>> {
        val langs = LinkedHashSet<String>()
        for (e in engines) e.voices.orEmpty().filter { usable(e, it, trustUnknown) }.forEach { langs += it.parts.lang }
        langs.remove("")
        return langs.mapNotNull { l ->
            // 粤语退回普通话的不算"有粤语"
            val c = (if (l == "zh") chooseZh(engines, trustUnknown, emptySet()) else chooseExact(l, engines, trustUnknown, emptySet()))
                ?: return@mapNotNull null
            l to c.engine
        }.sortedWith(compareBy<Pair<String, String>> { when (it.first) { "zh" -> 0; "en" -> 1; else -> 2 } }.thenBy { it.first })
    }

    /**
     * 缺这种语言时该去哪个引擎装:列着这种语言、但没装好的(notInstalled,点一下能下)的引擎先,
     * 再是只有联网语音的(多半也有离线的可以下),都没有就默认引擎;一个引擎都没有 = null。
     */
    fun installTarget(lang: String, engines: List<Engine>): String? {
        val want = LangCode.norm(lang)
        val o = ordered(engines)
        o.firstOrNull { e -> e.voices.orEmpty().any { (it.notInstalled || FEATURE_NOT_INSTALLED in it.features) && matches(it, want) } }?.let { return it.pkg }
        o.firstOrNull { e -> e.voices.orEmpty().any { it.needsNetwork && matches(it, want) } }?.let { return it.pkg }
        return o.firstOrNull()?.pkg
    }
}
