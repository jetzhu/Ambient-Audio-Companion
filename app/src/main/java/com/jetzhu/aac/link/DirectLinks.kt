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

/** 一次调用的应答,以及它走的是哪条路(打洞直连,还是中继)。 */
class LinkReply(val response: DcHttp.Response, val via: LinkChannel.Via)

/**
 * 管着已经连到电脑端的通道:一个直连码一条,建好之后留着给后面的调用用,闲了 [idleCloseMs] 就关掉。
 *
 * 建一条的顺序(jet 2026-12-08 定的路径顺序里的第 4、5 步):
 * 1. **打洞直连**(UDP,点对点),最多 [DirectLinks.CONNECT_LIMIT_MS];
 * 2. 打不通,而且直连码里有碰头点的邀请码:**经碰头点的中继**(TCP,内容端到端加密),最多 [DirectLinks.RELAY_LIMIT_MS]。
 *
 * 打洞是因为网络的原因没通([NoUdpPath])时,记住 [udpBlockedMemoryMs]:这段时间里直接走中继,不再每次白等几秒。
 * 过了这段时间、又需要新建通道时,再从打洞试起(换了网络就可能通了;能点对点就不经过碰头点)。
 *
 * 两条路都没通时,[retryQuietMs] 内不再重试(兜底顺序里下一个模型用的是同一个直连码时,不必再等一遍)。
 *
 * 真正的建立动作是传进来的,所以这里的逻辑可以脱离网络来测。
 */
