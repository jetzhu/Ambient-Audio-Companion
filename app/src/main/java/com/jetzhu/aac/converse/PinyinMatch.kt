package com.jetzhu.aac.converse

/**
 * 中文唤醒词按音节比(CONV-18,第 7.1 节;jet 2026-12-12 定的)。纯逻辑,不碰 Android(汉字转拼音用 [SoundKey.hanToLatin])。
 *
 * 起因:电视剧里的「一些细节」按英文读音键(x→ks、j→x、元音全去)和 "xiaojia xiaojia" 只差一步,误触发了。
 * 中文的读音要一个音节一个音节地比:
 * - 一个汉字是一个音节(拼音,不带声调);打的拼音(如 "xiaojia")用音节表切开(从长到短试,切不通就退回来换一种)。
 *   带声调的拼音("xiǎojiā"、"xiao3jia1"、"nǚ")先去掉声调再切,不然会退回英文读音键,「一些细节」的误触发又回来了。
 * - 每个音节只放过常见的近音(见 [near]),别的都要一样。声调本来就不看。
 * - 音节数要够(jet 的 80% 规则):听到的这一段至少要有唤醒词 ⌈80%⌉ 的音节,按顺序,一个挨一个;
 *   缺的只能在两头(4 个音节一个都不能少,6 个音节可以少头或尾的 1 个)。
 */
object PinyinMatch {
    /**
     * 原文里的一个音节:[s] = 拼音(汉字转不了拼音时就是这个字本身);null = 不是音节(英文词、数字),谁都对不上。
     * [start]..[end](不含)是原文里的位置;[w] = 写出来的样子(汉字就是这个字,拼音就是去掉声调的拼音),用来分"写法一样"和"读音相近"。
     */
    data class Syl(val s: String?, val start: Int, val end: Int, val w: String = s ?: "")

    /** 至少要听到几个(⌈n × 80%⌉,整数算,免得小数误差) */
    fun need(n: Int): Int = (4 * n + 4) / 5

