package com.xiaoyi.jumprope.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import com.xiaoyi.jumprope.counter.JumpCounter
import com.xiaoyi.jumprope.counter.JumpEvent
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.counter.PoseLandmarkPoint
import kotlin.math.max

/**
 * 基于 Google 官方 MediaPipe Tasks Pose Landmarker 示例改造的端侧姿态推理封装。
 *
 * 关键设计：
 * 1. 只内置并默认加载 pose_landmarker_lite.task，完全离线运行。
 * 2. numPoses 设为 2，以支持检测多人同时入镜干扰（对齐项目计划 7.2 #7）。
 * 3. 统一采用 SystemClock.elapsedRealtime() 单调时基作为 LIVE_STREAM 帧采集时间戳，
 *    避免将系统墙钟 (System.currentTimeMillis) 或回调完成时刻当作动作采集时刻。
 * 4. 内置本地视频逐帧回放复核管线，与实时相机共用同一个 JumpCounter 状态机。
 */
class PoseLandmarkerHelper(
    var minPoseDetectionConfidence: Float = DEFAULT_POSE_DETECTION_CONFIDENCE,
    var minPoseTrackingConfidence: Float = DEFAULT_POSE_TRACKING_CONFIDENCE,
    var minPosePresenceConfidence: Float = DEFAULT_POSE_PRESENCE_CONFIDENCE,
    var currentDelegate: Int = DELEGATE_CPU,
    var runningMode: RunningMode = RunningMode.LIVE_STREAM,
    val context: Context,
    val listener: LandmarkerListener? = null,
) {
    private var poseLandmarker: PoseLandmarker? = null

    /** 确保传给 MediaPipe detectAsync 的单调时间戳严格递增 */
    private var lastSubmittedTimestampMs: Long = 0L

    val isClosed: Boolean
        get() = poseLandmarker == null

    init {
        setupPoseLandmarker()
    }

    fun clearPoseLandmarker() {
        runCatching { poseLandmarker?.close() }
        poseLandmarker = null
    }

    fun setupPoseLandmarker(): Boolean {
        clearPoseLandmarker()
        val baseOptionBuilder = BaseOptions.builder().setModelAssetPath(MODEL_LITE_PATH)
        when (currentDelegate) {
            DELEGATE_CPU -> baseOptionBuilder.setDelegate(Delegate.CPU)
            DELEGATE_GPU -> baseOptionBuilder.setDelegate(Delegate.GPU)
            else -> baseOptionBuilder.setDelegate(Delegate.CPU)
        }

        return try {
            val optionsBuilder = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(baseOptionBuilder.build())
                .setMinPoseDetectionConfidence(minPoseDetectionConfidence)
                .setMinTrackingConfidence(minPoseTrackingConfidence)
                .setMinPosePresenceConfidence(minPosePresenceConfidence)
                .setNumPoses(DEFAULT_NUM_POSES)
                .setRunningMode(runningMode)

            if (runningMode == RunningMode.LIVE_STREAM) {
                optionsBuilder
                    .setResultListener(this::returnLivestreamResult)
                    .setErrorListener(this::returnLivestreamError)
            }

            poseLandmarker = PoseLandmarker.createFromOptions(context, optionsBuilder.build())
            true
        } catch (e: RuntimeException) {
            val isGpu = currentDelegate == DELEGATE_GPU
            val msg = if (isGpu) {
                "当前设备或驱动不支持 GPU 加速，已可切回 CPU 模式 (${e.message})"
            } else {
                "姿态模型初始化失败: ${e.message}"
            }
            listener?.onError(msg, if (isGpu) GPU_ERROR else OTHER_ERROR)
            Log.e(TAG, "PoseLandmarker init failed", e)
            false
        }
    }

    /**
     * 将 CameraX RGBA_8888 图像帧按相机旋转角与前置镜像校准后送入异步推理。
     * @return 本帧实际分配的单调采集时间戳 (elapsedRealtime ms)，供会话控制器登记在途帧。
     */
    fun detectLiveStream(imageProxy: ImageProxy, isFrontCamera: Boolean): Long {
        if (runningMode != RunningMode.LIVE_STREAM) {
            imageProxy.close()
            return -1L
        }
        val landmarker = poseLandmarker
        if (landmarker == null) {
            imageProxy.close()
            return -1L
        }

        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
        val bitmapBuffer = try {
            imageProxy.use { proxy ->
                // 使用 CameraX 内置 toBitmap()，自动正确处理三星等设备 Camera2 RGBA_8888 的 rowStride 对齐填充
                proxy.toBitmap()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Convert ImageProxy to Bitmap failed: ${e.message}")
            return -1L
        }

        val matrix = Matrix().apply {
            if (rotationDegrees != 0) {
                postRotate(rotationDegrees.toFloat())
            }
            if (isFrontCamera) {
                postScale(-1f, 1f)
            }
        }
        val rotatedBitmap = try {
            if (rotationDegrees != 0 || isFrontCamera) {
                Bitmap.createBitmap(
                    bitmapBuffer,
                    0,
                    0,
                    bitmapBuffer.width,
                    bitmapBuffer.height,
                    matrix,
                    true,
                ).also {
                    if (it !== bitmapBuffer) bitmapBuffer.recycle()
                }
            } else {
                bitmapBuffer
            }
        } catch (e: Exception) {
            bitmapBuffer.recycle()
            Log.w(TAG, "Rotate bitmap failed: ${e.message}")
            return -1L
        }

        val rawNowMs = SystemClock.elapsedRealtime()
        val captureTimestampMs = synchronized(this) {
            val next = max(rawNowMs, lastSubmittedTimestampMs + 1L)
            lastSubmittedTimestampMs = next
            next
        }

        return try {
            val mpImage = BitmapImageBuilder(rotatedBitmap).build()
            landmarker.detectAsync(mpImage, captureTimestampMs)
            captureTimestampMs
        } catch (e: Exception) {
            Log.w(TAG, "detectAsync skipped due to lifecycle/state: ${e.message}")
            -1L
        }
    }

    /**
     * 本地视频回放复核：按 sampleIntervalMs（默认 33ms 约 30FPS）逐帧提取姿态并送入同一个 JumpCounter，
     * 返回完整逐帧骨架及每一次确认跳跃的详细起跳/峰值/落地时间戳，方便定位多计或漏计位置。
     */
    fun analyzeVideoWithCounter(
        videoUri: Uri,
        sampleIntervalMs: Long = 33L,
        isCancelled: () -> Boolean = { false },
        onProgress: (currentMs: Long, totalMs: Long, currentCount: Int) -> Unit = { _, _, _ -> },
    ): VideoReplayAnalysisResult? {
        if (runningMode != RunningMode.VIDEO) {
            runningMode = RunningMode.VIDEO
            if (!setupPoseLandmarker()) return null
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, videoUri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: return null
            val firstFrame = retriever.getFrameAtTime(0) ?: return null
            val width = firstFrame.width
            val height = firstFrame.height
            firstFrame.recycle()

            val counter = JumpCounter()
            val frameSnapshots = mutableListOf<ReplayFrameSnapshot>()
            val totalSteps = (durationMs / sampleIntervalMs).coerceAtLeast(1L)
            val startWallMs = SystemClock.elapsedRealtime()

            for (step in 0..totalSteps) {
                if (isCancelled()) return null
                val videoTimestampMs = step * sampleIntervalMs
                val rawFrame = retriever.getFrameAtTime(
                    videoTimestampMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                ) ?: continue

                val argbFrame = if (rawFrame.config == Bitmap.Config.ARGB_8888) {
                    rawFrame
                } else {
                    rawFrame.copy(Bitmap.Config.ARGB_8888, false)
                }

                try {
                    val mpImage = BitmapImageBuilder(argbFrame).build()
                    val result = poseLandmarker?.detectForVideo(mpImage, videoTimestampMs + 1L)
                    if (result != null) {
                        val poses = convertResultToLandmarkPoints(result)
                        val counterOut = counter.processFrame(
                            PoseFrameInput(
                                timestampMs = videoTimestampMs + 1L,
                                poses = poses,
                            ),
                            isSessionActive = true,
                        )
                        val overlayPoses = poses.map { pose ->
                            pose.map { pt -> (pt.x * width) to (pt.y * height) }
                        }
                        frameSnapshots.add(
                            ReplayFrameSnapshot(
                                videoTimestampMs = videoTimestampMs,
                                confirmedCount = counterOut.confirmedCount,
                                cycleState = counterOut.cycleState,
                                guidance = counterOut.qualityStatus.guidanceMessage,
                                overlayPoses = overlayPoses,
                                jumpEvent = counterOut.jumpEvent,
                            )
                        )
                    }
                } finally {
                    if (argbFrame !== rawFrame) argbFrame.recycle()
                    rawFrame.recycle()
                }

                if (step % 10L == 0L || step == totalSteps) {
                    onProgress(videoTimestampMs, durationMs, counter.confirmedCount)
                }
            }

            val totalElapsedMs = (SystemClock.elapsedRealtime() - startWallMs).coerceAtLeast(1L)
            val avgInferenceMs = totalElapsedMs / (totalSteps + 1L)

            VideoReplayAnalysisResult(
                videoUri = videoUri,
                videoDurationMs = durationMs,
                videoWidth = width,
                videoHeight = height,
                totalConfirmedJumps = counter.confirmedCount,
                hasTrackingGap = counter.hasTrackingGapInSession,
                jumpEvents = counter.recordedEvents.toList(),
                frameSnapshots = frameSnapshots,
                averageInferenceTimeMs = avgInferenceMs,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Video analysis failed", e)
            listener?.onError("视频回放分析失败: ${e.message}")
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun returnLivestreamResult(result: PoseLandmarkerResult, input: MPImage) {
        val finishElapsedMs = SystemClock.elapsedRealtime()
        val captureElapsedMs = result.timestampMs()
        val latencyMs = (finishElapsedMs - captureElapsedMs).coerceAtLeast(0L)
        listener?.onResults(
            LiveStreamResultBundle(
                result = result,
                poses = convertResultToLandmarkPoints(result),
                captureTimestampMs = captureElapsedMs,
                finishTimestampMs = finishElapsedMs,
                inferenceLatencyMs = latencyMs,
                inputImageWidth = input.width,
                inputImageHeight = input.height,
            )
        )
    }

    private fun returnLivestreamError(error: RuntimeException) {
        listener?.onError(error.message ?: "姿态推理发生未知错误")
    }

    companion object {
        const val TAG = "PoseLandmarkerHelper"
        const val MODEL_LITE_PATH = "pose_landmarker_lite.task"
        const val MODEL_VERSION_ID = "pose_landmarker_lite_fp16_v1"

        const val DELEGATE_CPU = 0
        const val DELEGATE_GPU = 1
        const val DEFAULT_POSE_DETECTION_CONFIDENCE = 0.35f
        const val DEFAULT_POSE_TRACKING_CONFIDENCE = 0.35f
        const val DEFAULT_POSE_PRESENCE_CONFIDENCE = 0.35f
        const val DEFAULT_NUM_POSES = 4

        const val OTHER_ERROR = 0
        const val GPU_ERROR = 1

        fun convertResultToLandmarkPoints(result: PoseLandmarkerResult): List<List<PoseLandmarkPoint>> {
            return result.landmarks().orEmpty().map { poseLandmarks ->
                poseLandmarks.map { lm ->
                    PoseLandmarkPoint(
                        x = lm.x(),
                        y = lm.y(),
                        z = lm.z(),
                        visibility = lm.visibility().orElse(1f),
                        presence = lm.presence().orElse(1f),
                    )
                }
            }
        }
    }

    data class LiveStreamResultBundle(
        val result: PoseLandmarkerResult,
        val poses: List<List<PoseLandmarkPoint>>,
        val captureTimestampMs: Long,
        val finishTimestampMs: Long,
        val inferenceLatencyMs: Long,
        val inputImageWidth: Int,
        val inputImageHeight: Int,
    )

    data class ReplayFrameSnapshot(
        val videoTimestampMs: Long,
        val confirmedCount: Int,
        val cycleState: JumpCounter.CycleState,
        val guidance: String,
        val overlayPoses: List<List<Pair<Float, Float>>>,
        val jumpEvent: JumpEvent?,
    )

    data class VideoReplayAnalysisResult(
        val videoUri: Uri,
        val videoDurationMs: Long,
        val videoWidth: Int,
        val videoHeight: Int,
        val totalConfirmedJumps: Int,
        val hasTrackingGap: Boolean,
        val jumpEvents: List<JumpEvent>,
        val frameSnapshots: List<ReplayFrameSnapshot>,
        val averageInferenceTimeMs: Long,
    )

    interface LandmarkerListener {
        fun onError(error: String, errorCode: Int = OTHER_ERROR)
        fun onResults(bundle: LiveStreamResultBundle)
    }
}
