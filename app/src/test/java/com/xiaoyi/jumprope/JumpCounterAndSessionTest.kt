package com.xiaoyi.jumprope

import com.xiaoyi.jumprope.counter.JumpCounter
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.counter.PoseLandmarkPoint
import com.xiaoyi.jumprope.data.BackupExporter
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.StatisticsCalculator
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.session.SessionController
import com.xiaoyi.jumprope.session.SessionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin

class JumpCounterAndSessionTest {

    /**
     * 构造 33 点归一化图像坐标姿态（y 向下增加：肩 0.30，髋 0.52，踝 0.86，躯干尺度 = 0.22）。
     * upwardJumpOffset > 0 表示向上起跳（即图像坐标 y 减小）。
     */
    private fun buildPose(
        upwardJumpOffset: Float = 0f,
        shoulderExtraDrop: Float = 0f,
        centerX: Float = 0.50f,
        ankleVisibility: Float = 0.95f,
        coreVisibility: Float = 0.98f,
    ): List<PoseLandmarkPoint> {
        val pts = MutableList(33) {
            PoseLandmarkPoint(x = centerX, y = 0.5f, visibility = coreVisibility, presence = coreVisibility)
        }
        val shoulderY = 0.30f - upwardJumpOffset + shoulderExtraDrop
        val hipY = 0.52f - upwardJumpOffset
        val kneeY = 0.70f - upwardJumpOffset
        val ankleY = 0.86f - upwardJumpOffset * 1.1f

        pts[JumpCounter.IDX_LEFT_SHOULDER] = PoseLandmarkPoint(centerX - 0.08f, shoulderY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_RIGHT_SHOULDER] = PoseLandmarkPoint(centerX + 0.08f, shoulderY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_LEFT_HIP] = PoseLandmarkPoint(centerX - 0.06f, hipY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_RIGHT_HIP] = PoseLandmarkPoint(centerX + 0.06f, hipY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_LEFT_KNEE] = PoseLandmarkPoint(centerX - 0.06f, kneeY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_RIGHT_KNEE] = PoseLandmarkPoint(centerX + 0.06f, kneeY, visibility = coreVisibility, presence = coreVisibility)
        pts[JumpCounter.IDX_LEFT_ANKLE] = PoseLandmarkPoint(centerX - 0.06f, ankleY, visibility = ankleVisibility, presence = ankleVisibility)
        pts[JumpCounter.IDX_RIGHT_ANKLE] = PoseLandmarkPoint(centerX + 0.06f, ankleY, visibility = ankleVisibility, presence = ankleVisibility)
        return pts
    }

    @Test
    fun `100 continuous child small jumps are counted accurately without drift`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L // ~30 FPS

