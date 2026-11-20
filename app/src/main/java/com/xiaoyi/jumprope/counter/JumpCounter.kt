package com.xiaoyi.jumprope.counter

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 归一化图像坐标下的单个人体关键点（x, y 范围通常为 [0, 1]，y 轴向下增加）。
 * 严禁传入 MediaPipe worldLandmarks（以髋部中点为原点，无法反映离地高度）。
 */
data class PoseLandmarkPoint(
    val x: Float,
    val y: Float,
    val z: Float = 0f,
    val visibility: Float = 1f,
    val presence: Float = 1f,
)

/**
 * 单帧姿态输入，timestampMs 必须采用统一的单调时基（如 SystemClock.elapsedRealtime() 或视频帧毫秒时间戳）。
 */
data class PoseFrameInput(
    val timestampMs: Long,
    val poses: List<List<PoseLandmarkPoint>>,
)

/**
 * 单次确认落地的完整跳跃事件。
 */
data class JumpEvent(
    val jumpNumber: Int,
    val takeoffTimestampMs: Long,
    val peakTimestampMs: Long,
    val landingTimestampMs: Long,
    val normalizedPeakAmplitude: Float,
)

/**
 * 识别质量与站位引导状态（区分“正常停跳休息”与“识别缺口/失效”）。
 */
enum class PoseQualityType {
    GOOD,
    UPPER_BODY_ONLY,
    ANKLES_OUT_OF_VIEW,
    BENDING_OR_CROUCHING,
    NO_PERSON,
    LOW_CONFIDENCE,
    MULTI_PERSON,
    TARGET_SWITCH,
    FRAME_GAP,
}

data class PoseQualityStatus(
    val type: PoseQualityType,
    val guidanceMessage: String,
    val isTrackingGap: Boolean,
)

/**
 * JumpCounter 单帧处理输出。
 * @param selectedPoseIndex 当前被锁定为主角的姿态在 input.poses 中的下标（-1 表示未锁定/丢失），用于 UI 高亮主角并淡化路人
 */
data class JumpCounterFrameOutput(
    val timestampMs: Long,
    val confirmedCount: Int,
    val cycleState: JumpCounter.CycleState,
    val qualityStatus: PoseQualityStatus,
    val jumpEvent: JumpEvent? = null,
    val calibratedTorsoLength: Float = 0f,
    val currentNormalizedDeltaUp: Float = 0f,
    val selectedPoseIndex: Int = -1,
)

/**
 * 跳绳跳跃事件计数器配置参数（所有位移阈值均以稳定躯干尺度 calibratedTorsoLength 为单位）。
 *
 * v1.3 多人场景主角锁定（Target Lock）+ 局部波谷→波峰→回落检测：
 * - 配合 PoseLandmarker numPoses = 4 同时检出画面内多人，按「位置 + 高度 + 体型尺度」持续锁定主角，自动忽略旁边经过的路人。
 * - 只需双肩清晰入镜即可工作（全身用肩髋距，仅上半身用肩宽 * 1.35 换算）。
 * - 追踪局部最低点（波谷 valleyY）到最高点（波峰 peakY）的真实相对振幅，解决含胸/屈膝漏拍问题。
 */
data class JumpCounterConfig(
    val minShoulderVisibility: Float = 0.28f,
    val minShoulderPresence: Float = 0.28f,
    val minHipVisibility: Float = 0.40f,
    val minAnkleVisibility: Float = 0.35f,
    val minValidScale: Float = 0.045f,
    val shoulderWidthToTorsoRatio: Float = 1.35f,
    val riseStartRatio: Float = 0.020f,
    val minPeakAmplitudeRatio: Float = 0.036f,
    val minDropFromPeakRatio: Float = 0.016f,
    val dropPeakFraction: Float = 0.42f,
    val maxJumpDurationMs: Long = 1050L,
    val maxAscentDurationMs: Long = 520L,
    val maxDescentDurationMs: Long = 550L,
    val minInterJumpIntervalMs: Long = 150L,
    val maxFrameGapMs: Long = 500L,
    val maxTargetMatchDx: Float = 0.20f,
    val maxTargetMatchDy: Float = 0.28f,
    val maxTargetScaleDiffRatio: Float = 0.45f,
    val targetLockHoldTimeoutMs: Long = 2200L,
    val reacquireStableFrames: Int = 2,
    val maxTransientMissingFrames: Int = 2,
)

