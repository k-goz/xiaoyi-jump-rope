package com.xiaoyi.jumprope

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.xiaoyi.jumprope.ui.JumpRopeAppScreen
import com.xiaoyi.jumprope.ui.JumpRopeViewModel
import com.xiaoyi.jumprope.ui.XiaoyiTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            XiaoyiTheme {
                val context = LocalContext.current
                val viewModel: JumpRopeViewModel =
                    viewModel(factory = JumpRopeViewModel.factory(context.applicationContext))
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()

                val cameraPermissionLauncher =
                    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                        viewModel.updateCameraPermission(granted)
                    }

                val exportCsvLauncher =
                    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                        if (uri != null) {
                            viewModel.exportCsvToUri(uri)
                        }
                    }

                val exportJsonLauncher =
                    rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                        if (uri != null) {
                            viewModel.exportJsonBackupToUri(uri)
                        }
                    }

                val importJsonLauncher =
                    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) {
                            viewModel.importJsonBackupFromUri(uri)
                        }
                    }

                val pickReplayVideoLauncher =
                    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) {
                            viewModel.analyzeReplayVideo(uri)
                        }
                    }

                LaunchedEffect(Unit) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    viewModel.updateCameraPermission(granted)
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    viewModel.updateCameraPermission(granted)
                    viewModel.refreshStatisticsDateIfNeeded()
                }

                // 切后台、锁屏、来电导致 ON_PAUSE/ON_STOP 时立即按中断规则保存当前训练
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                    viewModel.onAppBackgroundedOrPaused()
                }

                JumpRopeAppScreen(
                    uiState = uiState,
                    analyzerExecutor = viewModel.cameraAnalyzerExecutor,
                    onSelectTab = viewModel::selectTab,
                    onRequestCameraPermission = {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onFlipCamera = viewModel::toggleCameraLens,
                    onToggleMute = viewModel::toggleMute,
                    onToggleRecordVideo = viewModel::toggleRecordSessionVideo,
                    onSetRecordingActive = viewModel::setRecordingVideoActive,
                    onToggleGpuDelegate = viewModel::toggleGpuDelegate,
                    onConfigureTraining = viewModel::configureTraining,
                    onConfigureMetronome = viewModel::configureMetronome,
                    onStartTraining = viewModel::startTrainingSession,
                    onStopTrainingEarly = viewModel::stopTrainingEarly,
                    onCreateRecordingFile = viewModel::createNewRecordingFile,
                    onCameraFrame = viewModel::analyzeCameraFrame,
                    onCameraError = viewModel::setCameraError,
                    onApplyManualCorrection = viewModel::applyManualCorrection,
                    onDeleteSession = viewModel::deleteSession,
                    onExportCsvClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
                        exportCsvLauncher.launch("小依跳绳记录_$stamp.csv")
                    },
                    onExportJsonClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
                        exportJsonLauncher.launch("小依跳绳备份_$stamp.json")
                    },
                    onImportJsonClick = {
                        importJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                    onToggleStatsTrendRange = viewModel::toggleStatsTrendRange,
                    onPickReplayVideoClick = {
                        pickReplayVideoLauncher.launch(arrayOf("video/*"))
                    },
                    onAnalyzeReplayUri = viewModel::analyzeReplayVideo,
                    onDeleteLocalRecording = viewModel::deleteLocalRecordingFile,
                    onUpdateManualTruthInput = viewModel::updateManualTruthCountInput,
                    onSyncReplayTimeMs = viewModel::syncReplayOverlayToTimeMs,
                    onClearToast = viewModel::clearToast,
                )
            }
        }
    }
}
