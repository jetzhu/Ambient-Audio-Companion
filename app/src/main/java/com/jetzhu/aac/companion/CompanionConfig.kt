package com.jetzhu.aac.companion

/**
 * 已配对的近端 PC companion 连接信息(持久化在 [com.jetzhu.aac.query.ApiKeyStore])。
 *
 * companion 是「住在局域网里的云端 STT provider」(ADR-018):转写端点镜像 [com.jetzhu.aac.stt.CloudSttProvider],
 * 手机端用 [com.jetzhu.aac.stt.PcCompanionSttProvider] POST WAV 过去。协议 v1 见 protocol/sync-protocol.md。
 *
 * @param name  友好名(配对时 companion 回的 companion_name)
 * @param host  局域网 IP / 主机(可能因 DHCP 漂移;靠 [id] 重解析,见 tiered §5.1)
 * @param port  端口(默认 8765)
 * @param token 配对换来的 bearer token
 * @param id    服务器持久实例 ID(只认身份不认 IP)。旧配对可能为空串。
 */
data class CompanionConfig(
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
    val id: String,
) {
    /** v1 是明文 HTTP(信任局域网);TLS 是 slice 4。 */
    val baseUrl: String get() = "http://$host:$port"
}
