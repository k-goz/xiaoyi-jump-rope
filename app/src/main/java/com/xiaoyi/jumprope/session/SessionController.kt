package com.xiaoyi.jumprope.session

import com.xiaoyi.jumprope.counter.JumpCounter
import com.xiaoyi.jumprope.counter.JumpCounterFrameOutput
import com.xiaoyi.jumprope.counter.JumpEvent
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.counter.PoseQualityStatus
import com.xiaoyi.jumprope.counter.PoseQualityType
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.vision.PoseLandmarkerHelper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

enum class SessionPhase {
    IDLE,
    COUNTDOWN,
    ACTIVE,
    DRAINING_IN_FLIGHT,
    FINISHED,
}

private const val MAX_METRONOME_BPM = 360
private const val MAX_METRONOME_COUNT = 5000

private fun maxMetronomeCount(durationSec: Int): Int =
    (durationSec * MAX_METRONOME_BPM / 60).coerceAtMost(MAX_METRONOME_COUNT)

data class SessionSnapshot(
    val sessionId: String? = null,
    val phase: SessionPhase = SessionPhase.IDLE,
    val mode: TrainingMode = TrainingMode.TIMED,
    val targetDurationSec: Int = 60,
    val targetCount: Int = 500,
    val metronomeEnabled: Boolean = false,
    val metronomeTargetCount: Int = 100,
    val activeStartElapsedMs: Long = 0L,
    val countdownRemainingSec: Int = 0,
    val confirmedCount: Int = 0,
    val elapsedDurationMs: Long = 0L,
    val remainingDurationMs: Long = 60_000L,
    val hasTrackingGap: Boolean = false,
    val qualityStatus: PoseQualityStatus = PoseQualityStatus(
        type = PoseQualityType.GOOD,
        guidanceMessage = "准备就绪，全身或上半身入镜即可",
        isTrackingGap = false,
    ),
    val cycleState: JumpCounter.CycleState = JumpCounter.CycleState.CALIBRATING,
    val completionStatus: SessionCompletionStatus? = null,
    val statusBannerMessage: String? = null,
    val effectiveFps: Float = 0f,
    val lastFrameIntervalMs: Long = 0L,
    val lastInferenceLatencyMs: Long = 0L,
    val selectedPoseIndex: Int = -1,
) {
    val isInProgress: Boolean
        get() = phase == SessionPhase.COUNTDOWN ||
            phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT

    val maxMetronomeTargetCount: Int
        get() = maxMetronomeCount(targetDurationSec)

    /** 计时跳节拍器每分钟拍数（BPM） */
    val metronomeBpm: Int
        get() = if (targetDurationSec > 0) {
            ((metronomeTargetCount * 60.0) / targetDurationSec.toDouble()).toInt().coerceAtLeast(1)
        } else {
            120
        }

    /** 计时跳节拍器单拍间隔（毫秒） */
    val metronomeIntervalMs: Double
        get() = if (metronomeTargetCount > 0) {
            (targetDurationSec * 1000.0) / metronomeTargetCount.toDouble()
        } else {
            500.0
        }
}

/**
 * 训练会话与时钟边界控制器（纯 Kotlin 可测试设计，通过时钟接口注入单调时基与墙钟）。
 *
 * 严格落实项目计划 6.2、6.3、7.2 (#8, #9, #10)、7.3：
 * 1. 统一倒数 3 秒结束时刻为 t0（单调时基 elapsedRealtimeMs）。
 * 2. 计时跳到点 t0 + durationMs 时播放结束音，允许处理采集时刻 <= deadline 的在途帧，之后只结算保存一次。
 * 3. 计数跳在第 N 次确认落地时立即锁定结算，总耗时 = 第 N 次落地采集时刻 - t0，后续回调绝不改写次数或耗时。
 * 4. 切后台/锁屏/来电/相机中断时保存为 INTERRUPTED 中断记录，返回后明确提示。
 */
