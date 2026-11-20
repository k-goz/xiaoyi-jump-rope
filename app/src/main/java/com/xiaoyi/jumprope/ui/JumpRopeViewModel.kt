package com.xiaoyi.jumprope.ui

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.xiaoyi.jumprope.audio.SoundCuePlayer
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.data.BackupExporter
import com.xiaoyi.jumprope.data.JumpRopeDatabase
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.StatisticsCalculator
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.data.TrainingStatisticsSummary
import com.xiaoyi.jumprope.session.SessionController
import com.xiaoyi.jumprope.session.SessionPhase
import com.xiaoyi.jumprope.session.SessionSnapshot
import com.xiaoyi.jumprope.vision.PoseLandmarkerHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

enum class AppTab(val title: String) {
    TRAIN("训练"),
    HISTORY("历史"),
    STATS("统计"),
    REPLAY("回放复核"),
}

data class PoseOverlayFrame(
    val poses: List<List<Pair<Float, Float>>>,
    val imageWidth: Int,
    val imageHeight: Int,
    val primaryPoseIndex: Int = -1,
)

data class ReplayUiState(
    val isAnalyzing: Boolean = false,
    val progressText: String = "",
    val analysisResult: PoseLandmarkerHelper.VideoReplayAnalysisResult? = null,
    val currentPlaybackOverlay: PoseOverlayFrame? = null,
    val currentPlaybackCount: Int = 0,
    val currentPlaybackTimeMs: Long = 0L,
    val manualTruthCountInput: String = "",
    val savedLocalRecordings: List<File> = emptyList(),
)

data class JumpRopeUiState(
    val selectedTab: AppTab = AppTab.TRAIN,
    val hasCameraPermission: Boolean = false,
    val isFrontCamera: Boolean = true,
    val useGpuDelegate: Boolean = false,
    val isMuted: Boolean = false,
    val recordSessionVideo: Boolean = false,
    val isRecordingVideoActive: Boolean = false,
    val cameraErrorMessage: String? = null,
    val toastMessage: String? = null,
    val sessionSnapshot: SessionSnapshot = SessionSnapshot(),
    val liveOverlayFrame: PoseOverlayFrame? = null,
    val historySessions: List<TrainingSessionEntity> = emptyList(),
    val statsSummary: TrainingStatisticsSummary = StatisticsCalculator.compute(emptyList()),
    val show30DayTrendInStats: Boolean = false,
    val replayState: ReplayUiState = ReplayUiState(),
)

class JumpRopeViewModel(appContext: Context) : ViewModel() {

    private val context = appContext.applicationContext
    private val database = JumpRopeDatabase.getInstance(context)
    private val sessionDao = database.trainingSessionDao()
    private val soundPlayer = SoundCuePlayer()

    val cameraAnalyzerExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val engineDispatcher = cameraAnalyzerExecutor.asCoroutineDispatcher()
    private val replayExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val replayDispatcher = replayExecutor.asCoroutineDispatcher()

    private var liveLandmarkerHelper: PoseLandmarkerHelper? = null
    private var clockTickerJob: Job? = null
    private var metronomeJob: Job? = null
    private var metronomeSessionId: String? = null
    private var replayJob: Job? = null
    private var activeCountdownRecordingFile: File? = null

    private val sessionController = SessionController(
        monotonicClockMs = { SystemClock.elapsedRealtime() },
        wallClockEpochMs = { System.currentTimeMillis() },
        onPersistSession = { entity ->
            viewModelScope.launch(Dispatchers.IO) {
                sessionDao.upsertSession(entity)
            }
        },
        onPlayCountdownTick = { soundPlayer.playCountdownTick() },
        onPlayStartGo = { soundPlayer.playStartGo() },
        onPlayJumpTick = { count -> soundPlayer.playJumpTick(count) },
        onPlayComplete = { soundPlayer.playSessionComplete() },
        onPlayTrackingGapWarning = { soundPlayer.playTrackingGapWarning() },
    )

    private val _uiState = MutableStateFlow(
        JumpRopeUiState(
            sessionSnapshot = sessionController.onClockTick()
        )
    )
    val uiState: StateFlow<JumpRopeUiState> = _uiState.asStateFlow()