class LinkPool(
    private val connectUdp: suspend (LinkCode) -> LinkChannel,
    private val connectRelay: suspend (LinkCode) -> LinkChannel,
    private val idleCloseMs: Long = DirectLinks.IDLE_CLOSE_MS,
    private val retryQuietMs: Long = DirectLinks.RETRY_QUIET_MS,
    private val udpBlockedMemoryMs: Long = DirectLinks.UDP_BLOCKED_MEMORY_MS,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private class Entry(val link: LinkChannel, var lastUsedAt: Long) {
        var inUse = 0
    }

    /** 建立、取用、关闭都在这把锁里(一次只建一条) */
    private val mutex = Mutex()
    private val open = HashMap<String, Entry>()
    private val failedAt = HashMap<String, Long>()
    private val udpBlockedAt = HashMap<String, Long>()

    /** 只给调试用:跳过打洞,直接走中继(真机上没法让一个网络"不通 UDP",用它来验证中继这条路) */
    @Volatile var skipUdp = false

    /**
     * 发一个 POST,等应答收齐。没有现成的通道就先建一条。
     * @throws LinkUnavailable 两条路都没连上
     * @throws IOException 连上了,但请求没完成(超时、电脑端报错、中途断了)
     */
    suspend fun post(
        code: LinkCode, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)? = null,
    ): LinkReply = request("POST", code, path, headers, body, timeoutMs, onBody)

    /**
     * 发一个请求(GET 或 POST,电脑端只收这两种),等应答收齐。其余同 [post]。
     */
    suspend fun request(
        method: String, code: LinkCode, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)? = null,
    ): LinkReply {
        val key = key(code)
        val (first, reused) = acquire(code, key)
        try {
            return call(method, first, path, headers, body, timeoutMs, onBody)
        } catch (e: LinkDropped) {
            discard(key, first)
            // 新建的通道刚建好就断:不重试。留着的那条断了(比如手机换了网络)是常事,换一条新的再发一次
            if (!reused) throw e
            Logger.i(TAG, "留着的那条通道已经断了,重新建一条")
        } finally {
            release(key, first)
        }
        val (second, _) = acquire(code, key)
        try {
            return call(method, second, path, headers, body, timeoutMs, onBody)
        } catch (e: LinkDropped) {
            discard(key, second)
            throw e
        } finally {
            release(key, second)
        }
    }

    /**
     * 这个直连码现在是不是有一条现成能用的通道(刚用过、还没闲到被关掉)。
     * 别的调用正在建这一条时会等它建完。
     */
    suspend fun isOpen(code: LinkCode): Boolean = mutex.withLock { open[key(code)]?.link?.isUsable == true }

    /** 把所有留着的通道都关掉。 */
    suspend fun closeAll() {
        val links = mutex.withLock { open.values.map { it.link }.also { open.clear() } }
        withContext(Dispatchers.IO) { links.forEach { it.close() } }
    }

    /**
     * 手机换了网络:留着的通道是在旧网络上打的洞,关掉;"刚才打洞没通""刚才没连上"也都是旧网络上的事,忘掉。
     * 下一次请求在新网络上从打洞试起。正在用的那条被关掉时,[post] 会换一条新的再发一次。
     */
    suspend fun networkChanged() {
        mutex.withLock {
            udpBlockedAt.clear()
            failedAt.clear()
        }
        closeAll()
    }

    private suspend fun call(
        method: String, entry: Entry, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)?,
    ): LinkReply =
        // 等应答是阻塞的;调用方不等了(取消)就打断它
        LinkReply(runInterruptible(Dispatchers.IO) { entry.link.request(method, path, headers, body, timeoutMs, onBody) }, entry.link.via)

    /** @return 一条能用的通道,以及它是不是原来就留着的 */
    private suspend fun acquire(code: LinkCode, key: String): Pair<Entry, Boolean> = mutex.withLock {
        open[key]?.let { existing ->
            if (existing.link.isUsable) {
                existing.inUse++
                return@withLock existing to true
            }
            open.remove(key)
            closeQuietly(existing.link)
        }
        failedAt[key]?.let { at ->
            if (now() - at < retryQuietMs) throw LinkUnavailable("刚试过,没连上")
        }
        val link = connect(code, key)
        failedAt.remove(key)
        Entry(link, now()).also {
            it.inUse = 1
            open[key] = it
        } to false
    }

    /** 先打洞,不通再走中继。两条路都不通抛 [LinkUnavailable]。 */
    private suspend fun connect(code: LinkCode, key: String): LinkChannel {
        var udpProblem: String? = null
        val remembered = udpBlockedAt[key]?.let { now() - it < udpBlockedMemoryMs } == true
        if (skipUdp) {
            udpProblem = "调试开关:跳过打洞"
        } else if (remembered && code.invite != null) {
            udpProblem = "刚才在这个网络上打洞没通,这次直接走中继"
        } else {
            try {
                return connectUdp(code).also { udpBlockedAt.remove(key) }
            } catch (e: NoUdpPath) {
                udpBlockedAt[key] = now()
                udpProblem = e.message
            } catch (e: IOException) {
                udpProblem = e.message
            }
            Logger.i(TAG, "打洞没连上(碰头点 ${code.mailboxHost}):$udpProblem")
        }
        if (code.invite == null) {
            failedAt[key] = now()
            throw LinkUnavailable(udpProblem ?: "连不上")
        }
        try {
            return connectRelay(code)
        } catch (e: IOException) {
            failedAt[key] = now()
            Logger.i(TAG, "中继也没连上(碰头点 ${code.mailboxHost}):${e.message}")
            throw LinkUnavailable("打洞:$udpProblem;中继:${e.message}", e)
        }
    }

    private suspend fun release(key: String, entry: Entry) = withContext(NonCancellable) {
        mutex.withLock {
            entry.inUse--
            entry.lastUsedAt = now()
        }
        scope.launch {
            delay(idleCloseMs + 100)
            val idle = mutex.withLock {
                val current = open[key]
                if (current === entry && entry.inUse == 0 && now() - entry.lastUsedAt >= idleCloseMs) {
                    open.remove(key)
                    true
                } else {
                    false
                }
            }
            if (idle) {
                closeQuietly(entry.link)
                Logger.i(TAG, "${if (entry.link.via == LinkChannel.Via.RELAY) "中继" else "直连"}闲了 ${idleCloseMs / 1000} 秒,已关闭")
            }
        }
    }

    private suspend fun discard(key: String, entry: Entry) = withContext(NonCancellable) {
        mutex.withLock { if (open[key] === entry) open.remove(key) }
        closeQuietly(entry.link)
    }

    private suspend fun closeQuietly(link: LinkChannel) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            link.close()
        } catch (e: Exception) {
            Logger.w(TAG, "关闭通道时出错: ${e.message}")
        }
    }

    /** 内存里区分不同直连码用;不落盘、不进日志 */
    private fun key(code: LinkCode): String = code.mailbox + "|" + code.secret

    private companion object {
        const val TAG = "DirectLinks"
    }
}

