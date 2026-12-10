package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.link.DirectLinks
import com.jetzhu.aac.link.LinkCode
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 问家里电脑的前门"我是谁"(`/v1/whoami`;docs/household-design.md 第 5 节):这台电脑叫什么、这台设备算在哪个成员名下。
 * 设置页上写明"已连到 X,身份:Y",免得扫错码把自己的记录交到别人的归档里。
 * 只有设备码(`aaclink2.`)才问:旧的直连码连的可能是没有前门的电脑。
 */
object Whoami {
    private const val TAG = "Whoami"

    data class Identity(val computer: String, val person: String, val device: String, val legacyKey: Boolean)

    suspend fun overLink(context: Context, code: LinkCode): Identity? {
        if (code.version != 2) return null
        return try {
            val reply = DirectLinks.post(context.applicationContext, code, "/v1/whoami", emptyMap(), ByteArray(0), 15_000)
            if (reply.response.status != 200) {
                Logger.w(TAG, "前门没认出这台设备:${reply.response.status}")
                return null
            }
            parse(String(reply.response.body))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(TAG, "问不到:${e.javaClass.simpleName}")
            null
        }
    }

    internal fun parse(json: String): Identity? = try {
        val o = JSONObject(json)
        Identity(o.getString("computer"), o.getString("person"), o.optString("device"), o.optBoolean("legacy_key"))
    } catch (e: Exception) {
        null
    }
}
