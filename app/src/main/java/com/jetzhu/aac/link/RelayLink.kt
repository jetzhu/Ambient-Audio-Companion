package com.jetzhu.aac.link

import android.os.SystemClock
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.HybridTls
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 经碰头点的中继连到电脑端:打洞打不通时(这个网络不让 UDP 通过,或者两边的路由器打不穿)走这条路。
 *
 * 手机只往外连一条 WebSocket(HTTPS,和上网页一样,几乎哪里都通)到碰头点的 `/r/<信箱名>?role=dial`;
 * 电脑端早就在同一个信箱名下等着,碰头点把两条连接对接起来。之后先做密钥协商([RelayCipher]),
 * 再在上面跑 dc-http/1([DcHttp]),每一帧封成一条 WebSocket 消息。
 *
 * - 流量经过碰头点那台机器,但内容是端到端加密的,它看不到也改不了;
 * - 中继只给带邀请码的用(直连码里带着,见 [LinkCode.invite]),因为它占的是碰头点主人的带宽。
 *
 * 一个实例只连一次;断了就丢掉,重新建一个。
 */
class RelayLink(private val code: LinkCode, private val http: OkHttpClient = HTTP) : LinkChannel {

    override val via = LinkChannel.Via.RELAY

    private val sealing = Sealing(code.secret)
    private val cipher = RelayCipher.create(sealing.relayPsk, isClient = true)

    @Volatile private var socket: WebSocket? = null

    /** 当前这一次尝试的回调对象;旧的尝试、关掉以后迟到的回调都不是它,一律不理 */
    @Volatile private var current: Listener? = null
    @Volatile private var open = false

    /** 握手阶段收到的东西:ByteArray(一条消息)、[Refused](没接上)或 [CLOSED] */
    private val handshake = LinkedBlockingQueue<Any>()
    @Volatile private var secure = false

    private val nextRid = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, LinkedBlockingQueue<Any>>()
    private val sendLock = Any()

    override val isUsable: Boolean get() = open && secure

    /**
     * 建立通道,最多花 limitMs。连不上抛 [IOException](这时已经把自己收拾干净)。
     * 中继上这会儿没有电脑端在等(404)时会再试一次:电脑端的一条等待连接刚被别的手机用掉、新的还没补上时会这样。
     */
    fun connect(limitMs: Long) {
        val invite = code.invite ?: throw IOException("直连码里没有碰头点的邀请码,用不了中继")
        val t0 = SystemClock.elapsedRealtime()
        fun left() = (limitMs - (SystemClock.elapsedRealtime() - t0)).coerceAtLeast(1)
        val request = Request.Builder()
            .url("${code.mailbox}/r/${sealing.relayTopic}?role=dial")
            .header("Authorization", "Bearer $invite")
            .build()
        try {
            var attempt = 0
            while (true) {
                attempt++
                handshake.clear()
                val listener = Listener().also { current = it }      // 先登记,回调可能来得很快
                socket = http.newBuilder().connectTimeout(left(), TimeUnit.MILLISECONDS).build()
                    .newWebSocket(request, listener)
                when (val first = take(left(), "中继没有应答")) {
                    OPENED -> break
                    is Refused -> {
                        current = null
                        socket = null
                        if (first.status == 404 && attempt < DIAL_TRIES && left() > DIAL_RETRY_PAUSE_MS * 2) {
                            Thread.sleep(DIAL_RETRY_PAUSE_MS)
                            continue
                        }
                        throw IOException(
                            when (first.status) {
                                404 -> "电脑端没有在中继上等着(电脑上的直连服务开着吗?配了邀请码吗?)"
                                401 -> "碰头点不认这个邀请码(可能已经被作废)"
                                429, 503 -> "中继的名额或当天的额度用完了"
                                0 -> "连不上碰头点:${first.reason}"
                                else -> "中继答 ${first.status}"
                            },
                        )
                    }
                    else -> throw IOException("中继还没接上就断了")
                }
            }
            val connectedMs = SystemClock.elapsedRealtime() - t0
            val ws = socket ?: throw IOException("中继断了")
            if (!ws.send(cipher.hello.toByteString())) throw IOException("中继发不出去")
            val serverHello = take(left(), "电脑端没有回应握手") as? ByteArray ?: throw IOException("握手时中继断了")
            val confirm = take(left(), "电脑端没有确认密钥") as? ByteArray ?: throw IOException("握手时中继断了")
            try {
                cipher.complete(serverHello)
                if (!cipher.open(confirm).contentEquals(RelayCipher.OK)) throw SecurityException("电脑端的确认不对")
            } catch (e: SecurityException) {
                throw IOException("中继上的握手验证不过(对面不是配对的那台电脑):${e.message}")
            }
            synchronized(sendLock) {
                if (!ws.send(cipher.seal(RelayCipher.OK).toByteString())) throw IOException("中继发不出去")
            }
            secure = true
            Logger.i(
                TAG,
                "中继已接通:共 ${SystemClock.elapsedRealtime() - t0} ms(接上 $connectedMs,试了 $attempt 次)。" +
                    "流量经碰头点 ${code.mailboxHost} 转发,内容端到端加密",
            )
        } catch (e: Exception) {
            close()
            when (e) {
                is IOException, is InterruptedException -> throw e
                else -> throw IOException(e.message ?: e.javaClass.simpleName, e)
            }
        }
    }

