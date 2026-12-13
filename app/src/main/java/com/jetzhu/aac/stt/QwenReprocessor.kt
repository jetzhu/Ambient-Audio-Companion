package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 离线高质量重转 pipeline。
 *
 * 设计:实时用轻量端侧引擎(sherpa/Whisper),设备空闲+充电时对已转写段做高质量重转,
 * UI 标 ✨ 已升级。重转后端由设置 [ApiKeyStore.getOfflineSttModel] 决定:
 * - NONE:不重转
 * - QWEN_06B:**端侧** Qwen3-ASR(隐私,但耗电+慢)
 * - CLOUD:**云端**兜底链 [CloudSttRouter](先试自己的电脑,再 Gemini / DashScope-Qwen3-ASR)—— 高质量用例首选
 * - PC_ONLY:只用自己的电脑(语音服务),绝不回退付费云端
 *
 * 流程(各后端共用):取 `qwenText IS NULL` 待重转段 → 找父录音 → 解密 → 解码 PCM →
 * 按段时间窗(±500ms buffer)切片 → 转写 → 写回 `qwenText` + `qwenAt` + `qwenEngine`。
 * `qwenEngine`(protocol/records.md):`qwen-local`(端侧)/ `cloud-chain`(云端答的)/ `pc/<引擎名>`(自己的电脑答的,
 * 比如 `pc/sensevoice-small`)。电脑回的是占位引擎(`stub`)或没说引擎的应答不写([PcTranscript.usableEngine])。
 *
 * 中断:调用方 cancel 协程,本类 mutex 持有时段处理完后退出。
 * (类名沿用历史 QwenReprocessor;现已是后端无关的通用重转器。)
 *
 * @param maxSegments 单次最多处理多少段(端侧防 thermal;云端控调用量),默认 20
 */
