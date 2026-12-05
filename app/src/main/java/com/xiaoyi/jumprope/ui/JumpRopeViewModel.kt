package com.xiaoyi.jumprope.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.xiaoyi.jumprope.audio.SoundCuePlayer
import com.xiaoyi.jumprope.counter.PoseFrameInput
import com.xiaoyi.jumprope.counter.PoseQualityType
import com.xiaoyi.jumprope.data.BackupExporter
import com.xiaoyi.jumprope.data.JumpRopeDatabase
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.StatisticsCalculator
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.data.TrainingSessionDao
import com.xiaoyi.jumprope.data.TrainingStatisticsSummary
import com.xiaoyi.jumprope.session.SessionController
import com.xiaoyi.jumprope.session.SessionPhase
import com.xiaoyi.jumprope.session.SessionSnapshot
import com.xiaoyi.jumprope.vision.PoseLandmarkerHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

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
    val selectedVideoUri: Uri? = null,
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
    val isFrontCamera: Boolean = false,
    val useGpuDelegate: Boolean = false,
    val isMuted: Boolean = false,
    val recordSessionVideo: Boolean = false,
    val isRecordingVideoActive: Boolean = false,
    val isPreviewReady: Boolean = false,
    val isModelReady: Boolean = false,
    val previewErrorMessage: String? = null,
    val modelErrorMessage: String? = null,
    val toastMessage: String? = null,
    val sessionSnapshot: SessionSnapshot = SessionSnapshot(),
    val liveOverlayFrame: PoseOverlayFrame? = null,
    val historySessions: List<TrainingSessionEntity> = emptyList(),
    val statsSummary: TrainingStatisticsSummary = StatisticsCalculator.compute(emptyList()),
    val show30DayTrendInStats: Boolean = false,
    val replayState: ReplayUiState = ReplayUiState(),
) {
    val cameraErrorMessage: String?
        get() = previewErrorMessage ?: modelErrorMessage

    val isCameraReady: Boolean
        get() = hasCameraPermission && isPreviewReady && isModelReady && cameraErrorMessage == null

    val canStartTraining: Boolean
        get() = isCameraReady && !sessionSnapshot.isInProgress
}

class JumpRopeViewModel(application: Application) : AndroidViewModel(application) {

    private val context: Application
        get() = getApplication()
    private val database = JumpRopeDatabase.getInstance(context)
    private val sessionDao = database.trainingSessionDao()
    private val preferences = context.getSharedPreferences("training_settings", Context.MODE_PRIVATE)
    private val soundPlayer = SoundCuePlayer().apply { isMuted = preferences.getBoolean("mute", false) }
    private val recordingsDir = File(context.filesDir, "recordings")

    val cameraAnalyzerExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val engineDispatcher = cameraAnalyzerExecutor.asCoroutineDispatcher()
    private val replayExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val replayDispatcher = replayExecutor.asCoroutineDispatcher()

    private var liveLandmarkerHelper: PoseLandmarkerHelper? = null
    @Volatile private var modelGeneration = 0L
    @Volatile private var previewGeneration = 0L
    private var requestedGpu: Boolean? = null
    private var clockTickerJob: Job? = null
    private var metronomeJob: Job? = null
    private var metronomeSessionId: String? = null
    private var replayJob: Job? = null
    @Volatile private var replayGeneration = 0L
    @Volatile private var activeRecordingFile: File? = null
    private val discardedRecordings = mutableSetOf<File>()
    private val recordingsRefreshGeneration = AtomicLong()

    private val sessionController = SessionController(
        monotonicClockMs = { SystemClock.elapsedRealtime() },
        wallClockEpochMs = { System.currentTimeMillis() },
        onPersistSession = { entity ->
            queueSessionWrite("保存训练失败") { it.upsertSession(entity) }
        },
        onPlayCountdownTick = { soundPlayer.playCountdownTick() },
        onPlayStartGo = { soundPlayer.playStartGo() },
        onPlayJumpTick = { count -> soundPlayer.playJumpTick(count) },
        onPlayComplete = { soundPlayer.playSessionComplete() },
        onPlayTrackingGapWarning = { soundPlayer.playTrackingGapWarning() },
    )

