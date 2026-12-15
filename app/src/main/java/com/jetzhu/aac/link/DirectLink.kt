package com.jetzhu.aac.link

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.util.Log
import com.jetzhu.aac.BuildConfig
import com.jetzhu.aac.core.Logger
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.Logging
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一条到自己电脑的直连:WebRTC 数据通道,两边各自在自己的路由器上"打洞",数据不经过任何第三方。
 *
 * 建立的过程(都在 [connect] 里,有总时限):
 * 0. 挑 STUN 服务器:先问公共的,一个都问不到才用自己的([StunChooser]);两档都问不到就不往下走了;
 * 1. 收集自己的候选地址(本机的;问 STUN 得到的公网地址);
 * 2. 把 offer(候选地址 + DTLS 证书指纹)用配对密钥封好([Sealing]),放到碰头点([Mailbox]);
 * 3. 电脑端取走,回一封封好的 answer;
 * 4. 两边按对方的候选地址互相发包(ICE),通了之后做 DTLS 握手,数据通道打开。
 *
 * 之后的请求走 [DcHttp] 那层小协议,碰头点不再参与。指纹在封好的信里,所以握手的对方只能是拿着同一个配对密钥的那台电脑。
 *
 * 一个实例只连一次;断了就丢掉,重新建一个。方法都是阻塞的,在工作线程上调用(见 [DirectLinks])。
 * 日志里只写耗时和候选地址的种类,不写地址。
 */
class DirectLink(private val code: LinkCode) : LinkChannel {
    override val via = LinkChannel.Via.UDP

    private val sealing = Sealing(code.secret)
    private val mailbox = Mailbox(code.mailbox, code.invite)

    /** 保护 [pc] / [dc] 的创建、使用和销毁:销毁之后再碰它们会崩在原生代码里 */
    private val lock = Any()
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null

    private val nextRid = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, LinkedBlockingQueue<Any>>()
    private val opened = CountDownLatch(1)

    @Volatile private var channelOpen = false
    @Volatile private var iceState = PeerConnection.IceConnectionState.NEW
    @Volatile private var lastCandidateAt = 0L
    private val hostCount = AtomicInteger()
    private val srflxCount = AtomicInteger()

    /** 现在能不能发请求:通道开着,而且 ICE 没在"断开"状态(换了网络之后会先进这个状态) */
    override val isUsable: Boolean
        get() = channelOpen &&
            (iceState == PeerConnection.IceConnectionState.CONNECTED || iceState == PeerConnection.IceConnectionState.COMPLETED)

