package com.xiaoyi.jumprope.ui

import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun CameraPreviewWithVideoAndAnalyzer(
    isFrontCamera: Boolean,
    enableVideo: Boolean,
    retry: Int,
    shouldRecordVideo: Boolean,
    recordingTargetFile: File?,
    analyzerExecutor: ExecutorService,
    onFrame: (ImageProxy, Boolean) -> Unit,
    onRecordingStateChange: (Boolean) -> Unit,
    onRecordingFinalized: (File, Boolean, Boolean) -> Unit,
    onPreviewReady: (Boolean) -> Unit,
    onVideoAvailable: (Boolean) -> Unit,
    onCameraError: (String?) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    val currentFrameHandler by rememberUpdatedState(onFrame)
    val updateReady by rememberUpdatedState(onPreviewReady)
    val updateVideoAvailable by rememberUpdatedState(onVideoAvailable)
    val reportError by rememberUpdatedState(onCameraError)
    val reportRecordingState by rememberUpdatedState(onRecordingStateChange)
    val reportRecordingResult by rememberUpdatedState(onRecordingFinalized)

    var size by remember { mutableStateOf(IntSize.Zero) }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var activeRecording by remember { mutableStateOf<Recording?>(null) }
    var lastAttemptedFile by remember { mutableStateOf<File?>(null) }

    DisposableEffect(previewView, lifecycleOwner, retry) {
        cameraProvider = null
        var disposed = false
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!disposed) {
                runCatching { future.get() }
                    .onSuccess { cameraProvider = it }
                    .onFailure { reportError("相机初始化失败，可重试") }
            }
        }, mainExecutor)
        val layoutListener = android.view.View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            size = IntSize(right - left, bottom - top)
        }
        previewView.addOnLayoutChangeListener(layoutListener)
        onDispose {
            disposed = true
            previewView.removeOnLayoutChangeListener(layoutListener)
        }
    }

    DisposableEffect(cameraProvider, lifecycleOwner, isFrontCamera, size, enableVideo, retry) {
        updateReady(false)
        updateVideoAvailable(false)
        val provider = cameraProvider
        val viewPort = previewView.viewPort
        if (provider == null || viewPort == null) {
            return@DisposableEffect onDispose { }
        }

        val availableLens = listOf(isFrontCamera, !isFrontCamera).firstOrNull { front ->
            runCatching { provider.hasCamera(cameraSelector(front)) }.getOrDefault(false)
        }
        if (availableLens == null) {
            reportError("未检测到可用摄像头")
            return@DisposableEffect onDispose { }
        }

        val acceptingFrames = AtomicBoolean(true)
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val analysisResolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(480, 640),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                )
            )
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(analysisResolutionSelector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build().also {
                it.setAnalyzer(analyzerExecutor) { image ->
                    if (acceptingFrames.get()) currentFrameHandler(image, availableLens) else image.close()
                }
            }
        val video = if (enableVideo) {
            val recorder = Recorder.Builder().setQualitySelector(
                QualitySelector.from(Quality.SD, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
            ).build()
            VideoCapture.Builder(recorder).setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY).build()
        } else null
        val selector = cameraSelector(availableLens)

        fun bind(useCases: List<UseCase>) = provider.bindToLifecycle(
            lifecycleOwner, selector, UseCaseGroup.Builder().setViewPort(viewPort).apply {
                useCases.forEach { addUseCase(it) }
            }.build()
        )

        val previewCases = listOf(preview, analysis)
        val allCases = previewCases + listOfNotNull(video)
        var boundWithVideo = video != null
        val camera = runCatching { bind(allCases) }.recoverCatching { error ->
            if (video == null) throw error
            Log.w("TrainingCamera", "Video cannot share the camera with preview and analysis", error)
            provider.unbind(*allCases.toTypedArray())
            boundWithVideo = false
            bind(previewCases)
        }.onFailure {
            reportError("无法打开摄像头，可重试或切换镜头")
        }.getOrNull()

        if (camera != null) {
            videoCapture = video.takeIf { boundWithVideo }
            updateVideoAvailable(boundWithVideo)
            reportError(null)
            camera.cameraInfo.cameraState.observe(lifecycleOwner) { state ->
                if (state.error != null) {
                    updateReady(false)
                    reportError("摄像头暂不可用，请检查是否被其他应用占用")
                }
            }
            previewView.previewStreamState.observe(lifecycleOwner) { state ->
                val cameraError = camera.cameraInfo.cameraState.value?.error
                updateReady(state == PreviewView.StreamState.STREAMING && cameraError == null)
                if (state == PreviewView.StreamState.STREAMING && cameraError == null) reportError(null)
            }
        }

        onDispose {
            acceptingFrames.set(false)
            analysis.clearAnalyzer()
            camera?.cameraInfo?.cameraState?.removeObservers(lifecycleOwner)
            previewView.previewStreamState.removeObservers(lifecycleOwner)
            activeRecording?.stop()
            activeRecording = null
            videoCapture = null
            provider.unbind(*allCases.toTypedArray())
            updateReady(false)
            updateVideoAvailable(false)
        }
    }

    LaunchedEffect(shouldRecordVideo, recordingTargetFile, videoCapture) {
        val cap = videoCapture
        val file = recordingTargetFile
        if (!shouldRecordVideo) {
            activeRecording?.stop()
            activeRecording = null
        } else if (file != null && cap != null && file != lastAttemptedFile) {
            lastAttemptedFile = file
            reportRecordingState(true)
            runCatching {
                activeRecording = cap.output.prepareRecording(context, FileOutputOptions.Builder(file).build())
                    .start(mainExecutor) { event ->
                        if (event is VideoRecordEvent.Finalize) {
                            if (lastAttemptedFile == file) {
                                activeRecording = null
                                reportRecordingState(false)
                            }
                            reportRecordingResult(file, !event.hasError(), true)
                        }
                    }
            }.onFailure {
                reportRecordingState(false)
                reportRecordingResult(file, false, true)
            }
        }
    }

    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
}

private fun cameraSelector(front: Boolean): CameraSelector =
    if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
