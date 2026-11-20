package com.xiaoyi.jumprope.data

import java.time.LocalDate
import java.time.format.DateTimeFormatter

data class DailyJumpSummary(
    val date: String,
    val shortLabel: String,
    val totalJumps: Int,
    val sessionCount: Int,
)

data class PersonalBestRecord(
    val categoryKey: String,
    val targetLabel: String,
    val mode: TrainingMode,
    val bestValueText: String,
    val date: String,
    val sessionId: String,
)

data class TrainingStatisticsSummary(
    val todayDate: String,
    val todayTotalJumps: Int,
    val todaySessionCount: Int,
    val weekTotalJumps: Int,
    val weekSessionCount: Int,
    val monthTotalJumps: Int,
    val monthSessionCount: Int,
    val last7DaysTrend: List<DailyJumpSummary>,
    val last30DaysTrend: List<DailyJumpSummary>,
    val personalBests: List<PersonalBestRecord>,
)

object StatisticsCalculator {
    private val isoFormatter: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val shortFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")

    fun compute(
        sessions: List<TrainingSessionEntity>,
        today: LocalDate = LocalDate.now(),
    ): TrainingStatisticsSummary {
        val finishedSessions = sessions.filter {
            it.completionStatus != SessionCompletionStatus.IN_PROGRESS.code
        }
        val todayStr = today.format(isoFormatter)
        val byDate = finishedSessions.groupBy { it.localDate }

        val todaySessions = byDate[todayStr].orEmpty()
        val todayTotalJumps = todaySessions.sumOf { it.finalCount }
        val todaySessionCount = todaySessions.size

        val last7Days = (6 downTo 0).map { offset ->
            val d = today.minusDays(offset.toLong())
            val dStr = d.format(isoFormatter)
            val list = byDate[dStr].orEmpty()
            DailyJumpSummary(
                date = dStr,
                shortLabel = d.format(shortFormatter),
                totalJumps = list.sumOf { it.finalCount },
                sessionCount = list.size,
            )
        }

        val last30Days = (29 downTo 0).map { offset ->
            val d = today.minusDays(offset.toLong())
            val dStr = d.format(isoFormatter)
            val list = byDate[dStr].orEmpty()
            DailyJumpSummary(
                date = dStr,
                shortLabel = d.format(shortFormatter),
                totalJumps = list.sumOf { it.finalCount },
                sessionCount = list.size,
            )
        }

        val weekTotalJumps = last7Days.sumOf { it.totalJumps }
        val weekSessionCount = last7Days.sumOf { it.sessionCount }
        val monthTotalJumps = last30Days.sumOf { it.totalJumps }
        val monthSessionCount = last30Days.sumOf { it.sessionCount }

        // 个人最好成绩（PB）：仅在同样模式和同样目标的「完整完成、无识别缺口、未手动修正」记录中独立比较
        val eligibleForPb = finishedSessions.filter { it.isEligibleForPersonalBest }
        val pbGroups = eligibleForPb.groupBy { session ->
            val mode = TrainingMode.fromCode(session.mode)
            when (mode) {
                TrainingMode.TIMED -> "TIMED_${session.targetDurationSec ?: 60}"
                TrainingMode.TARGET_COUNT -> "TARGET_${session.targetCount ?: 500}"
            }
        }

        val personalBests = pbGroups.mapNotNull { (key, list) ->
            val sample = list.firstOrNull() ?: return@mapNotNull null
            val mode = TrainingMode.fromCode(sample.mode)
            when (mode) {
                TrainingMode.TIMED -> {
                    val best = list.maxWithOrNull(
                        compareBy<TrainingSessionEntity> { it.algorithmRawCount }
                            .thenBy { -it.startTimeEpochMs }
                    ) ?: return@mapNotNull null
                    PersonalBestRecord(
                        categoryKey = key,
                        targetLabel = best.targetLabel,
                        mode = mode,
                        bestValueText = "${best.algorithmRawCount} 次",
                        date = best.localDate,
                        sessionId = best.id,
                    )
                }

                TrainingMode.TARGET_COUNT -> {
                    val best = list.filter { it.totalDurationMs > 0L }.minWithOrNull(
                        compareBy<TrainingSessionEntity> { it.totalDurationMs }
                            .thenBy { it.startTimeEpochMs }
                    ) ?: return@mapNotNull null
                    PersonalBestRecord(
                        categoryKey = key,
                        targetLabel = best.targetLabel,
                        mode = mode,
                        bestValueText = formatDurationMs(best.totalDurationMs),
                        date = best.localDate,
                        sessionId = best.id,
                    )
                }
            }
        }.sortedBy { it.categoryKey }

        return TrainingStatisticsSummary(
            todayDate = todayStr,
            todayTotalJumps = todayTotalJumps,
            todaySessionCount = todaySessionCount,
            weekTotalJumps = weekTotalJumps,
            weekSessionCount = weekSessionCount,
            monthTotalJumps = monthTotalJumps,
            monthSessionCount = monthSessionCount,
            last7DaysTrend = last7Days,
            last30DaysTrend = last30Days,
            personalBests = personalBests,
        )
    }

    fun formatDurationMs(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val tenths = ((durationMs % 1000L) / 100L).coerceIn(0L, 9L)
        return if (minutes > 0L) {
            "${minutes}分${seconds}.${tenths}秒"
        } else {
            "${seconds}.${tenths}秒"
        }
    }
}
