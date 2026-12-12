package com.jetzhu.aac.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        RecordingEntity::class,
        TranscriptSegmentEntity::class,
        // v5 起:记录库(笔记 / 页面 / 链接)+ 检索索引,见 protocol/records.md
        NoteEntity::class,
        NoteItemEntity::class,
        PageEntity::class,
        RecordLinkEntity::class,
        SearchDocEntity::class,
        SearchFtsEntity::class,
        StoreMetaEntity::class,
        CaptureArchiveEntity::class,
        // v6 起:写笔记的记账(哪些段问过模型但没有笔记),只在手机上
        NoteSectionEntity::class,
        // v7 起:用户要求忘掉的时间段(FGT-1),见 protocol/records.md §5a
        ForgottenSpanEntity::class,
        // v8 起:模型调用的记账(COST-1),只有长度和时间,没有内容
        ModelCallEntity::class,
        // v9 起:AAC 在对话里说的话(CONV-7),见 protocol/records.md §3a
        AssistantTurnEntity::class,
    ],
    version = 9,
    exportSchema = true, // 导出到 app/schemas/,用于校验 Migration SQL
)
abstract class AacDatabase : RoomDatabase() {

    abstract fun recordingDao(): RecordingDao

    abstract fun transcriptDao(): TranscriptSegmentDao

    abstract fun noteDao(): NoteDao

    abstract fun pageDao(): PageDao

    abstract fun recordLinkDao(): RecordLinkDao

    abstract fun searchDao(): SearchDao

    abstract fun retentionDao(): RetentionDao
    abstract fun noteSectionDao(): NoteSectionDao

    abstract fun forgetDao(): ForgetDao

    abstract fun modelCallDao(): ModelCallDao

    abstract fun syncDao(): SyncDao

    abstract fun assistantTurnDao(): AssistantTurnDao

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

