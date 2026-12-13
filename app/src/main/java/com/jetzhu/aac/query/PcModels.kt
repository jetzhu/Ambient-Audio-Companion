package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.link.DirectLinks
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.link.LinkDropped
import com.jetzhu.aac.link.LinkRemoteError
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.link.LinkUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

/**
 * 问电脑"你那边有哪些模型"(`GET /v1/models`,OpenAI 的格式 `{"data":[{"id":…}]}`),好把模型名替用户填上。
 * 走的路和真正调用模型时一样:经直连码(设备码时由电脑的前门转给它的模型服务)。
 *
 * 起因(jet 2026-12-12):在 Samsung 上点「用「我的电脑」的码」只填了码,模型名还空着,
 * 自己的模型就一直不出现在对话页的模型列表里,直到手动敲进 ornith-35b 这样的名字。
 *
 * 日志里只有个数和状态码,没有模型名、码、key。
 */
object PcModels {
    private const val TAG = "PcModels"
    const val PATH = "/v1/models"

    /** 等应答最多 10 秒。建通道另有自己的时限(打洞 6 秒、中继 5 秒),整件事再兜一个总时限 */
    const val RESPONSE_LIMIT_MS = 10_000L
    const val TOTAL_LIMIT_MS = 25_000L

    /** 为什么没拿到 */
    enum class Problem {
        /** 连不上电脑(直连、中继都没通,通道在应答之前就断了,或者整件事超时) */
        UNREACHABLE,
        /**
         * 电脑上没配模型服务,或者它的模型服务连不上:前门 502/503/504,
         * 或者直连服务自己报错([LinkRemoteError],旧的直连码直通模型服务、模型服务没开时就是这样)
         */
        NO_MODEL_SERVICE,
        /** 连上了,但没等到完整的应答(等应答超时、应答到一半断了) */
        NO_ANSWER,
        /**
         * 401/403:那边不让查。这时码已经过了握手(码不对是连不上,算 [UNREACHABLE]),
         * 所以是模型服务不认 key(旧的直连码直通 vLLM --api-key 时),或者直连服务、前门不许问这个路径
         */
        REFUSED,
        /** 404/405:模型服务不提供模型列表(有的模型服务没有 GET /v1/models),只能手填 */
        UNSUPPORTED,
        /** 别的错误状态码,或者应答看不懂 */
        BAD_REPLY,
        /** 问到了,但一个模型都没有 */
        EMPTY,
    }

    sealed class Outcome {
        data class Ok(val ids: List<String>) : Outcome()
        data class Failed(val problem: Problem) : Outcome()
    }

    /** 拿到模型列表以后该怎么填 */
    sealed class Fill {
        /** 直接填(原来是空的) */
        data class Set(val id: String) : Fill()
        /** 原来填着别的:先问一句要不要换 */
        data class AskReplace(val current: String, val id: String) : Fill()
        /** 原来填的就是它:什么都不用做 */
        data class Already(val id: String) : Fill()
        /** 有好几个:让用户挑一个(挑了就算同意换) */
        data class Choose(val ids: List<String>, val current: String) : Fill()
    }

    /**
     * 解析 `/v1/models` 的应答:取 `data[].id`,去掉空的、重复的,顺序照旧。看不懂返回 null。
     * (Ollama、vLLM 在 /v1/models 上答的都是这个 OpenAI 格式。)
     */
    internal fun parse(json: String): List<String>? {
        val o = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        val data = o.optJSONArray("data") ?: return null
        val ids = LinkedHashSet<String>()
        for (i in 0 until data.length()) {
            data.optJSONObject(i)?.optString("id")?.trim()?.takeIf { it.isNotEmpty() }?.let { ids += it }
        }
        return ids.toList()
    }

    /** 应答 → 结果(和网络无关,单元测试用) */
    internal fun outcome(status: Int, body: String): Outcome = when (status) {
        in 200..299 -> when (val ids = parse(body)) {
            null -> Outcome.Failed(Problem.BAD_REPLY)
            else -> if (ids.isEmpty()) Outcome.Failed(Problem.EMPTY) else Outcome.Ok(ids)
        }
        401, 403 -> Outcome.Failed(Problem.REFUSED)
        404, 405 -> Outcome.Failed(Problem.UNSUPPORTED)
        502, 503, 504 -> Outcome.Failed(Problem.NO_MODEL_SERVICE)
        else -> Outcome.Failed(Problem.BAD_REPLY)
    }

    /**
     * 填的规矩:只有一个模型时,原来空着就直接填,原来是它就不动,原来是别的先问;好几个时让用户挑。
     * [ids] 不能是空的(空的在 [outcome] 里已经算 [Problem.EMPTY])。
     */
    fun decide(current: String, ids: List<String>): Fill {
        require(ids.isNotEmpty())
        val now = current.trim()
        if (ids.size > 1) return Fill.Choose(ids, now)
        val only = ids[0]
        return when {
            now.isEmpty() -> Fill.Set(only)
            now == only -> Fill.Already(only)
            else -> Fill.AskReplace(now, only)
        }
    }

    /**
     * 经 [code] 问电脑。不会抛异常(取消除外);不在主线程上等(发请求本身在 IO 线程上)。
     */
    suspend fun fetch(context: Context, code: LinkCode, apiKey: String?): Outcome {
        val app = context.applicationContext
        return fetchWith(apiKey) { path, headers -> DirectLinks.get(app, code, path, headers, RESPONSE_LIMIT_MS) }
    }

    /** [get] 是真正发请求的那一步,单元测试里换成假的 */
    internal suspend fun fetchWith(
        apiKey: String?, get: suspend (path: String, headers: Map<String, String>) -> LinkReply,
    ): Outcome {
        // 和调用模型时一样带上 key(旧的直连码直通模型服务时它要;设备码时前门不往后传)
        val headers = buildMap {
            put("accept", "application/json")
            apiKey?.takeIf { it.isNotBlank() }?.let { put("authorization", "Bearer ${it.trim()}") }
        }
        val result = try {
            withTimeoutOrNull(TOTAL_LIMIT_MS) {
                val reply = get(PATH, headers)
                outcome(reply.response.status, String(reply.response.body)).also {
                    Logger.i(TAG, "问模型列表:${reply.response.status},${(it as? Outcome.Ok)?.ids?.size ?: 0} 个")
                }
            } ?: Outcome.Failed(Problem.UNREACHABLE).also { Logger.w(TAG, "问模型列表:超时") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkUnavailable) {
            Logger.w(TAG, "问模型列表:没连上")
            Outcome.Failed(Problem.UNREACHABLE)
        } catch (e: LinkDropped) {
            // 换了一条也是还没应答就断了:和没连上一样
            Logger.w(TAG, "问模型列表:通道断了")
            Outcome.Failed(Problem.UNREACHABLE)
        } catch (e: LinkRemoteError) {
            // 连上了,是电脑那头没办成(多半是模型服务没开)。报错内容可能带地址,不进日志
            Logger.w(TAG, "问模型列表:电脑端报错")
            Outcome.Failed(Problem.NO_MODEL_SERVICE)
        } catch (e: IOException) {
            // 连上了,等应答超时或者中途断了
            Logger.w(TAG, "问模型列表:没等到完整的应答 ${e.javaClass.simpleName}")
            Outcome.Failed(Problem.NO_ANSWER)
        } catch (e: Exception) {
            Logger.w(TAG, "问模型列表:出错 ${e.javaClass.simpleName}")
            Outcome.Failed(Problem.UNREACHABLE)
        }
        return result
    }
}