    /**
     * 把原文切成音节:汉字一个一个转拼音;连着的拉丁字母先去掉声调(见 [fold]),能整个切成拼音音节的按音节,
     * 切不通的整个算一个"不是音节"
     */
    fun syllables(text: String): List<Syl> {
        val out = ArrayList<Syl>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                isHan(c) -> {
                    val latin = SoundKey.hanToLatin?.invoke(c.toString())?.lowercase()?.filter { it in 'a'..'z' }
                    out.add(Syl(if (latin.isNullOrEmpty()) c.toString() else latin, i, i + 1, c.toString()))
                    i++
                }
                inRun(c) -> {
                    val start = i
                    while (i < text.length && inRun(text[i])) i++
                    val (w, origin) = fold(text.substring(start, i))
                    if (w.isEmpty()) continue
                    val cuts = if (w.all { it in 'a'..'z' }) split(w) else null
                    if (cuts == null) out.add(Syl(null, start, i))
                    else {
                        var from = 0
                        for (to in cuts) {
                            // 音节在原文里到下一个音节开始为止(中间去掉的声调符号、声调数字算这个音节的)
                            val end = if (to < w.length) start + origin[to] else i
                            out.add(Syl(w.substring(from, to), start + origin[from], end))
                            from = to
                        }
                    }
                }
                else -> i++
            }
        }
        return out
    }

    /**
     * 一段连着的拉丁字母去掉声调:小写;ü(带不带声调)写成 v;别的带声调的字母去掉声调符号("xiǎojiā" → "xiaojia");
     * 跟在字母后面的声调数字 1-5 去掉("xiao3jia1" → "xiaojia")。返回去掉以后的字,和每个字在这一段里的位置。
     */
    fun fold(run: String): Pair<String, IntArray> {
        val sb = StringBuilder(run.length)
        val origin = ArrayList<Int>(run.length)
        for ((i, c0) in run.withIndex()) {
            val c = c0.lowercaseChar()
            when {
                c in "üǖǘǚǜ" -> { sb.append('v'); origin.add(i) }
                // 分开写的 ü(u + 两点)
                c == '̈' && sb.isNotEmpty() && sb.last() == 'u' -> sb.setCharAt(sb.length - 1, 'v')
                c in '1'..'5' && i > 0 && (run[i - 1].isLetter() || isMark(run[i - 1])) -> {}
                else -> for (d in java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD)) {
                    if (isMark(d)) continue
                    sb.append(d); origin.add(i)
                }
            }
        }
        return sb.toString() to origin.toIntArray()
    }

    /** 唤醒词算不算"中文的":全是汉字或能整个切成拼音音节时,返回它的音节;不然 null(按英文的规则比) */
    fun hotWord(spelling: String): List<Syl>? {
        val ss = syllables(spelling)
        if (ss.isEmpty() || ss.any { it.s == null }) return null
        return ss
    }

    fun hotWordSyllables(spelling: String): List<String>? = hotWord(spelling)?.map { it.s!! }

    /**
     * 小写字母的一个词切成拼音音节:返回每个音节结束的位置;切不通返回 null。
     * 每一步先试最长的音节,后面切不通再退回来试短的("xian" 是一个音节,"xiaojia" 是 xiao + jia)。
     */
    fun split(word: String): List<Int>? {
        if (word.isEmpty()) return null
        val cuts = ArrayList<Int>()
        // 记下从某个位置往后切不通的,免得重复试
        val dead = BooleanArray(word.length + 1)
        fun go(from: Int): Boolean {
            if (from == word.length) return true
            if (dead[from]) return false
            for (len in minOf(MAX_LEN, word.length - from) downTo 1) {
                if (word.substring(from, from + len) in SYLLABLES) {
                    cuts.add(from + len)
                    if (go(from + len)) return true
                    cuts.removeAt(cuts.size - 1)
                }
            }
            dead[from] = true
            return false
        }
        return if (go(0)) cuts else null
    }

    /**
     * 两个音节算不算读音相近(不看声调)。放过的近音(保守,jet 2026-12-12 定的范围里挑的):
     * - 声母:z/zh、c/ch、s/sh(平翘舌),n/l,j/q/x(jet 列的;所以「小夏小夏」「晓霞晓霞」也算 "xiaojia xiaojia",要不要留等 jet 定);
     * - 韵母:an/ang、en/eng、in/ing(前后鼻音);ü 写成 u 或 v 都一样。
     * 不放过:f/h、ian/iang、uan/uang、韵母别的不同(ie 和 ia、iao 都不算近)。两边有一边不是拼音(转不了拼音的汉字)就只认一样的。
     */
    fun near(a: String, b: String): Boolean {
        if (a == b) return true
        val pa = parts(a) ?: return false
        val pb = parts(b) ?: return false
        return pa == pb
    }

    /** 一个拼音音节 → (归一后的声母, 归一后的韵母);不是拼音返回 null */
    private fun parts(s: String): Pair<String, String>? {
        if (s.isEmpty() || !s.all { it in 'a'..'z' }) return null
        val ini = INITIALS.firstOrNull { s.startsWith(it) } ?: ""
        var fin = s.substring(ini.length).replace('v', 'u')
        val i2 = when (ini) {
            "zh" -> "z"; "ch" -> "c"; "sh" -> "s"
            "l" -> "n"
            "q", "x" -> "j"
            else -> ini
        }
        fin = when (fin) { "ang" -> "an"; "eng" -> "en"; "ing" -> "in"; else -> fin }
        return i2 to fin
    }

    /** 两个字母的声母放前面,先认 zh/ch/sh */
    private val INITIALS = listOf("zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w")

    private const val MAX_LEN = 6

    /** 普通话音节表(不带声调;ü 写成 v,也收了 Latin-ASCII 写出的 u/ue 形式) */
    val SYLLABLES: Set<String> = """
        a ai an ang ao
        ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu
        ca cai can cang cao ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo
        ci cong cou cu cuan cui cun cuo
        da dai dan dang dao de dei den deng di dia dian diao die ding diu dong dou du duan dui dun duo
        e ei en eng er
        fa fan fang fei fen feng fo fou fu
        ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo
        ha hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo
        ji jia jian jiang jiao jie jin jing jiong jiu ju juan jue jun
        ka kai kan kang kao ke kei ken keng kong kou ku kua kuai kuan kuang kui kun kuo
        la lai lan lang lao le lei leng li lia lian liang liao lie lin ling liu lo long lou lu luan lun luo lv lve lue
        ma mai man mang mao me mei men meng mi mian miao mie min ming miu mo mou mu
        na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nuo nv nve nue
        o ou
        pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu
        qi qia qian qiang qiao qie qin qing qiong qiu qu quan que qun
        ran rang rao re ren reng ri rong rou ru rua ruan rui run ruo
        sa sai san sang sao se sen seng sha shai shan shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo
        si song sou su suan sui sun suo
        ta tai tan tang tao te tei teng ti tian tiao tie ting tong tou tu tuan tui tun tuo
        wa wai wan wang wei wen weng wo wu
        xi xia xian xiang xiao xie xin xing xiong xiu xu xuan xue xun
        ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun
        za zai zan zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang
        zhui zhun zhuo zi zong zou zu zuan zui zun zuo
    """.trimIndent().split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()

    fun isHan(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    /** 组合用的声调符号(分开写的声调) */
    private fun isMark(c: Char): Boolean = Character.getType(c) == Character.NON_SPACING_MARK.toInt()

    /** 一段拉丁字母里的字:字母、数字、分开写的声调符号(汉字不算) */
    private fun inRun(c: Char): Boolean = (c.isLetterOrDigit() || isMark(c)) && !isHan(c)
}
