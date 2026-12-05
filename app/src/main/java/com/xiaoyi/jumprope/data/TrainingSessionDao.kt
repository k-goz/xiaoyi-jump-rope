package com.xiaoyi.jumprope.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TrainingSessionDao {

    @Query("SELECT * FROM training_sessions WHERE completionStatus != 'IN_PROGRESS' ORDER BY startTimeEpochMs DESC")
    fun observeFinishedSessions(): Flow<List<TrainingSessionEntity>>

    @Query("SELECT * FROM training_sessions ORDER BY startTimeEpochMs DESC")
    suspend fun getAllSessions(): List<TrainingSessionEntity>

    @Query("SELECT * FROM training_sessions WHERE id = :id LIMIT 1")
    suspend fun getSessionById(id: String): TrainingSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: TrainingSessionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSessionsIgnoreDuplicate(sessions: List<TrainingSessionEntity>): List<Long>

    @Query(
        """
        UPDATE training_sessions
        SET correctedCount = :correctedCount,
            isManuallyCorrected = :isCorrected
        WHERE id = :id
        """
    )
    suspend fun updateManualCorrection(id: String, correctedCount: Int?, isCorrected: Boolean)

    @Query(
        """
        UPDATE training_sessions
        SET completionStatus = 'INTERRUPTED'
        WHERE completionStatus = 'IN_PROGRESS'
        """
    )
    suspend fun recoverDanglingInProgressSessions(): Int

    @Query("UPDATE training_sessions SET localVideoPath = NULL WHERE localVideoPath = :path")
    suspend fun clearLocalVideoPath(path: String): Int

    @Query("DELETE FROM training_sessions WHERE id = :id")
    suspend fun deleteSessionById(id: String)
}
