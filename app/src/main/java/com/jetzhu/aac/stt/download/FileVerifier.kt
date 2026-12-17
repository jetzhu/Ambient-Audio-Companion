package com.jetzhu.aac.stt.download

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

/**
 * 校验(设计 8.4):先比字节数,再整个读一遍算 sha256。下完时算一次,结果记在 `.verified.json`(文件 mtime 变了就作废)。
 */
object FileVerifier {
    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 字节数不对时不算哈希直接判不对;[beforeHash] 只给测试看"算没算" */
    fun matches(file: File, mf: ModelFile, beforeHash: () -> Unit = {}): Boolean {
        if (!file.isFile || file.length() != mf.size) return false
        beforeHash()
        return sha256Hex(file).equals(mf.sha256, ignoreCase = true)
    }

    /** 整包等只知道 sha256 / 字节数的 */
    fun matches(file: File, sha256: String?, size: Long?): Boolean {
        if (!file.isFile) return false
        if (size != null && file.length() != size) return false
        return sha256 == null || sha256Hex(file).equals(sha256, ignoreCase = true)
    }
}

/** `<dir>/.verified.json`:`{"<name>":{"sha256":"…","size":…,"mtime":…}}`,校验过的记录。 */
class VerifiedLog(private val dir: File) {
    data class Entry(val sha256: String, val size: Long, val mtime: Long)

    private val file get() = File(dir, ".verified.json")

    fun read(): Map<String, Entry> = try {
        if (!file.isFile) emptyMap()
        else Json.parseToJsonElement(file.readText()).jsonObject.mapValues { (_, v) ->
            val o = v.jsonObject
            Entry(o.getValue("sha256").jsonPrimitive.content, o.getValue("size").jsonPrimitive.long, o.getValue("mtime").jsonPrimitive.long)
        }
    } catch (_: Exception) {
        emptyMap()
    }

    fun isVerified(f: File, mf: ModelFile): Boolean {
        val e = read()[mf.name] ?: return false
        return f.isFile && e.sha256.equals(mf.sha256, true) && e.size == mf.size && f.length() == mf.size && f.lastModified() == e.mtime
    }

    @Synchronized
    fun put(mf: ModelFile, f: File) {
        val all = read().toMutableMap()
        all[mf.name] = Entry(mf.sha256, mf.size, f.lastModified())
        write(all)
    }

    @Synchronized
    fun remove(name: String) {
        val all = read().toMutableMap()
        if (all.remove(name) != null) write(all)
    }

    private fun write(all: Map<String, Entry>) {
        val json = JsonObject(all.mapValues { (_, e) ->
            buildJsonObject { put("sha256", e.sha256); put("size", e.size); put("mtime", e.mtime) }
        })
        dir.mkdirs()
        val tmp = File(dir, ".verified.json.tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}

/** `<name>.part.json`:`{"sha256":"…","size":…}`,这个 .part 是哪个文件的(换来源续传靠它)。 */
object PartMeta {
    fun read(meta: File): Pair<String, Long>? = try {
        if (!meta.isFile) null
        else Json.parseToJsonElement(meta.readText()).jsonObject.let {
            it.getValue("sha256").jsonPrimitive.content to it.getValue("size").jsonPrimitive.long
        }
    } catch (_: Exception) {
        null
    }

    fun write(meta: File, sha256: String, size: Long) {
        meta.parentFile?.mkdirs()
        meta.writeText(buildJsonObject { put("sha256", sha256); put("size", size) }.toString())
    }

    fun matches(meta: File, sha256: String, size: Long): Boolean =
        read(meta)?.let { it.first.equals(sha256, true) && it.second == size } == true
}

/** 本地已有什么:校验过的文件、能续传的 .part 长度、整包的 .part 长度(按来源 id)。 */
data class LocalState(
    val verified: Set<String> = emptySet(),
    val partLen: Map<String, Long> = emptyMap(),
    val archivePartLen: Map<String, Long> = emptyMap(),
)

object ReadyCheck {
    /** 每个文件在、而且字节数正好等于清单里的数。只 stat,很便宜,主线程和录音服务里随时能调。 */
    fun isReady(dir: File, files: List<ModelFile>): Boolean =
        files.all { File(dir, it.name).let { f -> f.isFile && f.length() == it.size } }

    fun partFile(dir: File, name: String) = File(dir, "$name.part")
    fun partMeta(dir: File, name: String) = File(dir, "$name.part.json")

    /** 整包下载中的文件:`models/.dl/<来源id>-<整包文件名>.part`(不放 cacheDir:系统清缓存会删掉下了一半的整包) */
    fun archivePart(workDir: File, a: Source.Archive) =
        File(workDir, "${a.id}-${a.url.substringBefore('?').substringAfterLast('/')}.part")
    fun archiveMeta(workDir: File, a: Source.Archive) = File(archivePart(workDir, a).path + ".json")

    /**
     * 本地状态。"校验过" = `.verified.json` 里有记录且 mtime 对得上(老安装没有记录的,由门面在后台补算)。
     * .part 只有在 .part.json 说它就是这个文件时才算能续传。
     */
    fun localState(spec: ModelSpec, dir: File, workDir: File, sources: List<Source> = spec.sources): LocalState {
        val log = VerifiedLog(dir)
        val verified = spec.files.filter { log.isVerified(File(dir, it.name), it) }.map { it.name }.toSet()
        val parts = spec.files.filter { it.name !in verified }.mapNotNull { mf ->
            val p = partFile(dir, mf.name)
            if (p.isFile && p.length() > 0 && PartMeta.matches(partMeta(dir, mf.name), mf.sha256, mf.size)) mf.name to p.length() else null
        }.toMap()
        val arch = sources.filterIsInstance<Source.Archive>().mapNotNull { a ->
            val p = archivePart(workDir, a)
            if (a.sha256 != null && a.size != null && p.isFile && p.length() > 0 &&
                PartMeta.matches(archiveMeta(workDir, a), a.sha256, a.size)
            ) a.id to p.length() else null
        }.toMap()
        return LocalState(verified, parts, arch)
    }

    /**
     * 字节数对、但 `.verified.json` 里没有记录的文件(老安装):算一次 sha256,对的记上,返回收下了哪些。
     * 对不上的不动(下载时从 .part 下好以后会 rename 盖掉它)。只在下载那一轮里调,模型那时还没"就位",没人在用。
     */
    fun adoptUnverified(spec: ModelSpec, dir: File): List<String> {
        val log = VerifiedLog(dir)
        val out = mutableListOf<String>()
        for (mf in spec.files) {
            val f = File(dir, mf.name)
            if (!f.isFile || f.length() != mf.size || log.isVerified(f, mf)) continue
            if (FileVerifier.matches(f, mf)) {
                log.put(mf, f)
                out += mf.name
            }
        }
        return out
    }

    /** 删掉这些整包来源在 [workDir] 里的 .part 和 .part.json;返回删了几个整包的 */
    fun dropArchiveParts(workDir: File, sources: List<Source>): Int {
        var n = 0
        for (a in sources.filterIsInstance<Source.Archive>()) {
            val p = archivePart(workDir, a)
            val had = p.exists()
            p.delete()
            archiveMeta(workDir, a).delete()
            if (had) n++
        }
        return n
    }
}
