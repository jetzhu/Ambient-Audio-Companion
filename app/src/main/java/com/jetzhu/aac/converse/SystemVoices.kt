package com.jetzhu.aac.converse

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.core.content.ContextCompat
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机上的语音引擎(设计第 11.4 节):一个手机可能有好几个引擎(三星的 + Google 的,小米的 + 讯飞的……),
 * 每种语言按 [VoicePicker] 的规矩挑一个引擎的离线语音,在那个引擎上合成。
 *
 * - 默认引擎一直连着;别的引擎要用(或者要看它有什么语音)时才连,空闲 [IDLE_MS] 或对话结束后断开。
 * - 引擎报的语音抄成 [VoicePicker.Engine] 记着;从语音设置回来、装了新语音包、默认引擎换了,不在念的时候全部重来一次。
 * - 选好的语音设上以后再看一眼引擎现在用的语音:要联网的、没装好的、不知道是哪个的,不把文字交给它([apply])。
 * - 设不上的语音([rejectVoice])、连不上或者一直出错的引擎([failEngine])这次不再选,换下一个;重来时清掉。
 *
 * 日志里只有引擎包名、语音名字、语言,没有文字。
 */
internal object SystemVoices {
    private const val TAG = "SystemVoices"
    private const val INIT_TIMEOUT_MS = 8_000L
    /** 别的引擎空闲这么久就断开(默认引擎不断) */
    private const val IDLE_MS = 120_000L
    /** 找不到语音的语言过一会儿再查(用户可能刚装好) */
    private const val MISS_RECHECK_MS = 15_000L
    /** 没连着的引擎,记下的语音表过了这么久,查缺的语言时重新连上看一遍;对话开始时全部重来也看这个 */
    private const val STALE_SCAN_MS = 120_000L
    /** 起不来、一直出错的引擎过这么久再试 */
    private const val RETRY_FAILED_MS = 60_000L
    /** 诊断里给每个引擎问的语言 */
    val PROBE_LANGS = listOf("zh", "en", "yue", "ja", "ko", "es", "fr", "de")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    /** [applied]:上一次设好、查过的语音名字(同一个语音不再 setVoice、不再查,省得每句都把整个语音表拷一遍) */
    private class Bound(val tts: TextToSpeech, @Volatile var lastUsed: Long) {
        @Volatile var applied: String? = null
    }

    /** 包名 → 连着的引擎(stop 不拿锁也能读) */
    private val bound = ConcurrentHashMap<String, Bound>()
    private val failedAt = HashMap<String, Long>()
    /** 设上以后发现不能用的语音([VoicePicker.voiceKey]);重来时清掉 */
    private val rejectedVoices = HashSet<String>()
    /** 手机上所有的引擎(系统给的顺序) */
    @Volatile private var infos: List<TextToSpeech.EngineInfo> = emptyList()
    @Volatile private var defaultPkg: String? = null
    /** 上一次全部重来(连默认引擎)的时刻 */
    private var startedAt = 0L
    private val scanned = LinkedHashMap<String, VoicePicker.Engine>()
    private val scannedAt = HashMap<String, Long>()
    /** 诊断用:每个引擎 isLanguageAvailable(zh-CN / en-US) 的回答 */
    private val langAnswers = HashMap<String, String>()
    private val choices = HashMap<String, VoicePicker.Choice>()
    private val missAt = HashMap<String, Long>()
    /** 最近一次的引擎和语音表(主线程上给「打开语音设置」、[apply] 用,不拿锁) */
    @Volatile private var lastScan: List<VoicePicker.Engine> = emptyList()

    /** 从语音设置回来、装了新语音包:下次不在念的时候全部重来 */
    @Volatile var rescanPending = false
    /** 正在用某个引擎合成一句:这时不重来、不断开 */
    @Volatile private var busy = false
    @Volatile private var trimJob: Job? = null
    @Volatile private var receiverOn = false

    /** 至少有一个引擎连上过(现在连着,或者记着它的语音表) */
    fun hasEngine(): Boolean = bound.isNotEmpty() || lastScan.isNotEmpty()

    /** 默认引擎的包名(连过才知道) */
    fun defaultEngine(): String? = defaultPkg

    // ---- 连引擎 ----