    private fun take(timeoutMs: Long, what: String): Any =
        handshake.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw IOException("$what(等了 ${timeoutMs} ms)")

    override fun request(
        method: String, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)?,
    ): DcHttp.Response {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val rid = nextRid.getAndIncrement()
        val queue = LinkedBlockingQueue<Any>()
        pending[rid] = queue
        var gotAny = false
        var sent = false       // 电脑那边可能已经收到了这个请求的一部分
        var over = false       // 应答收完了(或者报了错、连接断了):不用再告诉电脑"不等了"
        try {
            // 先登记再看状态:在这之后断开的,断开的那一刻会往 queue 里放 CLOSED
            if (!isUsable) throw LinkDropped("中继已经断开")
            for (frame in DcHttp.requestFrames(rid, method, path, headers, body)) { sent = true; send(frame, deadline) }
            val collector = DcHttp.Collector()
            while (true) {
                val left = deadline - SystemClock.elapsedRealtime()
                val msg = (if (left > 0) queue.poll(left, TimeUnit.MILLISECONDS) else null)
                    ?: throw IOException("等了 ${timeoutMs / 1000} 秒没有收齐应答")
                if (msg === CLOSED) { over = true; throw if (gotAny) IOException("中继中途断了") else LinkDropped("中继断了") }
                gotAny = true
                val frame = msg as DcHttp.Frame
                if (DcHttp.isLast(frame.type)) over = true
                val done = collector.accept(frame)
                if (onBody != null && frame.type == DcHttp.RES_BODY && frame.payload.isNotEmpty()) onBody(frame.payload)
                done?.let { return it }
            }
        } finally {
            pending.remove(rid)
            // 超时了、被取消了(打断):告诉电脑停下,不然它会把这个请求一直转给模型服务,白占着它
            if (sent && !over) cancel(rid)
        }
    }

    /** 告诉电脑不等这个请求了。尽力而为:不等、不抛(WebSocket 的 send 只是排进队列) */
    private fun cancel(rid: Int) {
        try {
            val ws = socket?.takeIf { isUsable } ?: return
            synchronized(sendLock) { ws.send(cipher.seal(DcHttp.cancelFrame(rid)).toByteString()) }
            Logger.i(TAG, "请求 #$rid 不等了,告诉电脑停下")
        } catch (e: Exception) {
            Logger.w(TAG, "请求 #$rid 不等了,没告诉成电脑:${e.javaClass.simpleName}")
        }
    }

    /** 封一帧发出去。封和发在同一把锁里:计数器的顺序必须和线上的顺序一致。排队的太多时等一等。 */
    private fun send(frame: ByteArray, deadline: Long) {
        while (true) {
            val ws = socket?.takeIf { isUsable } ?: throw LinkDropped("中继已经断开")
            if (ws.queueSize() <= MAX_QUEUED) {
                synchronized(sendLock) {
                    if (!ws.send(cipher.seal(frame).toByteString())) throw LinkDropped("中继发不出去")
                }
                return
            }
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("发送超时")
            Thread.sleep(2)
        }
    }

    override fun close() {
        open = false
        secure = false
        current = null
        socket?.let { if (!it.close(1000, null)) it.cancel() }      // 能好好告别就告别,不能就直接断
        socket = null
        handshake.offer(CLOSED)
        pending.values.forEach { it.offer(CLOSED) }
    }

    private class Refused(val status: Int, val reason: String)

    /** OkHttp 在同一个线程上按顺序回调,所以消息是按收到的顺序解的(计数器靠这个)。 */
    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (this !== current) return webSocket.cancel()
            open = true
            handshake.offer(OPENED)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (this !== current) return
            if (!secure) {
                handshake.offer(bytes.toByteArray())
                return
            }
            val frame = try {
                DcHttp.parse(ByteBuffer.wrap(cipher.open(bytes.toByteArray())))
            } catch (e: SecurityException) {
                Logger.w(TAG, "中继上收到一条验证不过的消息,断开")
                return close()
            } ?: return
            pending[frame.rid]?.offer(frame)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (this === current) close()              // 这条通道上只有二进制消息
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (this === current) close()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (this !== current) return
            if (!open) {
                // 还没接上:握手被拒(有状态码),或者根本连不上碰头点
                handshake.offer(Refused(response?.code ?: 0, t.message ?: t.javaClass.simpleName))
                response?.close()
            } else {
                close()
            }
        }
    }

    companion object {
        private const val TAG = "RelayLink"

        /** 中继上没有电脑端在等时,一共试几次、每次隔多久 */
        private const val DIAL_TRIES = 2
        private const val DIAL_RETRY_PAUSE_MS = 250L

        /** 排着队还没发出去的超过这么多字节就先等等 */
        private const val MAX_QUEUED = 1024 * 1024L

        private val OPENED = Any()
        private val CLOSED = Any()

        /** 每 20 秒一个 ping:连接死了能发现,也让路上的设备别把它当闲置连接掐掉 */
        private val HTTP: OkHttpClient by lazy {
            HybridTls.on(OkHttpClient.Builder()).pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        }
    }
}