        /**
         * v4 → v5:记录库 + 检索索引(protocol/records.md)。
         * 只**新建**表:notes / note_items / pages / record_links(记录)、search_docs / search_fts /
         * store_meta(检索索引)、capture_archive(PC 确认账本,清理用)。
         * recordings 和 transcript_segments 一个字节不动 —— 已有的录音和转写不受影响。
         *
         * SQL 逐字取自 Room 导出的 app/schemas/…/5.json(createSql)。改实体后必须同步这里,
         * AacDatabaseMigrationTest 会校验迁移后的库和 Room 期望的结构一致。
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val statements = listOf(
                    "CREATE TABLE IF NOT EXISTS `notes` (`id` TEXT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `title` TEXT NOT NULL, `summary` TEXT NOT NULL, `language` TEXT, `sourceStamp` INTEGER NOT NULL, `generator` TEXT, `provisional` INTEGER NOT NULL, `userEdited` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER, `syncedAt` INTEGER, PRIMARY KEY(`id`))",
                    "CREATE INDEX IF NOT EXISTS `index_notes_startMs` ON `notes` (`startMs`)",
                    "CREATE INDEX IF NOT EXISTS `index_notes_endMs` ON `notes` (`endMs`)",
                    "CREATE INDEX IF NOT EXISTS `index_notes_updatedAt` ON `notes` (`updatedAt`)",
                    "CREATE TABLE IF NOT EXISTS `note_items` (`id` TEXT NOT NULL, `noteId` TEXT NOT NULL, `kind` TEXT NOT NULL, `position` INTEGER NOT NULL, `text` TEXT NOT NULL, `atMs` INTEGER, `owner` TEXT, `due` TEXT, `done` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`noteId`) REFERENCES `notes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                    "CREATE INDEX IF NOT EXISTS `index_note_items_noteId` ON `note_items` (`noteId`)",
                    "CREATE INDEX IF NOT EXISTS `index_note_items_kind_atMs` ON `note_items` (`kind`, `atMs`)",
                    "CREATE TABLE IF NOT EXISTS `pages` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `pageKey` TEXT NOT NULL, `title` TEXT NOT NULL, `body` TEXT NOT NULL, `startMs` INTEGER, `endMs` INTEGER, `generator` TEXT, `provisional` INTEGER NOT NULL, `userEdited` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `deletedAt` INTEGER, `syncedAt` INTEGER, PRIMARY KEY(`id`))",
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_pages_kind_pageKey` ON `pages` (`kind`, `pageKey`)",
                    "CREATE INDEX IF NOT EXISTS `index_pages_startMs` ON `pages` (`startMs`)",
                    "CREATE INDEX IF NOT EXISTS `index_pages_updatedAt` ON `pages` (`updatedAt`)",
                    "CREATE TABLE IF NOT EXISTS `record_links` (`fromKind` TEXT NOT NULL, `fromId` TEXT NOT NULL, `relation` TEXT NOT NULL, `toKind` TEXT NOT NULL, `toId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`fromKind`, `fromId`, `relation`, `toKind`, `toId`))",
                    "CREATE INDEX IF NOT EXISTS `index_record_links_toKind_toId` ON `record_links` (`toKind`, `toId`)",
                    "CREATE TABLE IF NOT EXISTS `search_docs` (`docId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `kind` TEXT NOT NULL, `refId` TEXT NOT NULL, `timeMs` INTEGER NOT NULL)",
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_search_docs_kind_refId` ON `search_docs` (`kind`, `refId`)",
                    "CREATE INDEX IF NOT EXISTS `index_search_docs_timeMs` ON `search_docs` (`timeMs`)",
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `search_fts` USING FTS4(`body` TEXT NOT NULL, tokenize=porter)",
                    "CREATE TABLE IF NOT EXISTS `store_meta` (`name` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`name`))",
                    "CREATE TABLE IF NOT EXISTS `capture_archive` (`captureId` TEXT NOT NULL, `audioConfirmedAt` INTEGER, `textConfirmedAt` INTEGER, PRIMARY KEY(`captureId`))",
                )
                statements.forEach(db::execSQL)
            }
        }

        /**
         * v5 → v6:写第一条真的笔记之前,把记录模型里几处"以后再改就贵了"的地方补上(构建顺序第 2 步)。
         * 只**加列、加表**,已有的行一个字不动;新列在老数据上是 NULL 或默认值。
         * - recordings.timeZone:录的时候手机在哪个时区(REC-11,"这段话算哪一天"靠它)。
         * - transcript_segments.engine / qwenEngine:两版转写各是谁转的(REC-10)。
         * - notes.promptVersion / pages.promptVersion:生成时用的提示词版本。
         * - note_items.itemKey / userEdited / dismissed:条目的稳定标识,和"用户动过这一条"(REC-5a)。
         * - note_sections:写笔记的记账(只在手机上)。
         *
         * 建表语句逐字取自 Room 导出的 app/schemas/…/6.json;AacDatabaseMigrationTest 会校验。
         */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val statements = listOf(
                    "ALTER TABLE `recordings` ADD COLUMN `timeZone` TEXT",
                    "ALTER TABLE `transcript_segments` ADD COLUMN `engine` TEXT",
                    "ALTER TABLE `transcript_segments` ADD COLUMN `qwenEngine` TEXT",
                    "ALTER TABLE `notes` ADD COLUMN `promptVersion` TEXT",
                    "ALTER TABLE `pages` ADD COLUMN `promptVersion` TEXT",
                    "ALTER TABLE `note_items` ADD COLUMN `itemKey` TEXT NOT NULL DEFAULT ''",
                    "ALTER TABLE `note_items` ADD COLUMN `userEdited` INTEGER NOT NULL DEFAULT 0",
                    "ALTER TABLE `note_items` ADD COLUMN `dismissed` INTEGER NOT NULL DEFAULT 0",
                    "CREATE TABLE IF NOT EXISTS `note_sections` (`startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `outcome` TEXT NOT NULL, `sourceStamp` INTEGER NOT NULL, `promptVersion` TEXT, `attempts` INTEGER NOT NULL, `triedAt` INTEGER NOT NULL, `detail` TEXT, PRIMARY KEY(`startMs`, `endMs`))",
                )
                statements.forEach(db::execSQL)
            }
        }

        /**
         * v6 → v7:忘掉一段(FGT-1)。只**新建**一张表 forgotten_spans(用户要求忘掉的时间段,只有时间没有内容),
         * 已有的表和数据一个字不动。
         *
         * 建表语句逐字取自 Room 导出的 app/schemas/…/7.json;AacDatabaseMigrationTest 会校验。
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val statements = listOf(
                    "CREATE TABLE IF NOT EXISTS `forgotten_spans` (`id` TEXT NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `appliedAt` INTEGER, `syncedAt` INTEGER, PRIMARY KEY(`id`))",
                    "CREATE INDEX IF NOT EXISTS `index_forgotten_spans_startMs` ON `forgotten_spans` (`startMs`)",
                    "CREATE INDEX IF NOT EXISTS `index_forgotten_spans_endMs` ON `forgotten_spans` (`endMs`)",
                )
                statements.forEach(db::execSQL)
            }
        }

        /** v8:只新建 model_calls(模型调用的记账),别的表不动。 */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `model_calls` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `atMs` INTEGER NOT NULL, `task` TEXT NOT NULL, `provider` TEXT NOT NULL, `model` TEXT, `sentChars` INTEGER NOT NULL, `replyChars` INTEGER NOT NULL, `dataFromMs` INTEGER, `dataToMs` INTEGER, `ok` INTEGER NOT NULL, `elapsedMs` INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_model_calls_atMs` ON `model_calls` (`atMs`)")
            }
        }

        /**
         * v8 → v9:只新建 assistant_turns(AAC 在对话里说的话,CONV-7),别的不动。
         * 建表语句逐字取自 Room 导出的 app/schemas/…/9.json;AacDatabaseMigrationTest 会校验。
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `assistant_turns` (`id` TEXT NOT NULL, `threadId` TEXT NOT NULL, `seq` INTEGER NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, `replyToStartMs` INTEGER, `replyToEndMs` INTEGER, `text` TEXT NOT NULL, `language` TEXT, `spoken` INTEGER NOT NULL, `interrupted` INTEGER NOT NULL, `lookedUp` INTEGER NOT NULL, `sources` TEXT NOT NULL, `generator` TEXT, `fallbackFrom` TEXT, `promptVersion` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `syncedAt` INTEGER, PRIMARY KEY(`id`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_assistant_turns_startMs` ON `assistant_turns` (`startMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_assistant_turns_threadId` ON `assistant_turns` (`threadId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_assistant_turns_updatedAt` ON `assistant_turns` (`updatedAt`)")
            }
        }

        /** 全部 Migration。测试(MigrationTestHelper)也用这一份,保证测的就是线上跑的。 */
        val ALL_MIGRATIONS: Array<Migration>
            get() = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)

        @Volatile
        private var INSTANCE: AacDatabase? = null

        fun get(context: Context): AacDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AacDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    // 不再有 fallbackToDestructiveMigration():这个库里是用户的全部记录,
                    // 缺 Migration 时宁可启动失败(能被发现、能修),也不能悄悄清库。
                    // 所以:每次改表都必须写 Migration,并在 AacDatabaseMigrationTest 里验证。
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