    /**
     * 连上一个引擎([pkg] = null 是默认引擎)。指定了包名的:先看它还在不在手机上;
     * 连上以后看是不是系统悄悄换成了默认引擎(三个参数的构造函数连不上指定的引擎时会退到默认的、照样报成功)。
     */
    private suspend fun bind(app: Context, pkg: String?): TextToSpeech? {
        if (pkg != null && pkg != defaultPkg) {
            val fresh = defaultPkg?.let { bound[it]?.tts }?.let { try { it.engines } catch (_: Exception) { null } }
            if (fresh != null) {
                infos = fresh
                if (fresh.none { it.name == pkg }) { Logger.w(TAG, "引擎 $pkg 已经不在手机上了"); return null }
            }
        }
        val ready = CompletableDeferred<Boolean>()
        val t = if (pkg == null) TextToSpeech(app) { ready.complete(it == TextToSpeech.SUCCESS) }
        else TextToSpeech(app, { ready.complete(it == TextToSpeech.SUCCESS) }, pkg)
        val ok = withTimeoutOrNull(INIT_TIMEOUT_MS) { ready.await() } ?: false
        if (!ok) {
            if (pkg == null) {
                // 默认引擎起不来:引擎表照样拿得到(不靠连上),好去试别的
                infos = try { t.engines } catch (_: Exception) { emptyList() }
                defaultPkg = try { t.defaultEngine } catch (_: Exception) { null }
            }
            try { t.shutdown() } catch (_: Exception) {}
            Logger.w(TAG, "语音引擎起不来:${pkg ?: "默认"}")
            return null
        }
        if (pkg != null && looksLikeFallback(t, pkg)) {
            try { t.shutdown() } catch (_: Exception) {}
            Logger.w(TAG, "连 $pkg 时系统给的是默认引擎(它连不上),当作起不来")
            return null
        }
        return t
    }

    /** 连上的这个和默认引擎报的语音一模一样:多半是系统退到了默认引擎 */
    private fun looksLikeFallback(t: TextToSpeech, pkg: String): Boolean {
        val def = defaultPkg ?: return false
        if (def == pkg) return false
        val d = scanned[def] ?: return false
        val names = try { t.voices?.map { it.name }?.toSet() } catch (_: Exception) { null } ?: return false
        val dv = try { t.defaultVoice?.name } catch (_: Exception) { null }
        return names == d.voices.orEmpty().map { it.name }.toSet() && dv == d.defaultVoiceName
    }

    /** 先把默认引擎连上;要重来的(设置回来、默认引擎换了)先重来。拿着锁调;返回这次是不是刚重来过 */
    private suspend fun ensureLocked(app: Context): Boolean {
        if (!busy) {
            val def = defaultPkg?.let { bound[it]?.tts }
            val nowDefault = def?.let { try { it.defaultEngine } catch (_: Exception) { null } }
            val changed = nowDefault != null && nowDefault != defaultPkg
            if (rescanPending || changed) {
                Logger.i(TAG, "引擎和语音全部重来(${if (changed) "默认引擎换了" else "从语音设置回来、装了语音或对话开始"})")
                resetLocked()
            }
        }
        val now = System.currentTimeMillis()
        if (defaultPkg?.let { bound[it] } != null && startedAt != 0L) return false
        if (startedAt != 0L && now - startedAt < RETRY_FAILED_MS) return false
        startedAt = now
        val t = bind(app, null) ?: run { defaultPkg?.let { failedAt[it] = now }; return true }
        infos = try { t.engines } catch (_: Exception) { emptyList() }
        var def = try { t.defaultEngine } catch (_: Exception) { null }
        // 设置里的默认引擎没装:系统连的是排第一的那个
        if (def == null || (infos.isNotEmpty() && infos.none { it.name == def })) def = infos.firstOrNull()?.name ?: def ?: "default"
        defaultPkg = def
        bound.remove(def)?.let { old -> if (old.tts !== t) try { old.tts.shutdown() } catch (_: Exception) {} }
        bound[def] = Bound(t, now)
        failedAt.remove(def)
        Logger.i(TAG, "默认语音引擎 $def;手机上 ${infos.size} 个引擎:${infos.joinToString { it.name }}")
        scanLocked(app, def)
        return true
    }

