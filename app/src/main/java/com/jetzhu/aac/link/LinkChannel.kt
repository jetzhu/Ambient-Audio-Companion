package com.jetzhu.aac.link

import java.io.IOException

/**
 * 一条已经连到电脑端的通道,不管它是怎么连上的。上面跑的都是 dc-http/1([DcHttp]):
 *
 * - [Via.UDP]:打洞直连([DirectLink]),手机和电脑之间点对点;
 * - [Via.RELAY]:经碰头点的中继([RelayLink]),打洞打不通时用。内容端到端加密,碰头点只搬运密文。
 *
 * 方法都是阻塞的,在工作线程上调用(见 [DirectLinks])。
 */
interface LinkChannel {
    enum class Via { UDP, RELAY }

    val via: Via

    /** 现在能不能发请求 */
    val isUsable: Boolean

    /**
     * 发一个请求,等应答收齐(阻塞)。
     * @param timeoutMs 从发出到收齐的总时限
     * @param onBody 应答正文每到一块就交给它(在收消息的线程上;流式的模型回答要边到边用);收齐的应答里照样有整段正文
     * @throws LinkDropped 通道在收到任何应答之前断了
     * @throws IOException 超时、电脑端报错、中途断了
     */
    fun request(
        method: String, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long,
        onBody: ((ByteArray) -> Unit)? = null,
    ): DcHttp.Response

    /** 关掉并释放。可以重复调用;之后这个实例不能再用。 */
    fun close()
}

/** 通道在请求得到任何应答之前就断了(可以换一条新的再试一次)。 */
class LinkDropped(message: String) : IOException(message)

/**
 * 打洞没打通,而且看起来是网络的原因(这个网络不让 UDP 通过,或者两边的路由器打不穿),不是电脑端没开。
 * [DirectLinks] 据此记住"这里打洞不通",接下来一段时间直接走中继,不再每次白等。
 */
class NoUdpPath(message: String) : IOException(message)