    /**
     * 建立连接,最多花 limitMs。连不上抛 [IOException](这时已经把自己收拾干净)。
     * 进程里第一次用时还要先加载 WebRTC 的库(一次性的,不算在 limitMs 里:时限管的是网络,不是加载)。
     */
    fun connect(context: Context, limitMs: Long) {
        // 先挑 STUN(要等网络,算在时限里)。放在加载 WebRTC 之前:两档都问不到时连库都不用加载
        val stun = stunChooser.choose(code.stun, code.stunOwn, activeNetwork(context))
        if (stun.tier == StunChooser.Tier.NONE) {
            throw NoUdpPath("STUN ${stun.describe()}(这个网络多半不让 UDP 通过)")
        }
        val factory = factory(context)
        val t0 = SystemClock.elapsedRealtime() - stun.waitedMs
        fun spent() = SystemClock.elapsedRealtime() - t0
        fun left() = (limitMs - spent()).coerceAtLeast(1)
        try {
            val servers = stun.servers.map { PeerConnection.IceServer.builder(it).createIceServer() }
            val rc = PeerConnection.RTCConfiguration(servers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            }
            val peer = factory.createPeerConnection(rc, PcObserver()) ?: throw IOException("建不了连接对象")
            synchronized(lock) { pc = peer }
            // 有序、可靠(不设重传上限):上面跑的是请求 / 应答,不能丢不能乱
            val channel = peer.createDataChannel(DcHttp.LABEL, DataChannel.Init().apply { ordered = true })
            synchronized(lock) { dc = channel }
            channel.registerObserver(DcObserver(channel))

            val offer = SdpWait().also { peer.createOffer(it, MediaConstraints()) }.await("createOffer", left())
                ?: throw IOException("没有生成 offer")
            SdpWait().also { peer.setLocalDescription(it, offer) }.await("setLocalDescription", left())

            // 候选地址收齐了再发(一次发完,不分批):少一轮和碰头点的来回
            val gatheredAll = awaitCandidates(minOf(GATHER_CAP_MS, left() / 2), needSrflx = servers.isNotEmpty())
            if (servers.isNotEmpty() && srflxCount.get() == 0) {
                // 刚才还答了的 STUN,这会儿库去问却一个公网地址都没问到:不必再等电脑端的回应和打洞超时,直接换路
                throw NoUdpPath("STUN 没有应答(这个网络多半不让 UDP 通过)")
            }
            val offerSdp = peer.localDescription.description
            val gatheredMs = spent()

            val sid = sealing.newSid()
            mailbox.post(sealing.offerTopic, sealing.seal(Sealing.KIND_OFFER, sealing.offerTopic, sid, offerSdp), left())
            val postedMs = spent()

            val answerTopic = sealing.answerTopic(sid)
            val waitS = ((left() - ANSWER_SLACK_MS) / 1000).toInt().coerceIn(1, MAX_ANSWER_WAIT_S)
            val blob = mailbox.get(answerTopic, waitS, waitS * 1000L + ANSWER_SLACK_MS)
                ?: throw IOException("电脑端没有回应(电脑上的直连服务开着吗?)")
            val answer = try {
                sealing.open(Sealing.KIND_ANSWER, answerTopic, blob, expectSid = sid)
            } catch (e: SecurityException) {
                throw IOException("电脑端的回应验证不过:${e.message}")
            }
            val answerMs = spent()

            SdpWait().also { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer.sdp)) }
                .await("setRemoteDescription", left())
            if (!opened.await(left(), TimeUnit.MILLISECONDS)) {
                throw NoUdpPath("两边互相连不上(ICE 状态 $iceState;多半是有一边的网络不让 UDP 通过)")
            }
            Logger.i(
                TAG,
                "直连已建立:共 ${spent()} ms(收集候选 $gatheredMs${if (gatheredAll) "" else ",没收齐"}," +
                    "发出 offer $postedMs,收到 answer $answerMs);" +
                    "本端候选 ${candidateSummary(offerSdp)},对端候选 ${candidateSummary(answer.sdp)};" +
                    "时钟差 ${answer.skewMs} ms;STUN ${stun.describe()};走的是 ${selectedPath()}",
            )
        } catch (e: Exception) {
            close()
            when (e) {
                is IOException, is InterruptedException -> throw e
                else -> throw IOException(e.message ?: e.javaClass.simpleName, e)
            }
        }
    }

    /**
     * 等候选地址。不等 WebRTC 的"收集完成"信号:这个版本的库里它可能比候选地址来得还早(那时发出去的 offer 里一个地址都没有),
     * 也可能晚几百毫秒。规则:该有的种类都有了(本机的;配了 STUN 时还要有公网的)而且 [GATHER_SETTLE_MS] 内没有新的,就算收齐;
     * 最多等 capMs,到点有什么发什么。
     * @return 是不是收齐了
     */
    private fun awaitCandidates(capMs: Long, needSrflx: Boolean): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < capMs) {
            val have = hostCount.get() > 0 && (!needSrflx || srflxCount.get() > 0)
            if (have && SystemClock.elapsedRealtime() - lastCandidateAt >= GATHER_SETTLE_MS) return true
            Thread.sleep(5)
        }
        return false
    }

    /**
     * 发一个请求,等应答收齐(阻塞)。
     * @param timeoutMs 从发出到收齐的总时限
     * @throws LinkDropped 连接在收到任何应答之前断了
     * @throws IOException 超时、电脑端报错、中途断了
     */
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
            if (!channelOpen) throw LinkDropped("直连已经断开")
            for (frame in DcHttp.requestFrames(rid, method, path, headers, body)) { sent = true; send(frame, deadline) }
            val collector = DcHttp.Collector()
            while (true) {
                val left = deadline - SystemClock.elapsedRealtime()
                val msg = (if (left > 0) queue.poll(left, TimeUnit.MILLISECONDS) else null)
                    ?: throw IOException("等了 ${timeoutMs / 1000} 秒没有收齐应答")
                if (msg === CLOSED) { over = true; throw if (gotAny) IOException("直连中途断了") else LinkDropped("直连断了") }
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

    /** 告诉电脑不等这个请求了。尽力而为:不等、不抛 */
    private fun cancel(rid: Int) {
        try {
            synchronized(lock) {
                dc?.takeIf { channelOpen }?.send(DataChannel.Buffer(ByteBuffer.wrap(DcHttp.cancelFrame(rid)), true))
            }
            Logger.i(TAG, "请求 #$rid 不等了,告诉电脑停下")
        } catch (e: Exception) {
            Logger.w(TAG, "请求 #$rid 不等了,没告诉成电脑:${e.javaClass.simpleName}")
        }
    }

    /** 发一条消息。发送缓冲里积得太多时等一等(大的请求体会分成很多条)。 */
    private fun send(message: ByteArray, deadline: Long) {
        while (true) {
            synchronized(lock) {
                val channel = dc?.takeIf { channelOpen } ?: throw LinkDropped("直连已经断开")
                if (channel.bufferedAmount() <= MAX_BUFFERED) {
                    if (!channel.send(DataChannel.Buffer(ByteBuffer.wrap(message), true))) throw LinkDropped("直连发不出去")
                    return
                }
            }
            if (SystemClock.elapsedRealtime() > deadline) throw IOException("发送超时")
            Thread.sleep(2)
        }
    }

    /** 关掉并释放。可以重复调用;之后这个实例不能再用。 */
    override fun close() {
        channelOpen = false
        synchronized(lock) {
            dc?.let {
                it.unregisterObserver()
                it.close()
                it.dispose()
            }
            dc = null
            pc?.let {
                it.close()
                it.dispose()
            }
            pc = null
        }
        failPending()
    }

    /** 让正在等应答的请求马上知道连接没了,而不是等到各自超时。 */
    private fun failPending() {
        pending.values.forEach { it.offer(CLOSED) }
    }

    /** 实际走通的那一对候选地址的种类,如 `srflx/udp ↔ srflx/udp`(都是 host = 同一个网络里;srflx = 经过了路由器的地址转换)。 */
    private fun selectedPath(): String = try {
        val done = CountDownLatch(1)
        var text = "?"
        val peer = synchronized(lock) { pc }
        peer?.getStats { report ->
            val stats = report.statsMap
            val transport = stats.values.firstOrNull { it.type == "transport" }?.members
            val pairId = transport?.get("selectedCandidatePairId") as? String
            val pair = stats[pairId]?.members
            if (pair != null) {
                fun kind(idKey: String): String =
                    stats[pair[idKey] as? String]?.members?.let { "${it["candidateType"]}/${it["protocol"]}" } ?: "?"
                text = "${kind("localCandidateId")} ↔ ${kind("remoteCandidateId")}"
            }
            // 加密层的版本和套件(密钥交换用的组这里读不到,在电脑端的日志里)
            val dtls = dtlsVersionName(transport?.get("tlsVersion") as? String)
            if (dtls != null) text += ",$dtls ${transport?.get("dtlsCipher") ?: "?"}"
            done.countDown()
        }
        done.await(STATS_WAIT_MS, TimeUnit.MILLISECONDS)
        text
    } catch (e: Exception) {
        "?"
    }

    /** 统计里的版本是十六进制的协议号:FEFC = DTLS 1.3(混合密钥交换只在 1.3 里),FEFD = DTLS 1.2。 */
    private fun dtlsVersionName(hex: String?): String? = when (hex?.uppercase()) {
        null, "" -> null
        "FEFC" -> "DTLS 1.3"
        "FEFD" -> "DTLS 1.2"
        else -> "DTLS 0x$hex"
    }

    private class SdpWait : SdpObserver {
        private val latch = CountDownLatch(1)
        @Volatile private var sdp: SessionDescription? = null
        @Volatile private var error: String? = null

        fun await(what: String, timeoutMs: Long): SessionDescription? {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw IOException("$what 超时")
            error?.let { throw IOException("$what 失败:$it") }
            return sdp
        }

        override fun onCreateSuccess(d: SessionDescription) {
            sdp = d
            latch.countDown()
        }

        override fun onSetSuccess() = latch.countDown()

        override fun onCreateFailure(e: String?) {
            error = e ?: "?"
            latch.countDown()
        }

        override fun onSetFailure(e: String?) {
            error = e ?: "?"
            latch.countDown()
        }
    }

    // 下面两个观察者的回调都在 WebRTC 自己的线程上:只记状态、往队列里放东西,不在里面调用会阻塞的 WebRTC 方法

    private inner class DcObserver(private val channel: DataChannel) : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            val state = try {
                channel.state()
            } catch (e: IllegalStateException) { // 已经释放了
                DataChannel.State.CLOSED
            }
            when (state) {
                DataChannel.State.OPEN -> {
                    channelOpen = true
                    opened.countDown()
                }
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> {
                    channelOpen = false
                    failPending()
                }
                else -> Unit
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            // buffer.data 只在这个回调里有效,parse 会把内容拷出来
            val frame = DcHttp.parse(buffer.data) ?: return
            pending[frame.rid]?.offer(frame)
        }
    }

    private inner class PcObserver : PeerConnection.Observer {
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            iceState = state
            if (state == PeerConnection.IceConnectionState.FAILED || state == PeerConnection.IceConnectionState.CLOSED) {
                channelOpen = false
                failPending()
            }
        }

        override fun onIceCandidate(candidate: IceCandidate) {
            lastCandidateAt = SystemClock.elapsedRealtime()
            when {
                " typ host" in candidate.sdp -> hostCount.incrementAndGet()
                " typ srflx" in candidate.sdp -> srflxCount.incrementAndGet()
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    companion object {
        private const val TAG = "DirectLink"

        /** 收集候选地址最多等多久;到点有什么发什么 */
        private const val GATHER_CAP_MS = 3_000L

        /** 该有的候选地址都有了之后,这么久没有新的就算收齐 */
        private const val GATHER_SETTLE_MS = 100L

        /** 等 answer 时,给和碰头点之间的网络来回留的余量 */
        private const val ANSWER_SLACK_MS = 500L

        /**
         * 最多让碰头点等电脑端的 answer 多少秒。电脑端的直连服务开着时,它一直在碰头点等着,offer 一到就回
         * (实测十几到几百毫秒);等几秒还没有,就是没开着,不必把整个时限等完。
         */
        private const val MAX_ANSWER_WAIT_S = 3

        /** 发送缓冲里超过这么多就先等等 */
        private const val MAX_BUFFERED = 1024 * 1024L
        private const val STATS_WAIT_MS = 2_000L

        /** 放进等应答的队列里,表示"连接没了" */
        private val CLOSED = Any()

        /** 见 [factory] 里的说明。 */
        private const val DTLS_FIELD_TRIALS = "WebRTC-EnableDtlsPqc/Enabled/"

        /** 整个进程共用一个:它记着"在这个网络上公共的 STUN 问不到" */
        private val stunChooser = StunChooser()

        /** 现在用的是哪个网络(只用来比较是不是换了网络);读不到就是 null */
        private fun activeNetwork(context: Context): Any? = try {
            context.getSystemService(ConnectivityManager::class.java)?.activeNetwork?.networkHandle
        } catch (e: Exception) {
            null
        }

        private var factory: PeerConnectionFactory? = null

        /** 第一次用时加载 WebRTC 的原生库(约十几 MB,只加载一次);之后一直留着。 */
        @Synchronized
        private fun factory(context: Context): PeerConnectionFactory = factory ?: run {
            val t0 = SystemClock.elapsedRealtime()
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    // 打开 DTLS 握手里的抗量子混合密钥交换(X25519MLKEM768)。这个版本的库带着它,但默认不用:
                    // 没有这个开关时,电脑那头报了混合的,这头只挑经典的 X25519(2026-12-08 实测)。
                    // 协商结果手机这头读不到(统计里只有版本和加密套件),看电脑端直连服务的日志:"密钥交换 … X25519MLKEM768"。
                    // 升级这个库以后要重新看一眼:开关是实验性质的,名字可能变,变了就悄悄退回经典的。
                    .setFieldTrials(DTLS_FIELD_TRIALS)
                    // 库自己的日志很多(每次连接几十行,还带着本机的网络信息):只留警告以上的,而且只在 debug 包里输出
                    .setInjectableLogger(
                        { message, _, tag -> if (BuildConfig.DEBUG) Log.w("AAC/webrtc", "$tag: ${message.trimEnd()}") },
                        Logging.Severity.LS_WARNING,
                    )
                    .createInitializationOptions(),
            )
            PeerConnectionFactory.builder().createPeerConnectionFactory().also {
                factory = it
                Logger.i(TAG, "WebRTC 已加载(${SystemClock.elapsedRealtime() - t0} ms)")
            }
        }

        /** SDP 里各种候选地址有几个,如 `{host/udp=1, srflx/udp=1}`;只数种类,不带地址。 */
        internal fun candidateSummary(sdp: String): String {
            val counts = sortedMapOf<String, Int>()
            for (line in sdp.lineSequence()) {
                if (!line.startsWith("a=candidate:")) continue
                val parts = line.trim().split(" ")
                val typ = parts.indexOf("typ")
                if (typ in 3 until parts.size - 1) counts.merge("${parts[typ + 1]}/${parts[2].lowercase()}", 1, Int::plus)
            }
            return if (counts.isEmpty()) "没有" else counts.toString()
        }
    }
}