/**
 * App 里用的那一个 [LinkPool]:打洞用 [DirectLink](WebRTC 数据通道),中继用 [RelayLink](WebSocket)。
 * 每一步都有时限。
 */
object DirectLinks {
    /** 打洞建立一条直连最多花多久。连得上的时候通常一两秒;到点还没通就当它连不上,去走下一条路 */
    const val CONNECT_LIMIT_MS = 6_000L

    /** 经中继接通最多花多久。通常不到一秒(一次 HTTPS 握手加一次密钥协商) */
    const val RELAY_LIMIT_MS = 5_000L

    /** 多久没有请求就把通道关掉 */
    const val IDLE_CLOSE_MS = 60_000L

    /** 两条路都没连上之后,这么久之内不再重试 */
    const val RETRY_QUIET_MS = 10_000L

    /** 打洞因为网络的原因没通之后,这么久之内直接走中继 */
    const val UDP_BLOCKED_MEMORY_MS = 300_000L

    @Volatile private var pool: LinkPool? = null

    private fun pool(context: Context): LinkPool = pool ?: synchronized(this) {
        pool ?: run {
            val app = context.applicationContext
            LinkPool(
                connectUdp = { code ->
                    DirectLink(code).also { link ->
                        try {
                            runInterruptible(Dispatchers.IO) { link.connect(app, CONNECT_LIMIT_MS) }
                        } catch (e: Throwable) {
                            link.close()     // 被打断(调用方不等了)时 connect 已经自己收拾了,这里再保一次
                            throw e
                        }
                    }
                },
                connectRelay = { code ->
                    RelayLink(code).also { link ->
                        try {
                            runInterruptible(Dispatchers.IO) { link.connect(RELAY_LIMIT_MS) }
                        } catch (e: Throwable) {
                            link.close()
                            throw e
                        }
                    }
                },
            ).also { pool = it }
        }
    }

    /**
     * 经直连(打洞,不通则中继)发一个 POST,等应答收齐。没有现成的通道就先建一条。
     * @throws LinkUnavailable 没连上
     * @throws IOException 连上了,但请求没完成(超时、电脑端报错、中途断了)
     */
    suspend fun post(
        context: Context, code: LinkCode, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)? = null,
    ): LinkReply = pool(context).post(code, path, headers, body, timeoutMs, onBody)

    /**
     * 经直连发一个 GET(如 `/v1/models`),等应答收齐。没连上、出错同 [post]。
     */
    suspend fun get(
        context: Context, code: LinkCode, path: String, headers: Map<String, String>, timeoutMs: Long,
    ): LinkReply = pool(context).request("GET", code, path, headers, ByteArray(0), timeoutMs)

    /** 这个直连码现在是不是有一条现成能用的通道。 */
    suspend fun isOpen(code: LinkCode): Boolean = pool?.isOpen(code) == true

    /** 把所有留着的通道都关掉。 */
    suspend fun closeAll() {
        pool?.closeAll()
    }

    /** 手机换了网络:关掉旧网络上的通道,忘掉旧网络上打洞没通的记录。 */
    suspend fun networkChanged() {
        pool?.networkChanged()
    }

    /** 只给 debug 动作用:跳过打洞,直接走中继。 */
    fun debugSkipUdp(context: Context, skip: Boolean) {
        pool(context).skipUdp = skip
    }
}
