package com.jetzhu.aac.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 播放某一刻前后的录音(NOTE-15:点出处听原声)。
 *
 * 音频在盘上是加密的。这里把那一片**解密到内存里**交给 MediaPlayer,不在盘上留下明文副本;
 * 从那一刻之前 [PRE_ROLL_MS] 开始,最多放 [MAX_PLAY_MS]。同一时间只放一段。
 * 忘掉一段 / 抹掉记录时调用 [stop](正在放的可能就是刚忘掉的)。
 */
object ClipPlayer {
    private const val TAG = "ClipPlayer"
    const val PRE_ROLL_MS = 2_000L
    const val MAX_PLAY_MS = 20_000L

    /** 正在放的:哪一刻(调用方给的 [atMs]);null = 没在放 */
    private val _playing = MutableStateFlow<Long?>(null)
    val playing: StateFlow<Long?> = _playing.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var player: MediaPlayer? = null
    private var stopper: Job? = null

    /** 每次 [stop] 加一:解密期间被停掉(比如那段刚被忘掉)的播放就不再开始 */
    @Volatile
    private var generation = 0

    /** 这一刻的音频还在不在(录音片段有加密文件)。 */
    suspend fun available(context: Context, atMs: Long): Boolean =
        AacDatabase.get(context.applicationContext).recordingDao().findWithAudioAt(atMs) != null

    /** 放 [atMs] 前后的录音。音频不在、解密或解码失败返回 false。 */
    suspend fun play(context: Context, atMs: Long): Boolean {
        stop()
        val gen = generation
        val app = context.applicationContext
        val rec = AacDatabase.get(app).recordingDao().findWithAudioAt(atMs) ?: return false
        val bytes = withContext(Dispatchers.IO) {
            when (val r = EncryptedFileStore(app).openInputStream(rec.filePath)) {
                is AacResult.Success -> r.value.use { it.readBytes() }
                is AacResult.Failure -> null
            }
        } ?: return false
        val offset = (atMs - rec.startTime - PRE_ROLL_MS).coerceIn(0L, (rec.durationMs - 1).coerceAtLeast(0L))
        return withContext(Dispatchers.Main) {
            if (gen != generation) return@withContext false
            try {
                val mp = MediaPlayer()
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(BytesSource(bytes))
                mp.setOnCompletionListener { stop() }
                mp.setOnErrorListener { _, what, extra -> Logger.w(TAG, "播放出错: $what/$extra"); stop(); true }
                mp.prepare()
                mp.seekTo(offset, MediaPlayer.SEEK_CLOSEST)
                mp.start()
                player = mp
                _playing.value = atMs
                stopper = scope.launch { delay(MAX_PLAY_MS); stop() }
                Logger.i(TAG, "开始播放:片段内第 ${offset / 1000} 秒起,最多 ${MAX_PLAY_MS / 1000} 秒")
                true
            } catch (e: Exception) {
                Logger.w(TAG, "播放失败: ${e.javaClass.simpleName}")
                stop()
                false
            }
        }
    }

    fun stop() {
        generation++
        stopper?.cancel()
        stopper = null
        val mp = player
        player = null
        _playing.value = null
        if (mp != null) {
            scope.launch {
                try { mp.stop() } catch (_: Exception) {}
                mp.release()
            }
        }
    }

    /** 从内存里的字节读(明文只在内存里,不落盘) */
    private class BytesSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val n = minOf(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }
        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }
}
