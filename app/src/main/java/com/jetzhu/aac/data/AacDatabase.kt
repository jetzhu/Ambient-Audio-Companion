package com.jetzhu.aac.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [RecordingEntity::class, TranscriptSegmentEntity::class],
    version = 2,
    exportSchema = true, // 导出到 app/schemas/,用于校验 Migration SQL
)
abstract class AacDatabase : RoomDatabase() {

    abstract fun recordingDao(): RecordingDao

    abstract fun transcriptDao(): TranscriptSegmentDao

    companion object {
        private const val DB_NAME = "aac.db"

        /**
         * v1 → v2:增加 transcript_segments 表 + 索引。
         * 写 Migration 而不是 destructive,是为了保留 v1 阶段已录的 Recording 数据,
         * Step 3 转写测试时直接拿历史数据用。
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transcript_segments` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `recordingId` TEXT NOT NULL,
                        `text` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `confidence` REAL NOT NULL,
                        `language` TEXT,
                        `speakerId` TEXT,
                        FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`)
                          ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transcript_segments_recordingId` " +
                        "ON `transcript_segments` (`recordingId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_transcript_segments_startMs` " +
                        "ON `transcript_segments` (`startMs`)"
                )
            }
        }

        @Volatile
        private var INSTANCE: AacDatabase? = null

        fun get(context: Context): AacDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AacDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    // v0.1 玩具版兜底:Migration 没匹配上时直接重建
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