    private val liveListener = object : PoseLandmarkerHelper.LandmarkerListener {
        override fun onError(error: String, errorCode: Int) {
            _uiState.update { state ->
                state.copy(
                    cameraErrorMessage = error,
                    useGpuDelegate = if (errorCode == PoseLandmarkerHelper.GPU_ERROR) false else state.useGpuDelegate,
                )
            }
            if (errorCode == PoseLandmarkerHelper.GPU_ERROR) {
                prepareLiveLandmarker()
            }
        }

        override fun onResults(bundle: PoseLandmarkerHelper.LiveStreamResultBundle) {
            val snapshot = sessionController.onPoseFrame(
                frameInput = PoseFrameInput(
                    timestampMs = bundle.captureTimestampMs,
                    poses = bundle.poses,
                ),
                inferenceLatencyMs = bundle.inferenceLatencyMs,
            )
            val width = bundle.inputImageWidth.coerceAtLeast(1)
            val height = bundle.inputImageHeight.coerceAtLeast(1)
            val overlay = PoseOverlayFrame(
                poses = bundle.poses.map { pose ->
                    pose.map { pt -> (pt.x * width) to (pt.y * height) }
                },
                imageWidth = width,
                imageHeight = height,
                primaryPoseIndex = snapshot.selectedPoseIndex,
            )
            _uiState.update { state ->
                state.copy(
                    sessionSnapshot = snapshot,
                    liveOverlayFrame = overlay,
                )
            }
        }
    }

    init {
        // 1. 启动时将上次异常退出的 IN_PROGRESS 检查点记录转为 INTERRUPTED，确保不丢数据
        viewModelScope.launch(Dispatchers.IO) {
            sessionDao.recoverDanglingInProgressSessions()
            refreshLocalRecordingsList()
        }

        // 2. 订阅 Room 历史记录并实时重算今日/周/月统计与 PB 榜
        viewModelScope.launch(Dispatchers.IO) {
            sessionDao.observeFinishedSessions().collect { sessions ->
                val summary = StatisticsCalculator.compute(sessions)
                _uiState.update { state ->
                    state.copy(
                        historySessions = sessions,
                        statsSummary = summary,
                    )
                }
            }
        }

        // 3. 启动 50ms 会话时钟协程，保证倒数和计时到点结算精确响应，并按需启停高精度节拍器
        clockTickerJob = viewModelScope.launch {
            while (isActive) {
                val snapshot = sessionController.onClockTick()
                syncMetronomeJob(snapshot)
                _uiState.update { state ->
                    if (state.sessionSnapshot != snapshot) {
                        state.copy(sessionSnapshot = snapshot)
                    } else {
                        state
                    }
                }
                delay(50L)
            }
        }
    }

    fun selectTab(tab: AppTab) {
        if (_uiState.value.selectedTab == tab) return
        // 如果训练正在进行中切换标签页，视为中断当前实时训练
        val phase = _uiState.value.sessionSnapshot.phase
        if (tab != AppTab.TRAIN && (phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE)) {
            if (phase == SessionPhase.COUNTDOWN) {
                cleanupCancelledRecordingFile()
            }
            val snap = sessionController.onLifecycleInterrupted("离开训练页面")
            _uiState.update { it.copy(sessionSnapshot = snap) }
        }
        if (tab != AppTab.REPLAY) {
            replayJob?.cancel()
        }
        _uiState.update { it.copy(selectedTab = tab, cameraErrorMessage = null) }
        if (tab == AppTab.TRAIN && _uiState.value.hasCameraPermission) {
            prepareLiveLandmarker()
        } else if (tab == AppTab.REPLAY) {
            refreshLocalRecordingsList()
        }
    }

    fun updateCameraPermission(granted: Boolean) {
        val prev = _uiState.value.hasCameraPermission
        _uiState.update { it.copy(hasCameraPermission = granted) }
        if (!granted && prev) {
            val snap = sessionController.onLifecycleInterrupted("相机权限撤回")
            _uiState.update { it.copy(sessionSnapshot = snap) }
            releaseLiveLandmarkerAsync()
        } else if (granted && !prev && _uiState.value.selectedTab == AppTab.TRAIN) {
            prepareLiveLandmarker()
        }
    }

