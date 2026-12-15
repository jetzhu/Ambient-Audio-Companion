package com.jetzhu.aac.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * 直连上跑的那层小协议 `dc-http/1`:把一次 HTTP 请求 / 应答拆成数据通道里的若干条消息。
 * 和电脑端的 `dcproto.py` 是同一套。
 *
 * 每条消息:`类型(1 字节) | 请求号 rid(4 字节,大端) | 内容`,整条不超过 [CHUNK]。
 * 请求:REQ_HEAD(JSON:method、path、headers)→ 若干 REQ_BODY → REQ_END。
 * 不等了(时限到了、调用方取消了):发一条 REQ_CANCEL(空的,2026-12-14 起),电脑停下这个请求、断开到上游的连接,
 * 模型服务就不再接着生成;没有应答。老的电脑不认识它,照旧忽略。
 * 应答:RES_HEAD(JSON:status、headers)→ 若干 RES_BODY → RES_END;出错是一条 RES_ERROR。
 * 同一条连接上可以同时有几个请求,靠 rid 区分。
 */
object DcHttp {
    /** 数据通道的名字,电脑端靠它认协议 */
    const val LABEL = "dc-http/1"
    const val CHUNK = 16 * 1024
    const val HEADER = 5
    const val MAX_PAYLOAD = CHUNK - HEADER

    const val REQ_HEAD = 0x01
    const val REQ_BODY = 0x02
    const val REQ_END = 0x03
    const val REQ_CANCEL = 0x04
    const val RES_HEAD = 0x11
    const val RES_BODY = 0x12
    const val RES_END = 0x13
    const val RES_ERROR = 0x1F

    /** 应答最多收多少字节(模型的回答是文本,远用不到;防对面发个没完) */
    const val MAX_RESPONSE = 8 * 1024 * 1024

    class Frame(val type: Int, val rid: Int, val payload: ByteArray)

    class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    fun frame(type: Int, rid: Int, payload: ByteArray = EMPTY, offset: Int = 0, length: Int = payload.size - offset): ByteArray =
        ByteBuffer.allocate(HEADER + length).put(type.toByte()).putInt(rid).put(payload, offset, length).array()

    /** 太短的不是我们的消息,返回 null。 */
    fun parse(data: ByteBuffer): Frame? {
        if (data.remaining() < HEADER) return null
        val type = data.get().toInt() and 0xFF
        val rid = data.getInt()
        return Frame(type, rid, ByteArray(data.remaining()).also { data.get(it) })
    }

    /** 一次请求要发的全部消息,按顺序。 */
    fun requestFrames(rid: Int, method: String, path: String, headers: Map<String, String>, body: ByteArray): List<ByteArray> =
        buildList {
            add(frame(REQ_HEAD, rid, JSON.encodeToString(RequestHead(method, path, headers)).toByteArray()))
            var off = 0
            while (off < body.size) {
                val n = minOf(MAX_PAYLOAD, body.size - off)
                add(frame(REQ_BODY, rid, body, off, n))
                off += n
            }
            add(frame(REQ_END, rid))
        }

    /** 不等这个请求了:让电脑停下它 */
    fun cancelFrame(rid: Int): ByteArray = frame(REQ_CANCEL, rid)

    /** 这条应答消息是不是这个请求的最后一条(收到它以后不用再告诉电脑"不等了") */
    fun isLast(type: Int): Boolean = type == RES_END || type == RES_ERROR

    /** 把一个请求的应答消息一条条喂进来,收齐了给出 [Response]。 */
    class Collector {
        private var status = 0
        private var headers: Map<String, String> = emptyMap()
        private val body = ByteArrayOutputStream()

        /** @return 收齐了返回应答,否则 null;对面报错抛 [LinkRemoteError],应答太大抛 [IOException] */
        fun accept(f: Frame): Response? {
            when (f.type) {
                RES_HEAD -> JSON.decodeFromString<ResponseHead>(String(f.payload)).let { status = it.status; headers = it.headers }
                RES_BODY -> {
                    if (body.size() + f.payload.size > MAX_RESPONSE) throw IOException("应答太大(超过 ${MAX_RESPONSE / 1024 / 1024} MB)")
                    body.write(f.payload)
                }
                RES_END -> return Response(status, headers, body.toByteArray())
                RES_ERROR -> throw LinkRemoteError("电脑端报错:${String(f.payload).take(200)}")
            }
            return null
        }
    }

    @Serializable
    private class RequestHead(val method: String, val path: String, val headers: Map<String, String>)

    @Serializable
    private class ResponseHead(val status: Int = 0, val headers: Map<String, String> = emptyMap())

    private val EMPTY = ByteArray(0)
    private val JSON = Json { ignoreUnknownKeys = true }
}

/**
 * 通道是通的,电脑端的直连服务也收到了请求,但它自己没办成,回了一条 RES_ERROR
 * (比如旧的直连码直通模型服务时,模型服务没开:`upstream: ClientConnectorError`)。
 * 和"没连上"([LinkUnavailable])、"等不到应答"(普通的 [IOException])区分开,好跟用户说清楚是哪一头的问题。
 */
class LinkRemoteError(message: String) : IOException(message)
