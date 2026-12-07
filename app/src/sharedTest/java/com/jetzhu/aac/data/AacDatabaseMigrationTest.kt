package com.jetzhu.aac.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.records.NoteInput
import com.jetzhu.aac.records.RecordKind
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SaveResult
import com.jetzhu.aac.records.SearchRequest
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 数据库升级测试。库里是用户的全部记录,而且已经去掉了"迁移缺失就清库"的兜底,
 * 所以每条升级路径都要在这里证明:**老数据还在,新结构和 Room 期望的完全一致**。
 *
 * 做法:按 app/schemas/ 里导出的旧版 schema 原样建一个旧库、写入数据,再用线上同一份
 * [AacDatabase.ALL_MIGRATIONS] 打开。Room 打开时会校验迁移后的表结构(不一致直接抛异常)。
 *
 * 改表之后:加新的 Migration、把新版本号加进 [upgradeFrom] 的调用,这里才会覆盖到。
 */
@RunWith(AndroidJUnit4::class)
class AacDatabaseMigrationTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun upgrade_from_v4_keeps_recordings_and_transcripts() = upgradeFrom(4)

    @Test
    fun upgrade_from_v3_keeps_recordings_and_transcripts() = upgradeFrom(3)

    @Test
    fun upgrade_from_v2_keeps_recordings_and_transcripts() = upgradeFrom(2)

    @Test
    fun a_missing_migration_fails_loudly_and_leaves_the_data_alone() {
        // 比如用户装回了旧版本(降级),或者以后有人改了表却忘了写 Migration
        val name = "future.db"
        val file = createOldDatabase(name, 4)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = 99 }

        val db = Room.databaseBuilder(ctx, AacDatabase::class.java, name)
            .addMigrations(*AacDatabase.ALL_MIGRATIONS)
            .build()
        try {
            db.openHelper.writableDatabase
            fail("应该抛异常,而不是清库重建")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("migration", ignoreCase = true))
        } finally {
            db.close()
        }

        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { raw ->
            assertEquals(1L, raw.compileStatement("SELECT COUNT(*) FROM recordings").simpleQueryForLong())
            assertEquals(
                "迁移前的预算讨论",
                raw.compileStatement("SELECT text FROM transcript_segments").simpleQueryForString(),
            )
        }
        ctx.deleteDatabase(name)
    }

    // ------------------------------------------------------------------ helpers

    private fun upgradeFrom(version: Int) {
        val name = "upgrade-from-$version.db"
        createOldDatabase(name, version)

        val db = Room.databaseBuilder(ctx, AacDatabase::class.java, name)
            .addMigrations(*AacDatabase.ALL_MIGRATIONS)
            .build()
        try {
            // 打开 = 跑迁移 + Room 校验结构;结构不对这里就抛 IllegalStateException
            db.openHelper.writableDatabase
            runBlocking {
                // 老数据原样还在
                val rec = db.recordingDao().getById("rec-1")!!
                assertEquals(START_TIME, rec.startTime)
                assertEquals("/enc/rec-1.opus.enc", rec.filePath)
                val seg = db.transcriptDao().listByRecording("rec-1").single()
                assertEquals("迁移前的预算讨论", seg.text)
                assertEquals(5_000L, seg.startMs)

                // 新表可用:写笔记、全文检索(FTS 表是迁移建的)
                val store = RecordStore(db)
                val saved = store.saveGeneratedNote(
                    NoteInput(startMs = START_TIME, endMs = START_TIME + 60_000, title = "预算会", summary = "升级后写入的笔记")
                ) as SaveResult.Saved
                val hits = store.search(SearchRequest("预算"))
                assertEquals(
                    setOf(RecordKind.SEGMENT + ":" + seg.id, RecordKind.NOTE + ":" + saved.id),
                    hits.map { it.kind + ":" + it.refId }.toSet(),
                )
            }
        } finally {
            db.close()
            ctx.deleteDatabase(name)
        }
    }

    /**
     * 读导出的旧版 schema。设备上:schema 打进了测试 APK 的 assets;
     * JVM 上:直接读模块目录(单元测试的工作目录是 app/)。
     */
    private fun schemaJson(version: Int): String {
        val name = AacDatabase::class.java.name + "/$version.json"
        return try {
            InstrumentationRegistry.getInstrumentation().context.assets.open(name)
                .bufferedReader().use { it.readText() }
        } catch (e: IOException) {
            File("schemas/$name").readText()
        }
    }

    /** 按导出的 schema 建一个 [version] 版的库,写一条录音 + 一段转写。 */
    private fun createOldDatabase(name: String, version: Int): File {
        val schema = JSONObject(schemaJson(version)).getJSONObject("database")
        ctx.deleteDatabase(name) // 设备上数据库文件会留到下一次运行
        val file = ctx.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { raw ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) {
                    raw.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))

            raw.execSQL(
                "INSERT INTO recordings (id, startTime, endTime, durationMs, filePath, fileSizeBytes, sampleRate, bitrateBps) " +
                    "VALUES ('rec-1', $START_TIME, ${START_TIME + 60_000}, 60000, '/enc/rec-1.opus.enc', 480000, 16000, 64000)"
            )
            // 只用 v2 就有的列,各版本通用
            raw.execSQL(
                "INSERT INTO transcript_segments (recordingId, text, startMs, endMs, confidence) " +
                    "VALUES ('rec-1', '迁移前的预算讨论', 5000, 8000, 0.9)"
            )
            raw.version = version
        }
        return file
    }

    private companion object {
        const val START_TIME = 1_799_990_000_000L
    }
}
