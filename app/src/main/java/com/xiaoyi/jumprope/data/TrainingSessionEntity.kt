package com.xiaoyi.jumprope.data

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class TrainingMode(val code: String, val displayName: String) {
    TIMED("TIMED", "计时跳"),
    TARGET_COUNT("TARGET_COUNT", "计数跳");

    companion object {
        fun fromCode(code: String): TrainingMode =
            entries.firstOrNull { it.code == code } ?: TIMED
    }
}

enum class SessionCompletionStatus(val code: String, val displayName: String) {
    IN_PROGRESS("IN_PROGRESS", "进行中"),
    COMPLETED("COMPLETED", "已完成"),
    EARLY_STOP("EARLY_STOP", "提前结束"),
    INTERRUPTED("INTERRUPTED", "中断");

    companion object {
        fun fromCode(code: String): SessionCompletionStatus =
            entries.firstOrNull { it.code == code } ?: INTERRUPTED
    }
}

@Entity(tableName = "training_sessions")
data class TrainingSessionEntity(
    @PrimaryKey
    val id: String,
    val startTimeEpochMs: Long,
    val endTimeEpochMs: Long,
    val localDate: String,
    val timeZoneId: String,
    val mode: String,
    val targetDurationSec: Int?,
    val targetCount: Int?,
    val algorithmRawCount: Int,
    val correctedCount: Int? = null,
    val isManuallyCorrected: Boolean = false,
    val totalDurationMs: Long,
    val completionStatus: String,
    val hasTrackingGap: Boolean,
    val algorithmVersion: String,
    val modelVersion: String,
    val localVideoPath: String? = null,
    val jumpEventsJson: String = "[]",
) {
    /** 主统计采用的明确最终次数（如有家长手动修正则取修正值，否则取算法原始值） */
    val finalCount: Int
        get() = correctedCount ?: algorithmRawCount

    /** 是否符合个人最好成绩（PB）评定资格：已完成、无识别缺口、未手动改数 */
    val isEligibleForPersonalBest: Boolean
        get() = completionStatus == SessionCompletionStatus.COMPLETED.code &&
            !hasTrackingGap &&
            !isManuallyCorrected &&
            correctedCount == null &&
            when (mode) {
                TrainingMode.TIMED.code -> targetDurationSec != null && targetDurationSec > 0 &&
                    totalDurationMs == targetDurationSec * 1000L && algorithmRawCount > 0
                TrainingMode.TARGET_COUNT.code -> targetCount != null && targetCount > 0 &&
                    algorithmRawCount == targetCount && totalDurationMs > 0L
                else -> false
            }

    /** 目标规格描述，如 "计时 60秒" 或 "定数 500次" */
    val targetLabel: String
        get() = when (TrainingMode.fromCode(mode)) {
            TrainingMode.TIMED -> "计时 ${targetDurationSec ?: 60}秒"
            TrainingMode.TARGET_COUNT -> "目标 ${targetCount ?: 500}次"
        }
}
