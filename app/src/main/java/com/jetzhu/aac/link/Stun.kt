package com.jetzhu.aac.link

import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Executors

/*
 * STUN:问一句"我的公网地址是什么",以及先问谁、后问谁。
 *
 * 打洞要靠 STUN 知道自己在路由器外面的地址。直连码里的服务器分两档(jet 2026-12-08 定的):
 * - 公共的([LinkCode.stun]):先用它们;
 * - 自己的([LinkCode.stunOwn]):公共的一个都问不到时才用。
 *
 * 做法(电脑端是同一套,见 companion 的 link/stun.py)。每次要建一条直连之前,自己先发一轮最简单的 STUN 请求:
 * 1. 同时问所有公共的,每个最多发 3 次(第 0 / 0.2 / 0.45 秒)。有一个答了就定下来:用公共的,不碰自己的;
 * 2. 0.8 秒内一个都没答,再同样地问自己的。答了就用自己的,并且记住"在这个网络上公共的问不到",
 *    接下来 2 分钟里新的直连直接问自己的,不再每次白等那 0.8 秒;换了网络、或者过了 2 分钟,重新从公共的问起;
 * 3. 自己的也没答:这个网络多半不让 UDP 出去,不必再等打洞,直接换路(中继)。
 *    如果第 2 步走的是记住的近路,这里会回头把公共的再问一遍才下结论。
 *
 * 为什么不把两档都交给 WebRTC 的库:它同时问所有给它的服务器,不分先后,做不到"公共的不行才用自己的"。
 * 先问这一遍还有一个好处:两档都问不到时最多 1.6 秒就知道了,不用等库里收集候选地址的 3 秒。
 *
 * 请求只有协议规定的 20 个字节(类型、长度、固定的魔数、随机的事务号),没有任何能认出这个 App 或这个用户的东西。
 * STUN 服务器的运营者看得到的是:发请求的公网地址和时间。
 */

/** STUN 报文(RFC 8489):只做 Binding 这一问一答。 */
internal object StunMessage {
    const val MAGIC_COOKIE = 0x2112A442
    private const val BINDING_REQUEST = 0x0001
    private const val BINDING_SUCCESS = 0x0101
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020
    const val HEADER_SIZE = 20
    const val TXID_SIZE = 12

    class Mapped(val address: InetAddress, val port: Int)

    /** 一个不带任何属性的 Binding 请求:20 个字节。 */
    fun bindingRequest(txid: ByteArray): ByteArray {
        require(txid.size == TXID_SIZE) { "事务号要 12 个字节" }
        return ByteBuffer.allocate(HEADER_SIZE).putShort(BINDING_REQUEST.toShort()).putShort(0).putInt(MAGIC_COOKIE).put(txid).array()
    }

    /** 是对 [txid] 那个请求的成功应答,就返回它报的地址和端口;别的一律 null。只看 data 的前 [length] 个字节。 */
    fun parseBindingResponse(data: ByteArray, length: Int, txid: ByteArray): Mapped? {
        if (length < HEADER_SIZE || length > data.size) return null
        val buf = ByteBuffer.wrap(data, 0, length)
        val type = buf.short.toInt() and 0xFFFF
        val bodyLength = buf.short.toInt() and 0xFFFF
        if (type != BINDING_SUCCESS || buf.int != MAGIC_COOKIE) return null
        for (i in 0 until TXID_SIZE) if (data[8 + i] != txid[i]) return null
        if (bodyLength % 4 != 0 || HEADER_SIZE + bodyLength > length) return null
        var xored: Mapped? = null
        var plain: Mapped? = null
        var pos = HEADER_SIZE
        val end = HEADER_SIZE + bodyLength
        while (pos + 4 <= end) {
            val attrType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val attrLength = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            if (pos + 4 + attrLength > end) return null
            when (attrType) {
                ATTR_XOR_MAPPED_ADDRESS -> if (xored == null) xored = address(data, pos + 4, attrLength, txid, true)
                ATTR_MAPPED_ADDRESS -> if (plain == null) plain = address(data, pos + 4, attrLength, txid, false)
            }
            pos += 4 + attrLength + (4 - attrLength % 4) % 4
        }
        return xored ?: plain
    }

