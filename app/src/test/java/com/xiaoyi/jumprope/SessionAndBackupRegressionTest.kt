package com.xiaoyi.jumprope

import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.data.BackupExporter
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.session.SessionController
import com.xiaoyi.jumprope.session.SessionPhase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionAndBackupRegressionTest {
    @Test
    fun `repeated start during a session preserves its id and recording`() {
        var now = 1000L
        val saved = mutableListOf<TrainingSessionEntity>()
        val controller = SessionController(monotonicClockMs = { now }, onPersistSession = { saved += it })

        val first = controller.startCountdown("/recordings/first.mp4")
        assertEquals(first.sessionId, controller.startCountdown("/recordings/second.mp4").sessionId)
        now = 4000L
        controller.onClockTick()
        assertEquals(first.sessionId, controller.startCountdown().sessionId)
        now = 4990L
        controller.stopEarly()

        assertEquals(first.sessionId, saved.last().id)
        assertEquals("/recordings/first.mp4", saved.last().localVideoPath)
        assertEquals(990L, saved.last().totalDurationMs)
    }

    @Test
    fun `stopping after the timed deadline still finishes at the exact deadline`() {
        var now = 1000L
        var endSounds = 0
        val saved = mutableListOf<TrainingSessionEntity>()
        val controller = SessionController(
            monotonicClockMs = { now },
            wallClockEpochMs = { 1_800_000_000_000L + now },
            onPersistSession = { saved += it },
            onPlayComplete = { endSounds++ },
        )
        controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 5)
        controller.startCountdown()
        now = 4030L
        controller.onClockTick()

        now = 9050L
        val finished = controller.stopEarly()

        assertEquals(SessionCompletionStatus.COMPLETED, finished.completionStatus)
        assertEquals(5000L, finished.elapsedDurationMs)
        assertTrue(finished.hasTrackingGap)
        assertEquals(1, endSounds)
        assertEquals(1_800_000_004_000L, saved.last().startTimeEpochMs)
        assertEquals(1_800_000_009_000L, saved.last().endTimeEpochMs)
        assertFalse(saved.last().isEligibleForPersonalBest)
    }

    @Test
    fun `an unreturned deadline frame is marked missing and never changes the settled result`() {
        var now = 1000L
        val saved = mutableListOf<TrainingSessionEntity>()
        val controller = SessionController(monotonicClockMs = { now }, onPersistSession = { saved += it })
        controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 5)
        controller.startCountdown()
        now = 4000L
        controller.onClockTick()
        controller.registerSubmittedFrame(8990L)

        now = 9040L
        assertEquals(SessionPhase.DRAINING_IN_FLIGHT, controller.onClockTick().phase)

        now = 9150L
        val settled = controller.onClockTick()
        assertEquals(SessionPhase.FINISHED, settled.phase)
        assertTrue(settled.hasTrackingGap)
        controller.onPoseFrame(PoseFrameInput(8990L, emptyList()))
        assertEquals(1, saved.count { it.completionStatus == SessionCompletionStatus.COMPLETED.code })
    }

    @Test
    fun `metronome stays within playable tempo when duration changes`() {
        val controller = SessionController(monotonicClockMs = { 1000L })
        controller.configureMetronome(true, 400)
        val shortened = controller.configureMode(TrainingMode.TIMED, newTargetDurationSec = 5)
        assertEquals(30, shortened.metronomeTargetCount)
        assertEquals(360, shortened.metronomeBpm)
        assertEquals(30, controller.configureMetronome(true, 5000).metronomeTargetCount)
    }

    @Test
    fun `restoring legacy backups never restores private file paths and reports rejected rows`() {
        val localRecord = sampleSession().copy(localVideoPath = "/private/recordings/jumprope_original.mp4")
        val exported = BackupExporter.toJsonBackup(listOf(localRecord))
        assertFalse(exported.contains("localVideoPath"))

        val backup = JSONObject(exported)
        val sessions = backup.getJSONArray("sessions")
        val legacyRecord = sessions.getJSONObject(0)
        legacyRecord.put("localVideoPath", localRecord.localVideoPath)
        legacyRecord.put("completionStatus", SessionCompletionStatus.IN_PROGRESS.code)
        sessions.put(JSONObject(legacyRecord.toString()).put("mode", "UNKNOWN"))

        val restored = BackupExporter.readJsonBackup(backup.toString())
        assertEquals(1, restored.invalidRecordCount)
        assertEquals(SessionCompletionStatus.INTERRUPTED.code, restored.sessions.single().completionStatus)
        assertNull(restored.sessions.single().localVideoPath)
    }

    @Test
    fun `unsupported backups cannot be imported and spreadsheet output treats text as text`() {
        val session = sampleSession().copy(algorithmVersion = "=3+4", modelVersion = "model\rold")
        val csv = BackupExporter.toCsv(listOf(session))
        assertTrue(csv.contains(",'=3+4,\"model\rold\""))
        val backup = JSONObject(BackupExporter.toJsonBackup(listOf(session))).put("schemaVersion", 2)
        assertThrows(IllegalArgumentException::class.java) { BackupExporter.readJsonBackup(backup.toString()) }
    }

    @Test
    fun `incomplete or empty records cannot become personal bests`() {
        val valid = sampleSession()
        assertTrue(valid.isEligibleForPersonalBest)
        assertFalse(valid.copy(totalDurationMs = 4000L).isEligibleForPersonalBest)
        assertFalse(valid.copy(algorithmRawCount = 0).isEligibleForPersonalBest)
        assertFalse(valid.copy(
            mode = TrainingMode.TARGET_COUNT.code,
            targetDurationSec = null,
            targetCount = 100,
        ).isEligibleForPersonalBest)
    }

    private fun sampleSession() = TrainingSessionEntity(
        id = "session-1",
        startTimeEpochMs = 1_800_000_000_000L,
        endTimeEpochMs = 1_800_000_005_000L,
        localDate = "2027-01-15",
        timeZoneId = "Asia/Shanghai",
        mode = TrainingMode.TIMED.code,
        targetDurationSec = 5,
        targetCount = null,
        algorithmRawCount = 12,
        totalDurationMs = 5000L,
        completionStatus = SessionCompletionStatus.COMPLETED.code,
        hasTrackingGap = false,
        algorithmVersion = "v1",
        modelVersion = "lite",
    )
}