    private val _uiState = MutableStateFlow(
        JumpRopeUiState(
            isFrontCamera = preferences.getBoolean("front_camera", false),
            useGpuDelegate = preferences.getBoolean("gpu", false),
            isMuted = soundPlayer.isMuted,
            show30DayTrendInStats = preferences.getBoolean("trend_30_days", false),
            sessionSnapshot = restoreTrainingPreferences(),
        )
    )
    val uiState: StateFlow<JumpRopeUiState> = _uiState.asStateFlow()

    private fun liveListener(generation: Long) = object : PoseLandmarkerHelper.LandmarkerListener {
        override fun onError(error: String, errorCode: Int) {
            viewModelScope.launch {
                if (generation != modelGeneration) return@launch
                interruptTraining("姿态识别中断")
                _uiState.update { it.copy(modelErrorMessage = error, isModelReady = false) }
                requestedGpu = null
                if (errorCode == PoseLandmarkerHelper.GPU_ERROR && _uiState.value.useGpuDelegate) {
                    preferences.edit { putBoolean("gpu", false) }
                    _uiState.update { it.copy(useGpuDelegate = false) }
                    showToast("设备的 GPU 识别暂不可用，已切换到 CPU")
                    prepareLiveLandmarker()
                }
            }
        }

        override fun onResults(bundle: PoseLandmarkerHelper.LiveStreamResultBundle) {
            val previewAtCallback = previewGeneration
            val width = bundle.inputImageWidth.coerceAtLeast(1)
            val height = bundle.inputImageHeight.coerceAtLeast(1)
            viewModelScope.launch {
                val state = _uiState.value
                if (generation != modelGeneration || previewAtCallback != previewGeneration ||
                    !state.isCameraReady || state.selectedTab != AppTab.TRAIN ||
                    bundle.captureTimestampMs < previewReadySinceMs
                ) return@launch
                val snapshot = sessionController.onPoseFrame(
                    frameInput = PoseFrameInput(
                        timestampMs = bundle.captureTimestampMs,
                        poses = bundle.poses,
                        imageAspectRatio = width.toFloat() / height,
                    ),
                    inferenceLatencyMs = bundle.inferenceLatencyMs,
                )
                val overlay = PoseOverlayFrame(
                    poses = bundle.poses.map { pose ->
                        pose.map { pt -> (pt.x * width) to (pt.y * height) }
                    },
                    imageWidth = width,
                    imageHeight = height,
                    primaryPoseIndex = snapshot.selectedPoseIndex,
                )
                latestLiveTimestampMs = bundle.captureTimestampMs
                publishSnapshot(snapshot) { it.copy(liveOverlayFrame = overlay) }
            }
        }
    }

    private var previewReadySinceMs = Long.MAX_VALUE
    private var latestLiveTimestampMs = 0L

    init {
        queueSessionWrite("恢复上次训练记录失败") { refreshLocalRecordingsList() }

        // 2. 订阅 Room 历史记录并实时重算今日/周/月统计与 PB 榜
        viewModelScope.launch(Dispatchers.IO) {
            sessionDao.observeFinishedSessions()
                .catch { showToast("读取训练记录失败，请稍后重新打开应用") }
                .collect { sessions ->
                    withContext(Dispatchers.Main.immediate) {
                        _uiState.update { state ->
                            state.copy(historySessions = sessions, statsSummary = StatisticsCalculator.compute(sessions))
                        }
                    }
                }
        }

        // 3. 启动 50ms 会话时钟协程，保证倒数和计时到点结算精确响应，并按需启停高精度节拍器
        clockTickerJob = viewModelScope.launch {
            while (isActive) {
                val snapshot = sessionController.onClockTick()
                publishSnapshot(snapshot) {
                    if (it.liveOverlayFrame != null && SystemClock.elapsedRealtime() - latestLiveTimestampMs > 600L) {
                        it.copy(liveOverlayFrame = null)
                    } else {
                        it
                    }
                }
                delay(if (snapshot.isInProgress) 25L else 100L)
            }
        }
    }