    private fun address(data: ByteArray, at: Int, length: Int, txid: ByteArray, xored: Boolean): Mapped? {
        if (length < 4) return null
        val family = data[at + 1].toInt() and 0xFF
        var port = ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
        val raw = data.copyOfRange(at + 4, at + length)
        if (!(family == 1 && raw.size == 4) && !(family == 2 && raw.size == 16)) return null
        if (xored) {
            port = port xor (MAGIC_COOKIE ushr 16)
            val mask = ByteBuffer.allocate(4 + TXID_SIZE).putInt(MAGIC_COOKIE).put(txid).array()
            for (i in raw.indices) raw[i] = (raw[i].toInt() xor mask[i].toInt()).toByte()
        }
        return Mapped(InetAddress.getByAddress(raw), port)
    }

    /**
     * `stun:主机[:端口]` → (主机, 端口),端口不写就是 3478,IPv6 地址写在方括号里。
     * 别的写法(`stuns:`、`turn:` …)返回 null:这里只会用 UDP 问。
     */
    fun parseUrl(url: String): Pair<String, Int>? {
        if (!url.startsWith("stun:", ignoreCase = true)) return null
        val rest = url.substring(5)
        val host: String
        val portText: String
        if (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close < 0) return null
            host = rest.substring(1, close)
            val tail = rest.substring(close + 1)
            if (tail.isNotEmpty() && !tail.startsWith(":")) return null
            portText = tail.removePrefix(":")
        } else {
            host = rest.substringBefore(':')
            portText = rest.substringAfter(':', "")
        }
        if (host.isEmpty() || host.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-:") }) return null
        if (portText.isEmpty()) return host to 3478
        if (portText.length > 5 || portText.any { it !in '0'..'9' }) return null
        val port = portText.toInt()
        return if (port in 1..65535) host to port else null
    }
}

/** 真的去问。阻塞,在工作线程上调用。 */
internal object StunProbe {
    /** 每个服务器在这几个时刻各发一次(UDP 会丢包) */
    private val SEND_AT_MS = longArrayOf(0, 200, 450)

    /** 一档最多等多久 */
    const val WINDOW_MS = 800L
    private const val POLL_MS = 20

    /** 域名解析没有时限可设,所以放到别的线程上去做:解析卡住时这里照样按时结束 */
    private val resolver = Executors.newCachedThreadPool { r -> Thread(r, "aac-stun-dns").apply { isDaemon = true } }
    private val random = SecureRandom()

    private class Target(val url: String, val host: String, val port: Int) {
        val txid = ByteArray(StunMessage.TXID_SIZE).also { random.nextBytes(it) }
        @Volatile var address: InetAddress? = null
        @Volatile var failed = false
        var firstSentAt = 0L
        var sent = 0
    }

    /**
     * 同时问 [urls] 里的每一个 STUN 服务器,返回最先答上来的那个;[windowMs] 内都没答返回 null。
     * 域名解析不出来、发不出去、没有应答,都只是"没答",不抛异常。
     * @throws InterruptedException 调用方不等了
     */
    fun firstAnswer(urls: List<String>, windowMs: Long = WINDOW_MS): String? {
        val targets = urls.distinct().mapNotNull { url -> StunMessage.parseUrl(url)?.let { Target(url, it.first, it.second) } }
        if (targets.isEmpty()) return null
        fun now() = System.nanoTime() / 1_000_000
        val deadline = now() + windowMs
        for (t in targets) {
            resolver.execute {
                try {
                    val all = InetAddress.getAllByName(t.host)
                    // 手机的 IPv4 路由总是有的(纯 IPv6 的移动网络上系统会转成 IPv6),所以有 IPv4 地址就用它
                    t.address = all.firstOrNull { it is Inet4Address } ?: all.first()
                } catch (e: Exception) {
                    t.failed = true
                }
            }
        }
        val socket = try {
            DatagramSocket()
        } catch (e: IOException) {
            return null
        }
        try {
            socket.soTimeout = POLL_MS
            val buf = ByteArray(1500)
            val packet = DatagramPacket(buf, buf.size)
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val t = now()
                if (t >= deadline || targets.all { it.failed }) return null
                for (target in targets) {
                    val address = target.address ?: continue
                    if (target.failed || target.sent >= SEND_AT_MS.size) continue
                    if (target.sent == 0) target.firstSentAt = t
                    if (t - target.firstSentAt < SEND_AT_MS[target.sent]) continue
                    try {
                        val request = StunMessage.bindingRequest(target.txid)   // 重发用同一个事务号
                        socket.send(DatagramPacket(request, request.size, address, target.port))
                        target.sent++
                    } catch (e: IOException) {      // 比如这个网络上没有通往那个地址的路由
                        target.failed = true
                    }
                }
                try {
                    packet.setData(buf, 0, buf.size)
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: IOException) {
                    continue
                }
                for (target in targets) {
                    if (target.sent > 0 && StunMessage.parseBindingResponse(buf, packet.length, target.txid) != null) return target.url
                }
            }
        } finally {
            socket.close()
        }
    }
}

