package com.xiaoyi.jumprope.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [TrainingSessionEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class JumpRopeDatabase : RoomDatabase() {
    abstract fun trainingSessionDao(): TrainingSessionDao

    companion object {
        private const val DB_NAME = "xiaoyi_jumprope.db"

        @Volatile
        private var INSTANCE: JumpRopeDatabase? = null

        fun getInstance(context: Context): JumpRopeDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    JumpRopeDatabase::class.java,
                    DB_NAME,
                )
                    // 严禁 fallbackToDestructiveMigration 清空历史数据；后续升级必须通过显式 Migration
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
