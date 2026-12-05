package com.xiaoyi.jumprope.ui

import android.media.MediaPlayer
import android.widget.Toast
import android.widget.VideoView
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.xiaoyi.jumprope.counter.PoseQualityType
import com.xiaoyi.jumprope.data.DailyJumpSummary
import com.xiaoyi.jumprope.data.SessionCompletionStatus
import com.xiaoyi.jumprope.data.StatisticsCalculator
import com.xiaoyi.jumprope.data.TrainingMode
import com.xiaoyi.jumprope.data.TrainingSessionEntity
import com.xiaoyi.jumprope.session.SessionPhase
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import kotlin.math.min

private val XiaoyiColorScheme = lightColorScheme(
    primary = Color(0xFF0D652D),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFC8E6C9),
    onPrimaryContainer = Color(0xFF073B1A),
    secondary = Color(0xFF1565C0),
    onSecondary = Color.White,
    tertiary = Color(0xFFE65100),
    surface = Color(0xFFF9FBF9),
    onSurface = Color(0xFF1A1C19),
)

@Composable
fun XiaoyiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = XiaoyiColorScheme,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JumpRopeAppScreen(
    uiState: JumpRopeUiState,
    analyzerExecutor: ExecutorService,
    onSelectTab: (AppTab) -> Unit,
    onRequestCameraPermission: () -> Unit,
    onOpenCameraSettings: () -> Unit,
    onFlipCamera: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleRecordVideo: (Boolean) -> Unit,
    onSetRecordingActive: (Boolean) -> Unit,
    onToggleGpuDelegate: (Boolean) -> Unit,
    onConfigureTraining: (TrainingMode, Int, Int) -> Unit,
    onConfigureMetronome: (Boolean, Int) -> Unit,
    onStartTraining: (File?) -> Boolean,
    onStopTrainingEarly: () -> Unit,
    onCreateRecordingFile: () -> File,
    onCameraFrame: (ImageProxy, Boolean) -> Unit,
    onCameraError: (String?) -> Unit,
    onCameraReadyChanged: (Boolean) -> Unit,
    onRetryCamera: () -> Unit,
    onRecordingFinalized: (File, Boolean, Boolean) -> Unit,
    onApplyManualCorrection: (String, Int?) -> Unit,
    onDeleteSession: (TrainingSessionEntity) -> Unit,
    onExportCsvClick: () -> Unit,
    onExportJsonClick: () -> Unit,
    onImportJsonClick: () -> Unit,
    onToggleStatsTrendRange: (Boolean) -> Unit,
    onPickReplayVideoClick: () -> Unit,
    onAnalyzeLocalRecording: (File) -> Unit,
    onAnalyzeSessionVideo: (TrainingSessionEntity) -> Unit,
    onCancelReplayAnalysis: () -> Unit,
    onDeleteLocalRecording: (File) -> Unit,
    onUpdateManualTruthInput: (String) -> Unit,
    onSyncReplayTimeMs: (Long) -> Unit,
    onClearToast: () -> Unit,
) {
    val context = LocalContext.current
    var showSettingsSheet by rememberSaveable { mutableStateOf(false) }
    var leaveTrainingFor by remember { mutableStateOf<AppTab?>(null) }

    LaunchedEffect(uiState.toastMessage) {
        uiState.toastMessage?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            onClearToast()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "小依跳绳",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "纯本地离线 · Pose Lite (${if (uiState.useGpuDelegate) "GPU" else "CPU"})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    TextButton(onClick = onToggleMute) {
                        Text(if (uiState.isMuted) "🔇 静音" else "🔊 提示音")
                    }
                    TextButton(onClick = { showSettingsSheet = true }) {
                        Text("⚙️ 设置")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = uiState.selectedTab == tab,
                        onClick = {
                            val phase = uiState.sessionSnapshot.phase
                            if (uiState.selectedTab == AppTab.TRAIN && tab != AppTab.TRAIN &&
                                (phase == SessionPhase.COUNTDOWN || phase == SessionPhase.ACTIVE)
                            ) {
                                leaveTrainingFor = tab
                            } else {
                                onSelectTab(tab)
                            }
                        },
                        icon = {
                            val emoji = when (tab) {
                                AppTab.TRAIN -> "🏃"
                                AppTab.HISTORY -> "📋"
                                AppTab.STATS -> "📊"
                                AppTab.REPLAY -> "🎬"
                            }
                            Text(emoji, fontSize = 18.sp)
                        },
                        label = {
                            Text(
                                text = tab.title,
                                fontWeight = if (uiState.selectedTab == tab) FontWeight.Bold else FontWeight.Normal,
                            )
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (uiState.selectedTab) {
                AppTab.TRAIN -> TrainingPane(
                    uiState = uiState,
                    analyzerExecutor = analyzerExecutor,
                    onRequestCameraPermission = onRequestCameraPermission,
                    onOpenCameraSettings = onOpenCameraSettings,
                    onFlipCamera = onFlipCamera,
                    onConfigureTraining = onConfigureTraining,
                    onConfigureMetronome = onConfigureMetronome,
                    onStartTraining = onStartTraining,
                    onStopTrainingEarly = onStopTrainingEarly,
                    onCreateRecordingFile = onCreateRecordingFile,
                    onSetRecordingActive = onSetRecordingActive,
                    onCameraFrame = onCameraFrame,
                    onCameraError = onCameraError,
                    onCameraReadyChanged = onCameraReadyChanged,
                    onRetryCamera = onRetryCamera,
                    onRecordingFinalized = onRecordingFinalized,
                )

                AppTab.HISTORY -> HistoryPane(
                    sessions = uiState.historySessions,
                    onApplyManualCorrection = onApplyManualCorrection,
                    onDeleteSession = onDeleteSession,
                    onExportCsvClick = onExportCsvClick,
                    onExportJsonClick = onExportJsonClick,
                    onImportJsonClick = onImportJsonClick,
                    availableRecordings = uiState.replayState.savedLocalRecordings,
                    onReplayLocalVideo = onAnalyzeSessionVideo,
                )

                AppTab.STATS -> StatisticsPane(
                    summary = uiState.statsSummary,
                    show30DayTrend = uiState.show30DayTrendInStats,
                    onToggleTrendRange = onToggleStatsTrendRange,
                )

                AppTab.REPLAY -> ReplayVerificationPane(
                    replayState = uiState.replayState,
                    onPickVideoClick = onPickReplayVideoClick,
                    onCancelAnalysis = onCancelReplayAnalysis,
                    onSelectSavedRecording = onAnalyzeLocalRecording,
                    onDeleteSavedRecording = onDeleteLocalRecording,
                    onUpdateManualTruthInput = onUpdateManualTruthInput,
                    onSyncReplayTimeMs = onSyncReplayTimeMs,
                )
            }
        }
    }

    leaveTrainingFor?.let { tab ->
        val isCountdown = uiState.sessionSnapshot.phase == SessionPhase.COUNTDOWN
        AlertDialog(
            onDismissRequest = { leaveTrainingFor = null },
            title = { Text(if (isCountdown) "取消倒数并离开？" else "中断本场训练？") },
            text = { if (!isCountdown) Text("已确认的次数会保存为一条中断记录。") },
            confirmButton = {
                TextButton(onClick = {
                    leaveTrainingFor = null
                    onSelectTab(tab)
                }) { Text("离开训练") }
            },
            dismissButton = {
                TextButton(onClick = { leaveTrainingFor = null }) { Text("留在训练") }
            },
        )
    }

    if (showSettingsSheet) {
        ModalBottomSheet(onDismissRequest = { showSettingsSheet = false }) {
            SettingsSheet(
                uiState = uiState,
                onToggleRecordVideo = onToggleRecordVideo,
                onToggleGpuDelegate = onToggleGpuDelegate,
                onToggleMute = onToggleMute,
                onDismiss = { showSettingsSheet = false },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun TrainingPane(
    uiState: JumpRopeUiState,
    analyzerExecutor: ExecutorService,
    onRequestCameraPermission: () -> Unit,
    onOpenCameraSettings: () -> Unit,
    onFlipCamera: () -> Unit,
    onConfigureTraining: (TrainingMode, Int, Int) -> Unit,
    onConfigureMetronome: (Boolean, Int) -> Unit,
    onStartTraining: (File?) -> Boolean,
    onStopTrainingEarly: () -> Unit,
    onCreateRecordingFile: () -> File,
    onSetRecordingActive: (Boolean) -> Unit,
    onCameraFrame: (ImageProxy, Boolean) -> Unit,
    onCameraError: (String?) -> Unit,
    onCameraReadyChanged: (Boolean) -> Unit,
    onRetryCamera: () -> Unit,
    onRecordingFinalized: (File, Boolean, Boolean) -> Unit,
) {
    val snap = uiState.sessionSnapshot
    val isRunning = snap.phase == SessionPhase.COUNTDOWN ||
        snap.phase == SessionPhase.ACTIVE ||
        snap.phase == SessionPhase.DRAINING_IN_FLIGHT

    var showCustomDurationDialog by rememberSaveable { mutableStateOf(false) }
    var showCustomCountDialog by rememberSaveable { mutableStateOf(false) }
    var showCustomMetronomeCountDialog by rememberSaveable { mutableStateOf(false) }
    var pendingRecordingFile by remember { mutableStateOf<File?>(null) }
    var changeTraining by rememberSaveable { mutableStateOf(false) }
    var canRecord by remember { mutableStateOf(false) }
    var cameraRetry by remember { mutableStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. 相机实时画面 + 骨架叠加 + 超大跳绳计数 HUD
        Surface(
            color = Color.Black,
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp)),
        ) {
            if (!uiState.hasCameraPermission) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "需要相机权限以进行本地跳绳自动计数",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "所有画面均在手机本地实时计算，默认不保存录像、绝不联网上传。",
                        color = Color(0xFFB0BEC5),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Button(onClick = onRequestCameraPermission) {
                        Text("授予相机权限")
                    }
                    TextButton(onClick = onOpenCameraSettings) { Text("打开系统权限设置") }
                }
            } else {
                Box(modifier = Modifier.fillMaxSize()) {
                    CameraPreviewWithVideoAndAnalyzer(
                        isFrontCamera = uiState.isFrontCamera,
                        enableVideo = uiState.recordSessionVideo,
                        retry = cameraRetry,
                        shouldRecordVideo = uiState.recordSessionVideo && isRunning,
                        recordingTargetFile = pendingRecordingFile,
                        analyzerExecutor = analyzerExecutor,
                        onFrame = onCameraFrame,
                        onRecordingStateChange = onSetRecordingActive,
                        onRecordingFinalized = onRecordingFinalized,
                        onPreviewReady = onCameraReadyChanged,
                        onVideoAvailable = { canRecord = it },
                        onCameraError = onCameraError,
                    )

                    uiState.liveOverlayFrame?.let { frame ->
                        PoseOverlayCanvas(
                            frame = frame,
                            fillsCanvas = false,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    // 顶部：站位引导 + 识别缺口状态 + 前后镜头切换
                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val qualityColor = when (snap.qualityStatus.type) {
                                PoseQualityType.GOOD,
                                PoseQualityType.UPPER_BODY_ONLY,
                                PoseQualityType.ANKLES_OUT_OF_VIEW -> Color(0xFF1B5E20)
                                PoseQualityType.BENDING_OR_CROUCHING -> Color(0xFFE65100)
                                else -> Color(0xFFB71C1C)
                            }
                            Surface(
                                color = qualityColor.copy(alpha = 0.88f),
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.weight(1f, fill = false),
                            ) {
                                Text(
                                    text = if (uiState.isCameraReady) snap.qualityStatus.guidanceMessage else "正在准备相机识别",
                                    color = Color.White,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                )
                            }

                            if (!isRunning) {
                                FilledTonalButton(onClick = onFlipCamera) {
                                    Text(if (uiState.isFrontCamera) "🔄 前置" else "🔄 后置")
                                }
                            }
                        }

                        if (snap.hasTrackingGap) {
                            Surface(
                                color = Color(0xFFD32F2F).copy(alpha = 0.90f),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    text = "本场出现识别缺口，成绩不参与个人最好成绩比较。",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                )
                            }
                        }

                        if (uiState.recordSessionVideo && uiState.isCameraReady && !canRecord) {
                            Text(
                                "当前镜头组合无法同时录像，仍可正常计数。",
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.background(Color.Black.copy(alpha = 0.75f)).padding(6.dp),
                            )
                        }

                        if (uiState.isRecordingVideoActive) {
                            Surface(
                                color = Color(0xFFC62828).copy(alpha = 0.90f),
                                shape = RoundedCornerShape(50),
                            ) {
                                Text(
                                    text = "● 正在保存本地复核录像",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }

                        uiState.cameraErrorMessage?.let { errMsg ->
                            Surface(
                                color = Color(0xFFB71C1C).copy(alpha = 0.92f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = errMsg,
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                            if (!isRunning) {
                                FilledTonalButton(onClick = {
                                    onRetryCamera()
                                    cameraRetry++
                                }) { Text("重试相机") }
                            }
                        }
                    }

                    // 中心：倒数 3、2、1 超大数字提示
                    if (snap.phase == SessionPhase.COUNTDOWN) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "准备起跳",
                                    color = Color.White,
                                    fontSize = 28.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "${snap.countdownRemainingSec}",
                                    color = Color(0xFFFFEA00),
                                    fontSize = 140.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }

                    // 底部大数字 HUD（几米外清晰可见）
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.25f)),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(12.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            // 结束或中断状态横幅
                            snap.statusBannerMessage?.let { banner ->
                                Surface(
                                    color = when (snap.completionStatus) {
                                        SessionCompletionStatus.COMPLETED -> Color(0xFF2E7D32)
                                        SessionCompletionStatus.EARLY_STOP -> Color(0xFFEF6C00)
                                        SessionCompletionStatus.INTERRUPTED -> Color(0xFFC62828)
                                        else -> Color(0xFF37474F)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 6.dp),
                                ) {
                                    Text(
                                        text = banner,
                                        color = Color.White,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }

                            // 超大跳绳次数（108.sp，几米外清晰可读）
                            val countText = snap.confirmedCount.toString()
                            Text(
                                text = countText,
                                color = Color(0xFFFFEA00),
                                fontSize = (388f / countText.length).coerceAtMost(108f).sp,
                                lineHeight = 110.sp,
                                maxLines = 1,
                                fontWeight = FontWeight.ExtraBold,
                                fontFamily = FontFamily.Monospace,
                            )

                            // 计时 / 耗时大字体显示
                            val timeLabel = when (snap.mode) {
                                TrainingMode.TIMED -> {
                                    val remSec = snap.remainingDurationMs / 1000L
                                    val tenths = (snap.remainingDurationMs % 1000L) / 100L
                                    "剩余 ${String.format(Locale.US, "%02d:%02d.%d", remSec / 60, remSec % 60, tenths)}  (目标 ${snap.targetDurationSec}秒)"
                                }
                                TrainingMode.TARGET_COUNT -> {
                                    val elSec = snap.elapsedDurationMs / 1000L
                                    val tenths = (snap.elapsedDurationMs % 1000L) / 100L
                                    "用时 ${String.format(Locale.US, "%02d:%02d.%d", elSec / 60, elSec % 60, tenths)}  (目标 ${snap.targetCount}次)"
                                }
                            }
                            Text(
                                text = timeLabel,
                                color = Color.White,
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )

                            if (isRunning && snap.mode == TrainingMode.TIMED && snap.metronomeEnabled) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "🥁 节拍器 ${snap.metronomeBpm} 拍/分（${snap.targetDurationSec}秒目标 ${snap.metronomeTargetCount} 次）",
                                    color = Color(0xFF80D8FF),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${snap.mode.displayName} · " + when (snap.mode) {
                    TrainingMode.TIMED -> "${snap.targetDurationSec} 秒"
                    TrainingMode.TARGET_COUNT -> "${snap.targetCount} 次"
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            TextButton(
                enabled = !isRunning,
                onClick = { changeTraining = true },
            ) { Text("调整目标") }
        }
        if (isRunning) {
            Button(
                onClick = onStopTrainingEarly,
                enabled = snap.phase != SessionPhase.DRAINING_IN_FLIGHT,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    when (snap.phase) {
                        SessionPhase.COUNTDOWN -> "取消倒数"
                        SessionPhase.DRAINING_IN_FLIGHT -> "正在结算…"
                        else -> "提前结束并保存本场"
                    },
                    fontSize = 18.sp,
                )
            }
        } else {
            Button(
                onClick = {
                    val file = if (uiState.recordSessionVideo && canRecord) onCreateRecordingFile() else null
                    if (onStartTraining(file)) pendingRecordingFile = file
                },
                enabled = uiState.canStartTraining && !uiState.isRecordingVideoActive,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    when {
                        !uiState.hasCameraPermission -> "请先授予相机权限"
                        uiState.isRecordingVideoActive -> "正在保存录像…"
                        !uiState.isCameraReady -> "等待相机识别"
                        !uiState.canStartTraining -> "请站稳并露出双肩"
                        else -> "开始跳绳（倒数 3 秒）"
                    },
                    fontSize = 18.sp,
                )
            }
        }
    }

    if (changeTraining) {
        ModalBottomSheet(onDismissRequest = { changeTraining = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("训练目标", style = MaterialTheme.typography.titleLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TrainingMode.entries.forEach { modeItem ->
                        val selected = snap.mode == modeItem
                        FilterChip(
                            selected = selected,
                            onClick = {
                                onConfigureTraining(
                                    modeItem,
                                    snap.targetDurationSec,
                                    snap.targetCount,
                                )
                            },
                            label = {
                                Text(
                                    text = modeItem.displayName,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                if (snap.mode == TrainingMode.TIMED) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(30, 60, 120).forEach { sec ->
                            FilterChip(
                                selected = snap.targetDurationSec == sec,
                                onClick = { onConfigureTraining(TrainingMode.TIMED, sec, snap.targetCount) },
                                label = { Text("${sec}秒") },
                            )
                        }
                        val isCustom = snap.targetDurationSec !in listOf(30, 60, 120)
                        FilterChip(
                            selected = isCustom,
                            onClick = { showCustomDurationDialog = true },
                            label = {
                                Text(if (isCustom) "自定义(${snap.targetDurationSec}秒)" else "自定义时长")
                            },
                        )
                    }

                    // 计时跳专属：可选节拍器（按「时长 + 目标次数」自动计算拍频并播放木鱼节律音）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "🥁 节拍器（木鱼节律音）",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (snap.metronomeEnabled) {
                                val intervalSec = String.format(Locale.US, "%.2f", snap.metronomeIntervalMs / 1000.0)
                                Text(
                                    text = "${snap.targetDurationSec}秒跳${snap.metronomeTargetCount}次 · ${snap.metronomeBpm} 拍/分（每 ${intervalSec}s 一拍）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        Switch(
                            checked = snap.metronomeEnabled,
                            modifier = Modifier.semantics { contentDescription = "木鱼节拍器" },
                            onCheckedChange = { enabled ->
                                onConfigureMetronome(enabled, snap.metronomeTargetCount)
                            },
                        )
                    }

                    if (snap.metronomeEnabled) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            listOf(60, 100, 150, 200).filter { it <= snap.maxMetronomeTargetCount }.forEach { target ->
                                FilterChip(
                                    selected = snap.metronomeTargetCount == target,
                                    onClick = { onConfigureMetronome(true, target) },
                                    label = { Text("目标${target}次") },
                                )
                            }
                            val isCustomMetro = snap.metronomeTargetCount !in listOf(60, 100, 150, 200)
                            FilterChip(
                                selected = isCustomMetro,
                                onClick = { showCustomMetronomeCountDialog = true },
                                label = {
                                    Text(if (isCustomMetro) "自定义(${snap.metronomeTargetCount}次)" else "自定义目标")
                                },
                            )
                        }
                    }
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(50, 100, 300, 500).forEach { count ->
                            FilterChip(
                                selected = snap.targetCount == count,
                                onClick = { onConfigureTraining(TrainingMode.TARGET_COUNT, snap.targetDurationSec, count) },
                                label = { Text("${count}次") },
                            )
                        }
                        val isCustom = snap.targetCount !in listOf(50, 100, 300, 500)
                        FilterChip(
                            selected = isCustom,
                            onClick = { showCustomCountDialog = true },
                            label = {
                                Text(if (isCustom) "自定义(${snap.targetCount}次)" else "自定义次数")
                            },
                        )
                    }
                }

                Button(onClick = { changeTraining = false }, modifier = Modifier.fillMaxWidth()) {
                    Text("完成")
                }
            }
        }
    }

    if (showCustomDurationDialog) {
        NumberInputDialog(
            title = "设置自定义计时时长（秒）",
            initialValue = snap.targetDurationSec.toString(),
            allowedRange = 5..7200,
            unit = "秒",
            onConfirm = { sec ->
                onConfigureTraining(TrainingMode.TIMED, sec, snap.targetCount)
                showCustomDurationDialog = false
            },
            onDismiss = { showCustomDurationDialog = false },
        )
    }

    if (showCustomCountDialog) {
        NumberInputDialog(
            title = "设置自定义目标次数",
            initialValue = snap.targetCount.toString(),
            allowedRange = 1..20000,
            unit = "次",
            onConfirm = { cnt ->
                onConfigureTraining(TrainingMode.TARGET_COUNT, snap.targetDurationSec, cnt)
                showCustomCountDialog = false
            },
            onDismiss = { showCustomCountDialog = false },
        )
    }

    if (showCustomMetronomeCountDialog) {
        NumberInputDialog(
            title = "设置 ${snap.targetDurationSec} 秒内的节拍目标次数",
            initialValue = snap.metronomeTargetCount.toString(),
            allowedRange = 10..snap.maxMetronomeTargetCount,
            unit = "次",
            onConfirm = { cnt ->
                onConfigureMetronome(true, cnt)
                showCustomMetronomeCountDialog = false
            },
            onDismiss = { showCustomMetronomeCountDialog = false },
        )
    }
}

@Composable
private fun PoseOverlayCanvas(
    frame: PoseOverlayFrame,
    modifier: Modifier = Modifier,
    fillsCanvas: Boolean = false,
) {
    val connectionColor = Color(0xFF00E5FF)
    val pointColor = Color(0xFFFFEA00)
    val outlineColor = Color.Black

    Canvas(modifier = modifier) {
        val imgW = frame.imageWidth.toFloat().coerceAtLeast(1f)
        val imgH = frame.imageHeight.toFloat().coerceAtLeast(1f)
        val scale = min(size.width / imgW, size.height / imgH)
        val scaleX = if (fillsCanvas) size.width / imgW else scale
        val scaleY = if (fillsCanvas) size.height / imgH else scale
        val offsetX = (size.width - imgW * scaleX) / 2f
        val offsetY = (size.height - imgH * scaleY) / 2f
        val strokePx = 3.dp.toPx()
        val pointRadiusPx = 4.5.dp.toPx()
        val outlineRadiusPx = 6.dp.toPx()

        frame.poses.forEachIndexed { index, points ->
            val isPrimary = index == frame.primaryPoseIndex
            val lineCol = if (isPrimary) connectionColor else Color.White.copy(alpha = 0.25f)
            val dotCol = if (isPrimary) pointColor else Color.White.copy(alpha = 0.35f)
            val lineW = if (isPrimary) strokePx else strokePx * 0.55f
            val ptR = if (isPrimary) pointRadiusPx else pointRadiusPx * 0.6f

            for (connection in PoseLandmarker.POSE_LANDMARKS) {
                val startPt = points.getOrNull(connection.start()) ?: continue
                val endPt = points.getOrNull(connection.end()) ?: continue
                if (!startPt.first.isFinite() || !startPt.second.isFinite() ||
                    !endPt.first.isFinite() || !endPt.second.isFinite()
                ) continue
                drawLine(
                    color = lineCol,
                    start = Offset(offsetX + startPt.first * scaleX, offsetY + startPt.second * scaleY),
                    end = Offset(offsetX + endPt.first * scaleX, offsetY + endPt.second * scaleY),
                    strokeWidth = lineW,
                    cap = StrokeCap.Round,
                )
            }
            for ((px, py) in points) {
                if (!px.isFinite() || !py.isFinite()) continue
                val center = Offset(offsetX + px * scaleX, offsetY + py * scaleY)
                if (isPrimary) {
                    drawCircle(color = outlineColor, radius = outlineRadiusPx, center = center)
                }
                drawCircle(color = dotCol, radius = ptR, center = center)
            }
        }
    }
}

@Composable
private fun HistoryPane(
    sessions: List<TrainingSessionEntity>,
    onApplyManualCorrection: (String, Int?) -> Unit,
    onDeleteSession: (TrainingSessionEntity) -> Unit,
    onExportCsvClick: () -> Unit,
    onExportJsonClick: () -> Unit,
    onImportJsonClick: () -> Unit,
    availableRecordings: List<File>,
    onReplayLocalVideo: (TrainingSessionEntity) -> Unit,
) {
    var editingSession by remember { mutableStateOf<TrainingSessionEntity?>(null) }
    var inspectingEventsSession by remember { mutableStateOf<TrainingSessionEntity?>(null) }
    var deletingSession by remember { mutableStateOf<TrainingSessionEntity?>(null) }
    val availablePaths = remember(availableRecordings) {
        availableRecordings.mapTo(mutableSetOf()) { it.absolutePath }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onExportCsvClick,
                modifier = Modifier.weight(1f),
            ) {
                Text("导出 CSV")
            }
            OutlinedButton(
                onClick = onExportJsonClick,
                modifier = Modifier.weight(1f),
            ) {
                Text("备份 JSON")
            }
            OutlinedButton(
                onClick = onImportJsonClick,
                modifier = Modifier.weight(1f),
            ) {
                Text("恢复备份")
            }
        }

        if (sessions.isEmpty()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(24.dp),
                    ) {
                        Text(
                            text = "暂无训练记录",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "空库不预置任何演示数据。完成一场跳绳后，真实记录会自动保存在手机本地。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(sessions, key = { it.id }) { session ->
                    HistorySessionCard(
                        session = session,
                        onEditClick = { editingSession = session },
                        onInspectEventsClick = { inspectingEventsSession = session },
                        onDeleteClick = { deletingSession = session },
                        canReplayVideo = session.localVideoPath?.let { it in availablePaths } == true,
                        onReplayVideoClick = { onReplayLocalVideo(session) },
                    )
                }
            }
        }
    }

    editingSession?.let { target ->
        ManualCorrectionDialog(
            session = target,
            onSaveCorrection = { newCount ->
                onApplyManualCorrection(target.id, newCount)
                editingSession = null
            },
            onRestoreOriginal = {
                onApplyManualCorrection(target.id, null)
                editingSession = null
            },
            onDismiss = { editingSession = null },
        )
    }

    inspectingEventsSession?.let { target ->
        JumpEventsDetailDialog(
            session = target,
            onDismiss = { inspectingEventsSession = null },
        )
    }

    deletingSession?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingSession = null },
            title = { Text("确认删除记录？") },
            text = { Text("将删除 ${target.localDate} (${target.targetLabel}) 的记录（计入次数 ${target.finalCount} 次）。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteSession(target)
                        deletingSession = null
                    }
                ) {
                    Text("删除", color = Color(0xFFC62828))
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingSession = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistorySessionCard(
    session: TrainingSessionEntity,
    onEditClick: () -> Unit,
    onInspectEventsClick: () -> Unit,
    onDeleteClick: () -> Unit,
    canReplayVideo: Boolean,
    onReplayVideoClick: () -> Unit,
) {
    val timeFormat = remember(session.timeZoneId) {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).apply {
            timeZone = java.util.TimeZone.getTimeZone(session.timeZoneId)
        }
    }
    val status = SessionCompletionStatus.fromCode(session.completionStatus)
    val statusColor = when (status) {
        SessionCompletionStatus.COMPLETED -> Color(0xFF2E7D32)
        SessionCompletionStatus.EARLY_STOP -> Color(0xFFEF6C00)
        SessionCompletionStatus.INTERRUPTED -> Color(0xFFC62828)
        SessionCompletionStatus.IN_PROGRESS -> Color(0xFF1565C0)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = session.targetLabel,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = timeFormat.format(Date(session.startTimeEpochMs)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "${session.finalCount} 次",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "耗时 ${StatisticsCalculator.formatDurationMs(session.totalDurationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                StatusTag(text = status.displayName, bgColor = statusColor)

                if (session.hasTrackingGap) {
                    StatusTag(text = "含识别缺口（不计入PB）", bgColor = Color(0xFFB71C1C))
                } else {
                    StatusTag(text = "无识别缺口", bgColor = Color(0xFF00695C))
                }

                if (session.isManuallyCorrected && session.correctedCount != null) {
                    StatusTag(
                        text = "已修正（算法原始 ${session.algorithmRawCount} 次）",
                        bgColor = Color(0xFF6A1B9A),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onInspectEventsClick) {
                    Text("逐跳时刻")
                }
                if (canReplayVideo) {
                    TextButton(onClick = onReplayVideoClick) {
                        Text("回放录像")
                    }
                }
                TextButton(onClick = onEditClick) {
                    Text("家长改数")
                }
                TextButton(onClick = onDeleteClick) {
                    Text("删除", color = Color(0xFFC62828))
                }
            }
        }
    }
}