        // 1. 站立校准 15 帧
        repeat(15) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }
        assertEquals(0, counter.confirmedCount)

        // 2. 连续 100 次儿童小幅快速跳（每跳约 10 帧 = 330ms，峰值位移 0.030 即约 13.6% 躯干长度）
        val jumpPeakOffset = 0.030f
        repeat(100) {
            val framesPerJump = 10
            for (f in 1..framesPerJump) {
                val phase = (f.toDouble() / framesPerJump.toDouble()) * PI
                val offset = (sin(phase) * jumpPeakOffset).toFloat()
                counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += dt
            }
            // 落地缓冲 1 帧
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }

        assertEquals(100, counter.confirmedCount)
        assertEquals(100, counter.recordedEvents.size)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `tripping pause bending over to pick up rope and resuming never false counts or resets`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L

        // 站立校准
        repeat(10) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }

        // 先跳 10 次
        repeat(10) {
            for (f in 1..10) {
                val offset = (sin(f * PI / 10.0) * 0.032f).toFloat()
                counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += dt
            }
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }
        assertEquals(10, counter.confirmedCount)

        // 绊绳停下原地休息 2 秒（60 帧）
        repeat(60) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }
        assertEquals(10, counter.confirmedCount)

        // 弯腰捡绳并直立起身（肩部下沉 0.12 再恢复到 0）
        for (f in 1..30) {
            val bendDrop = (sin(f * PI / 30.0) * 0.12f).toFloat()
            counter.processFrame(
                PoseFrameInput(
                    t,
                    listOf(buildPose(upwardJumpOffset = 0f, shoulderExtraDrop = bendDrop))
                )
            )
            t += dt
        }
        // 起身后站稳 10 帧：不应因弯腰起身而多加 1 次！
        repeat(10) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }
        assertEquals(10, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)

        // 重新起跳 5 次：继续累计到 15 次
        repeat(5) {
            for (f in 1..10) {
                val offset = (sin(f * PI / 10.0) * 0.032f).toFloat()
                counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += dt
            }
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }
        assertEquals(15, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `leaving frame or multi person mid jump discards half cycle and flags tracking gap`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L

        repeat(8) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += dt
        }

        // 半跳上升到最高点时突然出画（空 poses）
        for (f in 1..5) {
            val offset = (sin(f * PI / 10.0) * 0.035f).toFloat()
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
            t += dt
        }
        assertEquals(JumpCounter.CycleState.ASCENDING, counter.cycleState)

        // 出画 3 帧（超过 2 帧瞬时容忍后触发识别缺口）
        var gapTriggered = false
        repeat(3) {
            val out = counter.processFrame(PoseFrameInput(t, emptyList()), isSessionActive = true)
            if (out.qualityStatus.isTrackingGap) gapTriggered = true
            t += dt
        }
        assertTrue(gapTriggered)
        assertTrue(counter.hasTrackingGapInSession)

        // 回到画面并完成下半程下落：绝不能跨遮挡拼出一跳！
        for (f in 6..10) {
            val offset = (sin(f * PI / 10.0) * 0.035f).toFloat()
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
            t += dt
        }
        assertEquals(0, counter.confirmedCount)
    }

    @Test
    fun `session controller settles timed mode with in-flight frame and locks idempotently`() {
        var nowElapsed = 10_000L
        val savedSessions = mutableListOf<TrainingSessionEntity>()

        val controller = SessionController(
            monotonicClockMs = { nowElapsed },
            wallClockEpochMs = { 1795132800000L + nowElapsed },
            onPersistSession = { entity -> savedSessions.add(entity) },
        )

        controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 30)
        controller.startCountdown()
        assertEquals(SessionPhase.COUNTDOWN, controller.onClockTick().phase)

        // 推进 3000ms 倒数结束，t0 = 13_000L，deadline = 43_000L
        nowElapsed = 13_000L
        assertEquals(SessionPhase.ACTIVE, controller.onClockTick().phase)

        // 站立校准（紧接截止前窗口，模拟持续连续相机帧流）
        for (i in 0 until 10) {
            nowElapsed = 42_300L + i * 33L
            controller.onPoseFrame(PoseFrameInput(nowElapsed, listOf(buildPose(0f))))
        }

        // 在截止前 (t = 42_650..42_980 <= 43_000) 采集了一跳，但最后一帧 (captureTs = 42_980) 处于在途推理
        val jumpStart = 42_650L
        for (f in 1..9) {
            val ts = jumpStart + f * 33L
            nowElapsed = ts
            controller.registerSubmittedFrame(ts)
            val offset = (sin(f * PI / 10.0) * 0.035f).toFloat()
            controller.onPoseFrame(PoseFrameInput(ts, listOf(buildPose(upwardJumpOffset = offset))))
        }
        val inFlightLandingCaptureTs = 42_980L // <= 43_000L deadline
        controller.registerSubmittedFrame(inFlightLandingCaptureTs)

        // 此时时钟到达 43_010L（已过 deadline 43_000L），进入 DRAINING_IN_FLIGHT 等待在途帧
        nowElapsed = 43_010L
        val drainingSnap = controller.onClockTick()
        assertEquals(SessionPhase.DRAINING_IN_FLIGHT, drainingSnap.phase)

        // 在途帧 (captureTs = 42_980 <= deadline) 回调到达：应被正确计入并立即完成唯一一次 COMPLETED 结算！
        nowElapsed = 43_025L
        val settledSnap = controller.onPoseFrame(PoseFrameInput(inFlightLandingCaptureTs, listOf(buildPose(0f))))
        assertEquals(SessionPhase.FINISHED, settledSnap.phase)
        assertEquals(1, settledSnap.confirmedCount)

        // 截止后采集的帧 (captureTs = 43_040 > deadline) 到达：不得再改变次数或重复保存
        nowElapsed = 43_060L
        controller.onPoseFrame(PoseFrameInput(43_040L, listOf(buildPose(0.04f))))
        assertEquals(1, controller.onClockTick().confirmedCount)

        val completedSaves = savedSessions.filter {
            it.completionStatus == SessionCompletionStatus.COMPLETED.code
        }
        assertEquals(1, completedSaves.size)
        assertEquals(1, completedSaves.first().algorithmRawCount)
    }

    @Test
    fun `statistics personal best separates targets and excludes gap or manually corrected records`() {
        val today = LocalDate.of(2026, 11, 20)
        val sessions = listOf(
            // 60秒完整无缺口原始 140 次 -> 应成为 60秒 PB
            TrainingSessionEntity(
                id = "s1",
                startTimeEpochMs = 1000L,
                endTimeEpochMs = 61000L,
                localDate = "2026-11-20",
                timeZoneId = "Asia/Shanghai",
                mode = TrainingMode.TIMED.code,
                targetDurationSec = 60,
                targetCount = null,
                algorithmRawCount = 140,
                correctedCount = null,
                isManuallyCorrected = false,
                totalDurationMs = 60_000L,
                completionStatus = SessionCompletionStatus.COMPLETED.code,
                hasTrackingGap = false,
                algorithmVersion = "v1",
                modelVersion = "lite",
            ),
            // 60秒家长手动改数为 180 次 -> 计入今日总次数，但绝不成为 PB
            TrainingSessionEntity(
                id = "s2",
                startTimeEpochMs = 2000L,
                endTimeEpochMs = 62000L,
                localDate = "2026-11-20",
                timeZoneId = "Asia/Shanghai",
                mode = TrainingMode.TIMED.code,
                targetDurationSec = 60,
                targetCount = null,
                algorithmRawCount = 135,
                correctedCount = 180,
                isManuallyCorrected = true,
                totalDurationMs = 60_000L,
                completionStatus = SessionCompletionStatus.COMPLETED.code,
                hasTrackingGap = false,
                algorithmVersion = "v1",
                modelVersion = "lite",
            ),
            // 500次目标含识别缺口 -> 绝不成为 PB
            TrainingSessionEntity(
                id = "s3",
                startTimeEpochMs = 3000L,
                endTimeEpochMs = 203000L,
                localDate = "2026-11-20",
                timeZoneId = "Asia/Shanghai",
                mode = TrainingMode.TARGET_COUNT.code,
                targetDurationSec = null,
                targetCount = 500,
                algorithmRawCount = 500,
                correctedCount = null,
                isManuallyCorrected = false,
                totalDurationMs = 190_000L,
                completionStatus = SessionCompletionStatus.COMPLETED.code,
                hasTrackingGap = true,
                algorithmVersion = "v1",
                modelVersion = "lite",
            ),
        )

        val summary = StatisticsCalculator.compute(sessions, today = today)
        // 今日总数 = 140 + 180(修正值) + 500 = 820
        assertEquals(820L, summary.todayTotalJumps)
        assertEquals(3, summary.todaySessionCount)

        // PB 榜只有 s1 (60秒 140次)，s2 因手动修正被排除，s3 因识别缺口被排除
        assertEquals(1, summary.personalBests.size)
        assertEquals("140 次", summary.personalBests.first().bestValueText)
    }

    @Test
    fun `countdown calibration is preserved at t0 so immediate first jump is counted`() {
        var nowElapsed = 5_000L
        val saved = mutableListOf<TrainingSessionEntity>()
        val controller = SessionController(
            monotonicClockMs = { nowElapsed },
            wallClockEpochMs = { 1795132800000L + nowElapsed },
            onPersistSession = { saved.add(it) },
        )

        controller.configureMode(TrainingMode.TARGET_COUNT, newTargetCount = 3)
        controller.startCountdown()

        // 倒数 3 秒尾声（7340..7967ms，模拟连续 30FPS 相机流）孩子站立在镜头前完成校准
        for (i in 0 until 20) {
            nowElapsed = 7_340L + i * 33L
            val snap = controller.onPoseFrame(PoseFrameInput(nowElapsed, listOf(buildPose(0f))))
            assertEquals(0, snap.confirmedCount)
        }

        // t0 = 8_000L：刚喊完“开始”立刻连续起跳 3 次，且不留任何额外站立校准帧
        nowElapsed = 8_000L
        assertEquals(SessionPhase.ACTIVE, controller.onClockTick().phase)

        var lastLandingTs = 0L
        var t = 8_033L
        repeat(3) {
            for (f in 1..9) {
                nowElapsed = t
                val offset = (sin(f * PI / 9.0) * 0.034f).toFloat()
                controller.onPoseFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += 33L
            }
            nowElapsed = t
            lastLandingTs = t
            controller.onPoseFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += 33L
        }

        val finalSnap = controller.onClockTick()
        assertEquals(SessionPhase.FINISHED, finalSnap.phase)
        assertEquals(3, finalSnap.confirmedCount)
        assertEquals(SessionCompletionStatus.COMPLETED, finalSnap.completionStatus)
        assertTrue(finalSnap.elapsedDurationMs in 1L..(lastLandingTs - 8_000L))

        // 完成后再有迟到帧到达，绝不改写次数或重复保存
        nowElapsed = t + 33L
        controller.onPoseFrame(PoseFrameInput(nowElapsed, listOf(buildPose(0.04f))))
        val completedSaves = saved.filter { it.completionStatus == SessionCompletionStatus.COMPLETED.code }
        assertEquals(1, completedSaves.size)
        assertEquals(3, completedSaves.first().algorithmRawCount)
    }

    @Test
    fun `lifecycle interruption saves partial count as INTERRUPTED`() {
        var nowElapsed = 1_000L
        val saved = mutableListOf<TrainingSessionEntity>()
        val controller = SessionController(
            monotonicClockMs = { nowElapsed },
            wallClockEpochMs = { 1795132800000L + nowElapsed },
            onPersistSession = { saved.add(it) },
        )

        controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 60)
        controller.startCountdown()
        for (i in 0 until 10) {
            nowElapsed = 3_670L + i * 33L
            controller.onPoseFrame(PoseFrameInput(nowElapsed, listOf(buildPose(0f))))
        }

        // t0 = 4_000L
        nowElapsed = 4_000L
        assertEquals(SessionPhase.ACTIVE, controller.onClockTick().phase)

        // 跳 2 次后切后台中断
        var t = 4_033L
        repeat(2) {
            for (f in 1..9) {
                nowElapsed = t
                val offset = (sin(f * PI / 9.0) * 0.034f).toFloat()
                controller.onPoseFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += 33L
            }
            nowElapsed = t
            controller.onPoseFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += 33L
        }

        nowElapsed = t + 500L
        val interruptedSnap = controller.onLifecycleInterrupted("切后台或锁屏")
        assertEquals(SessionPhase.FINISHED, interruptedSnap.phase)
        assertEquals(SessionCompletionStatus.INTERRUPTED, interruptedSnap.completionStatus)
        assertEquals(2, interruptedSnap.confirmedCount)

        val interruptedSaves = saved.filter { it.completionStatus == SessionCompletionStatus.INTERRUPTED.code }
        assertEquals(1, interruptedSaves.size)
        assertEquals(2, interruptedSaves.first().algorithmRawCount)
    }

    @Test
    fun `backup exporter preserves timezone in csv and round-trips json safely`() {
        val session = TrainingSessionEntity(
            id = "backup-test-1",
            startTimeEpochMs = 1795132800000L,
            endTimeEpochMs = 1795132860000L,
            localDate = "2026-11-20",
            timeZoneId = "Asia/Shanghai",
            mode = TrainingMode.TIMED.code,
            targetDurationSec = 60,
            targetCount = null,
            algorithmRawCount = 152,
            correctedCount = 150,
            isManuallyCorrected = true,
            totalDurationMs = 60_000L,
            completionStatus = SessionCompletionStatus.COMPLETED.code,
            hasTrackingGap = false,
            algorithmVersion = JumpCounter.ALGORITHM_VERSION,
            modelVersion = "pose_landmarker_lite_fp16_v1",
        )

        val csv = BackupExporter.toCsv(listOf(session))
        assertTrue(csv.startsWith("\uFEFF"))
        assertTrue(csv.contains("backup-test-1"))
        assertTrue(csv.contains("152,150,已修正,150"))

        val json = BackupExporter.toJsonBackup(listOf(session))
        val parsed = BackupExporter.parseJsonBackup(json)
        assertEquals(1, parsed.size)
        assertEquals(session.id, parsed.first().id)
        assertEquals(152, parsed.first().algorithmRawCount)
        assertEquals(150, parsed.first().correctedCount)
        assertTrue(parsed.first().isManuallyCorrected)
    }

    @Test
    fun `upper body only framing without hips or ankles counts small jumps accurately`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L

        fun buildUpperBodyOnlyPose(upwardOffset: Float): List<PoseLandmarkPoint> {
            val pts = MutableList(33) {
                PoseLandmarkPoint(x = 0.5f, y = 1.2f, visibility = 0.05f, presence = 0.05f)
            }
            val shoulderY = 0.45f - upwardOffset
            pts[JumpCounter.IDX_NOSE] = PoseLandmarkPoint(0.50f, shoulderY - 0.14f, visibility = 0.95f, presence = 0.95f)
            pts[JumpCounter.IDX_LEFT_SHOULDER] = PoseLandmarkPoint(0.38f, shoulderY, visibility = 0.95f, presence = 0.95f)
            pts[JumpCounter.IDX_RIGHT_SHOULDER] = PoseLandmarkPoint(0.62f, shoulderY, visibility = 0.95f, presence = 0.95f)
            // 髋部和脚踝完全在画面外（y > 1.0, visibility = 0）
            return pts
        }

        // 站立校准 6 帧
        repeat(6) {
            counter.processFrame(PoseFrameInput(t, listOf(buildUpperBodyOnlyPose(0f))))
            t += dt
        }
        assertEquals(0, counter.confirmedCount)

        // 20 次小幅跳跃（肩宽 0.24 -> 等效躯干尺度 0.324，峰值位移 0.018 ≈ 5.5% 躯干尺度）
        repeat(20) {
            for (f in 1..8) {
                val offset = (sin(f * PI / 8.0) * 0.018f).toFloat()
                counter.processFrame(PoseFrameInput(t, listOf(buildUpperBodyOnlyPose(offset))))
                t += dt
            }
            counter.processFrame(PoseFrameInput(t, listOf(buildUpperBodyOnlyPose(0f))))
            t += dt
        }

        assertEquals(20, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `hunched athletic stance at 20fps fast cadence never misses jumps`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 50L // 20 FPS

        // 倒数期间站直校准
        repeat(6) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = 0f))), isSessionActive = false)
            t += dt
        }
        counter.beginSessionKeepingCalibration()

        // 正式开跳后含胸微屈膝（整体重心比站直低 0.025），以 200次/分（每跳 300ms = 6 帧）连续跳 30 次
        repeat(30) {
            for (f in 0 until 6) {
                val phase = (f.toDouble() / 6.0) * PI
                val jumpWave = (sin(phase) * 0.022f).toFloat()
                // 含胸下沉 -0.025 + 跳跃波形
                val offset = -0.025f + jumpWave
                counter.processFrame(PoseFrameInput(t, listOf(buildPose(upwardJumpOffset = offset))))
                t += dt
            }
        }

        assertEquals(30, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `timed metronome calculates exact bpm and beat interval`() {
        var nowElapsed = 1000L
        val controller = SessionController(monotonicClockMs = { nowElapsed })
        controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 30)
        val snap = controller.configureMetronome(enabled = true, newMetronomeTargetCount = 100)

        assertTrue(snap.metronomeEnabled)
        assertEquals(100, snap.metronomeTargetCount)
        assertEquals(200, snap.metronomeBpm)
        assertEquals(300.0, snap.metronomeIntervalMs, 0.01)

        // 开启木鱼节拍器时，普通单跳不触发计数滴声（避免与木鱼混音混乱），关闭节拍器时正常触发
        val ticksWithMetronome = mutableListOf<Int>()
        var elapsed = 10_000L
        val metroController = SessionController(
            monotonicClockMs = { elapsed },
            onPlayJumpTick = { ticksWithMetronome.add(it) },
        )
        metroController.configureMode(TrainingMode.TIMED, newTargetDurationSec = 30)
        metroController.configureMetronome(enabled = true, newMetronomeTargetCount = 100)
        metroController.startCountdown()
        for (i in 0 until 8) {
            elapsed = 12_700L + i * 33L
            metroController.onPoseFrame(PoseFrameInput(elapsed, listOf(buildPose(0f))))
        }
        elapsed = 13_000L
        metroController.onClockTick()
        var t = 13_033L
        repeat(3) {
            for (f in 1..8) {
                elapsed = t
                val offset = (sin(f * PI / 8.0) * 0.032f).toFloat()
                metroController.onPoseFrame(PoseFrameInput(t, listOf(buildPose(offset))))
                t += 33L
            }
            elapsed = t
            metroController.onPoseFrame(PoseFrameInput(t, listOf(buildPose(0f))))
            t += 33L
        }
        assertEquals(3, metroController.onClockTick().confirmedCount)
        assertTrue("开启节拍器时普通单跳应自动静默计数滴声", ticksWithMetronome.isEmpty())
    }

    @Test
    fun `passerby walking next to jumper does not steal lock or drop counts even when list order swaps`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L

        // 准备阶段：主角站在画面中央 (centerX = 0.50)，角落里已经有一个人 (centerX = 0.15)
        repeat(8) {
            val jumper = buildPose(upwardJumpOffset = 0f, centerX = 0.50f)
            val cornerParent = buildPose(upwardJumpOffset = 0f, centerX = 0.15f)
            val out = counter.processFrame(
                PoseFrameInput(t, listOf(cornerParent, jumper)),
                isSessionActive = false,
            )
            // 应该自动锁定居中主角（下标 1）
            assertEquals(1, out.selectedPoseIndex)
            t += dt
        }
        counter.beginSessionKeepingCalibration()

        // 正式开跳 20 次：期间有路人从右侧走过 (centerX = 0.80)，且 MediaPipe 输出顺序随机互换！
        repeat(20) { jumpIdx ->
            for (f in 1..8) {
                val offset = (sin(f * PI / 8.0) * 0.028f).toFloat()
                val jumper = buildPose(upwardJumpOffset = offset, centerX = 0.50f)
                val passerby = buildPose(upwardJumpOffset = 0f, centerX = 0.80f)
                // 偶数跳把路人放在 index 0、主角放在 index 1，验证绝不会被路人抢走锁定
                val poses = if (jumpIdx % 2 == 0) listOf(passerby, jumper) else listOf(jumper, passerby)
                val expectedIdx = if (jumpIdx % 2 == 0) 1 else 0
                val out = counter.processFrame(PoseFrameInput(t, poses))
                assertEquals(expectedIdx, out.selectedPoseIndex)
                assertFalse(out.qualityStatus.isTrackingGap)
                t += dt
            }
            val jumperLand = buildPose(upwardJumpOffset = 0f, centerX = 0.50f)
            val passerby = buildPose(upwardJumpOffset = 0f, centerX = 0.80f)
            counter.processFrame(PoseFrameInput(t, listOf(passerby, jumperLand)))
            t += dt
        }

        assertEquals(20, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `when jumper leaves frame passerby jumping elsewhere is never counted as jumper`() {
        val counter = JumpCounter()
        var t = 1000L
        val dt = 33L

        // 锁定画面中央主角 (centerX = 0.50)
        repeat(6) {
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f, centerX = 0.50f))), isSessionActive = false)
            t += dt
        }
        counter.beginSessionKeepingCalibration()

        // 主角暂时消失，只有旁边 (centerX = 0.82) 的路人在原地跳 3 次：绝不能误计为跳绳主角的次数！
        repeat(3) {
            for (f in 1..8) {
                val offset = (sin(f * PI / 8.0) * 0.032f).toFloat()
                counter.processFrame(PoseFrameInput(t, listOf(buildPose(offset, centerX = 0.82f))))
                t += dt
            }
            counter.processFrame(PoseFrameInput(t, listOf(buildPose(0f, centerX = 0.82f))))
            t += dt
        }

        assertEquals(0, counter.confirmedCount)
        assertTrue(counter.hasTrackingGapInSession)
    }
}
