package com.jetzhu.aac.stt.download

import java.io.File
import java.security.MessageDigest
import kotlin.random.Random

/** 下载器测试共用的小工具:造内容、算哈希、造临时目录、造一个小模型清单。 */
internal object DlTestUtil {
    fun bytes(n: Int, seed: Int = n): ByteArray = Random(seed).nextBytes(n)

    fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun mf(name: String, content: ByteArray) = ModelFile(name, sha(content), content.size.toLong())

    fun tempDir(prefix: String = "mdl"): File =
        File.createTempFile(prefix.padEnd(3, '_'), "").let { it.delete(); it.mkdirs(); it }

    fun perFile(id: String, vararg names: String, group: String = id, goodIn: Set<Region> = setOf(Region.GLOBAL), lastResort: Boolean = false) =
        Source.PerFile(
            id = id, label = id, probeGroup = group, goodIn = goodIn,
            urls = names.associateWith { "https://$id.example/$it" }, lastResort = lastResort,
        )

    fun archive(id: String, vararg names: String, size: Long? = 100, sha256: String? = null, lastResort: Boolean = false) =
        Source.Archive(
            id = id, label = id, probeGroup = id, goodIn = setOf(Region.GLOBAL),
            url = "https://$id.example/pack.zip", format = ArchiveFormat.ZIP,
            sha256 = sha256, size = size, members = names.associateWith { it }, lastResort = lastResort,
        )
}