@Composable
private fun StatusTag(text: String, bgColor: Color) {
    Surface(
        color = bgColor.copy(alpha = 0.14f),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, bgColor.copy(alpha = 0.5f)),
    ) {
        Text(
            text = text,
            color = bgColor,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun StatisticsPane(
    summary: com.xiaoyi.jumprope.data.TrainingStatisticsSummary,
    show30DayTrend: Boolean,
    onToggleTrendRange: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 今日与周/月核心指标卡片
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MetricSummaryCard(
                title = "今日总数",
                mainValue = "${summary.todayTotalJumps} 次",
                subValue = "今日训练 ${summary.todaySessionCount} 场",
                modifier = Modifier.weight(1f),
            )
            MetricSummaryCard(
                title = "近 7 天累计",
                mainValue = "${summary.weekTotalJumps} 次",
                subValue = "共 ${summary.weekSessionCount} 场",
                modifier = Modifier.weight(1f),
            )
            MetricSummaryCard(
                title = "近 30 天累计",
                mainValue = "${summary.monthTotalJumps} 次",
                subValue = "共 ${summary.monthSessionCount} 场",
                modifier = Modifier.weight(1f),
            )
        }

        // 2. 周/月趋势图
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (show30DayTrend) "近 30 天每日趋势" else "近 7 天每日趋势",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = !show30DayTrend,
                            onClick = { onToggleTrendRange(false) },
                            label = { Text("7天") },
                        )
                        FilterChip(
                            selected = show30DayTrend,
                            onClick = { onToggleTrendRange(true) },
                            label = { Text("30天") },
                        )
                    }
                }

                val trendList = if (show30DayTrend) summary.last30DaysTrend else summary.last7DaysTrend
                DailyTrendBarChart(items = trendList)
            }
        }

        // 3. 个人最好成绩 (PB) 榜
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "🏆 个人最好成绩 (PB)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "口径说明：仅在相同模式和相同目标的「完整完成、无识别缺口、未家长改数」记录中独立比较。30秒、60秒和500次成绩绝不混排。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()

                if (summary.personalBests.isEmpty()) {
                    Text(
                        text = "暂无符合条件（完整、无识别缺口、未手动修正）的最好成绩记录。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                } else {
                    summary.personalBests.forEach { pb ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column {
                                Text(
                                    text = pb.targetLabel,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "达成日期: ${pb.date}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = pb.bestValueText,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricSummaryCard(
    title: String,
    mainValue: String,
    subValue: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = mainValue,
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                text = subValue,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun DailyTrendBarChart(items: List<DailyJumpSummary>) {
    val maxJumps = (items.maxOfOrNull { it.totalJumps } ?: 0L).coerceAtLeast(10L)
    val isCompact = items.size > 10

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(148.dp)
            .padding(top = 8.dp),
        horizontalArrangement = if (isCompact) Arrangement.spacedBy(2.dp) else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.Bottom,
    ) {
        items.forEachIndexed { index, day ->
            val ratio = (day.totalJumps.toFloat() / maxJumps.toFloat()).coerceIn(0.04f, 1f)
            val showDateLabel = !isCompact || index == 0 || index == items.lastIndex || index % 6 == 0
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
                modifier = Modifier
                    .fillMaxHeight()
                    .then(if (isCompact) Modifier.weight(1f) else Modifier),
            ) {
                if (!isCompact) {
                    Text(
                        text = if (day.totalJumps > 0) "${day.totalJumps}" else "",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                Box(
                    modifier = Modifier
                        .then(if (isCompact) Modifier.fillMaxWidth(0.75f) else Modifier.width(18.dp))
                        .fillMaxHeight(ratio * (if (isCompact) 0.80f else 0.72f))
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                        .background(
                            if (day.totalJumps > 0) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                        )
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (showDateLabel) day.shortLabel.takeLast(2) else "",
                    fontSize = 9.sp,
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ReplayVerificationPane(
    replayState: ReplayUiState,
    onPickVideoClick: () -> Unit,
    onCancelAnalysis: () -> Unit,
    onSelectSavedRecording: (File) -> Unit,
    onDeleteSavedRecording: (File) -> Unit,
    onUpdateManualTruthInput: (String) -> Unit,
    onSyncReplayTimeMs: (Long) -> Unit,
) {
    val result = replayState.analysisResult
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
    var playbackPlayer by remember(result?.videoUri) { mutableStateOf<MediaPlayer?>(null) }
    var isVideoPlaying by remember(result?.videoUri) { mutableStateOf(false) }
    var playbackReady by remember(result?.videoUri) { mutableStateOf(false) }
    var playbackError by remember(result?.videoUri) { mutableStateOf(false) }
    var pendingSeekMs by remember(result?.videoUri) { mutableStateOf<Float?>(null) }
    var recordingToDelete by remember { mutableStateOf<File?>(null) }
    var showAllRecordings by rememberSaveable { mutableStateOf(false) }
    var eventsPage by remember(result?.videoUri) { mutableStateOf(0) }
    val eventsPerPage = 30

    fun seekTo(positionMs: Long) {
        val player = playbackPlayer ?: return
        runCatching { player.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST) }
            .onFailure { videoViewRef?.seekTo(positionMs.toInt()) }
    }

    // 按 VideoView 真实播放进度（33ms 轮询）锁定同步骨架与实时计数，消除异步漂移
    LaunchedEffect(result?.videoUri, videoViewRef, playbackReady) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (result == null || !playbackReady) return@LaunchedEffect
        while (true) {
            runCatching {
                val posMs = vv.currentPosition.toLong().coerceAtLeast(0L)
                onSyncReplayTimeMs(posMs)
                isVideoPlaying = vv.isPlaying
            }
            delay(33L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "🎬 本地视频回放与逐跳事件复核",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "选择不超过 3 分钟的短片。在手机上估算每跳的起落时刻，复核结果独立于训练成绩。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onPickVideoClick,
                    enabled = !replayState.isAnalyzing,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("选择手机本地视频进行复核")
                }

                if (replayState.progressText.isNotEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (replayState.isAnalyzing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        Text(
                            text = replayState.progressText,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (replayState.isAnalyzing) {
                            TextButton(onClick = onCancelAnalysis) { Text("取消分析") }
                        }
                    }
                }
            }
        }

        // 应用内已保存的本地复核录像列表
        if (replayState.savedLocalRecordings.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "应用私有目录已保存录像 (${replayState.savedLocalRecordings.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    val recordings = replayState.savedLocalRecordings
                    val visibleRecordings = if (showAllRecordings) recordings else recordings.take(5)
                    visibleRecordings.forEach { file ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { onSelectSavedRecording(file) },
                                enabled = !replayState.isAnalyzing,
                            ) {
                                Text("复核")
                            }
                            TextButton(onClick = { recordingToDelete = file }, enabled = !replayState.isAnalyzing) {
                                Text("删除", color = Color(0xFFC62828))
                            }
                        }
                    }
                    if (recordings.size > 5) {
                        TextButton(onClick = { showAllRecordings = !showAllRecordings }) {
                            Text(if (showAllRecordings) "收起录像" else "查看全部录像")
                        }
                    }
                }
            }
        }

        if (result != null) {
            if (result.hasTrackingGap) {
                Text(
                    text = "片段中有画面读取失败或识别中断，建议核对这些时段。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // 视频回放 + 骨架叠加画面
            Surface(
                color = Color.Black,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(18.dp)),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                tag = result.videoUri
                                setVideoURI(result.videoUri)
                                setOnPreparedListener { mp ->
                                    mp.setVolume(0f, 0f)
                                    playbackPlayer = mp
                                    playbackReady = true
                                }
                                setOnErrorListener { _, _, _ ->
                                    playbackPlayer = null
                                    playbackReady = false
                                    playbackError = true
                                    true
                                }
                                setOnCompletionListener {
                                    isVideoPlaying = false
                                    onSyncReplayTimeMs(result.videoDurationMs)
                                }
                                videoViewRef = this
                            }
                        },
                        update = { view ->
                            videoViewRef = view
                            if (view.tag != result.videoUri) {
                                view.tag = result.videoUri
                                view.setVideoURI(result.videoUri)
                            }
                        },
                        onRelease = { view ->
                            view.stopPlayback()
                            if (videoViewRef === view) {
                                playbackPlayer = null
                                videoViewRef = null
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    replayState.currentPlaybackOverlay?.let { overlay ->
                        PoseOverlayCanvas(
                            frame = overlay,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilledTonalButton(
                            enabled = playbackReady,
                            onClick = {
                                val vv = videoViewRef ?: return@FilledTonalButton
                                if (vv.isPlaying) {
                                    vv.pause()
                                    isVideoPlaying = false
                                } else {
                                    vv.start()
                                    isVideoPlaying = true
                                }
                            }
                        ) {
                            Text(if (isVideoPlaying) "暂停" else "播放")
                        }
                        FilledTonalButton(
                            enabled = playbackReady,
                            onClick = {
                                val vv = videoViewRef ?: return@FilledTonalButton
                                seekTo(0)
                                vv.start()
                                isVideoPlaying = true
                                onSyncReplayTimeMs(0L)
                            }
                        ) {
                            Text("重播")
                        }
                    }
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = "回放计数: ${replayState.currentPlaybackCount} / 总识别 ${result.totalConfirmedJumps} 次 · 帧均耗时 ${result.averageInferenceTimeMs}ms",
                            color = Color(0xFFFFEA00),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (playbackError) {
                Text("视频分析已完成，但播放器无法打开这个文件。")
            } else if (result.videoDurationMs > 0L) {
                Slider(
                    value = (pendingSeekMs ?: replayState.currentPlaybackTimeMs.toFloat())
                        .coerceIn(0f, result.videoDurationMs.toFloat()),
                    onValueChange = { pendingSeekMs = it },
                    onValueChangeFinished = {
                        pendingSeekMs?.let { seekTo(it.toLong()) }
                        pendingSeekMs = null
                    },
                    valueRange = 0f..result.videoDurationMs.toFloat(),
                    enabled = playbackReady,
                )
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "多计/漏计复核与事件位置清单",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = replayState.manualTruthCountInput,
                            onValueChange = onUpdateManualTruthInput,
                            label = { Text("输入人工实数（次）") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )

                        val manualCount = replayState.manualTruthCountInput.toIntOrNull()
                        if (manualCount != null) {
                            val diff = result.totalConfirmedJumps - manualCount
                            val diffText = when {
                                diff == 0 -> "总数相同"
                                diff > 0 -> "识别总数多 $diff 次"
                                else -> "识别总数少 ${-diff} 次"
                            }
                            Text(diffText, style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    if (replayState.manualTruthCountInput.isNotBlank()) {
                        Text("总数差可能同时包含漏计和多计。可点下方时刻逐跳核对。", style = MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider()
                    Text(
                        text = "逐跳估算时刻（共 ${result.jumpEvents.size} 次）：",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )

                    if (result.jumpEvents.isEmpty()) {
                        Text(
                            text = "这段视频中识别到 0 次完整跳跃。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val pageCount = (result.jumpEvents.size + eventsPerPage - 1) / eventsPerPage
                        val page = eventsPage.coerceIn(0, pageCount - 1)
                        if (pageCount > 1) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { eventsPage = page - 1 }, enabled = page > 0) { Text("上一页") }
                                Text("${page + 1} / $pageCount")
                                TextButton(onClick = { eventsPage = page + 1 }, enabled = page < pageCount - 1) { Text("下一页") }
                            }
                        }
                        result.jumpEvents.drop(page * eventsPerPage).take(eventsPerPage).forEach { ev ->
                            val t0 = String.format(Locale.US, "%.2fs", ev.takeoffTimestampMs / 1000f)
                            val tp = String.format(Locale.US, "%.2fs", ev.peakTimestampMs / 1000f)
                            val tl = String.format(Locale.US, "%.2fs", ev.landingTimestampMs / 1000f)
                            val amp = String.format(Locale.US, "%.2f", ev.normalizedPeakAmplitude)
                            val isCurrent = replayState.currentPlaybackTimeMs in
                                (ev.takeoffTimestampMs - 50L)..(ev.landingTimestampMs + 120L)
                            Surface(
                                color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val seekTarget = (ev.takeoffTimestampMs - 150L).coerceAtLeast(0L)
                                        videoViewRef?.let { vv ->
                                            seekTo(seekTarget)
                                            if (!vv.isPlaying) {
                                                vv.start()
                                                isVideoPlaying = true
                                            }
                                        }
                                        onSyncReplayTimeMs(seekTarget)
                                    },
                            ) {
                                Text(
                                    text = "第 ${ev.jumpNumber} 跳｜起跳 $t0 → 峰值 $tp → 落地 $tl (幅 $amp)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    recordingToDelete?.let { file ->
        AlertDialog(
            onDismissRequest = { recordingToDelete = null },
            title = { Text("删除这段本地录像？") },
            text = { Text("对应的训练成绩会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    recordingToDelete = null
                    onDeleteSavedRecording(file)
                }) { Text("删除录像", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { recordingToDelete = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SettingsSheet(
    uiState: JumpRopeUiState,
    onToggleRecordVideo: (Boolean) -> Unit,
    onToggleGpuDelegate: (Boolean) -> Unit,
    onToggleMute: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isSessionBusy = uiState.sessionSnapshot.isInProgress
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = "设置与本地隐私说明",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("保存本次训练录像（本地复核用）", fontWeight = FontWeight.SemiBold)
                Text(
                    "默认关闭。开启后录像仅存于应用私有目录，可随时在「回放复核」页查看或删除，绝不上传。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = uiState.recordSessionVideo,
                modifier = Modifier.semantics { contentDescription = "保存训练录像" },
                onCheckedChange = onToggleRecordVideo,
                enabled = !isSessionBusy,
            )
        }

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("离线声音提示", fontWeight = FontWeight.SemiBold)
                Text(
                    "内置倒数 3 秒、开始、每 50 次里程碑及完成和弦提示音。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = !uiState.isMuted,
                modifier = Modifier.semantics { contentDescription = "提示音" },
                onCheckedChange = { onToggleMute() },
            )
        }

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("GPU 硬件加速（实验性）", fontWeight = FontWeight.SemiBold)
                Text(
                    "默认使用 CPU 稳定运行 MediaPipe Pose Lite。若在 S25U 上需对比帧率可切换。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = uiState.useGpuDelegate,
                modifier = Modifier.semantics { contentDescription = "GPU 加速" },
                onCheckedChange = onToggleGpuDelegate,
                enabled = !isSessionBusy,
            )
        }

        HorizontalDivider()

        val snap = uiState.sessionSnapshot
        Text(
            text = "当前实时监控：推理帧率 ${String.format(Locale.US, "%.1f", snap.effectiveFps)} FPS · 帧间隔 ${snap.lastFrameIntervalMs} ms · 推理耗时 ${snap.lastInferenceLatencyMs} ms\n模型：pose_landmarker_lite.task（随包内置，无网络权限）",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = onDismiss,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
        ) {
            Text("完成")
        }
    }
}

@Composable
private fun ManualCorrectionDialog(
    session: TrainingSessionEntity,
    onSaveCorrection: (Int) -> Unit,
    onRestoreOriginal: () -> Unit,
    onDismiss: () -> Unit,
) {
    var inputText by rememberSaveable {
        mutableStateOf((session.correctedCount ?: session.algorithmRawCount).toString())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("家长手动修正次数") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "算法原始识别值：${session.algorithmRawCount} 次（永久保留，不会被覆盖）。\n修正后的记录会标注「已修正」，计入日常总次数，但不参与个人最好成绩(PB)排名。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("修正后次数") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val value = inputText.toIntOrNull()
                    if (value != null) {
                        onSaveCorrection(value)
                    }
                }
            ) {
                Text("保存修正值")
            }
        },
        dismissButton = {
            Row {
                if (session.isManuallyCorrected) {
                    TextButton(onClick = onRestoreOriginal) {
                        Text("恢复原始值")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        }
    )
}

@Composable
private fun JumpEventsDetailDialog(
    session: TrainingSessionEntity,
    onDismiss: () -> Unit,
) {
    val lines = remember(session.jumpEventsJson) {
        runCatching {
            val arr = JSONArray(session.jumpEventsJson)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val n = obj.optInt("n", i + 1)
                val takeoff = String.format(Locale.US, "%.2fs", obj.optLong("takeoffMs") / 1000f)
                val peak = String.format(Locale.US, "%.2fs", obj.optLong("peakMs") / 1000f)
                val landing = String.format(Locale.US, "%.2fs", obj.optLong("landingMs") / 1000f)
                "第 $n 跳：起跳 $takeoff → 峰值 $peak → 落地 $landing"
            }
        }.getOrDefault(emptyList())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("逐跳事件时刻 (${session.targetLabel})") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "算法原始次数: ${session.algorithmRawCount} 次 · 总耗时: ${StatisticsCalculator.formatDurationMs(session.totalDurationMs)}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                if (lines.isEmpty()) {
                    Text("无逐跳事件明细。")
                } else {
                    lines.forEach { line ->
                        Text(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

@Composable
private fun NumberInputDialog(
    title: String,
    initialValue: String,
    allowedRange: IntRange,
    unit: String,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initialValue) }
    val parsed = text.toIntOrNull()?.takeIf { it in allowedRange }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.filter { ch -> ch in '0'..'9' }.take(8) },
                label = { Text("${allowedRange.first}–${allowedRange.last} $unit") },
                isError = text.isNotEmpty() && parsed == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(enabled = parsed != null, onClick = { parsed?.let(onConfirm) }) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