/**
 * 独立的跳绳自动计数器（主角锁定追踪 + 波谷→波峰→回落局部极值状态机）。
 */
class JumpCounter(
    private val config: JumpCounterConfig = JumpCounterConfig(),
) {
    enum class CycleState {
        CALIBRATING,
        GROUNDED,
        ASCENDING,
        DESCENDING,
    }

    private data class PoseCandidate(
        val originalIndex: Int,
        val pose: List<PoseLandmarkPoint>,
        val centerX: Float,
        val shoulderUpY: Float,
        val rawScale: Float,
        val hipsVisible: Boolean,
        val anklesVisible: Boolean,
    )

    var confirmedCount: Int = 0
        private set

    var cycleState: CycleState = CycleState.CALIBRATING
        private set

    var calibratedTorsoLength: Float = 0f
        private set

    var hasTrackingGapInSession: Boolean = false
        private set

    val recordedEvents: MutableList<JumpEvent> = mutableListOf()

    private var lastTimestampMs: Long = -1L
    private var lastLandingTimestampMs: Long = -1L

    private var smoothedShoulderUpY: Float = 0f
    private var hasSmoothedState: Boolean = false

    // 局部波谷追踪（当前着地/准备态的最低点）
    private var valleyUpY: Float = 0f
    private var valleyTimestampMs: Long = 0L

    // 主角锁定指纹（水平中心、肩部参考高度、体型尺度、最后一次匹配时刻）
    private var lockedCenterX: Float? = null
    private var lockedShoulderUpY: Float? = null
    private var lockedScale: Float? = null
    private var lastTargetMatchTimestampMs: Long = -1L

    private var stableFramesAfterGap: Int = 0
    private var consecutiveMissingFrames: Int = 0

    // 当前跳跃周期状态
    private var takeoffTimestampMs: Long = 0L
    private var peakTimestampMs: Long = 0L
    private var peakUpY: Float = 0f

    fun reset() {
        confirmedCount = 0
        cycleState = CycleState.CALIBRATING
        calibratedTorsoLength = 0f
        hasTrackingGapInSession = false
        recordedEvents.clear()
        lastTimestampMs = -1L
        lastLandingTimestampMs = -1L
        smoothedShoulderUpY = 0f
        hasSmoothedState = false
        valleyUpY = 0f
        valleyTimestampMs = 0L
        clearTargetLock()
        stableFramesAfterGap = 0
        consecutiveMissingFrames = 0
        resetPartialCycle()
    }

    private fun clearTargetLock() {
        lockedCenterX = null
        lockedShoulderUpY = null
        lockedScale = null
        lastTargetMatchTimestampMs = -1L
    }

    /**
     * 正式进入训练计时窗口（t0）时调用：
     * 清零计数、事件与缺口标志，保留倒数期间已锁定的主角指纹、稳定尺度与当前局部波谷。
     */
    fun beginSessionKeepingCalibration() {
        confirmedCount = 0
        hasTrackingGapInSession = false
        recordedEvents.clear()
        lastLandingTimestampMs = -1L
        consecutiveMissingFrames = 0
        resetPartialCycle()
        if (calibratedTorsoLength > 0f && stableFramesAfterGap >= config.reacquireStableFrames) {
            cycleState = CycleState.GROUNDED
            if (hasSmoothedState) {
                valleyUpY = smoothedShoulderUpY
            }
        }
    }

    private fun resetPartialCycle() {
        if (cycleState == CycleState.ASCENDING || cycleState == CycleState.DESCENDING) {
            cycleState = if (calibratedTorsoLength > 0f) CycleState.GROUNDED else CycleState.CALIBRATING
        }
        takeoffTimestampMs = 0L
        peakTimestampMs = 0L
        peakUpY = 0f
    }

    /**
     * 处理单帧姿态输入。
     * @param input 单帧姿态数据（含单调时间戳）
     * @param isSessionActive 当前是否处于正式训练计时窗口内
     */
    fun processFrame(
        input: PoseFrameInput,
        isSessionActive: Boolean = true,
    ): JumpCounterFrameOutput {
        val ts = input.timestampMs

        // 忽略乱序或重复时间戳回调
        if (lastTimestampMs >= 0L && ts <= lastTimestampMs) {
            return JumpCounterFrameOutput(
                timestampMs = ts,
                confirmedCount = confirmedCount,
                cycleState = cycleState,
                qualityStatus = PoseQualityStatus(
                    type = PoseQualityType.GOOD,
                    guidanceMessage = "时序重复帧已忽略",
                    isTrackingGap = false,
                ),
                calibratedTorsoLength = calibratedTorsoLength,
            )
        }

        // 检查长帧间隔缺口
        if (lastTimestampMs >= 0L && (ts - lastTimestampMs) > config.maxFrameGapMs) {
            lastTimestampMs = ts
            return handleTrackingGap(
                timestampMs = ts,
                type = PoseQualityType.FRAME_GAP,
                message = "画面卡顿或中断，已重置未完成半跳",
                isSessionActive = isSessionActive,
            )
        }
        lastTimestampMs = ts

        // 1. 提取画面中所有至少双肩清晰可见的候选人物
        val candidates = input.poses.mapIndexedNotNull { idx, pose ->
            extractCandidate(idx, pose)
        }

        if (candidates.isEmpty()) {
            return handleTargetUnavailable(
                ts = ts,
                type = if (input.poses.isEmpty()) PoseQualityType.NO_PERSON else PoseQualityType.LOW_CONFIDENCE,
                message = if (input.poses.isEmpty()) {
                    "未检测到人物，请站入画面中（上半身入镜即可）"
                } else {
                    "请保持双肩清晰入镜"
                },
                isSessionActive = isSessionActive,
            )
        }

        // 2. 主角锁定匹配：从多人中精准挑出跳绳主角，自动忽略旁边经过的路人
        val selected = selectPrimaryTarget(candidates, ts, isSessionActive)
            ?: return handleTargetUnavailable(
                ts = ts,
                type = PoseQualityType.TARGET_SWITCH,
                message = "主角暂时被遮挡或移出原位，等待主角回来（不误计路人）",
                isSessionActive = isSessionActive,
            )

        consecutiveMissingFrames = 0
        lastTargetMatchTimestampMs = ts

        // 平滑更新主角指纹（慢速跟踪，避免路人靠近时把指纹拉偏）
        val prevX = lockedCenterX
        val prevY = lockedShoulderUpY
        val prevS = lockedScale
        lockedCenterX = if (prevX == null) selected.centerX else (0.85f * prevX + 0.15f * selected.centerX)
        lockedShoulderUpY = if (prevY == null) selected.shoulderUpY else (0.90f * prevY + 0.10f * selected.shoulderUpY)
        lockedScale = if (prevS == null) selected.rawScale else (0.94f * prevS + 0.06f * selected.rawScale)

        val shoulderUpY = selected.shoulderUpY
        val rawScale = selected.rawScale
        val bystandersCount = (candidates.size - 1).coerceAtLeast(0)

        // 极轻度平滑（0.84/0.16）：抑制单帧微噪同时保留高速跳绳波峰
        if (!hasSmoothedState) {
            smoothedShoulderUpY = shoulderUpY
            hasSmoothedState = true
        } else {
            smoothedShoulderUpY = 0.84f * shoulderUpY + 0.16f * smoothedShoulderUpY
        }

        // 初始或恢复后的稳定帧校准
        if (stableFramesAfterGap < config.reacquireStableFrames) {
            stableFramesAfterGap++
            if (calibratedTorsoLength <= 0f) {
                calibratedTorsoLength = rawScale
                valleyUpY = smoothedShoulderUpY
                valleyTimestampMs = ts
            } else {
                valleyUpY = min(valleyUpY, smoothedShoulderUpY)
                valleyTimestampMs = ts
                calibratedTorsoLength = 0.90f * calibratedTorsoLength + 0.10f * rawScale
            }
            if (stableFramesAfterGap >= config.reacquireStableFrames) {
                cycleState = CycleState.GROUNDED
                valleyUpY = smoothedShoulderUpY
                valleyTimestampMs = ts
            }
            return JumpCounterFrameOutput(
                timestampMs = ts,
                confirmedCount = confirmedCount,
                cycleState = cycleState,
                qualityStatus = buildNormalQualityStatus(selected.hipsVisible, selected.anklesVisible, bystandersCount),
                calibratedTorsoLength = calibratedTorsoLength,
                currentNormalizedDeltaUp = 0f,
                selectedPoseIndex = selected.originalIndex,
            )
        }

        // 非正式训练窗口（待机/倒数3秒）：仅做主角锁定与尺度校准，不进入计数
        if (!isSessionActive) {
            resetPartialCycle()
            cycleState = CycleState.GROUNDED
            valleyUpY = smoothedShoulderUpY
            valleyTimestampMs = ts
            calibratedTorsoLength = 0.96f * calibratedTorsoLength + 0.04f * rawScale
            return JumpCounterFrameOutput(
                timestampMs = ts,
                confirmedCount = confirmedCount,
                cycleState = cycleState,
                qualityStatus = buildNormalQualityStatus(selected.hipsVisible, selected.anklesVisible, bystandersCount),
                calibratedTorsoLength = calibratedTorsoLength,
                currentNormalizedDeltaUp = 0f,
                selectedPoseIndex = selected.originalIndex,
            )
        }

        val scale = calibratedTorsoLength.coerceAtLeast(1e-4f)
        val deltaFromValley = smoothedShoulderUpY - valleyUpY
        var emittedEvent: JumpEvent? = null

        when (cycleState) {
            CycleState.CALIBRATING, CycleState.GROUNDED -> {
                cycleState = CycleState.GROUNDED
                val riseThreshold = config.riseStartRatio * scale

                if (smoothedShoulderUpY <= valleyUpY) {
                    valleyUpY = smoothedShoulderUpY
                    valleyTimestampMs = ts
                    calibratedTorsoLength = 0.98f * calibratedTorsoLength + 0.02f * rawScale
                } else if (deltaFromValley >= riseThreshold) {
                    cycleState = CycleState.ASCENDING
                    takeoffTimestampMs = ts
                    peakTimestampMs = ts
                    peakUpY = smoothedShoulderUpY
                } else if ((ts - valleyTimestampMs) > 350L) {
                    valleyUpY = 0.85f * valleyUpY + 0.15f * smoothedShoulderUpY
                    calibratedTorsoLength = 0.98f * calibratedTorsoLength + 0.02f * rawScale
                }
            }

            CycleState.ASCENDING -> {
                if (smoothedShoulderUpY > peakUpY) {
                    peakUpY = smoothedShoulderUpY
                    peakTimestampMs = ts
                }

                val amplitude = peakUpY - valleyUpY
                val dropFromPeak = peakUpY - smoothedShoulderUpY
                val minPeakAmp = config.minPeakAmplitudeRatio * scale
                val confirmDrop = max(
                    config.minDropFromPeakRatio * scale,
                    amplitude * config.dropPeakFraction,
                )

                if (amplitude >= minPeakAmp && dropFromPeak >= confirmDrop) {
                    emittedEvent = confirmJumpAndResetValley(ts, amplitude, scale, rawScale)
                } else if (amplitude >= minPeakAmp && dropFromPeak >= config.minDropFromPeakRatio * 0.65f * scale) {
                    cycleState = CycleState.DESCENDING
                } else if (smoothedShoulderUpY <= valleyUpY) {
                    valleyUpY = smoothedShoulderUpY
                    valleyTimestampMs = ts
                    resetPartialCycle()
                } else if ((ts - takeoffTimestampMs) > config.maxAscentDurationMs) {
                    valleyUpY = smoothedShoulderUpY
                    valleyTimestampMs = ts
                    resetPartialCycle()
                }
            }

            CycleState.DESCENDING -> {
                if (smoothedShoulderUpY > peakUpY) {
                    peakUpY = smoothedShoulderUpY
                    peakTimestampMs = ts
                }

                val amplitude = peakUpY - valleyUpY
                val dropFromPeak = peakUpY - smoothedShoulderUpY
                val confirmDrop = max(
                    config.minDropFromPeakRatio * scale,
                    amplitude * config.dropPeakFraction,
                )

                if (dropFromPeak >= confirmDrop) {
                    emittedEvent = confirmJumpAndResetValley(ts, amplitude, scale, rawScale)
                } else if ((ts - peakTimestampMs) > config.maxDescentDurationMs) {
                    valleyUpY = smoothedShoulderUpY
                    valleyTimestampMs = ts
                    resetPartialCycle()
                }
            }
        }

        return JumpCounterFrameOutput(
            timestampMs = ts,
            confirmedCount = confirmedCount,
            cycleState = cycleState,
            qualityStatus = buildNormalQualityStatus(selected.hipsVisible, selected.anklesVisible, bystandersCount),
            jumpEvent = emittedEvent,
            calibratedTorsoLength = calibratedTorsoLength,
            currentNormalizedDeltaUp = (smoothedShoulderUpY - valleyUpY) / scale,
            selectedPoseIndex = selected.originalIndex,
        )
    }

    /**
     * 从候选人列表中选出跳绳主角：
     * - 未锁定时（或丢失超时释放锁定后）：优先选最靠近画面中央（centerX ≈ 0.5）的人，避免边缘坐着的家人抢锁定；
     * - 已锁定时：按（水平位移 + 垂直位移 + 体型尺度差）综合代价选最近且在门限内的候选人，直接过滤所有路人。
     */
    private fun selectPrimaryTarget(
        candidates: List<PoseCandidate>,
        ts: Long,
        isSessionActive: Boolean,
    ): PoseCandidate? {
        val lockX = lockedCenterX
        val lockY = lockedShoulderUpY
        val lockScale = lockedScale

        // 若主角已丢失超过 targetLockHoldTimeoutMs（默认 2.2 秒），允许重新锁定画面中央人物
        val lockExpired = lastTargetMatchTimestampMs > 0L &&
            (ts - lastTargetMatchTimestampMs) > config.targetLockHoldTimeoutMs

        if (lockX == null || lockY == null || lockScale == null || (!isSessionActive && lockExpired)) {
            if (lockExpired) clearTargetLock()
            return candidates.minByOrNull { cand ->
                val centerPenalty = abs(cand.centerX - 0.5f)
                // 画面居中权重最高，同时略微偏好非极小远景路人
                centerPenalty - (cand.rawScale.coerceAtMost(0.35f) * 0.15f)
            }
        }

        val matched = candidates.mapNotNull { cand ->
            val dx = abs(cand.centerX - lockX)
            val dy = abs(cand.shoulderUpY - lockY)
            val dScale = abs(cand.rawScale - lockScale) / lockScale.coerceAtLeast(1e-4f)
            if (dx <= config.maxTargetMatchDx &&
                dy <= config.maxTargetMatchDy &&
                dScale <= config.maxTargetScaleDiffRatio
            ) {
                val cost = dx * 1.5f + dy * 0.8f + dScale * 0.6f
                cand to cost
            } else {
                null
            }
        }.minByOrNull { it.second }?.first

        if (matched != null) return matched

        // 正式训练中如果主角完全消失超过 2.2 秒（比如孩子真的换到了画面另一侧重新跳），再重新锁定居中人物
        if (lockExpired) {
            clearTargetLock()
            return candidates.minByOrNull { abs(it.centerX - 0.5f) }
        }
        return null
    }

    private fun extractCandidate(index: Int, pose: List<PoseLandmarkPoint>): PoseCandidate? {
        if (!hasValidUpperBody(pose)) return null
        val lShoulder = pose[IDX_LEFT_SHOULDER]
        val rShoulder = pose[IDX_RIGHT_SHOULDER]
        val lHip = pose.getOrNull(IDX_LEFT_HIP)
        val rHip = pose.getOrNull(IDX_RIGHT_HIP)
        val lAnkle = pose.getOrNull(IDX_LEFT_ANKLE)
        val rAnkle = pose.getOrNull(IDX_RIGHT_ANKLE)

        val hipsVisible = lHip != null && rHip != null &&
            lHip.visibility >= config.minHipVisibility &&
            rHip.visibility >= config.minHipVisibility &&
            lHip.y in 0.02f..0.98f && rHip.y in 0.02f..0.98f

        val anklesVisible = lAnkle != null && rAnkle != null &&
            lAnkle.visibility >= config.minAnkleVisibility &&
            rAnkle.visibility >= config.minAnkleVisibility &&
            lAnkle.y in 0.05f..0.99f && rAnkle.y in 0.05f..0.99f

        val centerX = 0.5f * (lShoulder.x + rShoulder.x)
        val shoulderUpY = 1.0f - 0.5f * (lShoulder.y + rShoulder.y)
        val shoulderWidth = abs(lShoulder.x - rShoulder.x)

        val rawScale = if (hipsVisible) {
            val hipUpY = 1.0f - 0.5f * (lHip!!.y + rHip!!.y)
            val torsoLen = shoulderUpY - hipUpY
            if (torsoLen >= config.minValidScale) torsoLen else shoulderWidth * config.shoulderWidthToTorsoRatio
        } else {
            shoulderWidth * config.shoulderWidthToTorsoRatio
        }

        if (rawScale < config.minValidScale) return null

        return PoseCandidate(
            originalIndex = index,
            pose = pose,
            centerX = centerX,
            shoulderUpY = shoulderUpY,
            rawScale = rawScale,
            hipsVisible = hipsVisible,
            anklesVisible = anklesVisible,
        )
    }

    private fun handleTargetUnavailable(
        ts: Long,
        type: PoseQualityType,
        message: String,
        isSessionActive: Boolean,
    ): JumpCounterFrameOutput {
        consecutiveMissingFrames++
        if (consecutiveMissingFrames <= config.maxTransientMissingFrames && calibratedTorsoLength > 0f) {
            return JumpCounterFrameOutput(
                timestampMs = ts,
                confirmedCount = confirmedCount,
                cycleState = cycleState,
                qualityStatus = PoseQualityStatus(
                    type = type,
                    guidanceMessage = message,
                    isTrackingGap = false,
                ),
                calibratedTorsoLength = calibratedTorsoLength,
                selectedPoseIndex = -1,
            )
        }
        return handleTrackingGap(
            timestampMs = ts,
            type = type,
            message = message,
            isSessionActive = isSessionActive,
        )
    }

    private fun confirmJumpAndResetValley(
        ts: Long,
        amplitude: Float,
        scale: Float,
        rawScale: Float,
    ): JumpEvent? {
        val totalDurationMs = ts - takeoffTimestampMs
        val intervalOk = lastLandingTimestampMs < 0L ||
            (ts - lastLandingTimestampMs) >= config.minInterJumpIntervalMs
        val durationOk = totalDurationMs <= config.maxJumpDurationMs

        var event: JumpEvent? = null
        if (intervalOk && durationOk) {
            confirmedCount += 1
            lastLandingTimestampMs = ts
            event = JumpEvent(
                jumpNumber = confirmedCount,
                takeoffTimestampMs = takeoffTimestampMs,
                peakTimestampMs = peakTimestampMs,
                landingTimestampMs = ts,
                normalizedPeakAmplitude = amplitude / scale,
            )
            recordedEvents.add(event)
        }

        valleyUpY = smoothedShoulderUpY
        valleyTimestampMs = ts
        calibratedTorsoLength = 0.98f * calibratedTorsoLength + 0.02f * rawScale
        resetPartialCycle()
        cycleState = CycleState.GROUNDED
        return event
    }

    private fun handleTrackingGap(
        timestampMs: Long,
        type: PoseQualityType,
        message: String,
        isSessionActive: Boolean,
    ): JumpCounterFrameOutput {
        resetPartialCycle()
        stableFramesAfterGap = 0
        hasSmoothedState = false
        if (isSessionActive) {
            hasTrackingGapInSession = true
        }
        return JumpCounterFrameOutput(
            timestampMs = timestampMs,
            confirmedCount = confirmedCount,
            cycleState = cycleState,
            qualityStatus = PoseQualityStatus(
                type = type,
                guidanceMessage = message,
                isTrackingGap = true,
            ),
            calibratedTorsoLength = calibratedTorsoLength,
            selectedPoseIndex = -1,
        )
    }

    private fun hasValidUpperBody(pose: List<PoseLandmarkPoint>): Boolean {
        if (pose.size <= IDX_RIGHT_SHOULDER) return false
        val lShoulder = pose[IDX_LEFT_SHOULDER]
        val rShoulder = pose[IDX_RIGHT_SHOULDER]
        return lShoulder.visibility >= config.minShoulderVisibility &&
            rShoulder.visibility >= config.minShoulderVisibility &&
            lShoulder.presence >= config.minShoulderPresence &&
            rShoulder.presence >= config.minShoulderPresence &&
            lShoulder.x in 0.01f..0.99f &&
            lShoulder.y in 0.01f..0.99f &&
            rShoulder.x in 0.01f..0.99f &&
            rShoulder.y in 0.01f..0.99f
    }

    private fun buildNormalQualityStatus(
        hipsVisible: Boolean,
        anklesVisible: Boolean,
        bystandersCount: Int,
    ): PoseQualityStatus {
        val bystanderSuffix = if (bystandersCount > 0) " · 已忽略旁边 ${bystandersCount} 人" else ""
        return when {
            hipsVisible && anklesVisible -> PoseQualityStatus(
                type = PoseQualityType.GOOD,
                guidanceMessage = "已锁定主角（全身入镜）$bystanderSuffix",
                isTrackingGap = false,
            )
            hipsVisible -> PoseQualityStatus(
                type = PoseQualityType.ANKLES_OUT_OF_VIEW,
                guidanceMessage = "已锁定主角（上半身可正常计数）$bystanderSuffix",
                isTrackingGap = false,
            )
            else -> PoseQualityStatus(
                type = PoseQualityType.UPPER_BODY_ONLY,
                guidanceMessage = "已锁定主角（上半身可正常计数）$bystanderSuffix",
                isTrackingGap = false,
            )
        }
    }

    companion object {
        const val IDX_NOSE = 0
        const val IDX_LEFT_SHOULDER = 11
        const val IDX_RIGHT_SHOULDER = 12
        const val IDX_LEFT_ELBOW = 13
        const val IDX_RIGHT_ELBOW = 14
        const val IDX_LEFT_WRIST = 15
        const val IDX_RIGHT_WRIST = 16
        const val IDX_LEFT_HIP = 23
        const val IDX_RIGHT_HIP = 24
        const val IDX_LEFT_KNEE = 25
        const val IDX_RIGHT_KNEE = 26
        const val IDX_LEFT_ANKLE = 27
        const val IDX_RIGHT_ANKLE = 28

        const val ALGORITHM_VERSION = "jumpcounter-v1.3-target-lock"
    }
}
