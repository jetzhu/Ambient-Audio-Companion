package com.jetzhu.aac.converse

/**
 * 一句回答用哪种语言的语音念(CONV-13):给一句话,返回语言代码(BCP-47,如 zh、en、ja、de、yue)。
 *
 * - 非拉丁文字按文字定:汉字 = zh,汉字带平假名(真像日文)= ja,谚文 = ko,西里尔字母 = ru(有乌克兰字母 = uk)……
 *   中文里夹一个片假名的牌子(ユニクロ)、一个「の」还是中文。
 * - 中英夹杂沿用原来的规则:非拉丁字母占(非拉丁 + 拉丁字母)的 30% 以上就按那种文字,不然按拉丁字母那边算。
 * - 拉丁字母:常用小词、带符号的字母、几种语言独有的字母(vi、pl、tr、cs)一起打分;拿不准就 en
 *   (英文句子里一个外国人名、地名不会把整句变成别的语言)。
 * - 汉字里有粤语专用字(嘅、咗、喺……)= yue;没有粤语语音时念的地方退回 zh。
 * - 一个字母都没有(只有表情、数字、符号):没有语言,[detect] 返回 null。
 *
 * 纯 Kotlin,不碰 Android,不记文字。
 */
object SpeechLang {
    /** 非拉丁文字占到这个比例就按它(原来中文的 0.3) */
    private const val SCRIPT_RATIO = 0.3f

    /** 认出来的语言;[sure]:有足够的把握(拉丁字母里分数低的不算有把握,缺这种语音时按英文念、不提示) */
    data class Guess(val lang: String, val sure: Boolean)

    /** 这句话的语言代码;一个字母都没有 = null */
    fun detect(text: String): String? = guess(text)?.lang

