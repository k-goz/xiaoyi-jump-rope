package com.xiaoyi.jumprope.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

@Database(
    entities = [TrainingSessionEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class JumpRopeDatabase : RoomDatabase() {
    abstract fun trainingSessionDao(): TrainingSessionDao

    // 检查点和最终结果按到达顺序写入，Activity 销毁时仍可完成已入队的保存。
    private val sessionWrites = Channel<suspend (TrainingSessionDao) -> Unit>(Channel.UNLIMITED)
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun startSessionWriter() {
        writerScope.launch {
            val dao = trainingSessionDao()
            for (write in sessionWrites) write(dao)
        }
    }

    fun enqueueSessionWrite(onError: (Exception) -> Unit, write: suspend (TrainingSessionDao) -> Unit) {
        sessionWrites.trySend { dao ->
            try {
                if (!recoveredCheckpoints) {
                    dao.recoverDanglingInProgressSessions()
                    recoveredCheckpoints = true
                }
                write(dao)
            } catch (error: Exception) {
                onError(error)
            }
        }
    }

    private var recoveredCheckpoints = false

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
                    .also {
                        it.startSessionWriter()
                        INSTANCE = it
                    }
            }
        }
    }
}
