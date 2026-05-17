package com.jetzhu.aac.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RecordingEntity::class],
    version = 1,
    exportSchema = false, // 玩具版先不导出,Step 4 引入 FTS5 时再开
)
abstract class AacDatabase : RoomDatabase() {

    abstract fun recordingDao(): RecordingDao

    companion object {
        private const val DB_NAME = "aac.db"

        @Volatile
        private var INSTANCE: AacDatabase? = null

        fun get(context: Context): AacDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AacDatabase::class.java,
                    DB_NAME
                )
                    // v0.1 玩具版:版本升迁直接重建,不写 Migration
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
