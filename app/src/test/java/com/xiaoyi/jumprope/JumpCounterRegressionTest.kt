package com.xiaoyi.jumprope

import com.xiaoyi.jumprope.counter.JumpCounter
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.counter.PoseLandmarkPoint
import com.xiaoyi.jumprope.counter.PoseQualityType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class JumpCounterRegressionTest {
    @Test
    fun `a passerby outside the lock does not take over after a long occlusion`() {
        val counter = JumpCounter()
        var timestamp = 0L
        repeat(5) {
            counter.processFrame(PoseFrameInput(timestamp, listOf(pose())), isSessionActive = false)
            timestamp += 33L
        }
        counter.beginSessionKeepingCalibration()

        repeat(15) {
            for (frame in 0..8) {
                val rise = (sin(frame * PI / 8) * 0.04).toFloat()
                val result = counter.processFrame(PoseFrameInput(timestamp, listOf(pose(rise, centerX = 0.85f))))
                assertEquals(-1, result.selectedPoseIndex)
                timestamp += 33L
            }
        }
        assertTrue(counter.hasTrackingGapInSession)
        assertEquals(0, counter.confirmedCount)

        repeat(4) {
            counter.processFrame(PoseFrameInput(timestamp, listOf(pose())))
            timestamp += 33L
        }
        for (frame in 0..8) {
            val rise = (sin(frame * PI / 8) * 0.04).toFloat()
            counter.processFrame(PoseFrameInput(timestamp, listOf(pose(rise))))
            timestamp += 33L
        }
        assertEquals(1, counter.confirmedCount)
    }

    @Test
    fun `a visible deep bend freezes the cycle and rebaselines when standing again`() {
        val counter = JumpCounter()
        repeat(5) { counter.processFrame(PoseFrameInput(it * 33L, listOf(pose()))) }

        val bend = counter.processFrame(PoseFrameInput(165, listOf(pose(shoulderDrop = 0.12f))))
        assertEquals(PoseQualityType.BENDING_OR_CROUCHING, bend.qualityStatus.type)
        assertEquals(0, bend.selectedPoseIndex)
        assertFalse(bend.qualityStatus.isTrackingGap)

        val straightening = counter.processFrame(PoseFrameInput(198, listOf(pose(shoulderDrop = 0.07f))))
        assertEquals(PoseQualityType.BENDING_OR_CROUCHING, straightening.qualityStatus.type)
        assertEquals(JumpCounter.CycleState.CALIBRATING, straightening.cycleState)

        counter.processFrame(PoseFrameInput(231, listOf(pose(rise = 0.035f))))
        counter.processFrame(PoseFrameInput(264, listOf(pose())))
        assertEquals(0, counter.confirmedCount)
        assertFalse(counter.hasTrackingGapInSession)
    }

    @Test
    fun `hip clipping does not change the locked person while small jumps continue`() {
        val counter = JumpCounter()
        val aspectRatio = 1.6f
        repeat(5) { counter.processFrame(PoseFrameInput(it * 33L, listOf(pose()), aspectRatio)) }

        val clipped = counter.processFrame(PoseFrameInput(165, listOf(pose(upperBodyOnly = true)), aspectRatio))
        assertEquals(PoseQualityType.UPPER_BODY_ONLY, clipped.qualityStatus.type)
        assertEquals(0, clipped.selectedPoseIndex)
        for (frame in 1..8) {
            val rise = (sin(frame * PI / 8) * 0.03).toFloat()
            counter.processFrame(PoseFrameInput(165 + frame * 33L, listOf(pose(rise, upperBodyOnly = true)), aspectRatio))
        }
        assertEquals(1, counter.confirmedCount)
    }

    @Test
    fun `shoulder based scale measures horizontal displacement in image height units`() {
        val portrait = JumpCounter()
        val landscape = JumpCounter()
        repeat(3) { frame ->
            portrait.processFrame(PoseFrameInput(frame * 33L, listOf(pose(halfShoulderWidth = 0.10f, upperBodyOnly = true)), 0.5f))
            landscape.processFrame(PoseFrameInput(frame * 33L, listOf(pose(halfShoulderWidth = 0.05f, upperBodyOnly = true)), 1f))
        }
        assertEquals(portrait.calibratedTorsoLength, landscape.calibratedTorsoLength, 0.00001f)
    }

    @Test
    fun `single frame movement and overlong descent cannot confirm a jump`() {
        val impulse = JumpCounter()
        repeat(5) { impulse.processFrame(PoseFrameInput(it * 33L, listOf(pose()))) }
        impulse.processFrame(PoseFrameInput(165, listOf(pose(rise = 0.05f))))
        impulse.processFrame(PoseFrameInput(198, listOf(pose())))
        assertEquals(0, impulse.confirmedCount)

        val slowDescent = JumpCounter()
        repeat(5) { slowDescent.processFrame(PoseFrameInput(it * 33L, listOf(pose()))) }
        slowDescent.processFrame(PoseFrameInput(165, listOf(pose(rise = 0.02f))))
        slowDescent.processFrame(PoseFrameInput(198, listOf(pose(rise = 0.05f))))
        slowDescent.processFrame(PoseFrameInput(231, listOf(pose(rise = 0.04f))))
        slowDescent.processFrame(PoseFrameInput(264, listOf(pose(rise = 0.04f))))
        assertEquals(JumpCounter.CycleState.DESCENDING, slowDescent.cycleState)
        slowDescent.processFrame(PoseFrameInput(500, listOf(pose(rise = 0.04f))))
        slowDescent.processFrame(PoseFrameInput(800, listOf(pose())))
        assertEquals(0, slowDescent.confirmedCount)
    }

    @Test
    fun `two missing frames cannot hide an elapsed tracking gap and duplicates preserve quality`() {
        val counter = JumpCounter()
        repeat(4) { counter.processFrame(PoseFrameInput(it * 33L, listOf(pose()))) }
        counter.processFrame(PoseFrameInput(132, listOf(pose(rise = 0.035f))))
        counter.processFrame(PoseFrameInput(400, emptyList()))
        val missing = counter.processFrame(PoseFrameInput(650, emptyList()))
        assertTrue(missing.qualityStatus.isTrackingGap)
        assertEquals(0, counter.confirmedCount)

        val duplicate = counter.processFrame(PoseFrameInput(650, listOf(pose())))
        assertEquals(missing.qualityStatus, duplicate.qualityStatus)
        assertNull(duplicate.jumpEvent)
    }

    private fun pose(
        rise: Float = 0f,
        shoulderDrop: Float = 0f,
        centerX: Float = 0.5f,
        halfShoulderWidth: Float = 0.08f,
        upperBodyOnly: Boolean = false,
    ): List<PoseLandmarkPoint> {
        val invisible = PoseLandmarkPoint(centerX, 1.2f, visibility = 0f, presence = 0f)
        val points = MutableList(33) { invisible }
        val shoulderY = 0.30f - rise + shoulderDrop
        points[JumpCounter.IDX_LEFT_SHOULDER] = PoseLandmarkPoint(centerX - halfShoulderWidth, shoulderY)
        points[JumpCounter.IDX_RIGHT_SHOULDER] = PoseLandmarkPoint(centerX + halfShoulderWidth, shoulderY)
        if (!upperBodyOnly) {
            points[JumpCounter.IDX_LEFT_HIP] = PoseLandmarkPoint(centerX - 0.05f, 0.52f - rise)
            points[JumpCounter.IDX_RIGHT_HIP] = PoseLandmarkPoint(centerX + 0.05f, 0.52f - rise)
            points[JumpCounter.IDX_LEFT_ANKLE] = PoseLandmarkPoint(centerX - 0.05f, 0.86f - rise)
            points[JumpCounter.IDX_RIGHT_ANKLE] = PoseLandmarkPoint(centerX + 0.05f, 0.86f - rise)
        }
        return points
    }
}
