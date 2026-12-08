package com.jetzhu.aac.link

import android.content.Context
import android.os.SystemClock
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** 直连没连上(和"连上了但那边出错"区分开:没连上时调用方还可以去试别的路)。 */
class LinkUnavailable(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * 管着已经建好的直连:一个直连码一条,建好之后留着给后面的调用用,闲了 [IDLE_CLOSE_MS] 就关掉。
 *
 * - 留着:建一条要一两秒(要和碰头点来回一次,再打洞),连着问几个问题时不该每次都重来;
 * - 关掉:开着的连接每隔几秒要发保活的包,一直开着费电。
 *
 * 每一步都有时限:建立最多 [CONNECT_LIMIT_MS];刚失败过的 [RETRY_QUIET_MS] 内不再重试
 * (兜底顺序里下一个模型用的是同一个直连码时,不必再等一遍)。
 */
object DirectLinks {
    private const val TAG = "DirectLinks"

    /** 建立一条直连最多花多久。连得上的时候通常一两秒;到点还没通就当它连不上,去走下一条路 */
    const val CONNECT_LIMIT_MS = 6_000L

    /** 多久没有请求就把连接关掉 */
    const val IDLE_CLOSE_MS = 60_000L

    /** 建立失败之后,这么久之内不再重试 */
    const val RETRY_QUIET_MS = 10_000L

    private class Entry(val link: DirectLink) {
        var inUse = 0
        var lastUsedAt = SystemClock.elapsedRealtime()
    }

    /** 建立、取用、关闭都在这把锁里(一次只建一条) */
    private val mutex = Mutex()
    private val open = HashMap<String, Entry>()
    private val failedAt = HashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 经直连发一个 POST,等应答收齐。没有现成的连接就先建一条。
     * @throws LinkUnavailable 直连没连上
     * @throws IOException 连上了,但请求没完成(超时、电脑端报错、中途断了)
     */
    suspend fun post(
        context: Context, code: LinkCode, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
    ): DcHttp.Response {
        val key = key(code)
        val (first, reused) = acquire(context.applicationContext, code, key)
        try {
            return call(first, path, headers, body, timeoutMs)
        } catch (e: DirectLink.Dropped) {
            discard(key, first)
            // 新建的连接刚建好就断:不重试。留着的那条断了(比如手机换了网络)是常事,换一条新的再发一次
            if (!reused) throw e
            Logger.i(TAG, "留着的那条直连已经断了,重新建一条")
        } finally {
            release(key, first)
        }
        val (second, _) = acquire(context.applicationContext, code, key)
        try {
            return call(second, path, headers, body, timeoutMs)
        } catch (e: DirectLink.Dropped) {
            discard(key, second)
            throw e
        } finally {
            release(key, second)
        }
    }

    /**
     * 这个直连码现在是不是有一条现成能用的连接(刚用过、还没闲到被关掉)。
     * 别的调用正在建这一条时会等它建完(最多 [CONNECT_LIMIT_MS])。
     */
    suspend fun isOpen(code: LinkCode): Boolean = mutex.withLock { open[key(code)]?.link?.isUsable == true }

    /** 把所有留着的连接都关掉。 */
    suspend fun closeAll() {
        val links = mutex.withLock { open.values.map { it.link }.also { open.clear() } }
        withContext(Dispatchers.IO) { links.forEach { it.close() } }
    }

    private suspend fun call(
        entry: Entry, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
    ): DcHttp.Response =
        // 等应答是阻塞的;调用方不等了(取消)就打断它
        runInterruptible(Dispatchers.IO) { entry.link.request("POST", path, headers, body, timeoutMs) }

    /** @return 一条能用的连接,以及它是不是原来就留着的 */
    private suspend fun acquire(app: Context, code: LinkCode, key: String): Pair<Entry, Boolean> = mutex.withLock {
        open[key]?.let { existing ->
            if (existing.link.isUsable) {
                existing.inUse++
                return@withLock existing to true
            }
            open.remove(key)
            closeQuietly(existing.link)
        }
        failedAt[key]?.let { at ->
            if (SystemClock.elapsedRealtime() - at < RETRY_QUIET_MS) throw LinkUnavailable("刚试过,没连上")
        }
        val link = DirectLink(code)
        try {
            runInterruptible(Dispatchers.IO) { link.connect(app, CONNECT_LIMIT_MS) }
        } catch (e: IOException) {
            failedAt[key] = SystemClock.elapsedRealtime()
            Logger.i(TAG, "直连没连上(碰头点 ${code.mailboxHost}):${e.message}")
            throw LinkUnavailable(e.message ?: "连不上", e)
        } catch (e: Throwable) {
            // 调用方不等了(取消)等:connect 被打断时已经自己收拾了,这里再保一次
            closeQuietly(link)
            throw e
        }
        failedAt.remove(key)
        Entry(link).also {
            it.inUse = 1
            open[key] = it
        } to false
    }

    private suspend fun release(key: String, entry: Entry) = withContext(NonCancellable) {
        mutex.withLock {
            entry.inUse--
            entry.lastUsedAt = SystemClock.elapsedRealtime()
        }
        scope.launch {
            delay(IDLE_CLOSE_MS + 100)
            val idle = mutex.withLock {
                val current = open[key]
                if (current === entry && entry.inUse == 0 && SystemClock.elapsedRealtime() - entry.lastUsedAt >= IDLE_CLOSE_MS) {
                    open.remove(key)
                    true
                } else {
                    false
                }
            }
            if (idle) {
                entry.link.close()
                Logger.i(TAG, "直连闲了 ${IDLE_CLOSE_MS / 1000} 秒,已关闭")
            }
        }
    }

    private suspend fun discard(key: String, entry: Entry) = withContext(NonCancellable) {
        mutex.withLock { if (open[key] === entry) open.remove(key) }
        closeQuietly(entry.link)
    }

    private suspend fun closeQuietly(link: DirectLink) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            link.close()
        } catch (e: Exception) {
            Logger.w(TAG, "关闭直连时出错: ${e.message}")
        }
    }

    /** 内存里区分不同直连码用;不落盘、不进日志 */
    private fun key(code: LinkCode): String = code.mailbox + "|" + code.secret
}