    private fun resetLocked() {
        for (b in bound.values) try { b.tts.shutdown() } catch (_: Exception) {}
        bound.clear(); failedAt.clear(); scanned.clear(); scannedAt.clear(); choices.clear(); missAt.clear()
        rejectedVoices.clear(); langAnswers.clear()
        infos = emptyList(); startedAt = 0L; lastScan = emptyList()
        rescanPending = false
    }

    /** 连上 [pkg](没连着的话)、把它的语音抄下来 */
    private suspend fun scanLocked(app: Context, pkg: String) {
        val now = System.currentTimeMillis()
        val t = bound[pkg]?.tts ?: run {
            failedAt[pkg]?.let { if (now - it < RETRY_FAILED_MS) return }
            val nt = bind(app, pkg) ?: run { failedAt[pkg] = now; return }
            bound[pkg] = Bound(nt, now)
            scheduleTrim()
            nt
        }
        val voices = try { t.voices?.toList() } catch (e: Exception) { Logger.w(TAG, "$pkg 列语音出错: ${e.javaClass.simpleName}"); null }
        val dv = try { t.defaultVoice } catch (_: Exception) { null }
        val label = infos.firstOrNull { it.name == pkg }?.label ?: pkg
        val e = VoicePicker.Engine(
            pkg = pkg, label = label, isDefault = pkg == defaultPkg,
            voices = voices?.map(::info), defaultVoiceName = dv?.name,
            cannotReachNetwork = !hasInternet(app, pkg),
            legacy = { lang -> legacyProbe(t, lang) },
        )
        scanned[pkg] = e
        scannedAt[pkg] = now
        langAnswers[pkg] = listOf(Locale("zh", "CN"), Locale("en", "US")).joinToString(" ") { l ->
            "${l.toLanguageTag()}=${try { t.isLanguageAvailable(l) } catch (_: Exception) { "出错" }}"
        }
        lastScan = scanned.values.toList()
        // 记着的选择:这个引擎的语音变了(装了、删了语音包),用它的选择重新挑
        val names = e.voices.orEmpty().map { it.name }.toSet()
        choices.entries.removeAll { it.value.engine == pkg && it.value.voice.name !in names }
        val offline = e.voices.orEmpty().count { VoicePicker.usable(e, it) }
        Logger.i(TAG, "$pkg:语音 ${voices?.size ?: "没列"} 个,能用的离线 $offline 个" +
            (if (e.frameworkList) ",语音表是系统替它造的" else "") + (if (e.cannotReachNetwork) ",没有联网权限" else ""))
    }

