package com.jetzhu.aac.web

import com.jetzhu.aac.sync.SyncError
import com.jetzhu.aac.sync.SyncTransport
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 网页访问的凭据,本人在手机上设(HH-16;电脑端 companion/aac_companion/webauth.py,算法两边一样)。
 *
 * - **口令**:电脑见不到口令本身。手机用 PBKDF2-SHA256(口令, 盐, 60 万轮)得口令钥匙,
 *   再算 auth = HMAC-SHA256(口令钥匙, "aac-web-login");交给电脑的是 SHA-256(auth)(验证值)。
 *   网页登录时浏览器照样算出 auth 交上去,电脑比对散列。
 * - **抄写码**:10 个,每个 20 个字符(Crockford base32,19 个随机 + 1 个校验),分 5 组显示;交给电脑的只是散列。一次性。
 * - 口令、码、验证器的密钥都不进日志。
 */
object WebAccess {
    const val KDF_NAME = "pbkdf2-sha256"
    const val KDF_ITER = 600_000
    const val CODES = 10
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val CODE_LEN = 20
    const val MIN_PASSWORD = 12
    private val random = SecureRandom()

    // ---- 抄写码 ----

    fun checkChar(body: String): Char = ALPHABET[body.withIndex().sumOf { (i, c) -> (i + 1) * ALPHABET.indexOf(c) } % 32]

    /** 一组新的抄写码(显示用的样子:XXXX-XXXX-XXXX-XXXX-XXXX) */
    fun newCodes(n: Int = CODES): List<String> = List(n) {
        val body = String(CharArray(CODE_LEN - 1) { ALPHABET[random.nextInt(32)] })
        (body + checkChar(body)).chunked(4).joinToString("-")
    }.also { require(it.toSet().size == n) }

    /** 去掉横线和空格、大写;O→0,I/L→1;长度或校验位不对返回 null */
    fun normalize(code: String): String? {
        val s = code.uppercase().filterNot { it in " -_\t" }.replace('O', '0').replace('I', '1').replace('L', '1')
        if (s.length != CODE_LEN || s.any { it !in ALPHABET }) return null
        return if (checkChar(s.dropLast(1)) == s.last()) s else null
    }

    fun codeHash(normalized: String): String = sha256Hex("aac-web-code:$normalized".toByteArray())

    // ---- 口令 ----

