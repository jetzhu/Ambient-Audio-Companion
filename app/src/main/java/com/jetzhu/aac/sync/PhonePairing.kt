package com.jetzhu.aac.sync

import org.json.JSONObject
import java.util.Base64

/**
 * 网页上加手机,方式二(docs/household-design.md 13.5):扫到的是网页开的**申请门票**,不是设备码。
 * 经直连向电脑申请 → 两边显示同一个 6 位数字 → 人在网页上批准 → 电脑把设备码封给这部手机。
 * 门票这把钥匙在电脑上只许走 /v1/pair/…;拿到真的设备码以后照常走「认这台电脑」。
 */
class PhonePairing(private val transport: SyncTransport, private val keys: PairCrypto.KeyPair = PairCrypto.newKeyPair()) {

    class Asked(val requestId: String, val number: String, val computer: String, val person: String)

    sealed class Outcome {
        object Waiting : Outcome()
        object Rejected : Outcome()
        object Expired : Outcome()
        class Approved(val deviceCode: String) : Outcome()
    }

    /** 申请:先交承诺,拿到电脑的随机数,再亮出自己的,两边各算出那个数字。 */
    suspend fun ask(name: String, model: String): Asked {
        val np = PairCrypto.nonce()
        val c = post("/v1/pair/commit", JSONObject().put("name", name).put("model", model)
            .put("commit", b64(PairCrypto.commitment(keys.public, np))))
        val rid = c.getString("requestId")
        val nc = unb64(c.getString("nc"))
        require(nc.size == 16) { "bad nc" }
        val r = post("/v1/pair/reveal", JSONObject().put("requestId", rid).put("pub", b64(keys.public)).put("np", b64(np)))
        val mine = PairCrypto.number(keys.public, np, nc)
        // 电脑算的和自己算的不一样:路上被人动过(或者电脑那头不对),不往下走
        if (r.optString("number") != mine) throw SyncError("pair_number_mismatch")
        return Asked(rid, mine, r.optString("computer"), r.optString("person"))
    }

    suspend fun result(requestId: String): Outcome {
        val o = post("/v1/pair/result", JSONObject().put("requestId", requestId))
        return when (o.optString("state")) {
            "approved" -> o.getJSONObject("sealed").let { s ->
                Outcome.Approved(PairCrypto.openSealed(unb64(s.getString("epk")), unb64(s.getString("nonce")), unb64(s.getString("ct")), keys))
            }
            "rejected" -> Outcome.Rejected
            "expired" -> Outcome.Expired
            else -> Outcome.Waiting
        }
    }

    private suspend fun post(path: String, body: JSONObject): JSONObject {
        val r = transport.post(path, "application/json", body.toString().toByteArray(), 30_000)
        if (r.status == 409) throw SyncError("pair_closed")
        if (r.status != 200) throw SyncError("http_${r.status}")
        return JSONObject(r.text)
    }

    private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun unb64(s: String) = Base64.getUrlDecoder().decode(s)
}