    /** 这个引擎的应用有没有联网权限(没有的话,系统替它标的"不用联网"可以信) */
    private fun hasInternet(app: Context, pkg: String): Boolean = try {
        app.packageManager.checkPermission(Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) { true }

    /** 还没看过的引擎都看一遍;[stale]:看过、但没连着、记下的表又旧了的也重看 */
    private suspend fun scanRestLocked(app: Context, stale: Boolean) {
        val now = System.currentTimeMillis()
        for (e in infos) {
            val seen = scannedAt[e.name]
            if (seen == null || (stale && bound[e.name] == null && now - seen > STALE_SCAN_MS)) scanLocked(app, e.name)
        }
    }

    /** 连着的引擎重新列一遍语音(不重连;有的引擎装了语音包就列得出来) */
    private suspend fun refreshBoundLocked(app: Context) { for (pkg in bound.keys.toList()) scanLocked(app, pkg) }

    fun info(v: Voice): VoicePicker.VoiceInfo {
        val f = v.features ?: emptySet()
        return VoicePicker.VoiceInfo(
            name = v.name ?: "",
            language = v.locale?.language.orEmpty(),
            country = v.locale?.country.orEmpty(),
            script = v.locale?.script.orEmpty(),
            variant = v.locale?.variant.orEmpty(),
            quality = v.quality,
            latency = v.latency,
            networkRequired = v.isNetworkConnectionRequired,
            notInstalled = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in f,
            features = f.toSet(),
            handle = v,
        )
    }

    /**
     * 老引擎(列不出语音)对一种语言的回答,只给诊断看(这种引擎 Android 5 起 setLanguage 设不上)。
     * 先找明说本机合成的 locale;说要联网 / 没装的跳过;都说不清就给第一个有的。
     */
    @Suppress("DEPRECATION")
    private fun legacyProbe(t: TextToSpeech, lang: String): VoicePicker.LegacyLang? {
        var unsure: VoicePicker.LegacyLang? = null
        var refused: VoicePicker.LegacyLang? = null
        for (loc in LangCode.candidateLocales(lang)) {
            val r = try { t.isLanguageAvailable(loc) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
            if (r < TextToSpeech.LANG_AVAILABLE) continue
            val f = try { t.getFeatures(loc) } catch (_: Exception) { null }.orEmpty()
            when {
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in f -> if (refused == null) refused = VoicePicker.LegacyLang(loc, false)
                TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS in f -> return VoicePicker.LegacyLang(loc, true)
                TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS in f -> if (refused == null) refused = VoicePicker.LegacyLang(loc, false)
                else -> if (unsure == null) unsure = VoicePicker.LegacyLang(loc, null)
            }
        }
        return unsure ?: refused
    }

    // ---- 选语音 ----

    /** 这次不选的:起不来、一直出错的引擎(过 [RETRY_FAILED_MS] 再试),设上以后发现不能用的语音 */
    private fun excludedLocked(now: Long): Set<String> =
        failedAt.filterValues { now - it < RETRY_FAILED_MS }.keys + rejectedVoices

    /** 这种语言([lang])念的时候用哪个引擎的哪个语音;没有离线的 = null(找到了就记住) */
    suspend fun choose(app: Context, lang: String): VoicePicker.Choice? = lock.withLock {
        ensureLocked(app)
        val now = System.currentTimeMillis()
        val ex = excludedLocked(now)
        choices[lang]?.let { c ->
            if (c.engine !in ex && VoicePicker.voiceKey(c.engine, c.voice.name) !in ex) return@withLock c
            choices.remove(lang)
        }
        val missed = missAt[lang]
        if (missed != null && now - missed < MISS_RECHECK_MS) return@withLock null
        if (missed != null) refreshBoundLocked(app)
        var c = VoicePicker.choose(lang, scanned.values.toList(), excluded = ex)
        if (c == null) {
            // 默认引擎没有:看看别的引擎
            scanRestLocked(app, stale = missed != null)
            c = VoicePicker.choose(lang, scanned.values.toList(), excluded = excludedLocked(now))
        }
        if (c != null) {
            choices[lang] = c; missAt.remove(lang)
            Logger.i(TAG, "$lang 用 ${c.engine} 的 ${c.voice.name}(${c.voice.language}_${c.voice.country})")
        } else missAt[lang] = now
        c
    }

    /** 这个语音设上以后不能用(引擎不认、落到联网的语音上):这次不再选它,马上换下一个 */
    suspend fun rejectVoice(c: VoicePicker.Choice) = lock.withLock {
        rejectedVoices += VoicePicker.voiceKey(c.engine, c.voice.name)
        choices.entries.removeAll { it.value.engine == c.engine && it.value.voice.name == c.voice.name }
        missAt.clear()
        Logger.w(TAG, "${c.engine} 的 ${c.voice.name} 不能用,换别的")
    }

    /** 这个引擎连不上、一直出错:断开,[RETRY_FAILED_MS] 内不选它 */
    suspend fun failEngine(pkg: String) = lock.withLock { failEngineLocked(pkg) }

    private fun failEngineLocked(pkg: String) {
        val now = System.currentTimeMillis()
        failedAt[pkg] = now
        choices.entries.removeAll { it.value.engine == pkg }
        missAt.clear()
        bound.remove(pkg)?.let { try { it.tts.shutdown() } catch (_: Exception) {} }
        // 默认引擎:过一会儿再重连
        if (pkg == defaultPkg) startedAt = now
        Logger.w(TAG, "引擎 $pkg 用不了,${RETRY_FAILED_MS / 1000} 秒内换别的引擎")
    }

    /** 这种语言缺语音时该去哪个引擎装(拿最近一次的表,不连引擎;主线程上也能调) */
    fun installTarget(lang: String?): String? {
        val engines = lastScan
        if (lang == null) return defaultPkg ?: engines.firstOrNull()?.pkg
        return VoicePicker.installTarget(lang, engines) ?: defaultPkg
    }

    /** 忘掉"找不到"的记录:下次查的时候马上重查 */
    suspend fun forgetMisses() = lock.withLock { missAt.clear() }

    /**
     * 对话开始、回到设置页:连着的引擎重新列语音、记着的选择重新挑(不重连;别的应用里装的语音包广播收不到)。
     * 上一次全部重来已经很久([STALE_SCAN_MS])、又不在念:全部重来(有的引擎要重连才列出新装的语音)。
     */
    suspend fun refresh(app: Context, fullIfStale: Boolean) = lock.withLock {
        if (fullIfStale && !busy && startedAt != 0L && System.currentTimeMillis() - startedAt > STALE_SCAN_MS) rescanPending = true
        if (!ensureLocked(app)) refreshBoundLocked(app)
        choices.clear(); missAt.clear()
    }

    // ---- 念 ----

    /** 拿 [pkg] 引擎来念一句(没连着就连上);拿到算 [busy],念完调 [release]。连不上 = null(这个引擎这次不再选) */
    suspend fun engineFor(app: Context, pkg: String): TextToSpeech? = lock.withLock {
        val now = System.currentTimeMillis()
        val b = bound[pkg] ?: run {
            failedAt[pkg]?.let { if (now - it < RETRY_FAILED_MS) return@withLock null }
            val t = bind(app, pkg) ?: run { failEngineLocked(pkg); return@withLock null }
            if (pkg != defaultPkg) scheduleTrim()
            Bound(t, now).also { bound[pkg] = it }
        }
        b.lastUsed = now
        busy = true
        b.tts
    }

    fun release() { busy = false; scheduleTrim() }

    /** 这个引擎合成不了了(服务被系统杀了等):断开,下次重连 */
    suspend fun drop(pkg: String) = lock.withLock {
        bound.remove(pkg)?.let { try { it.tts.shutdown() } catch (_: Exception) {} }
        if (scanned[pkg]?.listsVoices == false) scanned.remove(pkg)
        if (pkg == defaultPkg) startedAt = 0L
        Logger.i(TAG, "断开 $pkg,下一句重连")
    }

    /** [apply] 的结果:能念;这个语音不能用(换别的,文字没交出去);引擎出错(多半是服务死了,重连再试) */
    enum class Outcome { OK, REFUSED, ENGINE_ERROR }

    /** [via]:怎么设上的(setVoice、setLanguage、之前设好的) */
    data class Applied(val outcome: Outcome, val via: String)

    /**
     * 把选好的语音设到引擎上。有的引擎不认 setVoice:退一步用这个语音自己的 locale(三星的是 eng_USA、zho_CHN 这样的)setLanguage。
     * 设完再看一眼引擎现在用的语音:要联网的、没装好的、查不到是哪个的(null),都不念,文字不交给引擎。
     * 同一个引擎实例上同一个语音设好、查过一次,以后不再设、不再查。
     */
    fun apply(t: TextToSpeech, c: VoicePicker.Choice): Applied {
        val b = bound[c.engine]?.takeIf { it.tts === t }
        val v = c.voice.handle as? Voice ?: return Applied(Outcome.REFUSED, "没有语音")
        if (b != null && b.applied == v.name) return Applied(Outcome.OK, "之前设好的")
        b?.applied = null
        var via = "setVoice"
        var ok = try { t.setVoice(v) == TextToSpeech.SUCCESS } catch (_: Exception) { false }
        if (!ok) {
            via = "setLanguage"
            ok = try { t.setLanguage(v.locale) >= TextToSpeech.LANG_AVAILABLE } catch (_: Exception) { false }
            Logger.i(TAG, "${c.engine} 不认 setVoice(${v.name}),改用 setLanguage(${v.locale}):${if (ok) "行" else "不行"}")
        }
        if (!ok) return Applied(if (engineDead(t)) Outcome.ENGINE_ERROR else Outcome.REFUSED, via)
        // 设完再看一眼:引擎现在用的语音要联网、没装好、或者查不到,就不念
        val cur = try { t.voice } catch (_: Exception) { null }
        if (cur == null) {
            if (engineDead(t)) return Applied(Outcome.ENGINE_ERROR, via)
            Logger.w(TAG, "${c.engine} 设完($via)查不到用的是哪个语音,这一句不念")
            return Applied(Outcome.REFUSED, via)
        }
        val ci = info(cur)
        val engine = lastScan.firstOrNull { it.pkg == c.engine }
        if (!ci.offline || (engine != null && !VoicePicker.usable(engine, ci))) {
            Logger.w(TAG, "${c.engine} 设完($via)用的是要联网 / 没装好 / 不能确定离线的语音 ${cur.name},这一句不念")
            return Applied(Outcome.REFUSED, via)
        }
        if (cur.name != v.name) Logger.i(TAG, "${c.engine} 设完($via)用的是 ${cur.name},也是离线的")
        b?.applied = v.name
        return Applied(Outcome.OK, via)
    }

    /** 引擎的服务断了:getVoices 只在连不上时返回 null(连着的引擎没有语音也是空表) */
    private fun engineDead(t: TextToSpeech): Boolean = try { t.voices == null } catch (_: Exception) { true }

    /** 立刻停:每个连着的引擎都叫停 */
    fun stopAll() { for (b in bound.values) try { b.tts.stop() } catch (_: Exception) {} }

    // ---- 断开不用的 ----

    private fun scheduleTrim() {
        trimJob?.cancel()
        trimJob = scope.launch {
            delay(IDLE_MS)
            lock.withLock { if (!busy) trimLocked(force = false) }
        }
    }

    /** 对话结束:不在念的话,别的引擎马上断开(默认引擎留着) */
    fun conversationEnded() {
        scope.launch { lock.withLock { if (!busy) trimLocked(force = true) } }
    }

    private fun trimLocked(force: Boolean) {
        val now = System.currentTimeMillis()
        for ((pkg, b) in bound.entries.toList()) {
            if (pkg == defaultPkg) continue
            if (!force && now - b.lastUsed < IDLE_MS) continue
            try { b.tts.shutdown() } catch (_: Exception) {}
            bound.remove(pkg)
            // 列得出语音的引擎:记下的表还能用;列不出的断开就忘掉
            if (scanned[pkg]?.listsVoices == false) { scanned.remove(pkg); scannedAt.remove(pkg); lastScan = scanned.values.toList() }
            Logger.d(TAG, "断开不用的引擎 $pkg")
        }
    }

    // ---- 装了语音包:重来 ----

    /** 引擎装好语音数据、装上 / 换掉 / 删掉一个应用(三星、小米的语音包是单独的应用)时,下次重来 */
    fun watchInstalls(app: Context) {
        if (receiverOn) return
        receiverOn = true
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                // 装上、换掉的是别的应用(比如应用商店更新了什么)不用管:只管语音引擎本身和它的语音包
                val pkg = i?.data?.schemeSpecificPart
                if (pkg != null && !voiceRelated(app, pkg)) return
                rescanPending = true
                Logger.d(TAG, "语音可能变了(${i?.action?.substringAfterLast('.')} ${pkg ?: ""}),下次重查")
            }
        }
        try {
            ContextCompat.registerReceiver(app, r, IntentFilter(TextToSpeech.Engine.ACTION_TTS_DATA_INSTALLED), ContextCompat.RECEIVER_EXPORTED)
            ContextCompat.registerReceiver(app, r, IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) { Logger.w(TAG, "听装语音的广播出错: ${e.javaClass.simpleName}") }
    }

    /** 这个应用和语音有关:是手机上的引擎、是某个引擎的语音包(com.samsung.SMT.lang_…),或者它自己就是一个语音引擎(刚装的) */
    private fun voiceRelated(app: Context, pkg: String): Boolean {
        val known = infos
        if (known.any { pkg == it.name || pkg.startsWith(it.name + ".") }) return true
        return try {
            app.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(pkg), 0).isNotEmpty()
        } catch (_: Exception) { false }
    }