/**
 * 按上面的规则给一条新的直连挑 STUN 服务器。[probe] 和 [now] 可以换掉,测试时不用真的等。
 * 记着的东西只在内存里,进程没了就没了。
 */
class StunChooser(
    private val probe: (List<String>) -> String? = { StunProbe.firstAnswer(it) },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val memoryMs: Long = PUBLIC_DOWN_MEMORY_MS,
) {
    enum class Tier {
        /** 公共的有应答:用公共的 */
        PUBLIC,

        /** 公共的问不到,自己的有应答:用自己的 */
        OWN,

        /** 配了,但都问不到 */
        NONE,

        /** 直连码里一个 STUN 都没有 */
        OFF,
    }

    class Choice(
        /** 交给 WebRTC 的 STUN 服务器(整一档);空 = 这一次不用 STUN */
        val servers: List<String>,
        val tier: Tier,
        /** 这一次没问公共的:不久前在同一个网络上刚问过,没有应答 */
        val skippedPublic: Boolean,
        /** 挑的过程花了多久 */
        val waitedMs: Long,
    ) {
        /** 给日志看的一句话,不带服务器的名字 */
        fun describe(): String = when (tier) {
            Tier.PUBLIC -> "公共的(问了 $waitedMs ms)"
            Tier.OWN -> "自己的(${if (skippedPublic) "不久前公共的没有应答,这次没再问" else "公共的都没有应答"},共 $waitedMs ms)"
            Tier.NONE -> "都没有应答(问了 $waitedMs ms)"
            Tier.OFF -> "没有配"
        }
    }

    private var publicDownAt: Long? = null
    private var publicDownOn: Pair<Any?, List<String>>? = null

    /**
     * @param public 先用的(公共的)STUN 服务器
     * @param own 公共的一个都问不到时才用的(自己的)
     * @param network 现在用的是哪个网络(Wi-Fi、移动网络各不相同;认不出来就给 null)。换了网络,记着的"公共的问不到"就作废
     */
    @Synchronized
    fun choose(public: List<String>, own: List<String>, network: Any?): Choice {
        val t0 = now()
        fun done(servers: List<String>, tier: Tier, skipped: Boolean = false) = Choice(servers, tier, skipped, now() - t0)

        val first = public.filter { StunMessage.parseUrl(it) != null }.distinct()
        val second = own.filter { StunMessage.parseUrl(it) != null && it !in first }.distinct()
        if (first.isEmpty() && second.isEmpty()) return done(emptyList(), Tier.OFF)
        // 记着"这个网络上公共的问不到"而且还有自己的可用:先走近路
        val downAt = publicDownAt
        val shortcut = first.isNotEmpty() && second.isNotEmpty() && downAt != null &&
            publicDownOn == (network to first) && now() - downAt < memoryMs
        if (first.isNotEmpty() && !shortcut) {
            if (probe(first) != null) {
                publicDownAt = null
                return done(first, Tier.PUBLIC)
            }
        }
        if (second.isNotEmpty()) {
            if (probe(second) != null) {
                if (!shortcut && first.isNotEmpty()) {      // 从发现的那一刻记起;走近路时不续期
                    publicDownAt = now()
                    publicDownOn = network to first
                }
                return done(second, Tier.OWN, skipped = shortcut)
            }
            if (shortcut) {                                 // 近路没走通:把公共的再问一遍才下结论
                publicDownAt = null
                if (probe(first) != null) return done(first, Tier.PUBLIC)
            }
        }
        publicDownAt = null
        return done(emptyList(), Tier.NONE)
    }

    companion object {
        /** 发现公共的问不到之后,多久之内(在同一个网络上)直接问自己的 */
        const val PUBLIC_DOWN_MEMORY_MS = 120_000L
    }
}
