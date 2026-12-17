package com.jetzhu.aac.stt.download

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 解整包(设计 8.3):只取 [members] 里列了的 basename,写到 `<destDir>/<name>.part`(连同 .part.json),
 * **不直接写最终文件名**:解到一半进程没了,留下的是 .part,不会被当成好的模型。校验和 rename 由调用方做。
 */
object Extractor {
    /** @return 写出来的 [ModelFile.name];包里缺的就不在里面 */
    fun extract(
        format: ArchiveFormat,
        archive: File,
        members: Map<String, String>,
        want: List<ModelFile>,
        destDir: File,
    ): Set<String> {
        val wanted = want.associateBy { it.name }
        val got = mutableSetOf<String>()
        destDir.mkdirs()
        fun take(entryName: String, isDir: Boolean, input: InputStream) {
            if (isDir) return
            val name = members[entryName.substringAfterLast('/')] ?: return
            val mf = wanted[name] ?: return
            if (name in got) return
            val part = ReadyCheck.partFile(destDir, name)
            PartMeta.write(ReadyCheck.partMeta(destDir, name), mf.sha256, mf.size)
            part.outputStream().use { input.copyTo(it, 64 * 1024) }
            got += name
        }
        when (format) {
            ArchiveFormat.ZIP -> ZipInputStream(archive.inputStream().buffered()).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    take(e.name, e.isDirectory, zin)
                    zin.closeEntry()
                    if (got.size == wanted.size) break
                    e = zin.nextEntry
                }
            }
            ArchiveFormat.TAR_BZ2 -> TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tin ->
                var e = tin.nextEntry
                while (e != null) {
                    take(e.name, e.isDirectory, tin)
                    if (got.size == wanted.size) break
                    e = tin.nextEntry
                }
            }
        }
        return got
    }
}