    fun onAppBackgroundedOrPaused() {
        val snap = sessionController.onLifecycleInterrupted("切后台或锁屏")
        _uiState.update { it.copy(sessionSnapshot = snap) }
    }

    fun toggleCameraLens() {
        val phase = _uiState.value.sessionSnapshot.phase
        if (phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE) {
            showToast("请先结束当前训练再切换前后镜头")
            return
        }
        _uiState.update { it.copy(isFrontCamera = !it.isFrontCamera, liveOverlayFrame = null) }
    }

    fun toggleMute() {
        val next = !_uiState.value.isMuted
        soundPlayer.isMuted = next
        _uiState.update { it.copy(isMuted = next) }
    }

    fun toggleRecordSessionVideo(enabled: Boolean) {
        _uiState.update { it.copy(recordSessionVideo = enabled) }
    }

    fun setRecordingVideoActive(active: Boolean) {
        val prev = _uiState.value.isRecordingVideoActive
        _uiState.update { it.copy(isRecordingVideoActive = active) }
        if (prev && !active) {
            viewModelScope.launch(Dispatchers.IO) {
                refreshLocalRecordingsList()
            }
        }
    }

    fun refreshStatisticsDateIfNeeded() {
        val currentSessions = _uiState.value.historySessions
        val recomputed = StatisticsCalculator.compute(currentSessions)
        if (recomputed.todayDate != _uiState.value.statsSummary.todayDate) {
            _uiState.update { it.copy(statsSummary = recomputed) }
        }
    }

    fun toggleGpuDelegate(useGpu: Boolean) {
        if (_uiState.value.useGpuDelegate == useGpu) return
        _uiState.update { it.copy(useGpuDelegate = useGpu, cameraErrorMessage = null) }
        prepareLiveLandmarker()
    }

    fun configureTraining(
        mode: TrainingMode,
        targetDurationSec: Int = _uiState.value.sessionSnapshot.targetDurationSec,
        targetCount: Int = _uiState.value.sessionSnapshot.targetCount,
    ) {
        val snap = sessionController.configureMode(
            newMode = mode,
            newTargetDurationSec = targetDurationSec,
            newTargetCount = targetCount,
        )
        _uiState.update { it.copy(sessionSnapshot = snap) }
    }

    fun configureMetronome(
        enabled: Boolean,
        targetCount: Int = _uiState.value.sessionSnapshot.metronomeTargetCount,
    ) {
        val wasEnabled = _uiState.value.sessionSnapshot.metronomeEnabled
        val snap = sessionController.configureMetronome(
            enabled = enabled,
            newMetronomeTargetCount = targetCount,
        )
        _uiState.update { it.copy(sessionSnapshot = snap) }
        if (enabled && !wasEnabled) {
            // 开启节拍器时试打一拍木鱼音，方便立刻分辨与计数音的区别
            soundPlayer.playMetronomeBeat(isAccent = true)
        }
    }