    fun guess(text: String): Guess? {
        val counts = HashMap<String, Int>()
        var latin = 0
        var hiragana = 0
        var katakana = 0
        var han = 0
        var cyrillicUk = 0
        var cyrillicOther = 0   // 别的斯拉夫语言独有的字母:决定 sr / mk / be / bg 时用
        var serbian = 0
        var macedonian = 0
        var belarusian = 0
        var persian = 0
        var urdu = 0
        var cantonese = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.LATIN -> latin++
                Character.UnicodeScript.HAN -> { han++; if (cp in CANTONESE) cantonese++ }
                Character.UnicodeScript.HIRAGANA -> hiragana++
                Character.UnicodeScript.KATAKANA -> katakana++
                Character.UnicodeScript.HANGUL -> counts.inc("ko")
                Character.UnicodeScript.CYRILLIC -> {
                    counts.inc("ru")
                    when (Character.toLowerCase(cp).toChar()) {
                        'є', 'і', 'ї', 'ґ' -> cyrillicUk++
                        'ђ', 'ћ', 'џ', 'љ', 'њ', 'ј' -> { serbian++; cyrillicOther++ }
                        'ѓ', 'ќ', 'ѕ' -> { macedonian++; cyrillicOther++ }
                        'ў' -> { belarusian++; cyrillicOther++ }
                        else -> {}
                    }
                }
                Character.UnicodeScript.ARABIC -> {
                    counts.inc("ar")
                    when (cp) {
                        0x067E, 0x0686, 0x0698, 0x06AF -> persian++          // پ چ ژ گ
                        0x0679, 0x0688, 0x0691, 0x06BA, 0x06D2 -> urdu++     // ٹ ڈ ڑ ں ے
                    }
                }
                Character.UnicodeScript.HEBREW -> counts.inc("he")
                Character.UnicodeScript.GREEK -> counts.inc("el")
                Character.UnicodeScript.THAI -> counts.inc("th")
                Character.UnicodeScript.DEVANAGARI -> counts.inc("hi")
                Character.UnicodeScript.BENGALI -> counts.inc("bn")
                Character.UnicodeScript.GURMUKHI -> counts.inc("pa")
                Character.UnicodeScript.GUJARATI -> counts.inc("gu")
                Character.UnicodeScript.ORIYA -> counts.inc("or")
                Character.UnicodeScript.TAMIL -> counts.inc("ta")
                Character.UnicodeScript.TELUGU -> counts.inc("te")
                Character.UnicodeScript.KANNADA -> counts.inc("kn")
                Character.UnicodeScript.MALAYALAM -> counts.inc("ml")
                Character.UnicodeScript.SINHALA -> counts.inc("si")
                Character.UnicodeScript.LAO -> counts.inc("lo")
                Character.UnicodeScript.KHMER -> counts.inc("km")
                Character.UnicodeScript.MYANMAR -> counts.inc("my")
                Character.UnicodeScript.GEORGIAN -> counts.inc("ka")
                Character.UnicodeScript.ARMENIAN -> counts.inc("hy")
                Character.UnicodeScript.ETHIOPIC -> counts.inc("am")
                Character.UnicodeScript.TIBETAN -> counts.inc("bo")
                Character.UnicodeScript.MONGOLIAN -> counts.inc("mn")
                else -> {}
            }
        }
        // 一个字母都没有(表情、数字、符号):没有语言
        if (latin == 0 && han + hiragana + katakana == 0 && counts.isEmpty()) return null
        // 汉字和假名算一组(粤语专用字出现就是粤语)
        val kana = hiragana + katakana
        if (han + kana > 0) counts["cjk"] = han + kana
        val top = counts.maxByOrNull { it.value }
        if (top != null && top.value.toFloat() / (top.value + latin) >= SCRIPT_RATIO) {
            val lang = when (top.key) {
                "cjk" -> when {
                    looksJapanese(han, hiragana, katakana) -> "ja"
                    cantonese > 0 -> "yue"
                    else -> "zh"
                }
                "ru" -> when {
                    cyrillicUk > 0 && cyrillicOther == 0 -> "uk"
                    // 马其顿文也用 ј љ њ џ:先看马其顿独有的 ѓ ќ ѕ
                    macedonian > 0 -> "mk"
                    serbian > 0 -> "sr"
                    belarusian > 0 -> "be"
                    else -> "ru"
                }
                "ar" -> when {
                    urdu > 0 -> "ur"
                    persian > 0 -> "fa"
                    else -> "ar"
                }
                else -> top.key
            }
            return Guess(lang, true)
        }
        return latinGuess(text)
    }

    /**
     * 日文要有平假名(助词、词尾):两个以上;或者一个、而且汉字不多;或者只有假名没有汉字。
     * 中文里夹的片假名牌子(ユニクロ)、「一ヶ月」、一个「の」都不算。
     */
    private fun looksJapanese(han: Int, hiragana: Int, katakana: Int): Boolean = when {
        hiragana >= 2 -> true
        hiragana == 1 -> hiragana * 4 >= han + hiragana
        else -> han == 0 && katakana > 0
    }

    /** 拉丁字母的句子用哪种语言念;拿不准 = en */
    fun latinLanguage(text: String): String = latinGuess(text).lang

    /**
     * 拉丁字母的句子:常用小词(每个词算一次)、带符号的字母、几种语言独有的字母(含它的词每个 2 分,最多 4 分)一起打分。
     * 别的语言要至少 3 分、而且比英文高,才不按英文念;有 4 分以上、比英文高 2 分以上才算有把握。
     */
    private fun latinGuess(text: String): Guess {
        val lower = text.lowercase()
        val score = HashMap<String, Int>()
        val words = lower.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        for (w in words.toSet()) for ((lang, set) in STOP_WORDS) if (w in set) score.inc(lang)
        // 只有这种语言用的字母:含它的词每个 2 分,最多 4 分(一个外国名字不够把整句变过去)
        val unique = HashMap<String, Int>()
        for (w in words) {
            for ((lang, letters) in UNIQUE_LETTERS) if (w.any(letters)) unique[lang] = minOf(4, (unique[lang] ?: 0) + 2)
        }
        unique.forEach { (lang, w) -> score[lang] = (score[lang] ?: 0) + w }
        // 带符号的字母:每种语言最多加 3 分
        val marks = HashMap<String, Int>()
        for (c in lower) MARKS[c]?.forEach { (lang, w) -> marks[lang] = minOf(3, (marks[lang] ?: 0) + w) }
        marks.forEach { (lang, w) -> score[lang] = (score[lang] ?: 0) + w }
        if (lower.contains("ij")) score.inc("nl")

        val en = score["en"] ?: 0
        // 同分时按固定顺序挑(不看 HashMap 的顺序)
        val best = score.filterKeys { it != "en" }.entries.sortedBy { it.key }.maxByOrNull { it.value } ?: return Guess("en", true)
        return if (best.value >= 3 && best.value > en) Guess(best.key, best.value >= 4 && best.value >= en + 2) else Guess("en", true)
    }

    private fun HashMap<String, Int>.inc(k: String) { this[k] = (this[k] ?: 0) + 1 }

    /** 粤语书面语专用的字(普通话里几乎不用) */
    private val CANTONESE: Set<Int> = "嘅咗喺冇哋嘢啲佢嚟睇乜冧嗰囉咩".codePoints().toArray().toSet()

    private fun words(s: String) = s.split(' ').filter { it.isNotEmpty() }.toSet()

    /** 只有这种语言用的字母 */
    private val UNIQUE_LETTERS: Map<String, (Char) -> Boolean> = mapOf(
        "vi" to { c -> c in 'Ạ'..'ỹ' || c == 'ơ' || c == 'ư' || c == 'đ' },
        "pl" to { c -> c == 'ł' || c == 'ą' || c == 'ę' || c == 'ś' || c == 'ź' || c == 'ż' || c == 'ń' || c == 'ć' },
        "tr" to { c -> c == 'ı' || c == 'ğ' || c == 'ş' },
        "cs" to { c -> c == 'ř' || c == 'ě' || c == 'ů' },
    )

    private val STOP_WORDS: Map<String, Set<String>> = mapOf(
        "en" to words("the and is are was were you i it of to that this what with for have has be not do does did on at my your we they he she will would can there from about how when where which an yes just so if or but don t s ll ve re am been here today tomorrow yesterday thanks hello"),
        "es" to words("el la los las de que y en un una es por con para del al lo se su sus como pero más muy está están estoy qué cómo yo tú hay tiene tengo eso esto este esta son fue sí también porque cuando dónde hoy ayer mañana nosotros usted ellos gracias hola bueno"),
        "fr" to words("le la les de des du un une et est que qui je tu il elle nous vous ils pas ne ce cette en dans pour avec sur au aux mais ou où c l d j qu n oui très bien sont été avoir être ça fait aujourd hier demain merci bonjour mon ma mes son sa ses"),
        "de" to words("der die das und ist nicht ich du er sie es wir ihr ein eine einen keine kein dem den des mit von zu auf für im auch sich wie was wo wann warum aber oder sind war haben hat habe bin noch schon heute morgen gestern ja nein danke bitte mein dein nur sehr"),
        "it" to words("il lo la gli le di che e è un una uno per con non sono sei del della dei delle nel nella al alla ho hai ha mi ti ci si come cosa perché anche ma ancora oggi ieri domani grazie ciao molto questo questa quello dove quando io lui lei noi voi loro dell all sull"),
        "pt" to words("o os a as de do da dos das que e é um uma em no na nos nas para com não por se mais mas como eu você ele ela nós eles isso isto este esta está estou são foi tem tenho muito também porque quando onde hoje ontem amanhã obrigado obrigada olá sim ao à pelo pela"),
        "tr" to words("bir ve bu da de çok mi mı mu mü ne için ile ama gibi var yok daha ben sen biz siz onlar değil evet hayır merhaba teşekkür teşekkürler bugün yarın dün şimdi nasıl neden nerede"),
        "pl" to words("nie jest się że na w z do to jak ale co czy tak już jestem są był była było dzisiaj jutro wczoraj dziękuję proszę cześć bardzo mam ma"),
        "cs" to words("je se že na v z do to jak ale co tak už jsem jsou byl byla bylo dnes zítra včera děkuji prosím ahoj velmi mám má není"),
        "vi" to words("là và của có không tôi bạn này đó được cho với một những các trong người đã sẽ đang rất cảm ơn xin chào hôm nay mai qua"),
        "nl" to words("de het een en van is dat die niet ik je jij u hij zij ze we wij met voor op aan er maar ook als bij nog wel geen zijn was heb heeft hebben wat hoe waar wanneer waarom dit deze naar om uit vandaag gisteren morgen dank bedankt hallo ja nee mijn jouw ons onze kan wordt worden zo al"),
    )

    /** 带符号的字母 → (语言, 分) */
    private val MARKS: Map<Char, List<Pair<String, Int>>> = mapOf(
        'ñ' to listOf("es" to 2), '¿' to listOf("es" to 2), '¡' to listOf("es" to 2),
        'á' to listOf("es" to 1, "pt" to 1), 'í' to listOf("es" to 1, "pt" to 1), 'ó' to listOf("es" to 1, "pt" to 1), 'ú' to listOf("es" to 1, "pt" to 1),
        'ã' to listOf("pt" to 2), 'õ' to listOf("pt" to 2), 'ç' to listOf("fr" to 1, "pt" to 1), 'â' to listOf("fr" to 1, "pt" to 1),
        'ê' to listOf("fr" to 1, "pt" to 1), 'ô' to listOf("fr" to 1, "pt" to 1),
        'œ' to listOf("fr" to 2), 'è' to listOf("fr" to 1, "it" to 1), 'à' to listOf("fr" to 1, "it" to 1),
        'ù' to listOf("fr" to 1, "it" to 1), 'î' to listOf("fr" to 1), 'ï' to listOf("fr" to 1), 'û' to listOf("fr" to 1), 'ë' to listOf("fr" to 1, "nl" to 1),
        'ò' to listOf("it" to 1), 'ì' to listOf("it" to 1),
        'ß' to listOf("de" to 2), 'ä' to listOf("de" to 1), 'ö' to listOf("de" to 1), 'ü' to listOf("de" to 1),
    )
}
