package com.jetzhu.aac.records

import com.jetzhu.aac.data.AacDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 让已经删掉的内容不再躺在数据库的文件里(尽力而为;删除本身在这之前已经做完了)。
 *
 * 删一行只是把它从表里拿掉。文件里还有两处留着它:
 * - **日志文件(aac.db-wal)**:库用的是预写日志,写进去和删掉的页都先记在这里,旧的记录不会自己消失;
 *   主文件里也还是删之前的样子,直到日志合并进去。→ 把日志合并进主文件并截成空的(`wal_checkpoint(TRUNCATE)`)。
 *   Android 自带的 SQLite 删除时会把腾出来的地方写成零(secure_delete),所以合并之后主文件里那几行也就没有了。
 * - **检索索引**:FTS 删一条只是记一笔"这条没了",原来的词表要等索引合并时才真的去掉。
 *   → 把索引合并成一段(`optimize`)。索引很大时这一步慢,所以只在 [optimizeIndex] 时做。
 *
 * 够不着的:闪存上已经写过的旧块(要等存储自己回收)。手机的存储是加密的,应用私有目录别的 App 读不到。
 */
internal object DbScrub {
    /**
     * @param rebuild 整个库重写一遍(VACUUM)。库大时很慢;只在抹掉全部记录之后用,那时库几乎是空的
     * @param optimizeIndex 把检索索引合并成一段,被删掉的条目的词从索引里真的去掉
     * @return 日志有没有合并干净(正好有别的读写在进行时合并不完,下次再做)
     */
    suspend fun run(db: AacDatabase, rebuild: Boolean = false, optimizeIndex: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val sdb = db.openHelper.writableDatabase
                if (optimizeIndex) sdb.execSQL("INSERT INTO search_fts(search_fts) VALUES('optimize')")
                if (rebuild) sdb.execSQL("VACUUM")
                // 返回一行 (busy, 日志里的帧数, 合并了的帧数)。busy = 1:有读者还在用旧的日志,等一下再试
                repeat(CHECKPOINT_TRIES) { attempt ->
                    val busy = sdb.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }
                    if (busy == 0) return@withContext true
                    if (attempt < CHECKPOINT_TRIES - 1) delay(CHECKPOINT_WAIT_MS)
                }
                false
            } catch (e: Throwable) {
                // 整理不了不算失败:内容已经从表里删了
                false
            }
        }

    private const val CHECKPOINT_TRIES = 5
    private const val CHECKPOINT_WAIT_MS = 200L
}