    /**
     * 独立高精度节拍器协程：基于 t0 单调时基绝对对齐每一拍，避免累计漂移。
     */
    private fun syncMetronomeJob(snapshot: SessionSnapshot) {
        val shouldRun = snapshot.phase == SessionPhase.ACTIVE &&
            snapshot.mode == TrainingMode.TIMED &&
            snapshot.metronomeEnabled &&
            snapshot.metronomeTargetCount > 0 &&
            snapshot.activeStartElapsedMs > 0L

        if (!shouldRun) {
            if (metronomeJob != null) {
                metronomeJob?.cancel()
                metronomeJob = null
                metronomeSessionId = null
            }
            return
        }

        if (metronomeSessionId == snapshot.sessionId && metronomeJob?.isActive == true) {
            return
        }

        metronomeJob?.cancel()
        metronomeSessionId = snapshot.sessionId
        val t0 = snapshot.activeStartElapsedMs
        val totalBeats = snapshot.metronomeTargetCount
        val intervalMs = snapshot.metronomeIntervalMs
        val deadlineMs = t0 + snapshot.targetDurationSec * 1000L

        metronomeJob = viewModelScope.launch(Dispatchers.Default) {
            // 第 0 拍避开 t0 开始哨声，从第 1 拍开始精准打拍直至截止前
            var beatIdx = 1
            while (isActive && beatIdx < totalBeats) {
                val targetElapsedMs = t0 + (beatIdx * intervalMs).toLong()
                if (targetElapsedMs >= deadlineMs - 40L) break
                val waitMs = targetElapsedMs - SystemClock.elapsedRealtime()
                if (waitMs > 0L) {
                    delay(waitMs)
                }
                if (!isActive) break
                val now = SystemClock.elapsedRealtime()
                if (now < deadlineMs - 30L) {
                    soundPlayer.playMetronomeBeat(isAccent = (beatIdx % 10 == 0))
                }
                beatIdx++
            }
        }
    }

    fun startTrainingSession(recordingFile: File? = null) {
        if (!_uiState.value.hasCameraPermission) {
            showToast("请先授予相机权限")
            return
        }
        activeCountdownRecordingFile = recordingFile
        val snap = sessionController.startCountdown(recordingFile?.absolutePath)
        _uiState.update { it.copy(sessionSnapshot = snap, cameraErrorMessage = null) }
    }

    fun stopTrainingEarly() {
        val wasCountdown = _uiState.value.sessionSnapshot.phase == SessionPhase.COUNTDOWN
        val snap = sessionController.stopEarly()
        if (wasCountdown) {
            cleanupCancelledRecordingFile()
        } else {
            activeCountdownRecordingFile = null
        }
        _uiState.update { it.copy(sessionSnapshot = snap) }
    }

    private fun cleanupCancelledRecordingFile() {
        val file = activeCountdownRecordingFile
        activeCountdownRecordingFile = null
        if (file != null) {
            viewModelScope.launch(Dispatchers.IO) {
                delay(400L) // 等待 CameraX Recorder.stop() 释放文件句柄后再清理
                runCatching { if (file.exists()) file.delete() }
                refreshLocalRecordingsList()
            }
        }
    }

    fun createNewRecordingFile(): File {
        val dir = File(context.filesDir, "recordings").apply { mkdirs() }
        return File(dir, "jumprope_${System.currentTimeMillis()}.mp4")
    }

