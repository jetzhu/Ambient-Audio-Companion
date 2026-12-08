package com.jetzhu.aac.link

import com.jetzhu.aac.query.LocalLlmEndpoint
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Base64

/**
 * "直连码":电脑端给出、用户贴进 App 的一串字。里面是不靠 Tailscale、直接连到自己那台电脑所需要的全部东西:
 *
 * - **碰头点**的地址:两边都连得上的一个地方。只用来交换"怎么连到我"的信息,看不到内容,连上之后就不再经过它;
 * - **配对密钥**:两边各自用它把连接信息封起来,碰头点打不开、也伪造不了(见 [Sealing]);
 * - **STUN 服务器**:各自去问一句"我的公网地址是什么"。
 *
 * 格式:`aaclink1.` + base64url(JSON `{"m": 碰头点, "s": 密钥, "t": [stun…]}`)。
 *
 * **直连码就是钥匙**:拿到它的人能冒充手机去连那台电脑。不写日志,界面上不显示全文。
 */
class LinkCode(
    /** 碰头点的地址,结尾没有 `/`(如 `https://example.org/aac-mailbox`) */
    val mailbox: String,
    /** 配对密钥,base64url、不带填充,至少 32 字节 */
    val secret: String,
    /** 如 `stun:example.org:3478`;可以为空(那就只有两边在同一个网络里才连得上) */
    val stun: List<String>,
) {
    /** 界面上给用户看的:碰头点的主机名 */
    val mailboxHost: String get() = mailbox.toHttpUrlOrNull()?.host ?: mailbox

    fun encode(): String =
        PREFIX + B64_ENCODE.encodeToString(JSON.encodeToString(Wire(mailbox, secret, stun)).toByteArray())

    @Serializable
    private class Wire(
        @SerialName("m") val mailbox: String = "",
        @SerialName("s") val secret: String = "",
        @SerialName("t") val stun: List<String> = emptyList(),
    )

    companion object {
        const val PREFIX = "aaclink1."

        /** 最多认几个 STUN 服务器 */
        private const val MAX_STUN = 4
        private val STUN_URL = Regex("""stuns?:[A-Za-z0-9.\-\[\]:]+""")
        private val JSON = Json { ignoreUnknownKeys = true }
        private val B64_ENCODE = Base64.getUrlEncoder().withoutPadding()

        /**
         * 认不出来、或者里面的东西不合规,返回 null。规则:
         * - 碰头点必须是 https;http 只允许私有地址(本机、局域网 —— 开发和自测用)。
         *   交换的内容本身是封好的,但 https 还挡住别人看见"谁在和谁碰头";
         * - 密钥至少 32 字节。
         */
        fun parse(text: String?): LinkCode? {
            val raw = text?.trim().orEmpty()
            if (!raw.startsWith(PREFIX)) return null
            return try {
                val wire = JSON.decodeFromString<Wire>(String(decodeBase64Url(raw.removePrefix(PREFIX))))
                val url = wire.mailbox.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
                if (!url.isHttps && !LocalLlmEndpoint.isPrivateHost(url.host)) return null
                if (decodeBase64Url(wire.secret).size < 32) return null
                val stun = wire.stun.map { it.trim() }.filter { STUN_URL.matches(it) }.distinct().take(MAX_STUN)
                LinkCode(url.toString().trimEnd('/'), wire.secret, stun)
            } catch (e: Exception) { // 不是 base64 / 不是 JSON
                null
            }
        }

        internal fun decodeBase64Url(text: String): ByteArray = Base64.getUrlDecoder().decode(text.trim().trimEnd('='))
    }
}