class QwenReprocessor(
    private val appContext: Context,
    private val maxSegments: Int = 20,
) {
    private val mutex = Mutex()
    private val db = AacDatabase.get(appContext)
    private val store = EncryptedFileStore(appContext)

    /**
     * 连续跑 [runOnce] 直到无待重转段(或非 Done 结果/达 [maxRounds])。返回累计处理段数。
     * @param shouldContinue 每轮前回调:返回 false 提前停(如充电/Wi-Fi 条件变化)。
     */
    /** AAC 一句播完后喇叭的尾音和房间回响(和 SpeechOut 的闸一样) */
    private val AAC_TAIL_MS = 300L

    suspend fun drain(
        forceCloud: Boolean = false,
        maxRounds: Int = 100,
        shouldContinue: () -> Boolean = { true },
    ): Int {
        var total = 0
        repeat(maxRounds) {
            if (!shouldContinue()) return total
            when (val r = runOnce(forceCloud)) {
                is RunResult.Done -> { total += r.processed; if (r.processed == 0) return total }
                else -> return total   // NoModel / Disabled / InitFailed / Cancelled → 停
            }
        }
        return total
    }

    /**
     * @param forceCloud true = 无视 [ApiKeyStore.getOfflineSttModel] 设置,强制走云端链
     *   (用于实时云端模式熄屏延后产生的占位段补全)。云端链未配置则 NoModel。
     */
    suspend fun runOnce(forceCloud: Boolean = false): RunResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            // ML 工作线程 pin 大核(端侧用;云端无害),见 [[whisper-thread-pin]]
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
            )

            // forceCloud 直接云端;否则按设置选重转后端
            val mode = if (forceCloud) ApiKeyStore.OfflineSttModel.CLOUD
            else ApiKeyStore.getOfflineSttModel(appContext)
            val transcriber: SegmentTranscriber = when (mode) {
                ApiKeyStore.OfflineSttModel.NONE -> {
                    Logger.i(TAG, "离线重转未启用(NONE)")
                    return@withContext RunResult.Disabled
                }
                ApiKeyStore.OfflineSttModel.QWEN_06B -> {
                    val modelFile = ModelManager.findLargeModel(
                        appContext, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
                    ) ?: return@withContext RunResult.NoModel
                    val provider = QwenAsrProvider(modelFile.absolutePath, nThreads = 2)
                    when (val r = provider.initialize()) {
                        is AacResult.Failure -> {
                            Logger.e(TAG, "Qwen 初始化失败: ${r.error.message}")
                            return@withContext RunResult.InitFailed
                        }
                        is AacResult.Success -> {}
                    }
                    LocalQwenTranscriber(provider)
                }
                ApiKeyStore.OfflineSttModel.CLOUD -> {
                    if (!CloudSttRouter.hasAnyProvider(appContext)) {
                        Logger.e(TAG, "云端 STT 未配置(无 key / 全禁用)")
                        return@withContext RunResult.NoModel
                    }
                    CloudTranscriber(appContext)
                }
                ApiKeyStore.OfflineSttModel.PC_ONLY -> {
                    // 仅近端 PC:未配对/未启用则跳过(绝不回退付费云端)
                    if (!ApiKeyStore.isCompanionUsable(appContext)) {
                        Logger.i(TAG, "PC_ONLY 但近端 PC 未配对/未启用 → 跳过本轮")
                        return@withContext RunResult.NoModel
                    }
                    PcOnlyTranscriber(appContext)
                }
            }

            val pending = db.transcriptDao().listPendingQwenReprocess(limit = maxSegments)
            if (pending.isEmpty()) {
                Logger.i(TAG, "无待重转段")
                return@withContext RunResult.Done(0)
            }
            Logger.i(TAG, "找到 ${pending.size} 段待重转(后端=${transcriber.name},本轮上限 $maxSegments)")

            var processed = 0
            try {
                // 同 recording 的段成组,避免重复 解密+解码
                val byRecording = pending.groupBy { it.recordingId }
                for ((recId, segs) in byRecording) {
                    val rec = db.recordingDao().getById(recId) ?: continue
                    if (rec.filePath.isBlank()) continue   // 仅文字模式无音频文件,无法重转
                    val tmpOgg = File(appContext.cacheDir, "reprocess_$recId.opus").also { it.delete() }
                    val plain = when (val r = store.openInputStream(rec.filePath)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$recId 解密失败: ${r.error.message}")
                            continue
                        }
                    }
                    plain.use { input -> tmpOgg.outputStream().use { input.copyTo(it) } }
                    val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$recId 解码失败: ${r.error.message}")
                            tmpOgg.delete()
                            continue
                        }
                    }
                    tmpOgg.delete()
                    val sr = 16_000
                    // AAC 外放说话的时间段(第 8.7 节):存下来的音频里有它的声音,和它重叠的段不拿原始音频重转
                    val aac = db.assistantTurnDao().listBetween(rec.startTime - 60_000, rec.startTime + pcm.size * 1000L / sr + 60_000)
                        .filter { it.spoken }.map { (it.startMs - rec.startTime) to (it.endMs + AAC_TAIL_MS - rec.startTime) }
                    for (seg in segs) {
                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                            Logger.i(TAG, "协程被取消,本轮处理 $processed 段后退出")
                            return@withContext RunResult.Cancelled(processed)
                        }
                        // 段时间窗前后加 500ms buffer(防切句误差),从父录音 PCM 截
                        val bufMs = 500
                        if (aac.any { (a, b) -> a < seg.endMs && b > seg.startMs }) {
                            // 和 AAC 外放说话重叠:留着端侧当时的文字,记成"转过了"(不然每轮都白排一次、音频也清不掉)
                            db.transcriptDao().updateQwenText(seg.id, "", System.currentTimeMillis(), "skip-aac")
                            Logger.i(TAG, "段 ${seg.id} 和 AAC 说话重叠,不重转")
                            continue
                        }
                        // 放宽的范围截在 AAC 说话的时间段之外
                        var from = (seg.startMs - bufMs).coerceAtLeast(0L)
                        var to = seg.endMs + bufMs
                        for ((a, b) in aac) {
                            if (b in (from + 1)..seg.startMs) from = b
                            if (a in seg.endMs until to) to = a
                        }
                        val i0 = (from * sr / 1000).toInt()
                        val i1 = (to * sr / 1000).toInt().coerceAtMost(pcm.size)
                        if (i1 - i0 < sr / 2) {  // < 500ms 太短跳过
                            Logger.w(TAG, "段 ${seg.id} 切片过短 ${i1 - i0} samples,跳过")
                            continue
                        }
                        val slice = pcm.copyOfRange(i0, i1)
                        when (val r = transcriber.transcribe(slice, sr)) {
                            is AacResult.Success -> {
                                val text = r.value.text.trim()
                                val engine = r.value.engine
                                if (text.isNotBlank()) {
                                    db.transcriptDao().updateQwenText(
                                        seg.id, text, System.currentTimeMillis(), engine
                                    )
                                    processed++
                                    // 日志不记转写的字,只记谁转的、多少字
                                    Logger.i(TAG, "✨ 段 ${seg.id} 重转完成($engine,${text.length} 字)")
                                } else {
                                    // 转成功了但没听出内容(静音、噪声):记成"转过了,结果为空"。
                                    // 不记的话这段永远算待重转 —— 每轮都白转一次,它所在录音的音频也永远清不掉。
                                    // 空串在显示 / 检索 / 问答里都当作"没有重转结果",仍用实时转写的文字。
                                    db.transcriptDao().updateQwenText(seg.id, "", System.currentTimeMillis(), engine)
                                    Logger.i(TAG, "段 ${seg.id} 重转输出为空,记为已处理")
                                }
                            }
                            is AacResult.Failure -> {
                                Logger.e(TAG, "段 ${seg.id} 重转失败: ${r.error.message}")
                                // 只用电脑时,电脑说没有引擎(503)、忙(429)或者回的不是真的转写(老版本电脑):
                                // 这一轮别再一段段去问了,等下一轮
                                if (mode == ApiKeyStore.OfflineSttModel.PC_ONLY && stopRoundOn(r)) {
                                    Logger.w(TAG, "电脑答 ${r.error.cause?.message},本轮停在第 $processed 段")
                                    return@withContext RunResult.Done(processed)
                                }
                            }
                        }
                    }
                }
            } finally {
                transcriber.close()
            }
            Logger.i(TAG, "本轮重转完成,处理 $processed 段")
            return@withContext RunResult.Done(processed)
        }
    }

    /** 一段重转的结果:字,和写进 qwenEngine 的"谁转的"。 */
    private data class Transcribed(val text: String, val engine: String)

    /** 重转后端策略:把一段 PCM 转成文本。[name] 只用于本轮日志;写库用结果里的 engine。 */
    private interface SegmentTranscriber {
        val name: String
        suspend fun transcribe(pcmSlice: FloatArray, sampleRate: Int): AacResult<Transcribed>
        suspend fun close()
    }

    /** 端侧 Qwen3-ASR。 */
    private class LocalQwenTranscriber(private val provider: QwenAsrProvider) : SegmentTranscriber {
        override val name = "qwen-local"
        override suspend fun transcribe(pcmSlice: FloatArray, sampleRate: Int): AacResult<Transcribed> =
            when (val r = provider.transcribePcm(pcmSlice, "auto")) {
                is AacResult.Success -> AacResult.Success(Transcribed(r.value.joinToString(" ") { it.text.trim() }, name))
                is AacResult.Failure -> r
            }
        override suspend fun close() = provider.release()
    }

    /** 云端兜底链(先试自己的电脑,再 Gemini / DashScope)。PCM → WAV → 路由器。电脑答的记 pc/<引擎名>。 */
    private class CloudTranscriber(private val ctx: Context) : SegmentTranscriber {
        override val name = "cloud-chain"
        override suspend fun transcribe(pcmSlice: FloatArray, sampleRate: Int): AacResult<Transcribed> =
            when (val r = CloudSttRouter.transcribeTagged(ctx, WavEncoder.pcm16Wav(pcmSlice, sampleRate), "auto")) {
                is AacResult.Success -> AacResult.Success(Transcribed(r.value.text, engineFor(r.value)))
                is AacResult.Failure -> r
            }
        override suspend fun close() {}
    }

    /** 仅近端 PC(PC_ONLY)。只走 companion,绝不回退付费云端。写 pc/<引擎名>。 */
    private class PcOnlyTranscriber(private val ctx: Context) : SegmentTranscriber {
        override val name = "pc-only"
        override suspend fun transcribe(pcmSlice: FloatArray, sampleRate: Int): AacResult<Transcribed> =
            when (val r = CloudSttRouter.transcribeCompanionOnly(ctx, WavEncoder.pcm16Wav(pcmSlice, sampleRate), "auto")) {
                is AacResult.Success -> AacResult.Success(Transcribed(r.value.text, r.value.qwenEngine))
                is AacResult.Failure -> r
            }
        override suspend fun close() {}
    }

    sealed class RunResult {
        object NoModel : RunResult()
        object InitFailed : RunResult()
        object Disabled : RunResult()
        data class Done(val processed: Int) : RunResult()
        data class Cancelled(val processed: Int) : RunResult()
    }

    companion object {
        private const val TAG = "QwenReprocessor"

        /**
         * 只用电脑时,这次失败要不要停掉这一轮:电脑答了 503(没有能用的引擎)、429(忙),
         * 或者答了 200 却不是真的转写(老版本电脑的占位引擎,[PcNotRealTranscript])→ 停,
         * 不然一轮里每段(最多 20 段)都要再问一遍。连不上、别的错误 → 不停(那一段跳过)。
         */
        internal fun stopRoundOn(f: AacResult.Failure): Boolean = when (val c = f.error.cause) {
            is CompanionHttpStatus -> c.code == 503 || c.code == 429
            is PcNotRealTranscript -> true
            else -> false
        }

        /** 云端链的结果记成谁转的:电脑答的 `pc/<引擎名>`,云端答的 `cloud-chain`。 */
        internal fun engineFor(t: CloudSttRouter.SttText): String =
            t.pcEngine?.let { "pc/$it" } ?: "cloud-chain"
    }
}
