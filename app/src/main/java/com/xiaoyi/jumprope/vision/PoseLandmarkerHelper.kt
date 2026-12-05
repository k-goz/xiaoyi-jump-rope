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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * 基于 Google 官方 MediaPipe Tasks Pose Landmarker 示例改造的端侧姿态推理封装。
 *
 * 关键设计：
 * 1. 只内置并默认加载 pose_landmarker_lite.task，完全离线运行。
 * 2. 最多检测 4 个人体，由计数器持续追踪已锁定的训练者。
 * 3. 实时图像进入分析器时记录单调时钟，供会话判断训练开始和截止边界。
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
    @Volatile private var poseLandmarker: PoseLandmarker? = null
    private val generation = AtomicLong()
    private val pendingFrame = AtomicReference<PendingFrame?>()
    private var videoStreamUsed = false

    private data class PendingFrame(
        val timestampMs: Long,
        val onFailure: (Long) -> Unit,
    )

    /** 确保传给 MediaPipe detectAsync 的单调时间戳严格递增 */
    private var lastSubmittedTimestampMs: Long = 0L

    val isClosed: Boolean
        get() = poseLandmarker == null

    init {
        setupPoseLandmarker()
    }

    fun clearPoseLandmarker() {
        generation.incrementAndGet()
        val previous = poseLandmarker
        poseLandmarker = null
        pendingFrame.getAndSet(null)?.let { it.onFailure(it.timestampMs) }
        videoStreamUsed = false
        runCatching { previous?.close() }
            .onFailure { Log.w(TAG, "Pose landmarker close failed", it) }
    }

    fun setupPoseLandmarker(): Boolean {
        clearPoseLandmarker()
        val listenerGeneration = generation.get()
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
                    .setResultListener { result, input -> returnLivestreamResult(listenerGeneration, result, input) }
                    .setErrorListener { error -> returnLivestreamError(listenerGeneration, error) }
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
     * 对 CameraX 图像应用取景裁剪、方向和镜像，沿用 Android elapsedRealtime 时钟。
     * 用分析器收到图像的时间近似采集时刻。设备的传感器时钟可能采用其他时基。
     */
    fun detectLiveStream(
        imageProxy: ImageProxy,
        isFrontCamera: Boolean,
        onFrameSubmitted: (Long) -> Unit = {},
        onFrameSubmissionFailed: (Long) -> Unit = {},
    ): Long {
        val arrivalMs = SystemClock.elapsedRealtime()
        val landmarker = poseLandmarker
        if (runningMode != RunningMode.LIVE_STREAM || landmarker == null) {
            imageProxy.close()
            return -1L
        }
        val previous = pendingFrame.get()
        if (previous != null && arrivalMs - previous.timestampMs < RESULT_TIMEOUT_MS) {
            imageProxy.close()
            return -1L
        }
        if (previous != null && pendingFrame.compareAndSet(previous, null)) {
            imageProxy.close()
            previous.onFailure(previous.timestampMs)
            listener?.onError("姿态推理未返回结果，请重试相机", delegateErrorCode())
            return -1L
        }

        val timestampMs = max(arrivalMs, lastSubmittedTimestampMs + 1L)
        val submitted = PendingFrame(timestampMs, onFrameSubmissionFailed)
        if (!pendingFrame.compareAndSet(null, submitted)) {
            imageProxy.close()
            return -1L
        }
        lastSubmittedTimestampMs = timestampMs
        return try {
            val bitmap = imageProxy.use {
                onFrameSubmitted(timestampMs)
                toAnalysisBitmap(it, isFrontCamera)
            }
            // MediaPipe 的 bitmap 输入在 detectAsync 内已复制到原生数据包，提交后立即回收避免长时间训练触发 GC 抖动
            try {
                BitmapImageBuilder(bitmap).build().use { input ->
                    check(landmarker === poseLandmarker) { "Camera pose graph changed during submission" }
                    landmarker.detectAsync(input, timestampMs)
                    timestampMs
                }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        } catch (error: RuntimeException) {
            if (pendingFrame.compareAndSet(submitted, null)) submitted.onFailure(timestampMs)
            Log.w(TAG, "Camera frame analysis failed", error)
            if (landmarker === poseLandmarker) {
                listener?.onError("相机画面分析失败，请重试", delegateErrorCode())
            }
            -1L
        }
    }

    private fun toAnalysisBitmap(image: ImageProxy, mirror: Boolean): Bitmap {
        // CameraX 负责按 RGBA rowStride 拷贝完整帧，裁剪用同一个 ViewPort 的有效区域。
        val bitmap = image.toBitmap()
        val crop = image.cropRect
        val rotationDegrees = image.imageInfo.rotationDegrees
        if (!mirror && rotationDegrees == 0 && crop.left == 0 && crop.top == 0 &&
            crop.width() == bitmap.width && crop.height() == bitmap.height
        ) return bitmap
        val matrix = Matrix().apply {
            postRotate(rotationDegrees.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        var transformed: Bitmap? = null
        try {
            return Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height(), matrix, true)
                .also { transformed = it }
        } finally {
            if (transformed !== bitmap) bitmap.recycle()
        }
    }

    /**
     * 每隔约 33ms 读取最近的视频画面，共用实时计数器。解码器未提供实际画面时间戳，
     * 回放位置为采样时刻，低帧率视频的相邻采样可能读到同一画面。
     */
    fun analyzeVideoWithCounter(
        videoUri: Uri,
        sampleIntervalMs: Long = 33L,
        isCancelled: () -> Boolean = { false },
        onProgress: (currentMs: Long, totalMs: Long, currentCount: Int) -> Unit = { _, _, _ -> },
    ): VideoReplayAnalysisResult? {
        if (runningMode != RunningMode.VIDEO || videoStreamUsed) {
            runningMode = RunningMode.VIDEO
            if (!setupPoseLandmarker()) return null
        }
        val landmarker = poseLandmarker ?: return null
        videoStreamUsed = true

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, videoUri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }
                ?: return replayError("无法读取视频时长")
            if (durationMs > MAX_REPLAY_DURATION_MS) {
                return replayError("请选用 3 分钟以内的短片进行复核")
            }
            val intervalMs = sampleIntervalMs.coerceAtLeast(MIN_REPLAY_SAMPLE_INTERVAL_MS)
            var width = 0
            var height = 0
            var inferredFrames = 0L
            var inferenceTimeMs = 0L
            var hadDecodeGap = false

            val counter = JumpCounter()
            val frameSnapshots = mutableListOf<ReplayFrameSnapshot>()
            val lastStep = (durationMs - 1L) / intervalMs
            for (step in 0..lastStep) {
                if (isCancelled()) return null
                val videoTimestampMs = step * intervalMs
                val bitmap = retriever.getScaledFrameAtTime(
                    videoTimestampMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    MAX_REPLAY_IMAGE_EDGE,
                    MAX_REPLAY_IMAGE_EDGE,
                )
                val poses = if (bitmap == null) {
                    hadDecodeGap = true
                    emptyList()
                } else {
                    if (width == 0) {
                        width = bitmap.width
                        height = bitmap.height
                    }
                    val startMs = SystemClock.elapsedRealtime()
                    val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else {
                        try {
                            requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    val result = try {
                        BitmapImageBuilder(argb).build().use { image ->
                            landmarker.detectForVideo(image, videoTimestampMs)
                        }
                    } finally {
                        if (!argb.isRecycled) argb.recycle()
                    }
                    inferenceTimeMs += SystemClock.elapsedRealtime() - startMs
                    inferredFrames++
                    convertResultToLandmarkPoints(result)
                }
                val output = counter.processFrame(
                    PoseFrameInput(videoTimestampMs, poses, width.toFloat() / height.coerceAtLeast(1)),
                )
                if (step % 2L == 0L || step == lastStep || output.jumpEvent != null || bitmap == null) {
                    frameSnapshots += ReplayFrameSnapshot(
                        videoTimestampMs = videoTimestampMs,
                        confirmedCount = output.confirmedCount,
                        cycleState = output.cycleState,
                        guidance = if (bitmap == null) "此处画面读取失败" else output.qualityStatus.guidanceMessage,
                        overlayPoses = poses.map { pose -> pose.map { (it.x * width) to (it.y * height) } },
                        jumpEvent = output.jumpEvent,
                        selectedPoseIndex = output.selectedPoseIndex,
                    )
                }

                if (step % 10L == 0L || step == lastStep) {
                    val progressMs = if (step == lastStep) durationMs else videoTimestampMs
                    onProgress(progressMs, durationMs, counter.confirmedCount)
                }
            }

            if (inferredFrames == 0L) return replayError("无法解码该视频中的画面")
            VideoReplayAnalysisResult(
                videoUri = videoUri,
                videoDurationMs = durationMs,
                videoWidth = width,
                videoHeight = height,
                totalConfirmedJumps = counter.confirmedCount,
                hasTrackingGap = hadDecodeGap || counter.hasTrackingGapInSession,
                jumpEvents = counter.recordedEvents.toList(),
                frameSnapshots = frameSnapshots,
                averageInferenceTimeMs = inferenceTimeMs / inferredFrames,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Video analysis failed", e)
            replayError("视频读取或姿态分析失败，请检查视频格式")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun replayError(message: String): VideoReplayAnalysisResult? {
        listener?.onError(message)
        return null
    }

    private fun returnLivestreamResult(listenerGeneration: Long, result: PoseLandmarkerResult, input: MPImage) {
        input.use {
            if (listenerGeneration != generation.get()) return
            val pending = pendingFrame.get() ?: return
            val captureElapsedMs = result.timestampMs()
            if (pending.timestampMs != captureElapsedMs || !pendingFrame.compareAndSet(pending, null)) return
            val finishElapsedMs = SystemClock.elapsedRealtime()
            listener?.onResults(
                LiveStreamResultBundle(
                    result = result,
                    poses = convertResultToLandmarkPoints(result),
                    captureTimestampMs = captureElapsedMs,
                    finishTimestampMs = finishElapsedMs,
                    inferenceLatencyMs = (finishElapsedMs - captureElapsedMs).coerceAtLeast(0L),
                    inputImageWidth = input.width,
                    inputImageHeight = input.height,
                )
            )
        }
    }

    private fun returnLivestreamError(listenerGeneration: Long, error: RuntimeException) {
        if (listenerGeneration != generation.get()) return
        pendingFrame.getAndSet(null)?.let { it.onFailure(it.timestampMs) }
        Log.w(TAG, "MediaPipe live stream graph reported an error", error)
        listener?.onError("姿态推理失败，请重试相机", delegateErrorCode())
    }

    private fun delegateErrorCode(): Int = if (currentDelegate == DELEGATE_GPU) GPU_ERROR else OTHER_ERROR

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
        const val MAX_REPLAY_DURATION_MS = 180_000L
        private const val MIN_REPLAY_SAMPLE_INTERVAL_MS = 33L
        private const val MAX_REPLAY_IMAGE_EDGE = 640
        private const val RESULT_TIMEOUT_MS = 1_500L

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
        val selectedPoseIndex: Int = -1,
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
