package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Test

/** 念回答时按句子定语言(CONV-13):任何语言都要认出来,缺语音时才能写明缺的是哪种 */
class SpeechLangTest {
    private fun check(expected: String?, vararg sentences: String) {
        for (s in sentences) assertEquals("「$s」", expected, SpeechLang.detect(s))
    }

    @Test fun chinese() = check("zh", "今天下午三点开会。", "预算下周再定", "你好")

    @Test fun mixedChineseEnglishKeepsTheOldRatioRule() {
        // 汉字占(汉字 + 拉丁字母)30% 以上按中文,不然按英文(原来的规则)
        check("zh", "我用 iPhone 拍的照片", "明天的 meeting 改到三点")
        check("en", "Please open the 微信 app", "The meeting is about Project Atlas")
    }

    @Test fun cantonese() = check("yue", "我哋今日去咗飲茶。", "佢喺邊度?")

    @Test fun japanese() = check("ja", "今日はいい天気ですね。", "会議は三時からです。", "ありがとう", "東京駅は", "コーヒー")

    @Test fun chineseQuotingKatakanaOrNoIsStillChinese() =
        check("zh", "我在ユニクロ买了一件衣服。", "一ヶ月以后再说。", "XXの店在二楼。", "这家店叫ラーメン屋,在二楼。")

    @Test fun korean() = check("ko", "오늘 날씨가 좋네요.", "회의는 세 시에 시작합니다.")

    @Test fun cyrillic() {
        check("ru", "Привет, как дела?", "Встреча начнётся в три часа.")
        check("uk", "Привіт, як справи?", "Зустріч почнеться о третій.")
        check("sr", "Њен брат живи у Београду.")
        // 马其顿文也用 ј:有 ѓ ќ ѕ 就是马其顿文
        check("mk", "Ќе одам во Скопје утре.", "Јас ѓо видов вчера.")
    }

    @Test fun otherScripts() {
        check("ar", "مرحبا، كيف حالك؟")
        check("fa", "امروز هوا خیلی خوب است و من به پارک می‌روم.")
        check("he", "שלום, מה שלומך?")
        check("th", "สวัสดีครับ วันนี้อากาศดี")
        check("hi", "नमस्ते, आप कैसे हैं?")
        check("el", "Γεια σου, τι κάνεις;")
        check("ka", "გამარჯობა")
        check("hy", "Բարեւ, ինչպես ես?")
        check("ta", "வணக்கம்")
        check("bn", "আপনি কেমন আছেন?")
    }

    @Test fun english() = check("en",
        "I don't know where the station is, but I will go tomorrow.",
        "The budget review is on Friday.",
        "OK.",
        "Sure",
        "Hola",   // 一个词拿不准:按英文
    )

    @Test fun spanish() = check("es",
        "¿Dónde está la biblioteca? Hoy hace buen tiempo.",
        "No sé si la reunión es mañana o el lunes.",
    )

    @Test fun french() = check("fr",
        "Je ne sais pas où est la gare.",
        "C'est une très bonne idée pour demain.",
    )

    @Test fun german() = check("de",
        "Ich habe heute keine Zeit für das Treffen.",
        "Das Budget ist noch nicht fertig, aber wir sind auf dem Weg.",
    )

    @Test fun italian() = check("it",
        "Non so dove sia la stazione, ma ci vado domani.",
        "Questa è una buona idea, grazie.",
    )

    @Test fun portuguese() = check("pt",
        "Eu não sei onde fica a estação, mas vou amanhã.",
        "Você tem tempo hoje para a reunião?",
    )

    @Test fun dutch() = check("nl",
        "Ik weet niet waar het station is, maar ik ga morgen.",
        "Dit is een goed idee, bedankt.",
    )

    @Test fun latinLettersOnlyOneLanguageUses() {
        check("vi", "Hôm nay trời đẹp quá.")
        check("pl", "Dziękuję bardzo, to było miłe.")
        check("tr", "Bugün hava çok güzel, değil mi?")
        check("cs", "Děkuji, to je skvělé řešení.")
    }

    @Test fun englishWithOneForeignNameStaysEnglish() = check("en",
        "President Erdoğan met the prime minister today.",
        "Novak Đoković won again.",
        "I like Dvořák's music.",
        "We flew to Łódź on Monday.",
        "I met Peña.",
        "La La Land won six Oscars.",
        "No, no, a bit.",
    )

    @Test fun lowScoringLatinGuessesAreNotSure() {
        // 分数低的(可能是英文里的名字):缺那种语音时按英文念、不提示
        assertEquals(SpeechLang.Guess("es", false), SpeechLang.guess("Peña and Muñoz met."))
        assertEquals(true, SpeechLang.guess("¿Dónde está la biblioteca? Hoy hace buen tiempo.")?.sure)
        assertEquals(true, SpeechLang.guess("Dziękuję bardzo, to było miłe.")?.sure)
        assertEquals(true, SpeechLang.guess("The budget review is on Friday.")?.sure)
    }

    @Test fun noLettersMeansNoLanguage() = check(null, "", "123", "…", "3.5", "😊", "100%", "(2024)", "👍🎉")
}
