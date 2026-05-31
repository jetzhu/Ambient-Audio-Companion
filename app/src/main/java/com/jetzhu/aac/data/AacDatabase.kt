package com.jetzhu.aac.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [RecordingEntity::class, TranscriptSegmentEntity::class],
    version = 4,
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

        /**
         * v2 → v3:transcript_segments 加 audioRms / qwenText / qwenAt 三列,
         * 支撑 Qwen 离线重转 pipeline(Whisper 主 + Qwen 异步补刀)。
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transcript_segments` ADD COLUMN `audioRms` REAL")
                db.execSQL("ALTER TABLE `transcript_segments` ADD COLUMN `qwenText` TEXT")
                db.execSQL("ALTER TABLE `transcript_segments` ADD COLUMN `qwenAt` INTEGER")
            }
        }

        /**
         * v3 → v4:transcript_segments 加 needsQwen 列。
         * 英文主语言策略:实时 Whisper 探到非英文段不硬转,标 needsQwen=1 占位,
         * 等 Qwen 离线原生语言转(reprocessor 优先处理)。
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transcript_segments` ADD COLUMN `needsQwen` INTEGER")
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
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    // v0.1 玩具版兜底:Migration 没匹配上时直接重建
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