    // ---- 设置页、诊断 ----

    /** 有离线语音的语言 → 引擎名字(设置页);[engines]:手机上的引擎数 */
    data class Summary(val engineOk: Boolean, val langs: List<Pair<String, String>>, val engines: Int)

    /** 设置页:每次回到这一页都重新列连着的引擎的语音、重新挑(用户可能在别处装了语音包) */
    suspend fun summary(app: Context): Summary = lock.withLock {
        if (!ensureLocked(app) && !busy) refreshBoundLocked(app)
        choices.clear(); missAt.clear()
        scanRestLocked(app, stale = true)
        val engines = scanned.values.toList()
        val langs = VoicePicker.offlineLangs(engines).map { (l, pkg) -> l to (engines.firstOrNull { it.pkg == pkg }?.label ?: pkg) }
        Summary(bound.isNotEmpty(), langs, infos.size)
    }

    /**
     * 语音诊断(设置页和 debug 动作 tts_voices):手机型号、每个引擎的版本、有没有联网权限、语音数、离线的语言、默认语音、
     * 语音的特性组合,每种常用语言会选哪个。[voicesUnder]:语音少于这么多的引擎把每个语音都列出来
     * (名字、引擎报的原样语言和地区、标记)。没有文字。
     */
    suspend fun diagnose(app: Context, voicesUnder: Int = 0): List<String> = lock.withLock {
        ensureLocked(app)
        scanRestLocked(app, stale = true)
        val out = ArrayList<String>()
        out += "手机 ${Build.MANUFACTURER} ${Build.MODEL},Android ${Build.VERSION.RELEASE}(SDK ${Build.VERSION.SDK_INT})"
        out += "默认引擎 ${defaultPkg ?: "无"};手机上 ${infos.size} 个引擎:${infos.joinToString { "${it.name}(${it.label})" }}"
        for (e in infos) {
            val ver = try { app.packageManager.getPackageInfo(e.name, 0).versionName } catch (_: Exception) { null } ?: "?"
            out += "${e.name}:版本 $ver;联网权限 ${if (hasInternet(app, e.name)) "有" else "没有"};${langAnswers[e.name]?.let { "isLanguageAvailable $it" } ?: ""}"
            val s = scanned[e.name]
            if (s == null) { out += "  起不来${failedAt[e.name]?.let { "(${(System.currentTimeMillis() - it) / 1000} 秒前)" } ?: ""}"; continue }
            val voices = s.voices.orEmpty()
            if (s.listsVoices) {
                val off = voices.filter { VoicePicker.usable(s, it) }
                val langs = off.map { it.parts.lang }.distinct().sorted()
                out += "  语音 ${voices.size} 个,能用的离线 ${off.size} 个(要联网 ${voices.count { it.needsNetwork }},没装好 ${voices.count { it.notInstalled }});" +
                    "系统造的表 ${if (s.frameworkList) "是" else "否"};默认语音 ${s.defaultVoiceName ?: "无"};离线语言 ${langs.joinToString(" ").ifEmpty { "无" }}"
                // 特性组合:查"特性里说联网"这条规矩会不会误伤(按出现次数排,最多 8 种)
                val combos = voices.groupBy { it.features.sorted().joinToString(",") + "|net=" + it.networkRequired }
                    .entries.sortedByDescending { it.value.size }.take(8)
                out += "  特性组合:" + combos.joinToString(";") { (k, v) -> "[${k.substringBefore('|')}] ${k.substringAfter('|')} ×${v.size}" }
                if (voices.size < voicesUnder) for (v in voices.sortedBy { it.name }) {
                    out += "  ${v.name} | ${v.language}_${v.country}${if (v.script.isNotEmpty()) "_" + v.script else ""}${if (v.variant.isNotEmpty()) "_" + v.variant else ""}" +
                        " → ${v.parts.lang}-${v.parts.region} | q=${v.quality} lat=${v.latency} net=${v.networkRequired} notInstalled=${v.notInstalled}" +
                        " 系统造=${v.frameworkMade} 能用=${VoicePicker.usable(s, v)} | ${v.features.sorted().joinToString(",")}"
                }
            } else {
                val probes = PROBE_LANGS.joinToString(" ") { l ->
                    val p = try { s.legacy(l) } catch (_: Exception) { null }
                    "$l=" + when { p == null -> "无"; p.offline == true -> "离线"; p.offline == false -> "联网/没装"; else -> "不清楚" }
                }
                out += "  没列出语音(不用:setLanguage 设不上),问到的:$probes"
            }
        }
        val now = System.currentTimeMillis()
        val ex = excludedLocked(now)
        if (ex.isNotEmpty()) out += "这次不选的:${ex.sorted().joinToString(" ")}"
        val engines = scanned.values.toList()
        for (l in PROBE_LANGS) {
            val c = VoicePicker.choose(l, engines, excluded = ex)
            out += if (c != null) "选 $l → ${c.engine} / ${c.voice.name}(${c.voice.language}_${c.voice.country})"
            else "选 $l → 没有离线的(装的话去 ${VoicePicker.installTarget(l, engines) ?: "无"})"
        }
        out
    }
}