class SessionController(
    private val jumpCounter: JumpCounter = JumpCounter(),
    private val monotonicClockMs: () -> Long,
    private val wallClockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val timeZoneIdProvider: () -> String = { ZoneId.systemDefault().id },
    private val onPersistSession: (TrainingSessionEntity) -> Unit = {},
    private val onPlayCountdownTick: () -> Unit = {},
    private val onPlayStartGo: () -> Unit = {},
    private val onPlayJumpTick: (Int) -> Unit = {},
    private val onPlayComplete: () -> Unit = {},
    private val onPlayTrackingGapWarning: () -> Unit = {},
) {
    private val lock = Any()

    private var currentSessionId: String? = null
    private var phase: SessionPhase = SessionPhase.IDLE
    private var mode: TrainingMode = TrainingMode.TIMED
    private var targetDurationSec: Int = 60
    private var targetCount: Int = 500
    private var metronomeEnabled: Boolean = false
    private var metronomeTargetCount: Int = 100

    private var countdownStartElapsedMs: Long = 0L
    private var lastCountdownBeepSec: Int = -1

    private var t0ElapsedMs: Long = 0L
    private var deadlineElapsedMs: Long = 0L
    private var drainDeadlineElapsedMs: Long = 0L
    private var startWallEpochMs: Long = 0L
    private var localDateAtStart: String = ""
    private var timeZoneAtStart: String = ""

    private var isSettled: Boolean = false
    private var finalTotalDurationMs: Long = 0L
    private var finalConfirmedCount: Int = 0
    private var finalHasTrackingGap: Boolean = false
    private var finalCompletionStatus: SessionCompletionStatus? = null
    private var statusBannerMessage: String? = null
    private var activeVideoPath: String? = null

    private var lastSubmittedBeforeDeadlineMs: Long = -1L
    private var lastProcessedCaptureMs: Long = -1L
    private var lastCheckpointElapsedMs: Long = 0L
    private var lastGapWarningElapsedMs: Long? = null
    private var trackingGapWithoutResult: Boolean = false
    private val serializedEvents = StringBuilder()

    // 实时推理帧率与延迟统计
    private val recentFrameTimestamps = ArrayDeque<Long>()
    private var lastFrameIntervalMs: Long = 0L
    private var lastInferenceLatencyMs: Long = 0L
    private var effectiveFps: Float = 0f

    private var latestQualityStatus: PoseQualityStatus = PoseQualityStatus(
        type = PoseQualityType.GOOD,
        guidanceMessage = "准备就绪，全身或上半身入镜即可",
        isTrackingGap = false,
    )
    private var latestSelectedPoseIndex: Int = -1

    fun configureMode(
        newMode: TrainingMode,
        newTargetDurationSec: Int = targetDurationSec,
        newTargetCount: Int = targetCount,
    ): SessionSnapshot = synchronized(lock) {
        if (phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT) {
            return buildSnapshotLocked(monotonicClockMs())
        }
        mode = newMode
        targetDurationSec = newTargetDurationSec.coerceIn(5, 7200)
        targetCount = newTargetCount.coerceIn(1, 20000)
        metronomeTargetCount = metronomeTargetCount.coerceAtMost(maxMetronomeCount(targetDurationSec))
        currentSessionId = null
        phase = SessionPhase.IDLE
        finalCompletionStatus = null
        statusBannerMessage = null
        return buildSnapshotLocked(monotonicClockMs())
    }

    fun configureMetronome(
        enabled: Boolean,
        newMetronomeTargetCount: Int = metronomeTargetCount,
    ): SessionSnapshot = synchronized(lock) {
        if (phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT) {
            return buildSnapshotLocked(monotonicClockMs())
        }
        metronomeEnabled = enabled
        metronomeTargetCount = newMetronomeTargetCount.coerceIn(10, maxMetronomeCount(targetDurationSec))
        return buildSnapshotLocked(monotonicClockMs())
    }

    /** 启动 3 秒倒数 */
    fun startCountdown(recordingVideoPath: String? = null): SessionSnapshot = synchronized(lock) {
        val nowElapsed = monotonicClockMs()
        if (phase != SessionPhase.IDLE && phase != SessionPhase.FINISHED) {
            return buildSnapshotLocked(nowElapsed)
        }
        currentSessionId = UUID.randomUUID().toString()
        phase = SessionPhase.COUNTDOWN
        countdownStartElapsedMs = nowElapsed
        lastCountdownBeepSec = 3
        isSettled = false
        finalTotalDurationMs = 0L
        finalCompletionStatus = null
        statusBannerMessage = null
        activeVideoPath = recordingVideoPath
        lastSubmittedBeforeDeadlineMs = -1L
        lastProcessedCaptureMs = -1L
        lastGapWarningElapsedMs = null
        trackingGapWithoutResult = false
        serializedEvents.clear()
        jumpCounter.beginSessionKeepingCalibration()
        onPlayCountdownTick()
        return buildSnapshotLocked(nowElapsed)
    }

    /** 登记已送入推理管线的相机帧采集时间戳（用于计时截止时判断是否还有在途帧） */
    fun registerSubmittedFrame(captureTimestampMs: Long) = synchronized(lock) {
        val start = if (phase == SessionPhase.COUNTDOWN) {
            countdownStartElapsedMs + COUNTDOWN_DURATION_MS
        } else {
            t0ElapsedMs
        }
        if ((phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE ||
                phase == SessionPhase.DRAINING_IN_FLIGHT) &&
            mode == TrainingMode.TIMED &&
            captureTimestampMs >= start &&
            captureTimestampMs <= start + targetDurationSec * 1000L
        ) {
            lastSubmittedBeforeDeadlineMs = maxOf(lastSubmittedBeforeDeadlineMs, captureTimestampMs)
        }
    }

    fun unregisterSubmittedFrame(captureTimestampMs: Long) = synchronized(lock) {
        if (lastSubmittedBeforeDeadlineMs == captureTimestampMs) {
            lastSubmittedBeforeDeadlineMs = lastProcessedCaptureMs
        }
    }

    fun clearRecordingPath(path: String) = synchronized(lock) {
        if (activeVideoPath == path) activeVideoPath = null
    }

    fun resetPoseTracking(): SessionSnapshot = synchronized(lock) {
        if (phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT) {
            return buildSnapshotLocked(monotonicClockMs())
        }
        jumpCounter.reset()
        recentFrameTimestamps.clear()
        lastFrameIntervalMs = 0L
        lastInferenceLatencyMs = 0L
        effectiveFps = 0f
        latestQualityStatus = SessionSnapshot().qualityStatus
        latestSelectedPoseIndex = -1
        buildSnapshotLocked(monotonicClockMs())
    }

    /** 周期性驱动会话时钟（例如每 50ms 由协程调用，或每帧调用） */
    fun onClockTick(): SessionSnapshot = synchronized(lock) {
        val nowElapsed = monotonicClockMs()
        advanceClockLocked(nowElapsed)
        return buildSnapshotLocked(nowElapsed)
    }

    /**
     * 处理来自 PoseLandmarker 的异步姿态结果。
     */
    fun onPoseFrame(
        frameInput: PoseFrameInput,
        inferenceLatencyMs: Long = 0L,
    ): SessionSnapshot = synchronized(lock) {
        val nowElapsed = monotonicClockMs()
        updateFpsMetricsLocked(frameInput.timestampMs, inferenceLatencyMs)
        registerSubmittedFrame(frameInput.timestampMs)
        advanceClockLocked(nowElapsed)

        // 待机或倒计时阶段：仅运行姿态质量引导与基线预热，不计入正式训练次数
        if (phase == SessionPhase.IDLE || phase == SessionPhase.COUNTDOWN || phase == SessionPhase.FINISHED) {
            val previewOut = jumpCounter.processFrame(frameInput, isSessionActive = false)
            latestQualityStatus = previewOut.qualityStatus
            latestSelectedPoseIndex = previewOut.selectedPoseIndex
            return buildSnapshotLocked(nowElapsed)
        }

        // 若已结算完毕，忽略任何迟到的在途回调
        if (isSettled) {
            return buildSnapshotLocked(nowElapsed)
        }

        val captureTs = frameInput.timestampMs
        // 严格过滤早于 t0 的旧帧
        if (captureTs < t0ElapsedMs || captureTs <= lastProcessedCaptureMs) {
            return buildSnapshotLocked(nowElapsed)
        }

        // 计时模式下：严格过滤采集时刻晚于 deadlineElapsedMs 的帧
        if (mode == TrainingMode.TIMED && captureTs > deadlineElapsedMs) {
            return buildSnapshotLocked(nowElapsed)
        }

        val previousQualityWasGap = latestQualityStatus.isTrackingGap
        val output: JumpCounterFrameOutput = jumpCounter.processFrame(
            input = frameInput,
            isSessionActive = true,
        )
        lastProcessedCaptureMs = maxOf(lastProcessedCaptureMs, captureTs)
        latestQualityStatus = output.qualityStatus
        latestSelectedPoseIndex = output.selectedPoseIndex

        if (!previousQualityWasGap && output.qualityStatus.isTrackingGap) {
            warnTrackingGapLocked(nowElapsed)
        }

        val event: JumpEvent? = output.jumpEvent
        if (event != null) {
            appendJumpEventLocked(event)
            // 计数跳模式：到达目标次数第 N 次确认落地时，立即结算一次！
            if (mode == TrainingMode.TARGET_COUNT && output.confirmedCount >= targetCount) {
                val exactDurationMs = (event.landingTimestampMs - t0ElapsedMs).coerceAtLeast(1L)
                onPlayComplete()
                settleSessionLocked(
                    status = SessionCompletionStatus.COMPLETED,
                    durationMs = exactDurationMs,
                    banner = "目标达成！完成 $targetCount 次",
                )
                return buildSnapshotLocked(nowElapsed)
            } else {
                // 当计时跳开启木鱼节拍器时，自动静默普通单跳「滴」声（仅保留每 50/100 次里程碑轻响），
                // 彻底避免计数音与木鱼声混在一起变成“交响乐”，让孩子清晰听清每一拍木鱼节奏！
                val isMetronomeActive = mode == TrainingMode.TIMED && metronomeEnabled
                val isMilestone = output.confirmedCount > 0 && output.confirmedCount % 50 == 0
                if (!isMetronomeActive || isMilestone) {
                    onPlayJumpTick(output.confirmedCount)
                }
                if (phase == SessionPhase.ACTIVE && output.confirmedCount % 5 == 0) {
                    saveCheckpointLocked(nowElapsed)
                }
            }
        }

        // 若处于计时截止在途帧排空阶段，且所有截止前已提交帧均已处理完毕，立即完成结算
        if (phase == SessionPhase.DRAINING_IN_FLIGHT) {
            val allInFlightDrained = lastSubmittedBeforeDeadlineMs <= 0L ||
                lastProcessedCaptureMs >= lastSubmittedBeforeDeadlineMs ||
                nowElapsed >= drainDeadlineElapsedMs
            if (allInFlightDrained) {
                completeTimedSessionLocked()
            }
        }

        return buildSnapshotLocked(nowElapsed)
    }

    /** 用户主动提前结束训练 */
    fun stopEarly(): SessionSnapshot = synchronized(lock) {
        val nowElapsed = monotonicClockMs()
        if (phase == SessionPhase.COUNTDOWN) {
            phase = SessionPhase.IDLE
            currentSessionId = null
            statusBannerMessage = "已取消倒数"
            return buildSnapshotLocked(nowElapsed)
        }
        if (phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT) {
            advanceClockLocked(nowElapsed)
        }
        if (phase == SessionPhase.ACTIVE) {
            val elapsed = (nowElapsed - t0ElapsedMs).coerceAtLeast(0L)
            settleSessionLocked(
                status = SessionCompletionStatus.EARLY_STOP,
                durationMs = elapsed,
                banner = "已提前结束，识别到 ${jumpCounter.confirmedCount} 次",
            )
        }
        return buildSnapshotLocked(nowElapsed)
    }

    /**
     * 切后台、锁屏、来电导致相机流中断或相机权限撤回：
     * 保存为 INTERRUPTED 中断记录，返回后清楚显示状态，绝不伪装成完整连续训练。
     */
    fun onLifecycleInterrupted(reason: String = "切后台或相机中断"): SessionSnapshot = synchronized(lock) {
        val nowElapsed = monotonicClockMs()
        if (phase == SessionPhase.COUNTDOWN) {
            phase = SessionPhase.IDLE
            currentSessionId = null
            statusBannerMessage = "倒数因${reason}已取消，请重新开始"
            return buildSnapshotLocked(nowElapsed)
        }
        if (phase == SessionPhase.ACTIVE || phase == SessionPhase.DRAINING_IN_FLIGHT) {
            advanceClockLocked(nowElapsed)
        }
        if (phase == SessionPhase.DRAINING_IN_FLIGHT) {
            completeTimedSessionLocked()
        } else if (phase == SessionPhase.ACTIVE) {
            val elapsed = (nowElapsed - t0ElapsedMs).coerceAtLeast(0L)
            settleSessionLocked(
                status = SessionCompletionStatus.INTERRUPTED,
                durationMs = elapsed,
                banner = "训练因${reason}已中断，识别到 ${jumpCounter.confirmedCount} 次",
            )
        }
        return buildSnapshotLocked(nowElapsed)
    }

    private fun advanceClockLocked(nowElapsed: Long) {
        when (phase) {
            SessionPhase.COUNTDOWN -> {
                val elapsedCountdownMs = (nowElapsed - countdownStartElapsedMs).coerceAtLeast(0L)
                if (elapsedCountdownMs >= COUNTDOWN_DURATION_MS) {
                    // 倒数 3 秒结束，精确设定 t0
                    t0ElapsedMs = countdownStartElapsedMs + COUNTDOWN_DURATION_MS
                    deadlineElapsedMs = t0ElapsedMs + targetDurationSec * 1000L
                    val wallNow = wallClockEpochMs()
                    startWallEpochMs = wallNow - (nowElapsed - t0ElapsedMs)
                    val zoneIdStr = timeZoneIdProvider()
                    val zoneId = runCatching { ZoneId.of(zoneIdStr) }.getOrDefault(ZoneId.systemDefault())
                    timeZoneAtStart = zoneId.id
                    localDateAtStart = Instant.ofEpochMilli(startWallEpochMs)
                        .atZone(zoneId)
                        .toLocalDate()
                        .format(DateTimeFormatter.ISO_LOCAL_DATE)

                    jumpCounter.beginSessionKeepingCalibration()
                    phase = SessionPhase.ACTIVE
                    saveCheckpointLocked(t0ElapsedMs)
                    if (mode != TrainingMode.TIMED || nowElapsed < deadlineElapsedMs) onPlayStartGo()
                    advanceClockLocked(nowElapsed)
                } else {
                    val remainingSec = ((COUNTDOWN_DURATION_MS - elapsedCountdownMs + 999L) / 1000L)
                        .toInt()
                        .coerceIn(1, 3)
                    if (remainingSec != lastCountdownBeepSec) {
                        lastCountdownBeepSec = remainingSec
                        onPlayCountdownTick()
                    }
                }
            }

            SessionPhase.ACTIVE -> {
                val trackingNow = if (mode == TrainingMode.TIMED) minOf(nowElapsed, deadlineElapsedMs) else nowElapsed
                val lastFrameTime = maxOf(t0ElapsedMs, lastProcessedCaptureMs)
                if (trackingNow - lastFrameTime > 500L) {
                    trackingGapWithoutResult = true
                    if (!latestQualityStatus.isTrackingGap) {
                        latestQualityStatus = PoseQualityStatus(
                            type = PoseQualityType.FRAME_GAP,
                            guidanceMessage = "暂未收到姿态结果，请确认相机画面正常",
                            isTrackingGap = true,
                        )
                        latestSelectedPoseIndex = -1
                        warnTrackingGapLocked(nowElapsed)
                    }
                }
                if (mode == TrainingMode.TIMED && nowElapsed >= deadlineElapsedMs) {
                    // 固定时长到点：立即播放结束提示音，进入短暂在途帧排空阶段
                    onPlayComplete()
                    val hasPendingInFlight = lastSubmittedBeforeDeadlineMs > lastProcessedCaptureMs
                    if (hasPendingInFlight && nowElapsed < deadlineElapsedMs + IN_FLIGHT_DRAIN_WINDOW_MS) {
                        phase = SessionPhase.DRAINING_IN_FLIGHT
                        drainDeadlineElapsedMs = deadlineElapsedMs + IN_FLIGHT_DRAIN_WINDOW_MS
                    } else {
                        completeTimedSessionLocked()
                    }
                } else if (nowElapsed - lastCheckpointElapsedMs >= 5000L) {
                    saveCheckpointLocked(nowElapsed)
                }
            }

            SessionPhase.DRAINING_IN_FLIGHT -> {
                if (nowElapsed >= drainDeadlineElapsedMs ||
                    lastSubmittedBeforeDeadlineMs <= lastProcessedCaptureMs
                ) {
                    completeTimedSessionLocked()
                }
            }

            SessionPhase.IDLE, SessionPhase.FINISHED -> Unit
        }
    }

    private fun warnTrackingGapLocked(nowElapsed: Long) {
        if (lastGapWarningElapsedMs?.let { nowElapsed - it <= 2000L } == true) return
        lastGapWarningElapsedMs = nowElapsed
        onPlayTrackingGapWarning()
    }

    private fun completeTimedSessionLocked() {
        if (lastSubmittedBeforeDeadlineMs > lastProcessedCaptureMs) {
            trackingGapWithoutResult = true
        }
        settleSessionLocked(
            status = SessionCompletionStatus.COMPLETED,
            durationMs = targetDurationSec * 1000L,
            banner = "计时结束！共完成 ${jumpCounter.confirmedCount} 次",
        )
    }

    private fun saveCheckpointLocked(nowElapsed: Long) {
        val id = currentSessionId ?: return
        if (isSettled) return
        lastCheckpointElapsedMs = nowElapsed
        val elapsedMs = (nowElapsed - t0ElapsedMs).coerceAtLeast(0L)
        val entity = buildSessionEntityLocked(
            id = id,
            status = SessionCompletionStatus.IN_PROGRESS,
            durationMs = elapsedMs,
        )
        onPersistSession(entity)
    }

    /** 幂等单次结算与持久化（isSettled 锁保证每场训练只结算保存一次） */
    private fun settleSessionLocked(
        status: SessionCompletionStatus,
        durationMs: Long,
        banner: String,
    ) {
        if (isSettled) return
        isSettled = true
        phase = SessionPhase.FINISHED
        finalTotalDurationMs = durationMs
        finalConfirmedCount = jumpCounter.confirmedCount
        finalHasTrackingGap = jumpCounter.hasTrackingGapInSession || trackingGapWithoutResult
        finalCompletionStatus = status
        statusBannerMessage = banner

        val id = currentSessionId ?: UUID.randomUUID().toString().also { currentSessionId = it }
        val entity = buildSessionEntityLocked(
            id = id,
            status = status,
            durationMs = durationMs,
        )
        onPersistSession(entity)
    }

    private fun appendJumpEventLocked(event: JumpEvent) {
        if (serializedEvents.isNotEmpty()) serializedEvents.append(',')
        val takeoff = (event.takeoffTimestampMs - t0ElapsedMs).coerceAtLeast(0L)
        val peak = (event.peakTimestampMs - t0ElapsedMs).coerceAtLeast(0L)
        val landing = (event.landingTimestampMs - t0ElapsedMs).coerceAtLeast(0L)
        val amplitude = String.format(Locale.US, "%.3f", event.normalizedPeakAmplitude)
        serializedEvents.append(
            """{"n":${event.jumpNumber},"takeoffMs":$takeoff,"peakMs":$peak,"landingMs":$landing,"amp":$amplitude}"""
        )
    }

    private fun buildSessionEntityLocked(
        id: String,
        status: SessionCompletionStatus,
        durationMs: Long,
    ): TrainingSessionEntity {
        return TrainingSessionEntity(
            id = id,
            startTimeEpochMs = startWallEpochMs,
            endTimeEpochMs = startWallEpochMs + durationMs,
            localDate = localDateAtStart,
            timeZoneId = timeZoneAtStart,
            mode = mode.code,
            targetDurationSec = if (mode == TrainingMode.TIMED) targetDurationSec else null,
            targetCount = if (mode == TrainingMode.TARGET_COUNT) targetCount else null,
            algorithmRawCount = jumpCounter.confirmedCount,
            correctedCount = null,
            isManuallyCorrected = false,
            totalDurationMs = durationMs,
            completionStatus = status.code,
            hasTrackingGap = jumpCounter.hasTrackingGapInSession || trackingGapWithoutResult,
            algorithmVersion = JumpCounter.ALGORITHM_VERSION,
            modelVersion = PoseLandmarkerHelper.MODEL_VERSION_ID,
            localVideoPath = activeVideoPath,
            jumpEventsJson = "[$serializedEvents]",
        )
    }

    private fun updateFpsMetricsLocked(captureTimestampMs: Long, inferenceLatencyMs: Long) {
        lastInferenceLatencyMs = inferenceLatencyMs
        val prev = recentFrameTimestamps.lastOrNull()
        if (prev != null) {
            if (captureTimestampMs <= prev) return
            lastFrameIntervalMs = captureTimestampMs - prev
        }
        recentFrameTimestamps.addLast(captureTimestampMs)
        while (recentFrameTimestamps.size > 30) {
            recentFrameTimestamps.removeFirst()
        }
        if (recentFrameTimestamps.size >= 2) {
            val spanMs = (recentFrameTimestamps.last() - recentFrameTimestamps.first()).coerceAtLeast(1L)
            effectiveFps = ((recentFrameTimestamps.size - 1) * 1000f) / spanMs.toFloat()
        }
    }

    private fun buildSnapshotLocked(nowElapsed: Long): SessionSnapshot {
        val countdownRemSec = if (phase == SessionPhase.COUNTDOWN) {
            val elapsed = (nowElapsed - countdownStartElapsedMs).coerceAtLeast(0L)
            ((COUNTDOWN_DURATION_MS - elapsed + 999L) / 1000L).toInt().coerceIn(0, 3)
        } else {
            0
        }

        val elapsedMs = when (phase) {
            SessionPhase.IDLE, SessionPhase.COUNTDOWN -> 0L
            SessionPhase.ACTIVE -> (nowElapsed - t0ElapsedMs).coerceAtLeast(0L)
            SessionPhase.DRAINING_IN_FLIGHT -> targetDurationSec * 1000L
            SessionPhase.FINISHED -> finalTotalDurationMs
        }

        val remainingMs = if (mode == TrainingMode.TIMED) {
            val targetMs = targetDurationSec * 1000L
            (targetMs - elapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }

        val activeCount = when (phase) {
            SessionPhase.ACTIVE, SessionPhase.DRAINING_IN_FLIGHT -> jumpCounter.confirmedCount
            SessionPhase.FINISHED -> finalConfirmedCount
            SessionPhase.IDLE, SessionPhase.COUNTDOWN -> 0
        }
        val hasTrackingGap = when (phase) {
            SessionPhase.ACTIVE, SessionPhase.DRAINING_IN_FLIGHT ->
                jumpCounter.hasTrackingGapInSession || trackingGapWithoutResult
            SessionPhase.FINISHED -> finalHasTrackingGap
            SessionPhase.IDLE, SessionPhase.COUNTDOWN -> false
        }

        return SessionSnapshot(
            sessionId = currentSessionId,
            phase = phase,
            mode = mode,
            targetDurationSec = targetDurationSec,
            targetCount = targetCount,
            metronomeEnabled = metronomeEnabled,
            metronomeTargetCount = metronomeTargetCount,
            activeStartElapsedMs = if (phase == SessionPhase.ACTIVE) t0ElapsedMs else 0L,
            countdownRemainingSec = countdownRemSec,
            confirmedCount = activeCount,
            elapsedDurationMs = elapsedMs,
            remainingDurationMs = remainingMs,
            hasTrackingGap = hasTrackingGap,
            qualityStatus = latestQualityStatus,
            cycleState = jumpCounter.cycleState,
            completionStatus = finalCompletionStatus,
            statusBannerMessage = statusBannerMessage,
            effectiveFps = effectiveFps,
            lastFrameIntervalMs = lastFrameIntervalMs,
            lastInferenceLatencyMs = lastInferenceLatencyMs,
            selectedPoseIndex = latestSelectedPoseIndex,
        )
    }

    companion object {
        const val COUNTDOWN_DURATION_MS = 3000L
        const val IN_FLIGHT_DRAIN_WINDOW_MS = 150L
    }
}