    fun prepareLiveLandmarker() {
        val useGpu = _uiState.value.useGpuDelegate
        viewModelScope.launch {
            withContext(engineDispatcher) {
                val existing = liveLandmarkerHelper
                val delegateCode = if (useGpu) PoseLandmarkerHelper.DELEGATE_GPU else PoseLandmarkerHelper.DELEGATE_CPU
                if (existing == null || existing.isClosed) {
                    liveLandmarkerHelper = PoseLandmarkerHelper(
                        currentDelegate = delegateCode,
                        runningMode = RunningMode.LIVE_STREAM,
                        context = context,
                        listener = liveListener,
                    )
                } else {
                    existing.currentDelegate = delegateCode
                    existing.runningMode = RunningMode.LIVE_STREAM
                    existing.setupPoseLandmarker()
                }
            }
        }
    }

    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val state = _uiState.value
        if (state.selectedTab != AppTab.TRAIN || !state.hasCameraPermission) {
            imageProxy.close()
            return
        }
        val helper = liveLandmarkerHelper
        if (helper == null || helper.isClosed) {
            imageProxy.close()
            return
        }
        val captureTs = helper.detectLiveStream(imageProxy, isFrontCamera = state.isFrontCamera)
        if (captureTs > 0L) {
            sessionController.registerSubmittedFrame(captureTs)
        }
    }

    fun setCameraError(message: String?) {
        _uiState.update { it.copy(cameraErrorMessage = message) }
    }

    private fun releaseLiveLandmarkerAsync() {
        cameraAnalyzerExecutor.execute {
            liveLandmarkerHelper?.clearPoseLandmarker()
            liveLandmarkerHelper = null
        }
    }

    // ---------------- 历史记录操作（家长修正、删除、CSV导出、JSON备份与恢复） ----------------

    fun applyManualCorrection(sessionId: String, newCount: Int?) {
        viewModelScope.launch(Dispatchers.IO) {
            val clamped = newCount?.coerceIn(0, 50000)
            sessionDao.updateManualCorrection(
                id = sessionId,
                correctedCount = clamped,
                isCorrected = clamped != null,
            )
            showToast(if (clamped != null) "已保存修正次数（同时保留算法原始值）" else "已恢复为算法原始次数")
        }
    }

    fun deleteSession(session: TrainingSessionEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            session.localVideoPath?.let { path ->
                runCatching { File(path).delete() }
            }
            sessionDao.deleteSessionById(session.id)
            refreshLocalRecordingsList()
            showToast("已删除该条训练记录")
        }
    }

    fun exportCsvToUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val all = sessionDao.getAllSessions().filter {
                    it.completionStatus != SessionCompletionStatus.IN_PROGRESS.code
                }
                val csv = BackupExporter.toCsv(all)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(csv.toByteArray(Charsets.UTF_8))
                }
                showToast("已成功导出 ${all.size} 条记录到 CSV")
            }.onFailure { e ->
                showToast("导出 CSV 失败: ${e.message}")
            }
        }
    }

    fun exportJsonBackupToUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val all = sessionDao.getAllSessions().filter {
                    it.completionStatus != SessionCompletionStatus.IN_PROGRESS.code
                }
                val json = BackupExporter.toJsonBackup(all)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                }
                showToast("已成功备份 ${all.size} 条记录到 JSON")
            }.onFailure { e ->
                showToast("备份 JSON 失败: ${e.message}")
            }
        }
    }

    fun importJsonBackupFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val jsonText = context.contentResolver.openInputStream(uri)?.use { input ->
                    input.bufferedReader(Charsets.UTF_8).readText()
                } ?: throw IllegalStateException("无法读取备份文件")

                val parsed = BackupExporter.parseJsonBackup(jsonText)
                val results = sessionDao.insertSessionsIgnoreDuplicate(parsed)
                val insertedCount = results.count { it != -1L }
                val skippedCount = parsed.size - insertedCount
                showToast("恢复完成：新增 $insertedCount 条，按 ID 去重跳过 $skippedCount 条")
            }.onFailure { e ->
                showToast("恢复备份失败: ${e.message}")
            }
        }
    }

    fun toggleStatsTrendRange(show30Days: Boolean) {
        _uiState.update { it.copy(show30DayTrendInStats = show30Days) }
    }

    // ---------------- 本地视频回放复核 (P0 核心验证工具) ----------------

    fun updateManualTruthCountInput(text: String) {
        _uiState.update { state ->
            state.copy(replayState = state.replayState.copy(manualTruthCountInput = text.filter { it.isDigit() }))
        }
    }

    fun refreshLocalRecordingsList() {
        val dir = File(context.filesDir, "recordings")
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        _uiState.update { state ->
            state.copy(replayState = state.replayState.copy(savedLocalRecordings = files))
        }
    }

    fun deleteLocalRecordingFile(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { file.delete() }
            refreshLocalRecordingsList()
            showToast("已删除本地录像 ${file.name}")
        }
    }

    fun analyzeReplayVideo(uri: Uri) {
        replayJob?.cancel()
        _uiState.update { state ->
            state.copy(
                selectedTab = AppTab.REPLAY,
                replayState = state.replayState.copy(
                    isAnalyzing = true,
                    progressText = "正在初始化视频回放姿态引擎...",
                    analysisResult = null,
                    currentPlaybackOverlay = null,
                    currentPlaybackCount = 0,
                    currentPlaybackTimeMs = 0L,
                )
            )
        }

        val useGpu = _uiState.value.useGpuDelegate
        replayJob = viewModelScope.launch {
            val result = withContext(replayDispatcher) {
                val helper = PoseLandmarkerHelper(
                    currentDelegate = if (useGpu) PoseLandmarkerHelper.DELEGATE_GPU else PoseLandmarkerHelper.DELEGATE_CPU,
                    runningMode = RunningMode.VIDEO,
                    context = context,
                )
                try {
                    helper.analyzeVideoWithCounter(
                        videoUri = uri,
                        sampleIntervalMs = 33L,
                        isCancelled = { !isActive },
                        onProgress = { curMs, totalMs, curCount ->
                            val curSec = String.format(java.util.Locale.US, "%.1f", curMs / 1000f)
                            val totSec = String.format(java.util.Locale.US, "%.1f", totalMs / 1000f)
                            _uiState.update { st ->
                                st.copy(
                                    replayState = st.replayState.copy(
                                        progressText = "逐帧复核中: ${curSec}s / ${totSec}s · 已识别 $curCount 次"
                                    )
                                )
                            }
                        }
                    )
                } finally {
                    helper.clearPoseLandmarker()
                }
            }

            if (!isActive) return@launch

            if (result != null) {
                val firstSnap = result.frameSnapshots.firstOrNull()
                _uiState.update { st ->
                    st.copy(
                        replayState = st.replayState.copy(
                            isAnalyzing = false,
                            progressText = "复核完成：共识别 ${result.totalConfirmedJumps} 次跳跃（点击下方事件可精准跳转）",
                            analysisResult = result,
                            currentPlaybackOverlay = firstSnap?.let {
                                PoseOverlayFrame(
                                    poses = it.overlayPoses,
                                    imageWidth = result.videoWidth,
                                    imageHeight = result.videoHeight,
                                )
                            },
                            currentPlaybackCount = firstSnap?.confirmedCount ?: result.totalConfirmedJumps,
                            currentPlaybackTimeMs = firstSnap?.videoTimestampMs ?: 0L,
                        )
                    )
                }
            } else {
                _uiState.update { st ->
                    st.copy(
                        replayState = st.replayState.copy(
                            isAnalyzing = false,
                            progressText = "视频解析失败或已取消，请确认视频格式有效",
                        )
                    )
                }
            }
        }
    }

    /**
     * 按 VideoView 当前真实播放时间（毫秒）二分查找最接近的逐帧骨架快照，
     * 保证回放画面、骨架叠加与实时计数 100% 同步不漂移。
     */
    fun syncReplayOverlayToTimeMs(positionMs: Long) {
        val result = _uiState.value.replayState.analysisResult ?: return
        val snaps = result.frameSnapshots
        if (snaps.isEmpty()) return

        var low = 0
        var high = snaps.lastIndex
        var bestIdx = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            val ts = snaps[mid].videoTimestampMs
            if (ts <= positionMs) {
                bestIdx = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        val snap = snaps[bestIdx]
        val current = _uiState.value.replayState
        if (current.currentPlaybackTimeMs == snap.videoTimestampMs &&
            current.currentPlaybackCount == snap.confirmedCount
        ) {
            return
        }
        _uiState.update { st ->
            st.copy(
                replayState = st.replayState.copy(
                    currentPlaybackOverlay = PoseOverlayFrame(
                        poses = snap.overlayPoses,
                        imageWidth = result.videoWidth,
                        imageHeight = result.videoHeight,
                    ),
                    currentPlaybackCount = snap.confirmedCount,
                    currentPlaybackTimeMs = snap.videoTimestampMs,
                )
            )
        }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private fun showToast(msg: String) {
        _uiState.update { it.copy(toastMessage = msg) }
    }

    override fun onCleared() {
        super.onCleared()
        clockTickerJob?.cancel()
        metronomeJob?.cancel()
        replayJob?.cancel()
        soundPlayer.release()
        replayExecutor.shutdownNow()
        val helper = liveLandmarkerHelper
        liveLandmarkerHelper = null
        cameraAnalyzerExecutor.execute {
            helper?.clearPoseLandmarker()
            cameraAnalyzerExecutor.shutdown()
        }
    }

    companion object {
        fun factory(appContext: Context): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return JumpRopeViewModel(appContext.applicationContext) as T
                }
            }
    }
}
