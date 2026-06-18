package com.katatrainer.ui

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.os.Environment
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.lifecycle.LifecycleOwner
import android.util.Size
import com.katatrainer.camera.PoseAnalyzer
import com.katatrainer.camera.YoiDetector
import com.katatrainer.data.PoseRecordingLogger
import com.google.mlkit.vision.pose.Pose
import kotlinx.coroutines.delay
import java.io.File

private const val TAG = "KataTrainerScreen"

enum class RecordingState { IDLE, ARMING, RECORDING, FINALIZING }

/**
 * Main camera screen for kata recording.
 *
 * @param onReviewRecording called with the video filename (e.g. "kata_123456789.mp4")
 *   when a recording completes and the user can review it.
 */
@Composable
fun KataTrainerScreen(
    onReviewRecording: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    var currentPose by remember { mutableStateOf<Pose?>(null) }
    var landmarkCount by remember { mutableIntStateOf(0) }
    var cameraStatus by remember { mutableStateOf("Initialising camera...") }

    // Recording state — MutableState ref so lambdas inside remember() see current values
    val recordingState = remember { mutableStateOf(RecordingState.IDLE) }
    val recordingDurationMs = remember { mutableLongStateOf(0L) }
    val recordingStartTimeMs = remember { mutableLongStateOf(0L) }
    val yoiDetector = remember { YoiDetector() }
    val currentRecording = remember { mutableStateOf<Recording?>(null) }

    // Landmark logging
    val recordingLogger = remember { mutableStateOf<PoseRecordingLogger?>(null) }
    var lastSavedFileName by remember { mutableStateOf<String?>(null) }

    // Timer while recording
    LaunchedEffect(recordingState.value) {
        if (recordingState.value == RecordingState.RECORDING) {
            val startTime = System.currentTimeMillis()
            while (true) {
                recordingDurationMs.longValue = System.currentTimeMillis() - startTime
                delay(100)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            cameraStatus = "Camera permission denied"
            Log.w(TAG, "Camera permission denied")
        }
    }

    if (!hasCameraPermission) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                Text("Grant Camera Permission")
            }
        }
        return
    }

    // Keep screen on while camera is active
    val activity = context as? Activity
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Create PreviewView once and keep reference across recompositions
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    // Recording hardware
    val recorder = remember {
        Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(Quality.FHD)
            )
            .build()
    }
    val videoCapture = remember { VideoCapture.withOutput(recorder) }

    fun startRecording() {
        val timestamp = System.currentTimeMillis()
        val fileName = "kata_${timestamp}.mp4"

        val contentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/KataTrainer")
        }
        val outputOptions = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )
            .setContentValues(contentValues)
            .build()
        val executor = ContextCompat.getMainExecutor(context)

        // Create logger for this recording
        val logger = PoseRecordingLogger(videoFileName = fileName, recordingStartMs = timestamp)
        recordingLogger.value = logger

        val pendingRecording = recorder.prepareRecording(context, outputOptions)
        val recording = pendingRecording.start(
            executor,
            Consumer<VideoRecordEvent> { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        Log.i(TAG, "Recording started: $fileName")
                    }
                    is VideoRecordEvent.Finalize -> {
                        if (event.hasError()) {
                            Log.e(TAG, "Recording failed: error=${event.error}", event.cause)
                            currentRecording.value = null
                            recordingLogger.value = null
                            recordingState.value = RecordingState.IDLE
                            Toast.makeText(
                                context,
                                "Recording failed: ${event.cause?.localizedMessage ?: "error ${event.error}"}",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Log.i(TAG, "Recording saved to Movies/KataTrainer/")

                            // Save landmark data
                            val logger = recordingLogger.value
                            if (logger != null) {
                                val saved = logger.save(context)
                                if (saved != null) {
                                    Log.i(TAG, "Pose data saved: ${saved.absolutePath}")
                                } else {
                                    Log.w(TAG, "Pose data save returned null")
                                }
                            }

                            currentRecording.value = null
                            recordingLogger.value = null
                            recordingState.value = RecordingState.IDLE
                            lastSavedFileName = fileName

                            Toast.makeText(
                                context,
                                "Saved to Movies/KataTrainer/",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    else -> {}  // Status, Pause, Resume — display only
                }
            }
        )
        currentRecording.value = recording

        recordingStartTimeMs.longValue = timestamp
        recordingState.value = RecordingState.RECORDING
        yoiDetector.reset()  // fresh counter for end-of-kata yoi detection
    }

    fun stopRecording() {
        currentRecording.value?.stop()
        recordingState.value = RecordingState.FINALIZING
        Toast.makeText(context, "Stopping recording...", Toast.LENGTH_SHORT).show()
    }

    // Set up PoseAnalyzer — uses MutableState.value to read state from within the captured lambda
    val poseAnalyzer = remember {
        PoseAnalyzer(
            onPoseDetected = { pose ->
                currentPose = pose
                landmarkCount = pose.allPoseLandmarks.size

                // Log landmarks during active recording
                if (recordingState.value == RecordingState.RECORDING) {
                    recordingLogger.value?.logPose(pose)
                }

                // Recording automation via yoi detection
                when (recordingState.value) {
                    RecordingState.ARMING -> {
                        if (yoiDetector.isYoi(pose)) {
                            startRecording()
                        }
                    }
                    RecordingState.RECORDING -> {
                        // Don't check for end-yoi until at least 10s have elapsed
                        // (user is still holding the stance from the start trigger)
                        val elapsed = System.currentTimeMillis() - recordingStartTimeMs.longValue
                        if (elapsed > 10_000L && yoiDetector.isYoi(pose)) {
                            stopRecording()
                        }
                    }
                    else -> {}  // IDLE or FINALIZING: no yoi checking
                }
            },
            onError = { e ->
                Log.e(TAG, "Pose detection error", e)
            }
        )
    }

    // Set up camera when composable enters composition
    DisposableEffect(lifecycleOwner) {
        cameraStatus = "Getting camera provider..."

        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)

        val cameraSetupListener = Runnable {
            try {
                val cameraProvider = cameraProviderFuture.get()

                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val imageAnalysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also { it.setAnalyzer(mainExecutor, poseAnalyzer) }

                val cameraSelector = CameraSelector.Builder()
                    .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                    .build()

                cameraProvider.unbindAll()
                val camera = cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    imageAnalysis,
                    videoCapture
                )

                cameraStatus = "Camera ready — ${camera.cameraInfo.sensorRotationDegrees}°"
                Log.i(TAG, "Camera bound successfully: ${camera.cameraInfo.sensorRotationDegrees}°")
            } catch (e: Exception) {
                cameraStatus = "Camera error: ${e.localizedMessage ?: e.javaClass.simpleName}"
                Log.e(TAG, "Camera setup failed", e)
                Toast.makeText(context, "Camera failed: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            }
        }

        cameraProviderFuture.addListener(cameraSetupListener, mainExecutor)

        onDispose {
            // Stop any active recording
            currentRecording.value?.stop()
            currentRecording.value = null
            try {
                val provider = cameraProviderFuture.get()
                provider.unbindAll()
                Log.i(TAG, "Camera unbound on dispose")
            } catch (e: Exception) {
                Log.e(TAG, "Error unbinding camera", e)
            }
        }
    }

    // ──────────────────────────────────────────────
    // UI
    // ──────────────────────────────────────────────
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f)) {
                // Camera preview
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { previewView }
                )

                // Skeleton overlay on top (mirrored for front camera preview)
                SkeletonOverlay(
                    pose = currentPose,
                    modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = -1f)
                )

                // ── Recording overlay ──
                when (recordingState.value) {
                    RecordingState.IDLE -> {
                        // Record button — bottom-right
                        RecordButton(
                            onClick = {
                                recordingState.value = RecordingState.ARMING
                                yoiDetector.reset()
                                Toast.makeText(context, "Waiting for yoi...", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(24.dp)
                        )

                        // Show "Review" button if a recording is available
                        val lastFile = lastSavedFileName
                        if (lastFile != null) {
                            Button(
                                onClick = { onReviewRecording(lastFile) },
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(24.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF1B5E20),
                                    contentColor = Color.White
                                )
                            ) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    "  Review",
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(start = 4.dp)
                                )
                            }
                        }
                    }

                    RecordingState.ARMING -> {
                        // Cancel button
                        Button(
                            onClick = {
                                recordingState.value = RecordingState.IDLE
                                yoiDetector.reset()
                            },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(24.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xCC666666),
                                contentColor = Color.White
                            )
                        ) {
                            Text("Cancel")
                        }

                        // "Waiting for yoi" banner
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 16.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "⏳ Waiting for yoi...",
                                color = Color(0xFFFFCC00),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    RecordingState.RECORDING -> {
                        // Stop button
                        Button(
                            onClick = { stopRecording() },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(24.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xCCCC0000),
                                contentColor = Color.White
                            )
                        ) {
                            Text("■ Stop", fontWeight = FontWeight.Bold)
                        }

                        // Recording timer + indicator
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 16.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "🔴 REC  ${formatDuration(recordingDurationMs.longValue)}",
                                color = Color(0xFFFF4444),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    RecordingState.FINALIZING -> {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 16.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "Saving recording...",
                                color = Color.White,
                                fontSize = 16.sp
                            )
                        }
                    }
                }
            }

            // Status bar with camera state info + recording state
            val stateLabel = when (recordingState.value) {
                RecordingState.IDLE -> ""
                RecordingState.ARMING -> " | Arming..."
                RecordingState.RECORDING -> " | ● Recording"
                RecordingState.FINALIZING -> " | ● Saving..."
            }
            Text(
                text = "Pose: ${if (currentPose != null) "$landmarkCount landmarks" else "No pose detected"}  |  $cameraStatus$stateLabel",
                modifier = Modifier.padding(8.dp),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun RecordButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(
        onClick = onClick,
        modifier = modifier.size(64.dp),
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xCCCC0000),
            contentColor = Color.White
        )
    ) {
        // Red inner circle
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Color.Red)
        )
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%02d:%02d".format(min, sec)
}