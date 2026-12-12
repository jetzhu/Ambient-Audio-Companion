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
 * - **STUN 服务器**:各自去问一句"我的公网地址是什么"。分两档:公共的先用,自己的只在公共的一个都问不到时才用
 *   (怎么挑见 [StunChooser])。
 *
 * - **邀请码**(可以没有):碰头点的主人发的。碰头点要邀请码时,手机每次找它都带上;中继只给带邀请码的用。
 *   它管的是"谁可以用这个碰头点",不是"连到哪台电脑"(那是配对密钥的事)。
 *
 * 格式:`aaclink1.` + base64url(JSON `{"m": 碰头点, "s": 密钥, "t": [公共的 stun…], "i": 邀请码, "f": [自己的 stun…]}`)。
 * `i` 和 `f` 没有就不写。早先的直连码没有 `f`,`t` 里是什么就先用什么。
 *
 * **设备码**(`aaclink2.`,2026-12-09 起;几个人共用一台电脑,docs/household-design.md 第 5 节):字段一样,
 * `s` 是电脑给**这台设备**发的钥匙(不再是整台电脑共用的),另加 `c`(电脑的实例 id)和 `n`(电脑的名字)。
 * 设备 id 和 HTTPS 上的 token 都从这把钥匙推出来([deviceId]、[httpToken]),和电脑端 household.py 同一套。
 *
 * **直连码就是钥匙**:拿到它的人能冒充手机去连那台电脑。不写日志,界面上不显示全文。
 */
class LinkCode(
    /** 碰头点的地址,结尾没有 `/`(如 `https://example.org/aac-mailbox`) */
    val mailbox: String,
    /** 配对密钥,base64url、不带填充,至少 32 字节 */
    val secret: String,
    /** 先用的 STUN 服务器(公共的),如 `stun:example.org:3478`;两档都空时只有两边在同一个网络里才连得上 */
    val stun: List<String>,
    /** 碰头点的邀请码;没有时碰头点若要邀请码就连不上,而且没有中继可走 */
    val invite: String? = null,
    /** 自己的 STUN 服务器:[stun] 里的一个都问不到时才用 */
    val stunOwn: List<String> = emptyList(),
    /** 1 = 整台电脑共用一把密钥的直连码;2 = 每台设备一把钥匙的设备码 */
    val version: Int = 1,
    /** 设备码里写着的电脑实例 id 和名字(直连码里没有) */
    val computerId: String? = null,
    val computerName: String? = null,
    /** 网页上「让新手机来申请」开的门票("p":1):只能拿来申请加手机,电脑上批准以后才换成真的设备码 */
    val pairTicket: Boolean = false,
) {
    /** 设备 id:两头各自从钥匙算出来(household.device_id_of) */
    fun deviceId(): String = Sealing.hex(derive("device/id")).take(32)

    /** 这台设备在 HTTPS 上用的 bearer token(household.http_token_of)。**是钥匙**,不写日志。 */
    fun httpToken(): String = B64_ENCODE.encodeToString(derive("http/token"))

    private fun derive(label: String): ByteArray =
        Sealing.hkdf(decodeBase64Url(secret), "p2plink-proto/v1".toByteArray(), label.toByteArray())

    /** 界面上给用户看的:碰头点的主机名 */
    val mailboxHost: String get() = mailbox.toHttpUrlOrNull()?.host ?: mailbox

    fun encode(): String =
        (if (version == 2) PREFIX_V2 else PREFIX) +
            B64_ENCODE.encodeToString(JSON.encodeToString(Wire(mailbox, secret, stun, invite, stunOwn, computerId, computerName)).toByteArray())

    @Serializable
    private class Wire(
        @SerialName("m") val mailbox: String = "",
        @SerialName("s") val secret: String = "",
        @SerialName("t") val stun: List<String> = emptyList(),
        @SerialName("i") val invite: String? = null,
        @SerialName("f") val stunOwn: List<String> = emptyList(),
        @SerialName("c") val computerId: String? = null,
        @SerialName("n") val computerName: String? = null,
        @SerialName("p") val pair: Int? = null,
    )

    companion object {
        const val PREFIX = "aaclink1."
        const val PREFIX_V2 = "aaclink2."

        /** 最多认几个 STUN 服务器:公共的,自己的 */
        private const val MAX_STUN = 4
        private const val MAX_STUN_OWN = 2
        private val STUN_URL = Regex("""stuns?:[A-Za-z0-9.\-\[\]:]+""")

        /** 邀请码会原样放进请求头,所以只认这些字符 */
        private val INVITE = Regex("""[A-Za-z0-9._\-]{8,128}""")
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
            val version = when {
                raw.startsWith(PREFIX) -> 1
                raw.startsWith(PREFIX_V2) -> 2
                else -> return null
            }
            return try {
                val wire = JSON.decodeFromString<Wire>(String(decodeBase64Url(raw.substring(PREFIX.length))))
                val url = wire.mailbox.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
                if (!url.isHttps && !LocalLlmEndpoint.isPrivateHost(url.host)) return null
                if (decodeBase64Url(wire.secret).size < 32) return null
                val stun = wire.stun.map { it.trim() }.filter { STUN_URL.matches(it) }.distinct().take(MAX_STUN)
                val stunOwn = wire.stunOwn.map { it.trim() }.filter { STUN_URL.matches(it) && it !in stun }.distinct().take(MAX_STUN_OWN)
                val invite = wire.invite?.trim()?.takeIf { INVITE.matches(it) }
                val computerId = wire.computerId?.trim()?.takeIf { version == 2 && it.matches(Regex("[0-9a-f]{8,64}")) }
                val computerName = wire.computerName?.trim()?.take(60)?.takeIf { version == 2 && it.isNotEmpty() }
                LinkCode(url.toString().trimEnd('/'), wire.secret, stun, invite, stunOwn, version, computerId, computerName,
                    pairTicket = version == 2 && wire.pair == 1)
            } catch (e: Exception) { // 不是 base64 / 不是 JSON
                null
            }
        }

        internal fun decodeBase64Url(text: String): ByteArray = Base64.getUrlDecoder().decode(text.trim().trimEnd('='))
    }
}