    /** 口令 → 验证值(交给电脑的 SHA-256(auth),十六进制)。60 万轮,在 Pixel 4 上要几秒:放在后台线程里算。 */
    fun verifier(password: String, salt: ByteArray, iterations: Int = KDF_ITER): String {
        val chars = Normalizer.normalize(password, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, 256)
        try {
            val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            val auth = mac.doFinal("aac-web-login".toByteArray())
            key.fill(0)
            return sha256Hex(auth)
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    fun newSalt(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    /** 口令哪里不行(给人看的原因代码);行返回 null。长度比花样要紧(NIST 800-63B 的思路)。 */
    fun weakness(password: String, name: String?): String? {
        val p = password.trim()
        if (p.codePointCount(0, p.length) < MIN_PASSWORD) return "short"
        val lower = p.lowercase()
        if (lower.toSet().size <= 3) return "repeated"
        if (lower.all { it.isDigit() || it in "-/. " }) return "digits"
        if (COMMON.any { lower.contains(it) } && lower.length < 16) return "common"
        if (!name.isNullOrBlank() && name.length >= 2 && lower.contains(name.lowercase()) && lower.length < 16) return "name"
        if (SEQUENCES.any { lower.contains(it) } && lower.length < 16) return "sequence"
        return null
    }

    private val COMMON = listOf("password", "passw0rd", "123456", "qwerty", "iloveyou", "admin", "welcome", "letmein",
        "woaini", "abc123", "111111", "000000", "888888", "666666", "monkey", "dragon", "football", "baseball", "sunshine")
    private val SEQUENCES = listOf("abcdef", "123456", "qwerty", "asdfgh", "zxcvbn", "654321", "987654")

    private fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun b64url(b: ByteArray): String = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    /** 验证器的密钥分组显示(4 个一组),方便手抄进验证器 App */
    fun groupSecret(secret: String): String = secret.chunked(4).joinToString(" ")
}

/** 电脑说的网页访问现状(/v1/web/status、/v1/web/set 的应答)。 */
data class WebStatus(
    val enabled: Boolean,
    val password: Boolean,
    val codesLeft: Int,
    val totp: Boolean,
    val browsers: List<Browser>,
    val log: List<Event>,
    /** 网页登录时填的名字(这台电脑上的成员名);老的电脑不给就是 null */
    val person: String? = null,
    /** 收邮件验证码的邮箱(确认过的);没设是 null */
    val email: String? = null,
    /** 发了确认码、还在等手机上填的邮箱 */
    val emailPending: String? = null,
    /** 电脑的主人配了发信账户没有(没配就没有邮件验证码这一项) */
    val mailConfigured: Boolean = false,
    /** 通行密钥(只能在浏览器里加;这里能看、能删) */
    val passkeys: List<Passkey> = emptyList(),
    /** 手机给过的加钥匙码什么时候过期(毫秒);没有在等的是 null */
    val passkeyEnrolUntil: Long? = null,
    /** 网页的地址:本机的 http://localhost:端口,加上经 Tailscale 的 https 地址;老的电脑不给就是空的 */
    val addresses: List<String> = emptyList(),
) {
    data class Browser(val id: String, val name: String, val lastSeen: Long)
    /** [rpId]:在哪个网址上加的(localhost、以后 Tailscale 的名字);[synced]:钥匙会同步到别的设备 */
    data class Passkey(val id: String, val name: String, val rpId: String, val created: Long, val lastUsed: Long?, val synced: Boolean)
    data class Event(val at: Long, val event: String, val method: String?, val browser: String?, val source: String?)

    companion object {
        fun from(o: JSONObject): WebStatus = WebStatus(
            enabled = o.optBoolean("enabled"), password = o.optBoolean("password"), codesLeft = o.optInt("codesLeft"),
            totp = o.optBoolean("totp"),
            person = o.optString("person").ifEmpty { null }.takeIf { !o.isNull("person") },
            email = o.optString("email").ifEmpty { null }.takeIf { !o.isNull("email") },
            emailPending = o.optString("emailPending").ifEmpty { null }.takeIf { !o.isNull("emailPending") },
            mailConfigured = o.optBoolean("mailConfigured"),
            passkeys = (o.optJSONArray("passkeys") ?: JSONArray()).let { a ->
                List(a.length()) {
                    a.getJSONObject(it).let { k ->
                        Passkey(k.getString("id"), k.optString("name"), k.optString("rpId"), k.optLong("created"),
                            k.optLong("lastUsed").takeIf { !k.isNull("lastUsed") && it > 0 }, k.optBoolean("synced"))
                    }
                }
            },
            passkeyEnrolUntil = o.optLong("passkeyEnrolUntil").takeIf { !o.isNull("passkeyEnrolUntil") && it > 0 },
            addresses = (o.optJSONArray("addresses") ?: JSONArray()).let { a -> List(a.length()) { a.optString(it) }.filter { it.isNotBlank() } },
            browsers = (o.optJSONArray("browsers") ?: JSONArray()).let { a ->
                List(a.length()) { a.getJSONObject(it).let { b -> Browser(b.getString("id"), b.optString("name"), b.optLong("lastSeen")) } }
            },
            log = (o.optJSONArray("log") ?: JSONArray()).let { a ->
                List(a.length()) {
                    a.getJSONObject(it).let { e ->
                        Event(e.optLong("at"), e.optString("event"), e.optString("method").ifEmpty { null },
                            e.optString("browser").ifEmpty { null }.takeIf { !e.isNull("browser") },
                            e.optString("source").ifEmpty { null }.takeIf { !e.isNull("source") })
                    }
                }
            },
        )
    }
}

/** 网页访问的设置经前门交给电脑(用这部手机自己的钥匙;浏览器调不了这些)。 */
class WebAccessClient(private val t: SyncTransport) {
    private suspend fun post(path: String, body: JSONObject = JSONObject()): JSONObject {
        val r = t.post(path, "application/json", body.toString().toByteArray(), 60_000)
        return when (r.status) {
            200 -> JSONObject(r.text)
            401 -> throw SyncError("unauthorized")
            403 -> throw SyncError("phone_only")
            404 -> throw SyncError("old_computer")              // 电脑上的前门还是旧版
            else -> throw SyncError("http_${r.status}")
        }
    }

    suspend fun status(): WebStatus = WebStatus.from(post("/v1/web/status"))

    suspend fun setPassword(salt: ByteArray, verifier: String): WebStatus = WebStatus.from(post("/v1/web/set", JSONObject().put(
        "password", JSONObject().put("salt", WebAccess.b64url(salt)).put("verifier", verifier)
            .put("kdf", JSONObject().put("name", WebAccess.KDF_NAME).put("iter", WebAccess.KDF_ITER)),
    )))

    suspend fun setCodes(codes: List<String>): WebStatus = WebStatus.from(post("/v1/web/set", JSONObject().put(
        "codes", JSONArray(codes.map { WebAccess.codeHash(WebAccess.normalize(it)!!) }),
    )))

    suspend fun setEnabled(on: Boolean): WebStatus = WebStatus.from(post("/v1/web/set", JSONObject().put("enabled", on)))

    /** @return (密钥, otpauth:// 链接) */
    suspend fun totpStart(): Pair<String, String> = post("/v1/web/totp/start").let { it.getString("secret") to it.getString("uri") }

    suspend fun totpConfirm(code: String): Boolean = post("/v1/web/totp/confirm", JSONObject().put("code", code)).optBoolean("ok")

    suspend fun totpRemove() { post("/v1/web/totp/remove") }

    /** 往 [address] 发确认码。返回 null 是发出去了;不然是原因(bad_address、wait:<秒>、no_mail、mail_<原因>) */
    suspend fun emailStart(address: String): String? = post("/v1/web/email/start", JSONObject().put("address", address)).let {
        if (it.optBoolean("ok")) null else it.optString("error").let { e -> if (e == "wait") "wait:${it.optInt("retryAfter", 30)}" else e }
    }

    /** ok / wrong / expired */
    suspend fun emailConfirm(code: String): String = post("/v1/web/email/confirm", JSONObject().put("code", code)).optString("result", "wrong")

    suspend fun emailRemove() { post("/v1/web/email/remove") }

    /** 拿一个加通行密钥的码(8 位,10 分钟);在已登录的网页上填 */
    suspend fun passkeyStart(): String = post("/v1/web/passkey/start").getString("code")

    suspend fun passkeyCancel() { post("/v1/web/passkey/cancel") }

    suspend fun passkeyRemove(id: String): Boolean = post("/v1/web/passkey/remove", JSONObject().put("id", id)).optBoolean("ok")

    suspend fun revokeBrowser(id: String): Boolean = post("/v1/web/browsers/revoke", JSONObject().put("id", id)).optBoolean("ok")

    suspend fun signoutAll() { post("/v1/web/signout-all") }
}
