package com.jetzhu.aac

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.core.Logger
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.SttTester
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.firstOrNull
import com.jetzhu.aac.ui.screen.ConsentScreen
import com.jetzhu.aac.ui.screen.MainScaffold
import com.jetzhu.aac.ui.theme.AACTheme

class MainActivity : ComponentActivity() {
    // ①界面语言:用所选 locale 包 context(改语言后 recreate 生效)
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.jetzhu.aac.core.LocaleManager.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.i(TAG, "MainActivity onCreate")
        // 仅 debug build:接受 adb 通过 intent extra "aac_action" 触发 start/stop。
        // 触发后立即 finish,不显示 UI,锁屏状态下也不会唤屏。
        // 不少动作在 when 里直接 return true、没走到末尾的 finish():这里统一收掉,不然留下一个没画界面的空白页盖在 App 上
        // (2026-12-12 用户在 Pixel 上看到的白屏)。要留着 Activity 顶住进程的动作除外。
        if (handleDebugAction(intent)) {
            if (!isFinishing && intent?.getStringExtra(EXTRA_DEBUG_ACTION) !in KEEP_OPEN_ACTIONS) finish()
            return
        }
        // 只在第一次创建时看:进程被系统回收后恢复的 Activity 拿到的是当初那个 intent,不该再弹一次
        if (savedInstanceState == null) handleForgetRequest(intent)
        enableEdgeToEdge()
        setContent {
            AACTheme {
                var consented by remember {
                    mutableStateOf(ApiKeyStore.hasConsented(this@MainActivity))
                }
                if (consented) {
                    // 自动启动录音(只在 Activity 首次创建时尝试)
                    val ctx = applicationContext
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        if (ApiKeyStore.getAutoStartRecording(ctx)) {
                            tryAutoStartRecording(ctx)
                        }
                    }
                    MainScaffold()
                } else {
                    ConsentScreen(
                        onAccept = {
                            ApiKeyStore.setConsented(this@MainActivity, true)
                            consented = true
                        },
                        onDecline = {
                            finishAffinity() // 不同意 → 退出 App
                        },
                    )
                }
            }
        }
    }

    /** 跑完不关 Activity 的 debug 动作(跑很久、要 Activity 顶住进程的) */
    private val KEEP_OPEN_ACTIONS = setOf("benchmark_compare")

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 若 Activity 已存在(launchMode 配 singleTop 或 adb 传 FLAG_ACTIVITY_SINGLE_TOP)
        if (handleDebugAction(intent)) return
        handleForgetRequest(intent)
    }

    /**
     * 录音通知上的「忘掉…」:打开选择 / 确认的对话框(FGT-1)。通知上不直接删 —— 删了不能撤销,要先看清楚会删什么。
     * 用过就把这个 extra 拿掉:屏幕旋转、改语言重建 Activity 时不会再弹一次。
     */
    private fun handleForgetRequest(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_FORGET, false) != true) return
        intent.removeExtra(EXTRA_OPEN_FORGET)
        com.jetzhu.aac.ui.screen.ForgetUi.open()
    }

    /**
     * 处理 adb 触发的 debug 命令。命令形式:
     *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
     *     --es aac_action start
     *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
     *     --es aac_action stop
     *
     * 只在 debug build 启用,release 直接返回 false 不做事。
     *
     * @return 是否消费了 intent(true 表示已处理且 Activity 应 finish)
     */
    private fun handleDebugAction(intent: Intent?): Boolean {
        if (!BuildConfig.DEBUG) return false
        val action = intent?.getStringExtra(EXTRA_DEBUG_ACTION) ?: return false
        Logger.i(TAG, "处理 debug action: $action")
        when (action) {
            "start" -> RecordingController.start(applicationContext)
            "stop" -> RecordingController.stop(applicationContext)
            "test_google_provider" -> {
                SttTester.runGoogleProviderTest(applicationContext)
                return true
            }
            "test_sherpa_provider" -> {
                SttTester.runSherpaProviderTest(applicationContext)
                return true
            }
            "benchmark_compare" -> {
                // 多模型对比(TTS 受控测试集):RTF + CER/WER。跑 2-3 分钟,留 Activity 顶进程。
                com.jetzhu.aac.stt.SttBenchmark.run(applicationContext)
                return true
            }
            "set_primary_sherpa" -> {
                com.jetzhu.aac.query.ApiKeyStore.setPrimarySttModel(
                    applicationContext,
                    com.jetzhu.aac.query.ApiKeyStore.SttModel.SHERPA_ZH_EN
                )
                Logger.i(TAG, "主 STT 模型已切到 sherpa-onnx 流式中英 (ensureProvider 会自动重建)")
                return true
            }
            "set_primary_google" -> {
                com.jetzhu.aac.query.ApiKeyStore.setPrimarySttModel(
                    applicationContext,
                    com.jetzhu.aac.query.ApiKeyStore.SttModel.GOOGLE_ONDEVICE
                )
                Logger.i(TAG, "主 STT 模型已切到 Google 端侧 (ensureProvider 会自动重建)")
                return true
            }
            "probe_google_stt" -> {
                // Stage 0:Google 端侧 STT 可行性探针(可用性 + EXTRA_AUDIO_SOURCE 文件喂入)。
                // 异步 + 主线程回调,留 Activity 顶进程,看完日志手动返回。
                SttTester.runGoogleOnDeviceProbe(applicationContext)
                return true
            }
            "test_stt" -> {
                SttTester.runJfkTest(applicationContext)
                // 转写在协程里异步跑(~6s)。不能 finish — 否则 Activity 没了又没 FGS,
                // 进程 ~10s 后被 cgroup-freeze,推理卡死(见 [[android-bg-process-freeze]])。
                // 留空白 Activity 顶住进程,跟 test_qwen 同理。看完日志手动返回即可。
                return true
            }
            "test_stt_real" -> SttTester.runRealRecordingTest(applicationContext)
            "benchmark" -> SttTester.runModelBenchmark(applicationContext)
            "vad_poc" -> SttTester.runVadPoc(applicationContext)
            "opus_encode_test" -> SttTester.runOpusEncodeTest(applicationContext)
            "test_qwen" -> {
                SttTester.runQwenTest(applicationContext)
                // Qwen 测试要跑 1-2 分钟,不能 finish 否则进程被冻结。让 Activity UI 顶着进程。
                return true
            }
            "dump_overnight" -> {
                // dump 过去 N 小时的转写到 logcat 便于 hallucination 诊断
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val hours = intent.getIntExtra("hours", 8)
                    val cutoff = System.currentTimeMillis() - hours * 3600_000L
                    val db = com.jetzhu.aac.data.AacDatabase.get(applicationContext)
                    val segs = db.transcriptDao().observeRecentWithTime(limit = 1000)
                        .firstOrNull() ?: emptyList()
                    val recent = segs.filter { it.absoluteStartMs >= cutoff }
                    Logger.i(TAG, "=== overnight dump: 过去 ${hours}h, ${recent.size} 段 ===")
                    // 找重复 token-loop hallucination
                    val loopRegex = Regex("(.{2,8})\\1{3,}")
                    var loopCount = 0
                    for (s in recent) {
                        val loopHit = loopRegex.containsMatchIn(s.text)
                        if (loopHit) loopCount++
                        val flag = if (loopHit) " ⚠LOOP" else ""
                        Logger.i(TAG, "${s.absoluteStartMs} (${s.durationMs}ms ${s.language})$flag ${s.text.take(100)}")
                    }
                    Logger.i(TAG, "=== 含 token-loop 段: $loopCount / ${recent.size} ===")
                }
                return true
            }
            "test_device_cap" -> {
                val rec = com.jetzhu.aac.stt.DeviceCapability.recommendBySoc()
                val summary = com.jetzhu.aac.stt.DeviceCapability.deviceSummary()
                Logger.i(TAG, "设备摘要: $summary")
                Logger.i(TAG, "SOC 推荐: ${rec.model.label} | 原因: ${rec.reason}")
            }
            "test_benchmark" -> {
                // FGS 顶进程防 cgroup-freeze。Settings UI 路径不需要(Activity 前台),
                // debug action 必须显式启 Service 才不被冻
                RecordingController.start(applicationContext)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    Logger.i(TAG, "开始 Qwen benchmark...")
                    val r = com.jetzhu.aac.stt.QwenBenchmark.run(applicationContext)
                    Logger.i(TAG, "Benchmark 结果: ${r.describe()}")
                    RecordingController.stop(applicationContext)
                }
                return true
            }
            "download_qwen" -> {
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val ok = com.jetzhu.aac.stt.ModelDownloader.ensureQwen(applicationContext)
                    Logger.i(TAG, "Qwen 下载结果: $ok")
                }
                return true
            }
            "model_dl_probe" -> {
                // 只测各下载地址的速度,写日志,不下载(在国内的手机上看各地址的情况):
                //   bash scripts/dev.sh action model_dl_probe [--es model sherpa|punct|qwen]
                val id = intent.getStringExtra("model") ?: "sherpa"
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val rows = com.jetzhu.aac.stt.ModelDownloader.probeOnly(applicationContext, id)
                        Logger.i(TAG, "model_dl_probe $id: " + rows.joinToString(" | ") { "${it.id} ${it.state} ${it.bps ?: "-"}B/s" })
                    } catch (e: Exception) {
                        Logger.w(TAG, "model_dl_probe 出错: ${e.javaClass.simpleName}")
                    }
                }
                return true
            }
            "qwen_reprocess" -> {
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val r = com.jetzhu.aac.stt.QwenReprocessor(applicationContext).runOnce()
                    Logger.i(TAG, "Qwen 重转结果: $r")
                }
                return true
            }
            "records_search" -> {
                // 记录库检索自测(真机上验证 FTS 索引):
                //   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
                //     --es aac_action records_search --es q "预算" [--es mode any|loose]
                // 会先把转写段索引追到最新:转写很多时第一次要跑一会儿。
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val q = intent.getStringExtra("q").orEmpty()
                    val mode = when (intent.getStringExtra("mode")) {
                        "any" -> com.jetzhu.aac.records.SearchText.Mode.ANY
                        "loose" -> com.jetzhu.aac.records.SearchText.Mode.LOOSE
                        else -> com.jetzhu.aac.records.SearchText.Mode.ALL
                    }
                    try {
                        val store = com.jetzhu.aac.records.RecordStore.get(applicationContext)
                        val t = android.os.SystemClock.elapsedRealtime()
                        val hits = store.search(com.jetzhu.aac.records.SearchRequest(q, mode))
                        val ms = android.os.SystemClock.elapsedRealtime() - t
                        Logger.i(TAG, "records_search \"$q\" ($mode): ${hits.size} 条, ${ms}ms, ${store.stats()}")
                        for (h in hits) {
                            Logger.i(TAG, "  [${h.kind}] t=${h.timeMs} score=${"%.2f".format(h.score)} ${h.title.orEmpty()} ${h.text.take(80)}")
                        }
                    } catch (e: Exception) {
                        Logger.e(TAG, "records_search 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "llm_local" -> {
                // 自己的模型连通性自测(模拟器上宿主机是 10.0.2.2):
                //   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
                //     --es aac_action llm_local [--ei slot 2] [--es url http://10.0.2.2:8089 --es model test [--es key K]
                //       [--es url2 …] [--es url3 …] [--es link_file 文件名]] [--ez udp_off true]
                // 带 model 和(url 或直连码)时先保存到这一档(slot 1 或 2,默认 1);不带则用已保存的。
                // url2 / url3 = 同一个模型的其它地址(排在 url 后面,哪个通用哪个)。
                // link_file = 直连码所在的文件(在 App 自己的 files 目录下)。直连码是钥匙,不要放在命令行上:
                //   adb shell "run-as com.jetzhu.aac.debug sh -c 'cat > files/link.txt'" < 直连码文件
                // (--es link <直连码> 也认,只给一次性的测试码用。)key_file 同理:模型服务的 key 放在文件里。
                // udp_off = 跳过打洞、直接走中继(验证中继用;真机上没法让网络"不通 UDP")。进程结束前一直有效。
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val slot = if (intent.getIntExtra("slot", 1) == 2) {
                            ApiKeyStore.LlmProviderId.LOCAL_2
                        } else {
                            ApiKeyStore.LlmProviderId.LOCAL
                        }
                        val url = intent.getStringExtra("url")
                        val model = intent.getStringExtra("model")
                        // 只认 files 目录下的文件名(不带路径)
                        fun fromFile(extra: String): String? = intent.getStringExtra(extra)
                            ?.let { java.io.File(filesDir, java.io.File(it).name).takeIf { f -> f.isFile }?.readText()?.trim() }
                        val link = fromFile("link_file") ?: intent.getStringExtra("link")
                        val key = fromFile("key_file") ?: intent.getStringExtra("key")
                        if (model != null && (url != null || link != null)) {
                            val more = listOfNotNull(intent.getStringExtra("url2"), intent.getStringExtra("url3"))
                            ApiKeyStore.setLocalLlm(
                                applicationContext, url.orEmpty(), model, key, slot, more, link,
                            )
                        }
                        val cfg = ApiKeyStore.getLocalLlm(applicationContext, slot)
                        if (cfg == null) {
                            Logger.w(TAG, "llm_local: $slot 没有配置(需要 model,以及 url 或直连码)")
                            return@launch
                        }
                        val parsed = cfg.addresses.map { com.jetzhu.aac.query.LocalLlmEndpoint.parse(it) }
                        // 直连码不进日志,只写碰头点的主机名
                        val linkInfo = when {
                            cfg.linkCode == null -> "无"
                            else -> com.jetzhu.aac.link.LinkCode.parse(cfg.linkCode)?.let {
                                "有(碰头点 ${it.mailboxHost},STUN 公共的 ${it.stun.size} 个、自己的 ${it.stunOwn.size} 个," +
                                    "邀请码 ${if (it.invite != null) "有" else "无"})"
                            } ?: "认不出"
                        }
                        if (intent.hasExtra("udp_off")) {
                            val off = intent.getBooleanExtra("udp_off", false)
                            com.jetzhu.aac.link.DirectLinks.debugSkipUdp(applicationContext, off)
                            Logger.i(TAG, "llm_local 调试开关:跳过打洞 = $off")
                        }
                        Logger.i(
                            TAG,
                            "llm_local $slot 地址: $parsed model=${cfg.model} key=${if (cfg.apiKey != null) "有" else "无"} 直连码=$linkInfo",
                        )
                        // 和真正调用同一条路:先确认连得上(有时限),再调用
                        val provider = com.jetzhu.aac.query.LocalLlmProvider.from(
                            applicationContext, cfg, interactive = true,
                            wakeTailscale = ApiKeyStore.getTailscaleWake(applicationContext),
                        )
                        if (provider == null) {
                            Logger.w(TAG, "llm_local: 地址和直连码都不可用")
                            return@launch
                        }
                        var t0 = System.currentTimeMillis()
                        val direct = provider.ask("你是连通性测试。", "请用一个字回复:好")
                        val used = when {
                            provider.usedRelay -> "中继"
                            provider.usedLink -> "直连"
                            else -> provider.usedAddress
                        }
                        Logger.i(TAG, "llm_local $slot 单独调用(${System.currentTimeMillis() - t0} ms,走 $used): $direct")
                        Logger.i(TAG, "llm_local 链: ${ApiKeyStore.getLlmChain(applicationContext)}")
                        t0 = System.currentTimeMillis()
                        val routed = com.jetzhu.aac.query.LlmRouter.ask(applicationContext, "你是连通性测试。", "请用一个字回复:好", tag = com.jetzhu.aac.query.CallTag(com.jetzhu.aac.query.CallTag.TEST))
                        Logger.i(TAG, "llm_local 经路由(${System.currentTimeMillis() - t0} ms): $routed")
                        // 设备码:问前门"我是谁"(只写电脑和成员的名字,不写钥匙)
                        com.jetzhu.aac.link.LinkCode.parse(cfg.linkCode)?.takeIf { it.version == 2 }?.let { code ->
                            val who = com.jetzhu.aac.query.Whoami.overLink(applicationContext, code)
                            Logger.i(TAG, "llm_local whoami: " + (who?.let { "电脑「${it.computer}」成员「${it.person}」设备「${it.device}」旧钥匙=${it.legacyKey}" } ?: "没认出"))
                        }
                    } catch (e: Exception) {
                        Logger.e(TAG, "llm_local 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "tailscale_wake" -> {
                // 叫醒 Tailscale 的自测(不带参数只看现状;带 host/port 则走一遍完整流程):
                //   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
                //     --es aac_action tailscale_wake [--es host 100.64.0.1 --ei port 11434]
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val ts = com.jetzhu.aac.tailscale.TailscaleWake
                        Logger.i(TAG, "tailscale_wake 现状: ${ts.describe(applicationContext)}")
                        val host = intent.getStringExtra("host")
                        if (host != null) {
                            val port = intent.getIntExtra("port", 80)
                            val outcome = ts.recover(applicationContext, host, port, interactive = true)
                            Logger.i(TAG, "tailscale_wake $host:$port → $outcome")
                        }
                    } catch (e: Exception) {
                        Logger.e(TAG, "tailscale_wake 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "retention_status" -> {
                // 保留与清理的现状和预演(只统计,不删任何东西)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val s = com.jetzhu.aac.records.RetentionRunner.status(applicationContext)
                        Logger.i(TAG, "retention_status 策略: ${s.policy}")
                        Logger.i(TAG, "retention_status 音频: ${s.audio} 预演: ${s.audioPreview}")
                        Logger.i(TAG, "retention_status 文字: ${s.text} 已清到: ${s.textPrunedThroughMs}")
                    } catch (e: Exception) {
                        Logger.e(TAG, "retention_status 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "notes_seed", "notes_plan", "notes_run", "notes_remote" -> {
                // 笔记(构建顺序第 2 步)的自测。日志里只有数量和状态,没有转写和笔记的内容。
                //   --es aac_action notes_seed                      在模拟器上造一天的转写(真手机上不做任何事)
                //   --es aac_action notes_plan [--es day 2026-12-09]  看这一天:几段、什么状态、几条笔记
                //   --es aac_action notes_run  [--es day …]           等同于在笔记页点「现在写」
                //   --es aac_action notes_remote --es allow on|off    「允许云端模型写笔记」开关(NOTE-13)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val app = applicationContext
                        val day = intent.getStringExtra("day")?.takeIf { com.jetzhu.aac.records.DayClock.isValid(it) }
                            ?: com.jetzhu.aac.records.DayClock.dayKey(System.currentTimeMillis(), java.time.ZoneId.systemDefault())
                        when (action) {
                            "notes_seed" -> Logger.i(TAG, "notes_seed: ${com.jetzhu.aac.notes.NotesDebug.seed(app)}")
                            "notes_remote" -> {
                                intent.getStringExtra("allow")?.let { ApiKeyStore.setNotesRemoteAllowed(app, it == "on") }
                                Logger.i(TAG, "notes_remote: 允许云端模型写笔记 = ${ApiKeyStore.isNotesRemoteAllowed(app)}")
                            }
                            "notes_run" -> {
                                val t = android.os.SystemClock.elapsedRealtime()
                                val report = com.jetzhu.aac.notes.NotesRunner.runDay(app, day)
                                Logger.i(TAG, "notes_run $day (${android.os.SystemClock.elapsedRealtime() - t} ms): ${report ?: "正在跑别的一轮"}")
                            }
                        }
                        Logger.i(TAG, "notes_plan: ${com.jetzhu.aac.notes.NotesDebug.describe(app, day)}")
                    } catch (e: Exception) {
                        Logger.e(TAG, "$action 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "forget_status", "forget_preview", "forget_span", "forget_ui", "erase_phone" -> {
                // 忘掉一段(FGT-1)和抹掉手机上的记录(HH-12)的自测。日志里只有数量,没有内容。
                //   --es aac_action forget_status                           现状:各有多少、忘掉过几段、磁盘上的文件
                //   --es aac_action forget_preview --ei from_min 60 --ei to_min 30   看 60 分钟前到 30 分钟前会删多少(不删)
                //   --es aac_action forget_span    --ei from_min 60 [--ei to_min 30] 真的忘掉;不给 to_min = 到现在为止。只在模拟器上做
                //                                  (也可以直接给时间:--el start_ms … --el end_ms …;
                //                                   --ez no_cut true = 不给正在录的那一片收尾,验证它落盘时不留音频)
                //   --es aac_action forget_ui                               打开「忘掉一段」的对话框(和点通知上的按钮一样)
                //   --es aac_action erase_phone                             真的抹掉手机上的全部记录。只在模拟器上做
                if (action == "forget_ui") {
                    intent.removeExtra(EXTRA_DEBUG_ACTION)
                    com.jetzhu.aac.ui.screen.ForgetUi.open()
                    return false   // 不算"消费":界面要照常显示出来
                }
                val now = System.currentTimeMillis()
                val fromMin = intent.getIntExtra("from_min", -1)
                val toMin = intent.getIntExtra("to_min", -1)
                val startMs = if (fromMin >= 0) now - fromMin * 60_000L else intent.getLongExtra("start_ms", -1L)
                val endMs = when {
                    toMin >= 0 -> now - toMin * 60_000L
                    intent.hasExtra("end_ms") -> intent.getLongExtra("end_ms", -1L)
                    else -> Long.MAX_VALUE
                }
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val app = applicationContext
                        val debug = com.jetzhu.aac.records.ForgetDebug
                        when (action) {
                            "forget_preview" ->
                                if (startMs < 0) Logger.w(TAG, "forget_preview: 要给 from_min 或 start_ms")
                                else Logger.i(TAG, "forget_preview: ${debug.preview(app, startMs, endMs)}")
                            "forget_span" ->
                                if (startMs < 0) Logger.w(TAG, "forget_span: 要给 from_min 或 start_ms")
                                else Logger.i(TAG, "forget_span: ${debug.forget(app, startMs, endMs, settle = !intent.getBooleanExtra("no_cut", false))}")
                            "erase_phone" -> Logger.i(TAG, "erase_phone: ${debug.erase(app)}")
                        }
                        Logger.i(TAG, "forget_status: ${debug.status(app)}")
                    } catch (e: Exception) {
                        Logger.e(TAG, "$action 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "companion_pair" -> {
                // 只在模拟器上:PIN 配对局域网里的电脑(真机上会顶掉已有的配对,要人在设置里自己做)
                //   --es host 127.0.0.1 --ei port 8766 --es pin 123456(配合 adb reverse)
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) {
                    Logger.w(TAG, "companion_pair: 不是模拟器,什么都没做")
                } else {
                    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                    kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val r = com.jetzhu.aac.companion.CompanionClient.pair(
                            intent.getStringExtra("host") ?: "10.0.2.2", intent.getIntExtra("port", 8765), intent.getStringExtra("pin").orEmpty(),
                        )
                        if (r is com.jetzhu.aac.core.AacResult.Success) ApiKeyStore.setCompanion(applicationContext, r.value)
                        Logger.i(TAG, "companion_pair: " + if (r is com.jetzhu.aac.core.AacResult.Success) "配上了「${r.value.name}」" else "没配上:$r")
                    }
                }
            }
            "consent_accept" -> {
                // 只在模拟器上:替测试点「同意」(真机上要人自己读、自己点)
                if (com.jetzhu.aac.notes.NotesDebug.isEmulator()) {
                    ApiKeyStore.setConsented(applicationContext, true)
                    Logger.i(TAG, "consent_accept: 模拟器上记为已同意第 ${ApiKeyStore.CONSENT_VERSION} 版")
                    recreate()
                } else {
                    Logger.w(TAG, "consent_accept: 不是模拟器,什么都没做")
                }
            }
            "sync_now" -> {
                // 同步自测:立即同步一次(不看触发时机),日志里只有数量
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val r = com.jetzhu.aac.sync.SyncRunner.runNow(applicationContext)
                    val st = com.jetzhu.aac.sync.SyncRunner.status(applicationContext)
                    Logger.i(TAG, "sync_now: ${r ?: "没同步(${st.lastResult})"};还没交的:采集 ${st.pendingCaptures}、音频 ${st.pendingAudio}、笔记 ${st.pendingNotes};电脑「${st.computer}」成员「${st.person}」")
                }
            }
            "sync_auto" -> {
                // 自动同步那条路(按现在的网络决定交什么;不等 15 分钟):--ez text_mobile true|false 先改设置
                if (intent.hasExtra("text_mobile")) ApiKeyStore.setSyncTextOnMobile(applicationContext, intent.getBooleanExtra("text_mobile", false))
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val net = com.jetzhu.aac.sync.SyncPolicy.current(applicationContext)
                    val r = com.jetzhu.aac.sync.SyncRunner.runNow(applicationContext)
                    val st = com.jetzhu.aac.sync.SyncRunner.status(applicationContext)
                    Logger.i(TAG, "sync_auto: 网络=$net 用移动数据交文字=${st.textOnMobile}; ${r ?: "没同步(${st.lastResult})"};" +
                        "路=${st.lastRoute};还没交的:采集 ${st.pendingCaptures}、音频 ${st.pendingAudio}(约 ${st.pendingAudioBytes / 1024} KB)、笔记 ${st.pendingNotes}")
                }
            }
            "sync_debug" -> {
                // 只在模拟器上:--el budget N 一轮音频上限(0 = 200 MB);--el charging_again_ms M 插电任务隔多久再跑(0 = 15 分钟)
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) {
                    Logger.w(TAG, "sync_debug: 只在模拟器上")
                } else {
                    val e = getSharedPreferences("sync_debug", MODE_PRIVATE).edit()
                    if (intent.hasExtra("budget")) e.putLong("audio_budget", intent.getLongExtra("budget", 0L))
                    if (intent.hasExtra("charging_again_ms")) e.putLong("charging_again_ms", intent.getLongExtra("charging_again_ms", 0L))
                    e.apply()
                    Logger.i(TAG, "sync_debug: 改好了")
                }
            }
            "computer_add" -> {
                // 只在模拟器上:认一台电脑。设备码是钥匙,放在 App 自己的 files 目录下的文件里(--es code_file 文件名),读完删掉
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) {
                    Logger.w(TAG, "computer_add: 不是模拟器,什么都没做(真机上在设置 →「我的电脑」里扫码)")
                } else {
                    val f = intent.getStringExtra("code_file")?.let { java.io.File(filesDir, java.io.File(it).name) }
                    val code = f?.takeIf { it.isFile }?.readText()?.trim()
                    f?.delete()
                    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                    kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        if (code == null) { Logger.w(TAG, "computer_add: 要给 --es code_file <files 目录下的文件名>"); return@launch }
                        when (val r = com.jetzhu.aac.sync.SyncRunner.checkComputer(applicationContext, code)) {
                            is com.jetzhu.aac.sync.ComputerCheck.Ok -> {
                                com.jetzhu.aac.sync.SyncRunner.saveComputer(applicationContext, code, r)
                                Logger.i(TAG, "computer_add: 认下了「${r.computer}」,算在「${r.person}」名下")
                            }
                            else -> Logger.w(TAG, "computer_add: 没认成:$r")
                        }
                    }
                }
            }
            "clip_play" -> {
                // 点出处听原声的自测:放某一刻前后的录音。--el at_ms <epoch ms> 或 --ei ago_s <几秒前>
                val at = intent.getLongExtra("at_ms", 0L).takeIf { it > 0 }
                    ?: (System.currentTimeMillis() - intent.getIntExtra("ago_s", 30) * 1000L)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val has = com.jetzhu.aac.audio.ClipPlayer.available(applicationContext, at)
                    val ok = has && com.jetzhu.aac.audio.ClipPlayer.play(applicationContext, at)
                    Logger.i(TAG, "clip_play: 音频在=$has, 开始播放=$ok")
                }
                return true
            }
            "capture_stats" -> {
                // 采集各路的帧数(C0,只读,只有数字):--ez reset true 先清零
                if (intent.getBooleanExtra("reset", false)) com.jetzhu.aac.audio.CaptureStats.reset()
                Logger.i(TAG, "capture_stats: ${com.jetzhu.aac.audio.CaptureStats.snapshot()}, 排着的测试声音 ${com.jetzhu.aac.audio.InjectedAudio.pending()} 个样本")
                return true
            }
            "conv_start" -> {
                // 开始说话对话(和页面上的按钮同一条路;麦克风权限要已经有了)
                val ok = com.jetzhu.aac.converse.ConversationController.start(applicationContext)
                Logger.i(TAG, "conv_start: 开始了=$ok, 状态=${com.jetzhu.aac.converse.ConversationController.state.value.javaClass.simpleName}")
                return true
            }
            "conv_say" -> {
                // 模拟器上:模拟有人对着手机说话,测对话的轮流、发问、结束(模拟器的识别器跟不上实时,真的声音测不了)。真机上什么都不做。
                //   第一次调用起一个 100 毫秒一帧的循环,接管给对话的那一路(真的识别那一路不再往对话推);
                //   --es text <话,空格写成 _>  --ei ms <说多久,默认 2000>:排上一句,轮到时按节奏推"有人声"和在途文字,说完推"没人声"
                //   --ez off true:停掉模拟
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) { Logger.w(TAG, "conv_say: 只在模拟器上"); return true }
                val feed = com.jetzhu.aac.audio.ConversationFeed
                //   --ez phones true|false:当作戴着耳机(测 C8)
                if (intent.hasExtra("phones")) {
                    com.jetzhu.aac.converse.OutputRoute.debugForcePhones = intent.getBooleanExtra("phones", false)
                    Logger.i(TAG, "conv_say: 当作戴耳机 ${com.jetzhu.aac.converse.OutputRoute.debugForcePhones}"); return true
                }
                //   --ez echo true|false:回声消除开关(下一次对话起)
                if (intent.hasExtra("echo")) {
                    com.jetzhu.aac.query.ApiKeyStore.setConvEchoCancel(this, intent.getBooleanExtra("echo", false))
                    Logger.i(TAG, "conv_say: 回声消除 ${com.jetzhu.aac.query.ApiKeyStore.isConvEchoCancel(this)}"); return true
                }
                if (intent.getBooleanExtra("off", false)) {
                    sayJob?.cancel(); sayJob = null; feed.simulating = false; feed.simulatedFlush = null
                    Logger.i(TAG, "conv_say: 不模拟了"); return true
                }
                intent.getStringExtra("text")?.let { sayQueue.add(it.replace('_', ' ') to intent.getIntExtra("ms", 2000).toLong()) }
                feed.simulating = true
                if (sayJob?.isActive != true) sayJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    var said: String? = null   // 说完了、还没定稿的那句
                    feed.simulatedFlush = {
                        val s = said
                        said = null
                        if (s != null) feed.listener?.onSentence(s, System.currentTimeMillis() - 2000, System.currentTimeMillis())
                        if (s != null) feed.hotWord?.onSentence(s, System.currentTimeMillis() - 2000, System.currentTimeMillis())
                        true
                    }
                    while (true) {
                        val next = sayQueue.pollFirst()
                        if (next == null) {
                            feed.listener?.onVoice(false, System.currentTimeMillis())
                            kotlinx.coroutines.delay(100)
                            continue
                        }
                        val (text, ms) = next
                        val frames = (ms / 100).toInt().coerceAtLeast(1)
                        Logger.i(TAG, "conv_say: 开始说(${ms} ms)")
                        for (i in 1..frames) {
                            feed.listener?.onInterim(text.take((text.length * i + frames - 1) / frames))
                            feed.hotWord?.onInterim(text.take((text.length * i + frames - 1) / frames))
                            feed.listener?.onVoice(true, System.currentTimeMillis())
                            kotlinx.coroutines.delay(100)
                        }
                        said = text
                        // 没在对话:没人来定稿,说完过一会儿自己定稿(给唤醒词看完整的一句)
                        if (feed.listener == null) { kotlinx.coroutines.delay(600); feed.simulatedFlush?.invoke() }
                    }
                }
                Logger.i(TAG, "conv_say: 模拟中,排着 ${sayQueue.size} 句")
                return true
            }
            "tts_say" -> {
                // 真手机也能用:让这台手机用自己的语音把一句话念出来(两台手机对测:一台问,另一台在对话里听)。
                //   --es text <话,空格写成 _>;--ez stop true:立刻停。日志里只有字数,没有文字。
                if (intent.getBooleanExtra("stop", false)) { com.jetzhu.aac.converse.SpeechOut.stop(); Logger.i(TAG, "tts_say: 停"); return true }
                val text = intent.getStringExtra("text")?.replace('_', ' ')?.trim().orEmpty()
                if (text.isEmpty()) { Logger.w(TAG, "tts_say: 没给 text"); return true }
                com.jetzhu.aac.converse.SpeechOut.sayAll(applicationContext, text)
                Logger.i(TAG, "tts_say: 排上 ${text.length} 个字")
                return true
            }
            "tts_voices" -> {
                // 真手机也能用(语音诊断):每个语音引擎有多少语音、哪些离线、默认语音;语音少于 60 个的引擎把每个语音都列出来
                //   (名字、引擎报的原样语言和地区、标记);再列每种常用语言(zh en yue ja ko es fr de)会选哪个引擎的哪个语音。没有文字。
                val app = applicationContext
                //   --ez test true:再用中文、英文各试念一句 App 自带的话(合成到临时文件,不播),报 setVoice 认不认、格式、有没有块、多久出第一块。
                val test = intent.getBooleanExtra("test", false)
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    for (line in com.jetzhu.aac.converse.SpeechOut.diagnose(app, voicesUnder = 60)) Logger.i(TAG, "tts_voices: $line")
                    if (test) for (l in listOf("zh", "en")) Logger.i(TAG, "tts_voices: ${com.jetzhu.aac.converse.SpeechOut.testRead(app, l)}")
                    Logger.i(TAG, "tts_voices: 完")
                }
                return true
            }
            "tts_file" -> {
                // 真手机也能用:用这台手机的离线语音把一句话合成成 files/<name>(WAV),给另一台没有离线语音的手机拿去放(两台手机对测)。
                //   --es text <话,空格写成 _>  --es name <文件名,默认 tts_test.wav>。日志里只有字数和大小。
                val text = intent.getStringExtra("text")?.replace('_', ' ')?.trim().orEmpty()
                val name = java.io.File(intent.getStringExtra("name") ?: "tts_test.wav").name
                if (text.isEmpty()) { Logger.w(TAG, "tts_file: 没给 text"); return true }
                val app = applicationContext
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    // 和念回答同一条路(同一个选法、同一个引擎实例、同样的设语音和检查)
                    val out = java.io.File(app.filesDir, name)
                    val ok = com.jetzhu.aac.converse.SpeechOut.synthToFile(app, text, out)
                    Logger.i(TAG, "tts_file: ${if (ok) "好了" else "没合成出来"},${text.length} 个字,${out.length()} 字节")
                }
                return true
            }
            "play_wav" -> {
                // 真手机也能用:从喇叭放 files/<wav>(两台手机对测:这台放,另一台在对话里听)。不给 wav = App 自带的 test/jfk.wav。
                //   音量用系统的媒体音量,这里不改。日志里只有时长。
                val name = intent.getStringExtra("wav")?.let { java.io.File(it).name }
                val mp = android.media.MediaPlayer()
                try {
                    mp.setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    if (name != null) mp.setDataSource(java.io.File(filesDir, name).absolutePath)
                    else assets.openFd("test/jfk.wav").use { mp.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                    mp.setOnCompletionListener { Logger.i(TAG, "play_wav: 放完了"); it.release() }
                    mp.prepare()
                    mp.start()
                    Logger.i(TAG, "play_wav: 开始放(${mp.duration} ms)")
                } catch (e: Exception) {
                    Logger.w(TAG, "play_wav: 放不了 ${e.javaClass.simpleName}"); mp.release()
                }
                return true
            }
            "stt_file" -> {
                // 真手机也能用:把 files/<wav> 按 100 毫秒一块喂给一个新的流式识别会话(和实时转写同一个模型、同样的喂法),
                // 看句首有没有丢字。--ei lead_ms 前面先喂多少毫秒静音(默认 0;给 3000 就是"安静了一会儿、识别器已经切过一次句"再开口);
                // --ef gain 放大倍数(默认 1)。只给测试用的声音用:认出来的字写进日志。
                val name = intent.getStringExtra("wav")?.let { java.io.File(it).name }
                if (name == null) { Logger.w(TAG, "stt_file: 没给 wav"); return true }
                val lead = intent.getIntExtra("lead_ms", 0)
                val gain = intent.getFloatExtra("gain", 1f)
                val app = applicationContext
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                    val parsed = com.jetzhu.aac.stt.SttBenchmark.parseWav(java.io.File(app.filesDir, name))
                    if (parsed == null) { Logger.w(TAG, "stt_file: 读不了 $name"); return@launch }
                    val pcm = com.jetzhu.aac.stt.SttBenchmark.resampleTo16k(parsed.first, parsed.second).let { p -> FloatArray(p.size) { (p[it] * gain).coerceIn(-1f, 1f) } }
                    // 前一秒每 100 毫秒的音量(dBFS),和录下来的比句首有没有被压低
                    val rms = (0 until minOf(10, pcm.size / 1600)).joinToString(" ") { i ->
                        var s = 0.0; for (j in i * 1600 until (i + 1) * 1600) s += pcm[j] * pcm[j]
                        "%.0f".format(10 * kotlin.math.log10(s / 1600 + 1e-12))
                    }
                    Logger.i(TAG, "stt_file 测试:$name ${pcm.size / 16} ms,前面静音 $lead ms,放大 $gain;前一秒 dBFS: $rms")
                    val dir = com.jetzhu.aac.stt.ModelDownloader.sherpaDir(app)
                    // --ez beam true:modified_beam_search;--es hw "<片段,空格写成 _,行之间用 |>":热词;--ef hw_score(默认 1.5)
                    val beam = intent.getBooleanExtra("beam", false)
                    val hw = intent.getStringExtra("hw")?.replace('_', ' ')?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                    val hwFile = if (hw.isEmpty()) "" else java.io.File(app.cacheDir, "stt_file_hotwords.txt").also { it.writeText(hw.joinToString("\n") + "\n") }.absolutePath
                    val hwScore = intent.getFloatExtra("hw_score", 1.5f)
                    Logger.i(TAG, "stt_file 测试:解码 ${if (beam || hw.isNotEmpty()) "modified_beam_search" else "greedy_search"},热词 ${hw.size} 个,分 $hwScore")
                    // --es vocab <files 里的 bpe.vocab>:热词就能写成普通文字(如 EA_VISION)
                    val vocab = intent.getStringExtra("vocab")?.let { java.io.File(app.filesDir, java.io.File(it).name) }?.takeIf { it.exists() }?.absolutePath ?: ""
                    // --ez quiet true:不写认出的字,只写有没有出现热词、字数(拿真实录音测误触发时用)
                    val quiet = intent.getBooleanExtra("quiet", false)
                    // 标点模型:和实时转写一样(RecordingService 有就用),在途的字才和实时一样长、定稿才和实时一样等下一句;--ez punct false 不用
                    val punctPath = if (intent.getBooleanExtra("punct", true)) com.jetzhu.aac.stt.ModelDownloader.punctModelFile(app) else null
                    val provider = com.jetzhu.aac.stt.SherpaOnnxProvider(dir.absolutePath, punctModelPath = punctPath,
                        decodingMethod = if (beam || hw.isNotEmpty()) "modified_beam_search" else "greedy_search", hotwordsFile = hwFile, hotwordsScore = hwScore,
                        bpeVocab = vocab)
                    if (provider.initialize() !is com.jetzhu.aac.core.AacResult.Success) { Logger.w(TAG, "stt_file: 识别器起不来"); return@launch }
                    try {
                        val s = provider.newStreamSession() ?: return@launch
                        val all = FloatArray(lead * 16) + pcm + FloatArray(16000 * 2)
                        var last = ""
                        var off = 0
                        val texts = ArrayList<String>()
                        // 唤醒词:--es hwlist "<写法,空格写成 _,之间用 |>" 用这张表(不给 = HotWord.DEFAULT);旧 = 2026-12-12 之前的按读音比,新 = 按音节 + 80% 规则。
                        // 和实时一模一样地交给 HotWord.onText:每喂一块,先交定稿的句子(不空的),再交在途的字(空的也交:实时就是这样清掉"这句已触发");
                        // 时间用音频里的毫秒,冷却照算。数 onText 返回 true 的次数,读音相近的看触发那一刻的 lastMatch
                        com.jetzhu.aac.converse.HotWordWatch.ensureHanToLatin()
                        val hwList = intent.getStringExtra("hwlist")?.replace('_', ' ')?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }
                            ?.takeIf { it.isNotEmpty() } ?: com.jetzhu.aac.converse.HotWord.DEFAULT
                        val oldHot = com.jetzhu.aac.converse.HotWord(hwList, legacy = true)
                        val newHot = com.jetzhu.aac.converse.HotWord(hwList)
                        var hitsOld = 0; var hitsNew = 0; var hitsNewSound = 0
                        fun look(t: String, final: Boolean, atMs: Long) {
                            if (oldHot.onText(t, final, atMs)) hitsOld++
                            if (newHot.onText(t, final, atMs)) { hitsNew++; if (newHot.lastMatch?.bySound == true) hitsNewSound++ }
                        }
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        while (off < all.size) {
                            val n = minOf(1600, all.size - off)
                            val atMs = (off + n) / 16L
                            s.feed(all.copyOfRange(off, off + n)).forEach {
                                texts.add(it.text); if (it.text.isNotBlank()) look(it.text, true, atMs)
                                if (!quiet) Logger.i(TAG, "stt_file 测试:定稿 [${it.startMs - lead}→${it.endMs - lead} ms]「${it.text}」")
                            }
                            val cur = s.currentText()
                            if (!quiet && cur != last && cur.isNotBlank()) Logger.i(TAG, "stt_file 测试:在途 @${off / 16 - lead} ms「$cur」 片段 ${s.debugTokens().joinToString(" ")}")
                            look(cur, false, atMs)
                            last = cur
                            off += n
                        }
                        val endMs = all.size / 16L
                        s.finish().forEach { texts.add(it.text); if (it.text.isNotBlank()) look(it.text, true, endMs); if (!quiet) Logger.i(TAG, "stt_file 测试:收尾「${it.text}」") }
                        look("", false, endMs)
                        val took = android.os.SystemClock.elapsedRealtime() - t0
                        Logger.i(TAG, "stt_file 测试:结果 段 ${texts.size} 个,字 ${texts.sumOf { it.length }} 个;标点模型 ${if (punctPath != null) "用了" else "没用"};唤醒词表 ${hwList.size} 种," +
                            "含唤醒词 旧 $hitsOld 新 $hitsNew(新里读音相近 $hitsNewSound;和实时一样交给 onText:每句最多一次、冷却 3 秒);用时 $took ms(音频 ${all.size / 16} ms)")
                    } finally { provider.release() }
                    Logger.i(TAG, "stt_file 测试:完")
                }
                return true
            }
            "stt_rec" -> {
                // 真手机也能用(测句首丢字):把今天 --es at HH:MM:SS.mmm 前 --ei before_ms(默认 3000)到后 --ei after_ms(默认 5000)
                // 那一段录音解密、解码,写成 files/<--es name,默认 rec_cut.wav>,给 stt_file 用;用完要删(--ez delete true 删)。
                // 日志里只有每 100 毫秒的音量。
                val name = java.io.File(intent.getStringExtra("name") ?: "rec_cut.wav").name
                if (intent.getBooleanExtra("delete", false)) { java.io.File(filesDir, name).delete(); Logger.i(TAG, "stt_rec: 删了 $name"); return true }
                val at = intent.getStringExtra("at") ?: run { Logger.w(TAG, "stt_rec: 没给 at"); return true }
                val before = intent.getIntExtra("before_ms", 3000); val after = intent.getIntExtra("after_ms", 5000)
                val app = applicationContext
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    // HH:MM:SS.mmm = 今天;也可以写 YYYY-MM-DDTHH:MM:SS.mmm
                    val ldt = if ('T' in at) java.time.LocalDateTime.parse(at) else java.time.LocalDate.now().atTime(java.time.LocalTime.parse(at))
                    val atMs = ldt.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    val rec = com.jetzhu.aac.data.AacDatabase.get(app).recordingDao().findWithAudioAt(atMs)
                    if (rec == null) { Logger.w(TAG, "stt_rec: 这一刻没有音频"); return@launch }
                    val tmp = java.io.File(app.cacheDir, "stt_rec.ogg")
                    try {
                        when (val r = com.jetzhu.aac.crypto.EncryptedFileStore(app).openInputStream(rec.filePath!!)) {
                            is com.jetzhu.aac.core.AacResult.Success -> r.value.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                            is com.jetzhu.aac.core.AacResult.Failure -> { Logger.w(TAG, "stt_rec: 解密失败"); return@launch }
                        }
                        val pcm = when (val r = com.jetzhu.aac.audio.OpusDecoder.decode(tmp)) {
                            is com.jetzhu.aac.core.AacResult.Success -> r.value
                            is com.jetzhu.aac.core.AacResult.Failure -> { Logger.w(TAG, "stt_rec: 解码失败"); return@launch }
                        }
                        val from = (((atMs - before) - rec.startTime) * 16).toInt().coerceIn(0, pcm.size)
                        val to = (((atMs + after) - rec.startTime) * 16).toInt().coerceIn(from, pcm.size)
                        val cut = pcm.copyOfRange(from, to)
                        val db = (0 until cut.size / 1600).joinToString(" ") { i ->
                            var s = 0.0; for (j in i * 1600 until (i + 1) * 1600) s += cut[j] * cut[j]
                            "%.0f".format(10 * kotlin.math.log10(s / 1600 + 1e-12))
                        }
                        Logger.i(TAG, "stt_rec: 片段 ${rec.id.take(8)} 起于 ${rec.startTime},截 ${cut.size / 16} ms(at 前 $before ms);每 100 ms dBFS: $db")
                        val bb = java.nio.ByteBuffer.allocate(44 + cut.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        bb.put("RIFF".toByteArray()); bb.putInt(36 + cut.size * 2); bb.put("WAVEfmt ".toByteArray()); bb.putInt(16)
                        bb.putShort(1); bb.putShort(1); bb.putInt(16000); bb.putInt(32000); bb.putShort(2); bb.putShort(16)
                        bb.put("data".toByteArray()); bb.putInt(cut.size * 2)
                        for (v in cut) bb.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        java.io.File(app.filesDir, name).writeBytes(bb.array())
                        Logger.i(TAG, "stt_rec: 写好 $name")
                    } finally { tmp.delete() }
                }
                return true
            }
            "hw_test" -> {
                // 真手机也能用:唤醒词临时开着 --ei secs 秒(默认 30),只在内存里,到时按设置恢复;期间很短的定稿句写进日志(看放的测试声音认成了什么)
                com.jetzhu.aac.converse.HotWordWatch.debugForce(this, intent.getIntExtra("secs", 30) * 1000L)
                return true
            }
            "conv_stop" -> {
                com.jetzhu.aac.converse.ConversationController.stop()
                Logger.i(TAG, "conv_stop")
                return true
            }
            "conv_stop_speaking" -> {
                // 和对话页上的「停」同一条路:AAC 停下这段话(回答还在出的话,这一轮整个停掉),对话不结束
                com.jetzhu.aac.converse.ConversationController.stopSpeaking()
                Logger.i(TAG, "conv_stop_speaking")
                return true
            }
            "hw_text" -> {
                // 模拟器上:把一段字当成实时转写出来的交给唤醒词(测「试一试」和按读音比;模拟器的识别器跟不上实时)
                //   --es text <字,空格写成 _>  --ez final true = 定稿句(默认在途)
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) { Logger.w(TAG, "hw_text: 只在模拟器上"); return true }
                val t = (intent.getStringExtra("text") ?: "").replace('_', ' ')
                val sink = com.jetzhu.aac.audio.ConversationFeed.hotWordSink
                if (sink == null) { Logger.w(TAG, "hw_text: 唤醒词和试一试都没开"); return true }
                if (intent.getBooleanExtra("final", false)) sink.onSentence(t, 0, 0) else sink.onInterim(t)
                Logger.i(TAG, "hw_text: 交了 ${t.length} 个字")
            }
            "ui_feed" -> {
                // 模拟器上:照录音的样子造一段在途的话慢慢长出来,再按标点模式定稿成真的段(真标点模型加标点),
                // 看时间线上实时行 → 定稿段的过渡。要先在录音(start)。日志只有字数。真手机上不做任何事。
                //   --es text <话,空格写成 _;标点处当作停顿>  [--ef pace 1.0](越大越快)
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) { Logger.w(TAG, "ui_feed: 只在模拟器上"); return true }
                val t = (intent.getStringExtra("text") ?: "").replace('_', ' ')
                val pace = intent.getFloatExtra("pace", 1f)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) {
                    val r = try { com.jetzhu.aac.audio.TimelineFeedDebug.run(applicationContext, t, pace) } catch (e: Throwable) { "出错: ${e.javaClass.simpleName}" }
                    Logger.i(TAG, "ui_feed: $r")
                }
                return true
            }
            "timeline_seed", "timeline_bench" -> {
                // 时间线往回翻(2026-12-14)。日志里只有句数和用时。
                //   --es aac_action timeline_seed [--ei days 3] [--ei every 60]   在模拟器上造几天的转写(真手机上不做任何事)
                //   --es aac_action timeline_bench                                量时间线几个查询的用时和查询计划
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val r = if (action == "timeline_seed") {
                            com.jetzhu.aac.ui.screen.TimelineDebug.seed(applicationContext, intent.getIntExtra("days", 3), intent.getIntExtra("every", 60).coerceAtLeast(1))
                        } else com.jetzhu.aac.ui.screen.TimelineDebug.bench(applicationContext)
                        Logger.i(TAG, "$action: $r")
                    } catch (e: Exception) {
                        Logger.e(TAG, "$action 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "timeline_zoom", "reading_zoom", "reading_text" -> {
                // 阅读文字大小 / 双指缩放(2026-12-22)。adb 做不了两根手指,这里走同一条路(只在模拟器上改):
                //   --es aac_action timeline_zoom --ef scale 1.5 [--ei steps 6] [--ef at 0.5]
                //       在正显示着的时间线上,锚点 = 列表 at 高度处(0 顶 1 底)、水平居中,分 steps 步换到 scale;
                //       和手指捏一样定位、存盘、写那行误差日志
                //   --es aac_action reading_zoom --es tab Notes|Ask|Timeline …   同上,发给笔记页 / 问答页(那一页要正显示着)
                //   --es aac_action reading_text [--ef scale 1.2] [--es pinch on|off]   直接改设置(不定位);不给参数只看现状
                if (action != "reading_text") {
                    if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) { Logger.w(TAG, "$action: 只在模拟器上"); return true }
                    val tab = if (action == "timeline_zoom") "Timeline" else (intent.getStringExtra("tab") ?: "Timeline")
                    val req = com.jetzhu.aac.ui.text.ReadingZoomDebug.Request(
                        tab, intent.getFloatExtra("scale", 1f), intent.getIntExtra("steps", 6), intent.getFloatExtra("at", 0.5f),
                    )
                    // 只有正显示着的那一页收得到:没显示就直接说,不假装发出去了
                    if (!com.jetzhu.aac.ui.text.ReadingZoomDebug.isShown(tab)) { Logger.w(TAG, "$action: $tab 页现在没显示,没做(先切到那一页)"); return true }
                    val sent = com.jetzhu.aac.ui.text.ReadingZoomDebug.requests.tryEmit(req)
                    Logger.i(TAG, "$action: ${if (sent) "发给 $tab 了(结果看 $tab 的日志)" else "没发出去"}")
                } else {
                    val wantScale = intent.hasExtra("scale")
                    val wantPinch = intent.getStringExtra("pinch")
                    if ((wantScale || wantPinch != null) && !com.jetzhu.aac.notes.NotesDebug.isEmulator()) {
                        Logger.w(TAG, "reading_text: 只在模拟器上改"); return true
                    }
                    if (wantScale) com.jetzhu.aac.ui.text.ReadingText.setScale(applicationContext, intent.getFloatExtra("scale", 1f), persist = true)
                    if (wantPinch != null) com.jetzhu.aac.ui.text.ReadingText.setPinchEnabled(applicationContext, wantPinch != "off")
                    Logger.i(TAG, "reading_text: ${com.jetzhu.aac.ui.text.ReadingText.percent()}%, 双指缩放${if (com.jetzhu.aac.ui.text.ReadingText.pinchEnabled) "开" else "关"}")
                }
                return true
            }
            "ui_smooth" -> {
                // 时间线定稿过渡的平滑开关(前后对比用;只影响显示):--es v on|off
                intent.getStringExtra("v")?.let { com.jetzhu.aac.ui.screen.TimelineSmoothing.enabled = it != "off" }
                Logger.i(TAG, "ui_smooth: ${if (com.jetzhu.aac.ui.screen.TimelineSmoothing.enabled) "开" else "关(老样子)"}")
                return true
            }
            "converse_feed" -> {
                // 模拟器上:把一段 WAV 当成麦克风说的插进正在录的那一路(C0、第 16 节)。真手机上不做任何事。
                //   --es wav <files 目录下的文件名>  不给 = App 自带的 test/jfk.wav
                if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) { Logger.w(TAG, "converse_feed: 只在模拟器上"); return true }
                val name = intent.getStringExtra("wav")?.let { java.io.File(it).name }
                val bytes = try {
                    if (name != null) java.io.File(filesDir, name).readBytes() else assets.open("test/jfk.wav").use { it.readBytes() }
                } catch (e: Exception) { null }
                val parsed = bytes?.let { com.jetzhu.aac.stt.SttBenchmark.parseWav(it) }
                if (parsed == null) { Logger.w(TAG, "converse_feed: 读不了这个 WAV"); return true }
                val pcm = com.jetzhu.aac.stt.SttBenchmark.resampleTo16k(parsed.first, parsed.second)
                com.jetzhu.aac.audio.InjectedAudio.queue(pcm)
                Logger.i(TAG, "converse_feed: 排上 ${pcm.size / 16} ms 的声音")
                return true
            }
            "ask_pick" -> {
                // 问答页的模型选择和远程开关(CONV-9、QA-3a):--es id LOCAL|LOCAL_2|CLAUDE|GEMINI|OPENROUTER|none  --es remote on|off
                intent.getStringExtra("id")?.let { v ->
                    ApiKeyStore.setAskPick(applicationContext, if (v == "none") null else ApiKeyStore.LlmProviderId.fromName(v))
                }
                intent.getStringExtra("remote")?.let { ApiKeyStore.setAskRemoteAllowed(applicationContext, it == "on") }
                if (com.jetzhu.aac.notes.NotesDebug.isEmulator()) intent.getStringExtra("stream")?.let { com.jetzhu.aac.query.LlmRouter.debugNoStream = it == "off" }
                Logger.i(TAG, "ask_pick: 选的=${com.jetzhu.aac.ask.AskModels.pick(applicationContext)?.name ?: "无"}, " +
                    "能选=${com.jetzhu.aac.ask.AskModels.choices(applicationContext).map { it.name }}, 允许云端=${ApiKeyStore.isAskRemoteAllowed(applicationContext)}")
                return true
            }
            "ask" -> {
                // 问答自测:问题放在 App 自己的 files 目录下的文件里(不放命令行),答案写到 files/ask-out.json。
                //   --es q_file q.txt [--ez new true](new = 开新对话;不给 = 接着上一个问题追问)
                // 日志里只有轮数、工具名、条数和用时,没有问题、材料和回答。
                val name = intent.getStringExtra("q_file")?.let { java.io.File(it).name }
                val qf = name?.let { java.io.File(filesDir, it) }
                if (qf == null || !qf.isFile) {
                    Logger.w(TAG, "ask: 要给 --es q_file <files 目录下的文件名>")
                    return true
                }
                if (intent.getBooleanExtra("new", false)) debugAskSession = com.jetzhu.aac.ask.AskSession()
                val session = debugAskSession
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        // 对话页那条线的引擎(CONV-10);--ez spoken true = 当成说的一轮,--ez lookup true = 一定先查;
                        // --ez old true = 老的问答引擎(每次先查,评测对比用)
                        val tm = com.jetzhu.aac.ask.AskRunner.TurnModel(applicationContext)
                        val spoken = intent.getBooleanExtra("spoken", false)
                        val q = qf.readText().trim()
                        val r = if (intent.getBooleanExtra("old", false)) com.jetzhu.aac.ask.AskRunner.engine(applicationContext, tm).ask(session, q)
                            else com.jetzhu.aac.ask.AskRunner.threadEngine(applicationContext, tm).answer(session, q, spoken, intent.getBooleanExtra("lookup", false))
                        val out = org.json.JSONObject().apply {
                            put("lookedUp", r.lookedUp)
                            put("spoken", r.spoken)
                            put("answeredBy", tm.chosen?.name ?: org.json.JSONObject.NULL)
                            put("fallbackFrom", org.json.JSONArray(tm.fallbackFrom.map { it.name }))
                            put("question", r.question)
                            put("answer", r.answer)
                            put("found", r.found)
                            put("error", r.error ?: org.json.JSONObject.NULL)
                            put("toolCalls", r.toolCalls)
                            put("tools", org.json.JSONArray(r.toolLog))
                            put("excerptsShown", r.excerptsShown)
                            put("unknownHandles", org.json.JSONArray(r.unknownHandles))
                            put("uncited", r.uncited)
                            put("looseFormat", r.looseFormat)
                            put("elapsedMs", r.elapsedMs)
                            put("coverage", r.coverage.name)
                            put("citations", org.json.JSONArray(r.citations.map { c ->
                                org.json.JSONObject().apply {
                                    put("n", c.number); put("handle", c.excerpt.handle); put("kind", c.excerpt.kind.name)
                                    put("atMs", c.excerpt.startMs); put("text", c.excerpt.text)
                                }
                            }))
                        }
                        java.io.File(filesDir, "ask-out.json").writeText(out.toString(2))
                        Logger.i(TAG, "ask: 完成(找到=${r.found}, 出处 ${r.citations.size} 个, 工具 ${r.toolCalls} 次, ${r.elapsedMs} ms),结果在 files/ask-out.json")
                    } catch (e: Exception) {
                        Logger.e(TAG, "ask 失败: ${e.javaClass.simpleName}", e)
                    }
                }
                return true
            }
            "records_rebuild" -> {
                // 从转写 / 笔记 / 页面整个重建检索索引(索引是派生数据,重建不丢任何记录)
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val store = com.jetzhu.aac.records.RecordStore.get(applicationContext)
                        val t = android.os.SystemClock.elapsedRealtime()
                        store.indexer.rebuild()
                        val ms = android.os.SystemClock.elapsedRealtime() - t
                        Logger.i(TAG, "records_rebuild 完成: ${ms}ms, ${store.stats()}")
                    } catch (e: Exception) {
                        Logger.e(TAG, "records_rebuild 失败: ${e.message}", e)
                    }
                }
                return true
            }
            "test_companion" -> {
                // 合成 2s 正弦 WAV → 走 CloudSttRouter.transcribe(应优先命中已配对的近端 PC)。
                // 独立验证 PcCompanionSttProvider + 路由,不依赖 DB 待重转段状态。
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val sr = 16_000
                    val pcm = FloatArray(sr * 2) { (0.3 * kotlin.math.sin(2 * Math.PI * 440 * it / sr)).toFloat() }
                    val wav = com.jetzhu.aac.stt.WavEncoder.pcm16Wav(pcm, sr)
                    Logger.i(TAG, "test_companion: 合成 WAV ${wav.size}B → CloudSttRouter.transcribe …")
                    val r = com.jetzhu.aac.stt.CloudSttRouter.transcribe(applicationContext, wav, "auto")
                    Logger.i(TAG, "test_companion 结果: $r")
                }
                return true
            }
            "set_primary_qwen" -> {
                com.jetzhu.aac.query.ApiKeyStore.setPrimarySttModel(
                    applicationContext,
                    com.jetzhu.aac.query.ApiKeyStore.SttModel.QWEN_06B_Q8
                )
                Logger.i(TAG, "主 STT 模型已切到 Qwen3-ASR-0.6B (ensureProvider 会自动重建)")
                // 不 finish,UI 顶进程防被 Android cgroup-freeze
                return true
            }
            "set_primary_whisper" -> {
                com.jetzhu.aac.query.ApiKeyStore.setPrimarySttModel(
                    applicationContext,
                    com.jetzhu.aac.query.ApiKeyStore.SttModel.WHISPER_BASE_Q5
                )
                Logger.i(TAG, "主 STT 模型已切到 Whisper base-q5_1 (ensureProvider 会自动重建)")
                return true
            }
            "export_wav" -> {
                val ids = intent.getStringExtra("ids")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                SttTester.runExportWav(applicationContext, idPrefixes = ids)
            }
            else -> {
                Logger.w(TAG, "未知 debug action: $action")
                return false
            }
        }
        finish()
        return true
    }

    private fun tryAutoStartRecording(ctx: android.content.Context) {
        if (autoStartTried) return
        autoStartTried = true
        com.jetzhu.aac.audio.AutoStart.tryStart(ctx, "App 启动")
    }

    companion object {
        /** conv_say 正在推的那一路(下一次 conv_say 先停掉它) */
        private var sayJob: kotlinx.coroutines.Job? = null
        private val sayQueue = java.util.concurrent.ConcurrentLinkedDeque<Pair<String, Long>>()

        private const val TAG = "MainActivity"
        private const val EXTRA_DEBUG_ACTION = "aac_action"
        /** 录音通知上的「忘掉…」带着它打开 App */
        const val EXTRA_OPEN_FORGET = "aac_open_forget"

        /** debug action "ask" 的对话(追问接着用;--ez new true 换一个新的) */
        @Volatile
        private var debugAskSession = com.jetzhu.aac.ask.AskSession()
        // 进程级:只在 App 首次 Activity 创建时自动启动,之后切后台再回来不重启
        @Volatile private var autoStartTried = false
    }
}
