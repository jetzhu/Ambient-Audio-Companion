package com.jetzhu.aac.records

import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.StoreMetaEntity

/** 抹掉之前先看一眼:手机上现在有多少。 */
data class EraseCounts(
    val captures: Int,
    val audioFiles: Int,
    val audioBytes: Long,
    val segments: Int,
    val notes: Int,
    val pages: Int,
    /** AAC 在对话里说的话 */
    val aacTurns: Int = 0,
) {
    val isEmpty: Boolean get() = captures == 0 && segments == 0 && notes == 0 && pages == 0 && audioFiles == 0 && aacTurns == 0
}

data class EraseResult(
    val counts: EraseCounts,
    /** 没删掉的音频文件有几个 */
    val audioFailed: Int,
)

/**
 * 抹掉这部手机上的全部记录(HH-12,D23):录音、转写、笔记、页面、链接、检索索引和它们的记账。
 *
 * **只动手机这一份。** 电脑上的归档(以后有的话)原样不动 —— 抹电脑上的是另一个菜单项。
 * 所以这次抹掉本身不留"忘掉"的记号(它不该传到电脑);而**以前留下的删除记号不删**:
 * 忘掉的时间段、删掉的笔记 / 页面的墓碑。它们没有内容,以后要靠它们把那些删除传给电脑。
 *
 * 留下的:设置、各种 key、和电脑的配对、下载的模型、同意记录、上面说的删除记号。
 *
 * 和 [Forgetter] 的区别(FGT-3):那是一段时间、两处都删;这是手机上的全部、只删手机。
 * 调用前要先停掉录音(正在录的那一片还在往库里写)。
 *
 * @param deleteFile 删一个音频文件(相对路径)。返回 true = 文件已不存在
 */
class PhoneEraser(
    private val db: AacDatabase,
    private val store: RecordStore,
    private val deleteFile: (relativePath: String) -> Boolean,
) {
    private val dao = db.forgetDao()

    suspend fun counts(): EraseCounts {
        val audio = db.retentionDao().audioTotals()
        return EraseCounts(
            captures = db.recordingDao().count(),
            audioFiles = audio.count,
            audioBytes = audio.bytes,
            segments = db.transcriptDao().count(),
            notes = db.noteDao().count(),
            pages = db.pageDao().count(),
            aacTurns = db.assistantTurnDao().count(),
        )
    }

    suspend fun eraseAll(): EraseResult {
        val before = counts()
        val paths = dao.allAudioPaths()
        // 先删库:文字是最要紧的,而且一个事务里要么全没要么全在。音频文件随后删;
        // 删不掉的由调用方再扫一遍目录(库里已经没有指向它们的行了)。
        store.indexer.exclusively {
            db.withTransaction {
                db.searchDao().clearIndex()
                dao.deleteAllLinks()
                dao.deleteAllNotes()        // 条目随外键一起删;墓碑留着
                dao.deleteAllPages()
                dao.deleteAllSections()
                dao.deleteAllMarks()
                dao.deleteAllCaptures()     // 转写段随外键一起删
                db.assistantTurnDao().deleteAll()  // AAC 在对话里说的话
                db.modelCallDao().deleteAll()  // 发给模型的记账:没有内容,但记着哪段时间的记录发出去过
                val epoch = db.searchDao().getMeta(MetaKeys.ERASE_EPOCH)?.toLongOrNull() ?: 0L
                // 从电脑取回到哪了:留着(不然下次同步会把电脑写的笔记又下回这部刚抹干净的手机)
                val keep = db.searchDao().listMetaNames(MetaKeys.PULL_PREFIX, 100)
                    .mapNotNull { key -> db.searchDao().getMeta(key)?.let { StoreMetaEntity(key, it) } }
                dao.deleteAllMeta()         // 索引游标、日摘要指纹、清理到哪了:都是上面这些东西的记账
                keep.forEach { db.searchDao().putMeta(it) }
                // 正在问模型的那一轮笔记靠它知道"记录被抹掉了",回来的答复不写(见 NoteGenerator)
                db.searchDao().putMeta(StoreMetaEntity(MetaKeys.ERASE_EPOCH, (epoch + 1).toString()))
            }
        }
        var failed = 0
        for (p in paths) if (!deleteFile(p)) failed++
        // 库文件整个重写一遍,日志截空:删掉的内容不再躺在文件里。做不成不算失败
        DbScrub.run(db, rebuild = true)
        return EraseResult(before, failed)
    }
}