    fun selectTab(tab: AppTab) {
        if (_uiState.value.selectedTab == tab) return
        if (_uiState.value.selectedTab == AppTab.TRAIN) {
            interruptTraining("离开训练页面")
            markPreviewUnavailable()
            releaseLiveLandmarkerAsync()
        }
        if (tab != AppTab.REPLAY) {
            cancelReplayAnalysis()
        }
        _uiState.update { it.copy(selectedTab = tab, previewErrorMessage = null) }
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
            interruptTraining("相机权限撤回")
            markPreviewUnavailable()
            releaseLiveLandmarkerAsync()
        } else if (granted && !prev && _uiState.value.selectedTab == AppTab.TRAIN) {
            prepareLiveLandmarker()
        }
    }

    fun onAppBackgroundedOrPaused() {
        interruptTraining("切后台或锁屏")
        markPreviewUnavailable()
    }

    fun onCameraReadyChanged(ready: Boolean) {
        val state = _uiState.value
        if (state.selectedTab != AppTab.TRAIN || !state.hasCameraPermission || state.isPreviewReady == ready) return
        if (ready) {
            previewReadySinceMs = SystemClock.elapsedRealtime()
            _uiState.update { it.copy(isPreviewReady = true, previewErrorMessage = null) }
            if (!state.isModelReady && state.modelErrorMessage == null) prepareLiveLandmarker()
        } else {
            interruptTraining("相机画面中断")
            markPreviewUnavailable()
        }
    }

    private fun markPreviewUnavailable() {
        previewGeneration++
        previewReadySinceMs = Long.MAX_VALUE
        publishSnapshot(sessionController.resetPoseTracking()) {
            it.copy(isPreviewReady = false, liveOverlayFrame = null)
        }
    }

    fun toggleCameraLens() {
        if (_uiState.value.sessionSnapshot.isInProgress) {
            showToast("请先结束当前训练再切换前后镜头")
            return
        }
        val useFront = !_uiState.value.isFrontCamera
        preferences.edit { putBoolean("front_camera", useFront) }
        markPreviewUnavailable()
        _uiState.update { it.copy(isFrontCamera = useFront) }
    }

    fun toggleMute() {
        val next = !_uiState.value.isMuted
        soundPlayer.isMuted = next
        preferences.edit { putBoolean("mute", next) }
        _uiState.update { it.copy(isMuted = next) }
    }

    fun toggleRecordSessionVideo(enabled: Boolean) {
        if (_uiState.value.sessionSnapshot.isInProgress) return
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
        _uiState.update {
            if (it.statsSummary.todayDate == LocalDate.now().toString()) it
            else it.copy(statsSummary = StatisticsCalculator.compute(it.historySessions))
        }
    }

    private fun restoreTrainingPreferences(): SessionSnapshot {
        sessionController.configureMode(
            newMode = TrainingMode.fromCode(preferences.getString("mode", TrainingMode.TIMED.code).orEmpty()),
            newTargetDurationSec = preferences.getInt("target_seconds", 60),
            newTargetCount = preferences.getInt("target_count", 500),
        )
        return sessionController.configureMetronome(
            enabled = preferences.getBoolean("metronome", false),
            newMetronomeTargetCount = preferences.getInt("metronome_count", 100),
        )
    }

    private fun persistTrainingPreferences(snapshot: SessionSnapshot) {
        preferences.edit {
            putString("mode", snapshot.mode.code)
            putInt("target_seconds", snapshot.targetDurationSec)
            putInt("target_count", snapshot.targetCount)
            putBoolean("metronome", snapshot.metronomeEnabled)
            putInt("metronome_count", snapshot.metronomeTargetCount)
        }
    }

    private fun publishSnapshot(
        snapshot: SessionSnapshot,
        transform: (JumpRopeUiState) -> JumpRopeUiState = { it },
    ) {
        syncMetronomeJob(snapshot)
        _uiState.update { transform(it.copy(sessionSnapshot = snapshot)) }
    }

    fun toggleGpuDelegate(useGpu: Boolean) {
        val state = _uiState.value
        if (state.useGpuDelegate == useGpu || state.sessionSnapshot.isInProgress) return
        preferences.edit { putBoolean("gpu", useGpu) }
        _uiState.update { it.copy(useGpuDelegate = useGpu) }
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
        persistTrainingPreferences(snap)
        publishSnapshot(snap)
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
        persistTrainingPreferences(snap)
        publishSnapshot(snap)
        if (snap.metronomeEnabled && !wasEnabled) {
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
                soundPlayer.cancelMetronomeBeats()
                metronomeJob = null
                metronomeSessionId = null
            }
            return
        }

        if (metronomeSessionId == snapshot.sessionId) {
            return
        }

        metronomeJob?.cancel()
        metronomeSessionId = snapshot.sessionId
        val t0 = snapshot.activeStartElapsedMs
        val totalBeats = snapshot.metronomeTargetCount
        val intervalMs = snapshot.metronomeIntervalMs
        val deadlineMs = t0 + snapshot.targetDurationSec * 1000L

        metronomeJob = viewModelScope.launch(Dispatchers.Default) {
            // 开始提示音是第 1 拍，后续木鱼拍在独立后台线程精准对齐训练时钟，避免主线程 UI 抖动影响节拍稳度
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
                if (now < deadlineMs - 30L && now - targetElapsedMs <= minOf(60L, (intervalMs / 2).toLong())) {
                    soundPlayer.playMetronomeBeat(isAccent = ((beatIdx + 1) % 10 == 0))
                }
                beatIdx++
            }
        }
    }

    fun startTrainingSession(recordingFile: File? = null): Boolean {
        val state = _uiState.value
        if (!state.canStartTraining) {
            if (!state.sessionSnapshot.isInProgress) {
                showToast("请等待相机和姿态识别就绪")
            }
            return false
        }
        activeRecordingFile = recordingFile?.let(::privateRecordingFile)
        val snap = sessionController.startCountdown(activeRecordingFile?.absolutePath)
        publishSnapshot(snap)
        return snap.phase == SessionPhase.COUNTDOWN
    }

    fun stopTrainingEarly() {
        discardCountdownRecording()
        publishSnapshot(sessionController.stopEarly())
    }

    private fun interruptTraining(reason: String) {
        discardCountdownRecording()
        publishSnapshot(sessionController.onLifecycleInterrupted(reason))
    }

    private fun discardCountdownRecording() {
        if (_uiState.value.sessionSnapshot.phase != SessionPhase.COUNTDOWN) return
        activeRecordingFile?.let {
            discardedRecordings.add(it)
            sessionController.clearRecordingPath(it.absolutePath)
        }
    }

    fun createNewRecordingFile(): File {
        recordingsDir.mkdirs()
        return File(recordingsDir, "jumprope_${UUID.randomUUID()}.mp4")
    }

    fun onRecordingFinalized(file: File, success: Boolean, keep: Boolean) {
        val local = privateRecordingFile(file) ?: return
        val discarded = discardedRecordings.remove(local)
        if (activeRecordingFile == local) activeRecordingFile = null
        if (success && keep && !discarded && local.isFile && local.length() > 0L) {
            refreshLocalRecordingsList()
            return
        }
        if (keep && !discarded) showToast("本次录像没有保存，训练记录仍会保留")
        sessionController.clearRecordingPath(local.absolutePath)
        queueSessionWrite("清理未保存的录像失败") { dao ->
            dao.clearLocalVideoPath(local.absolutePath)
            if (local.exists() && !local.delete()) throw IllegalStateException("无法清理录像文件")
            refreshLocalRecordingsList()
        }
    }

    fun prepareLiveLandmarker() {
        val state = _uiState.value
        if (!state.hasCameraPermission || state.selectedTab != AppTab.TRAIN) return
        val useGpu = state.useGpuDelegate
        if (requestedGpu == useGpu) return
        requestedGpu = useGpu
        val generation = ++modelGeneration
        publishSnapshot(sessionController.resetPoseTracking()) {
            it.copy(isModelReady = false, modelErrorMessage = null, liveOverlayFrame = null)
        }
        viewModelScope.launch {
            val ready = withContext(engineDispatcher) {
                if (generation != modelGeneration) return@withContext false
                liveLandmarkerHelper?.clearPoseLandmarker()
                val delegateCode = if (useGpu) PoseLandmarkerHelper.DELEGATE_GPU else PoseLandmarkerHelper.DELEGATE_CPU
                val helper = PoseLandmarkerHelper(
                    currentDelegate = delegateCode,
                    runningMode = RunningMode.LIVE_STREAM,
                    context = context,
                    listener = liveListener(generation),
                )
                liveLandmarkerHelper = helper
                !helper.isClosed
            }
            if (generation == modelGeneration && ready && requestedGpu == useGpu) {
                _uiState.update { it.copy(isModelReady = true) }
            }
        }
    }

    fun analyzeCameraFrame(imageProxy: ImageProxy, isFrontCamera: Boolean) {
        val state = _uiState.value
        if (state.selectedTab != AppTab.TRAIN || !state.isCameraReady) {
            imageProxy.close()
            return
        }
        val helper = liveLandmarkerHelper
        if (helper == null || helper.isClosed) {
            imageProxy.close()
            return
        }
        helper.detectLiveStream(
            imageProxy = imageProxy,
            isFrontCamera = isFrontCamera,
            onFrameSubmitted = sessionController::registerSubmittedFrame,
            onFrameSubmissionFailed = sessionController::unregisterSubmittedFrame,
        )
    }

    fun setCameraError(message: String?) {
        if (message != null && _uiState.value.selectedTab == AppTab.TRAIN) {
            interruptTraining("相机不可用")
            markPreviewUnavailable()
        }
        _uiState.update { it.copy(previewErrorMessage = message) }
    }

    private fun releaseLiveLandmarkerAsync() {
        modelGeneration++
        requestedGpu = null
        _uiState.update { it.copy(isModelReady = false, modelErrorMessage = null) }
        cameraAnalyzerExecutor.execute {
            liveLandmarkerHelper?.clearPoseLandmarker()
            liveLandmarkerHelper = null
        }
    }

    // ---------------- 历史记录操作（家长修正、删除、CSV导出、JSON备份与恢复） ----------------

    fun applyManualCorrection(sessionId: String, newCount: Int?) {
        queueSessionWrite("保存次数修正失败") { dao ->
            val clamped = newCount?.coerceIn(0, 50000)
            dao.updateManualCorrection(
                id = sessionId,
                correctedCount = clamped,
                isCorrected = clamped != null,
            )
            showToast(if (clamped != null) "已保存修正次数（同时保留算法原始值）" else "已恢复为算法原始次数")
        }
    }

    fun deleteSession(session: TrainingSessionEntity) {
        queueSessionWrite("删除训练记录失败") { dao ->
            val saved = dao.getSessionById(session.id) ?: return@queueSessionWrite
            val video = saved.localVideoPath?.let { privateRecordingFile(File(it)) }
            dao.deleteSessionById(saved.id)
            if (video != null && video.exists() && !video.delete()) {
                showToast("训练记录已删除，关联录像仍保留在回放页")
            } else {
                if (video != null) {
                    dao.clearLocalVideoPath(video.absolutePath)
                    clearDeletedVideoReplay(video)
                }
                showToast("已删除该条训练记录")
            }
            refreshLocalRecordingsList()
        }
    }

    fun exportCsvToUri(uri: Uri) {
        queueSessionWrite("导出 CSV 失败") { dao ->
            val sessions = dao.getAllSessions().filter { it.completionStatus != SessionCompletionStatus.IN_PROGRESS.code }
            writeExport(uri, BackupExporter.toCsv(sessions))
            showToast("已导出 ${sessions.size} 条记录到 CSV")
        }
    }

    fun exportJsonBackupToUri(uri: Uri) {
        queueSessionWrite("备份 JSON 失败") { dao ->
            val sessions = dao.getAllSessions().filter { it.completionStatus != SessionCompletionStatus.IN_PROGRESS.code }
            writeExport(uri, BackupExporter.toJsonBackup(sessions))
            showToast("已备份 ${sessions.size} 条记录到 JSON")
        }
    }

    fun importJsonBackupFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val parsed = try {
                BackupExporter.readJsonBackup(readBackup(uri))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showToast("恢复备份失败：${error.message?.take(160) ?: "无法识别文件"}")
                return@launch
            }
            queueSessionWrite("恢复备份失败") { dao ->
                val results = dao.insertSessionsIgnoreDuplicate(parsed.sessions)
                val inserted = results.count { it != -1L }
                val duplicates = parsed.sessions.size - inserted
                val invalid = if (parsed.invalidRecordCount > 0) "，无效 ${parsed.invalidRecordCount} 条" else ""
                showToast("恢复完成：新增 $inserted 条，重复 $duplicates 条$invalid")
            }
        }
    }

    private fun writeExport(uri: Uri, text: String) {
        val output = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IllegalStateException("无法写入所选文件")
        output.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    private fun readBackup(uri: Uri): String {
        val source = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取备份文件")
        return source.use { input ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                require(bytes.size() + size <= MAX_BACKUP_BYTES) { "备份文件超过 16 MB" }
                bytes.write(buffer, 0, size)
            }
            bytes.toString(Charsets.UTF_8.name())
        }
    }

    private fun queueSessionWrite(errorMessage: String, write: suspend (TrainingSessionDao) -> Unit) {
        database.enqueueSessionWrite(
            onError = { showToast("$errorMessage：${it.message?.take(160) ?: "请检查可用空间"}") },
            write = write,
        )
    }

    fun toggleStatsTrendRange(show30Days: Boolean) {
        preferences.edit { putBoolean("trend_30_days", show30Days) }
        _uiState.update { it.copy(show30DayTrendInStats = show30Days) }
    }

    // ---------------- 本地视频回放复核 (P0 核心验证工具) ----------------

    fun updateManualTruthCountInput(text: String) {
        _uiState.update { state ->
            state.copy(replayState = state.replayState.copy(manualTruthCountInput = text.filter { it in '0'..'9' }.take(6)))
        }
    }

    private fun privateRecordingFile(file: File): File? = runCatching {
        val directory = recordingsDir.canonicalFile
        val local = File(recordingsDir, file.name).absoluteFile
        local.takeIf {
            file.absoluteFile.parentFile?.canonicalFile == directory &&
                file.canonicalFile == File(directory, file.name) &&
                it.name.startsWith("jumprope_") && it.extension == "mp4"
        }
    }.getOrNull()

    fun refreshLocalRecordingsList() {
        val generation = recordingsRefreshGeneration.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) {
            val recording = activeRecordingFile
            val files = recordingsDir.listFiles()
                ?.mapNotNull(::privateRecordingFile)
                ?.filter { it != recording && it.isFile && it.length() > 0L }
                ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
                .orEmpty()
            _uiState.update { state ->
                if (generation != recordingsRefreshGeneration.get()) state
                else state.copy(replayState = state.replayState.copy(savedLocalRecordings = files))
            }
        }
    }

    fun deleteLocalRecordingFile(file: File) {
        val local = privateRecordingFile(file) ?: return
        queueSessionWrite("删除录像失败") { dao ->
            if (local == activeRecordingFile) throw IllegalStateException("训练录像正在保存")
            if (local.exists() && !local.delete()) throw IllegalStateException("无法移除文件")
            dao.clearLocalVideoPath(local.absolutePath)
            clearDeletedVideoReplay(local)
            refreshLocalRecordingsList()
            showToast("已删除本地录像")
        }
    }

    fun analyzeSessionVideo(session: TrainingSessionEntity) {
        val path = session.localVideoPath
        if (path == null) {
            showToast("这场训练没有本地录像")
            return
        }
        analyzeLocalRecording(File(path))
    }

    fun analyzeLocalRecording(file: File) {
        val local = privateRecordingFile(file)
        if (local == null || !local.isFile || local.length() <= 0L || local == activeRecordingFile) {
            refreshLocalRecordingsList()
            showToast("录像已不存在或尚未保存完成")
            return
        }
        analyzeReplayVideo(recordingUri(local))
    }

    private fun recordingUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    private fun clearDeletedVideoReplay(file: File) {
        viewModelScope.launch {
            if (_uiState.value.replayState.selectedVideoUri != recordingUri(file)) return@launch
            cancelReplayAnalysis()
            _uiState.update { state ->
                state.copy(replayState = ReplayUiState(savedLocalRecordings = state.replayState.savedLocalRecordings))
            }
        }
    }

    fun cancelReplayAnalysis() {
        replayGeneration++
        replayJob?.cancel()
        replayJob = null
        _uiState.update { state ->
            if (!state.replayState.isAnalyzing) state
            else state.copy(replayState = state.replayState.copy(isAnalyzing = false, progressText = "复核已取消"))
        }
    }

    fun analyzeReplayVideo(uri: Uri) {
        selectTab(AppTab.REPLAY)
        cancelReplayAnalysis()
        val generation = replayGeneration
        _uiState.update { state ->
            state.copy(
                selectedTab = AppTab.REPLAY,
                replayState = state.replayState.copy(
                    isAnalyzing = true,
                    progressText = "正在初始化视频回放姿态引擎...",
                    selectedVideoUri = uri,
                    analysisResult = null,
                    currentPlaybackOverlay = null,
                    currentPlaybackCount = 0,
                    currentPlaybackTimeMs = 0L,
                    manualTruthCountInput = "",
                )
            )
        }

        val useGpu = _uiState.value.useGpuDelegate
        replayJob = viewModelScope.launch {
            var errorMessage: String? = null
            val result = withContext(replayDispatcher) {
                val helper = PoseLandmarkerHelper(
                    currentDelegate = if (useGpu) PoseLandmarkerHelper.DELEGATE_GPU else PoseLandmarkerHelper.DELEGATE_CPU,
                    runningMode = RunningMode.VIDEO,
                    context = context,
                    listener = object : PoseLandmarkerHelper.LandmarkerListener {
                        override fun onError(error: String, errorCode: Int) {
                            errorMessage = error
                        }

                        override fun onResults(bundle: PoseLandmarkerHelper.LiveStreamResultBundle) = Unit
                    },
                )
                try {
                    helper.analyzeVideoWithCounter(
                        videoUri = uri,
                        sampleIntervalMs = 33L,
                        isCancelled = { !isActive },
                        onProgress = { curMs, totalMs, curCount ->
                            if (isActive && generation == replayGeneration) {
                                _uiState.update { state ->
                                    if (generation != replayGeneration) state else state.copy(
                                        replayState = state.replayState.copy(
                                            progressText = "正在复核 ${curMs / 1000}s / ${totalMs / 1000}s · 已识别 $curCount 次"
                                        )
                                    )
                                }
                            }
                        }
                    )
                } finally {
                    helper.clearPoseLandmarker()
                }
            }

            if (!isActive || generation != replayGeneration) return@launch

            if (result != null) {
                val firstSnap = result.frameSnapshots.firstOrNull()
                _uiState.update { st ->
                    st.copy(
                        replayState = st.replayState.copy(
                            isAnalyzing = false,
                            progressText = "复核完成，共识别 ${result.totalConfirmedJumps} 次跳跃",
                            analysisResult = result,
                            currentPlaybackOverlay = firstSnap?.let {
                                PoseOverlayFrame(
                                    poses = it.overlayPoses,
                                    imageWidth = result.videoWidth,
                                    imageHeight = result.videoHeight,
                                    primaryPoseIndex = it.selectedPoseIndex,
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
                            progressText = errorMessage ?: "无法分析此视频，请尝试其他文件",
                        )
                    )
                }
            }
        }
    }

    /**
     * 查找当前播放位置之前最近的姿态快照，避免未来的计数提前出现在画面上。
     */
    fun syncReplayOverlayToTimeMs(positionMs: Long) {
        val result = _uiState.value.replayState.analysisResult ?: return
        val snaps = result.frameSnapshots
        if (snaps.isEmpty()) return

        var low = 0
        var high = snaps.lastIndex
        var bestIdx = -1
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
        val snap = snaps.getOrNull(bestIdx)
        val snapshotTime = snap?.videoTimestampMs ?: 0L
        val count = snap?.confirmedCount ?: 0
        val current = _uiState.value.replayState
        if (current.currentPlaybackTimeMs == snapshotTime &&
            current.currentPlaybackCount == count &&
            (current.currentPlaybackOverlay == null) == (snap == null)
        ) {
            return
        }
        _uiState.update { st ->
            st.copy(
                replayState = st.replayState.copy(
                    currentPlaybackOverlay = snap?.let {
                        PoseOverlayFrame(
                            poses = it.overlayPoses,
                            imageWidth = result.videoWidth,
                            imageHeight = result.videoHeight,
                            primaryPoseIndex = it.selectedPoseIndex,
                        )
                    },
                    currentPlaybackCount = count,
                    currentPlaybackTimeMs = snapshotTime,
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
        clockTickerJob?.cancel()
        metronomeJob?.cancel()
        replayJob?.cancel()
        modelGeneration++
        soundPlayer.release()
        replayDispatcher.close()
        cameraAnalyzerExecutor.execute {
            liveLandmarkerHelper?.clearPoseLandmarker()
            liveLandmarkerHelper = null
            engineDispatcher.close()
        }
        super.onCleared()
    }

    companion object {
        private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024

        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return JumpRopeViewModel(application) as T
                }
            }
    }
}
