package com.katatrainer.ui

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.util.Log
import android.util.Size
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.lifecycle.LifecycleOwner
import android.os.Environment
import android.provider.MediaStore
import com.google.mlkit.vision.pose.Pose
import com.katatrainer.camera.PoseAnalyzer
import com.katatrainer.data.*
import kotlinx.coroutines.delay
import java.io.File

private const val TAG = "TrainingScreen"

enum class TrainingState { IDLE, ARMING, TRAINING, SAVING, SUMMARY }

/**
 * Training mode screen — live camera with colour-coded skeleton overlay
 * comparing user pose against a reference kata.
 *
 * Flow:
 * 1. Enter yoi to start (like recording mode)
 * 2. Live comparison with DTW-aligned reference frames
 * 3. Video + landmarks recorded automatically
 * 4. Exit yoi to finish
 * 5. Show summary score with option to review side-by-side
 */
@Composable
fun TrainingScreen(
    reference: KataReference,
    onBack: () -> Unit,
    onReviewTraining: (fileName: String) -> Unit = {}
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
    var cameraStatus by remember { mutableStateOf("Initialising camera...") }

    // Comparison state
    val comparisonEngine = remember { PoseComparisonEngine() }
    val dtwState = remember { DtwState() }
    var currentComparison by remember { mutableStateOf<FrameComparison?>(null) }
    var currentLandmarks by remember { mutableStateOf<Map<Int, Pair<Float, Float>>>(emptyMap()) }

    // Pre-compute reference angles (scale-invariant — computed from landmarks at any resolution)
    val refAngles = remember(reference) {
        reference.frames.map { snapshot ->
            val landmarkMap = mutableMapOf<Int, Pair<Float, Float>>()
            for (lm in snapshot.landmarks) {
                landmarkMap[lm.type] = lm.x to lm.y
            }
            comparisonEngine.extractAngles(landmarkMap)
        }
    }

    // Training state
    var trainingState by remember { mutableStateOf(TrainingState.IDLE) }
    var trainingDurationMs by remember { mutableLongStateOf(0L) }
    var trainingStartTimeMs by remember { mutableLongStateOf(0L) }
    val yoiDetector = remember { com.katatrainer.camera.YoiDetector() }

    // Running accuracy tracking
    var totalAccuracy by remember { mutableFloatStateOf(0f) }
    var accuracySamples by remember { mutableIntStateOf(0) }
    var finalScore by remember { mutableFloatStateOf(0f) }

    // ── Recording state (same pipeline as KataTrainerScreen) ──
    val recorder = remember {
        Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.FHD))
            .build()
    }
    val videoCapture = remember { VideoCapture.withOutput(recorder) }
    val recordingLogger = remember { mutableStateOf<PoseRecordingLogger?>(null) }
    val currentRecording = remember { mutableStateOf<Recording?>(null) }
    var lastTrainingFileName by remember { mutableStateOf<String?>(null) }

    // Timer
    LaunchedEffect(trainingState) {
        if (trainingState == TrainingState.TRAINING) {
            val start = System.currentTimeMillis()
            while (true) {
                trainingDurationMs = System.currentTimeMillis() - start
                delay(100)
            }
        }
    }

    // ── Recording functions ──
    fun startTrainingRecording() {
        val timestamp = System.currentTimeMillis()
        val fileName = "training_${timestamp}.mp4"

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

        // Create logger for this training session — tag as training with reference name
        val logger = PoseRecordingLogger(videoFileName = fileName, recordingStartMs = timestamp)
        recordingLogger.value = logger
        lastTrainingFileName = null

        val pendingRecording = recorder.prepareRecording(context, outputOptions)
        val recording = pendingRecording.start(
            executor,
            Consumer<VideoRecordEvent> { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        Log.i(TAG, "Training recording started: $fileName")
                    }
                    is VideoRecordEvent.Finalize -> {
                        if (event.hasError()) {
                            Log.e(TAG, "Training recording failed: error=${event.error}", event.cause)
                            currentRecording.value = null
                            recordingLogger.value = null
                            Toast.makeText(
                                context,
                                "Recording failed: ${event.cause?.localizedMessage ?: "error ${event.error}"}",
                                Toast.LENGTH_LONG
                            ).show()
                            trainingState = TrainingState.SUMMARY  // still show score
                        } else {
                            Log.i(TAG, "Training recording saved to Movies/KataTrainer/")

                            // 1. Save landmarks via the logger (which queries MediaStore for the URI)
                            val logger = recordingLogger.value
                            if (logger != null) {
                                val savedFile = logger.save(context)
                                if (savedFile != null) {
                                    // 2. Reload, augment with training metadata, re-save
                                    try {
                                        val recording = PoseRecording.fromJson(
                                            org.json.JSONObject(savedFile.readText())
                                        )
                                        val augmented = recording.copy(
                                            sessionType = SESSION_TRAINING,
                                            referenceName = reference.name
                                        )
                                        savedFile.writeText(augmented.toJson().toString(2))
                                        lastTrainingFileName = fileName
                                        Log.i(TAG, "Training data saved: ${savedFile.name} " +
                                                "(${augmented.frames.size} frames vs ${reference.name})")
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Failed to augment training metadata", e)
                                    }
                                }
                            }

                            currentRecording.value = null
                            recordingLogger.value = null
                            trainingState = TrainingState.SUMMARY
                        }
                    }
                    else -> {}
                }
            }
        )
        currentRecording.value = recording
        recordingLogger.value = logger
        trainingStartTimeMs = timestamp
        trainingState = TrainingState.TRAINING
        yoiDetector.reset()
    }

    fun stopTrainingRecording() {
        currentRecording.value?.stop()
        Toast.makeText(context, "Finishing training session…", Toast.LENGTH_SHORT).show()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) cameraStatus = "Camera permission denied"
    }

    if (!hasCameraPermission) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                Text("Grant Camera Permission")
            }
        }
        return
    }

    val activity = context as? Activity
    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val previewView = remember {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }

    // Pose analyzer — runs comparison + logs landmarks on every frame
    val poseAnalyzer = remember {
        PoseAnalyzer(
            onPoseDetected = { pose ->
                currentPose = pose

                if (trainingState == TrainingState.TRAINING) {
                    val landmarkMap = mutableMapOf<Int, Pair<Float, Float>>()
                    for (type in com.katatrainer.data.ALL_LANDMARK_TYPES) {
                        val lm = pose.getPoseLandmark(type)
                        if (lm != null && lm.position.x >= 0 && lm.position.y >= 0) {
                            landmarkMap[type] = lm.position.x to lm.position.y
                        }
                    }
                    currentLandmarks = landmarkMap

                    // Log landmarks for saved recording
                    recordingLogger.value?.logPose(pose)

                    if (landmarkMap.isNotEmpty() && refAngles.isNotEmpty()) {
                        val userAngles = comparisonEngine.extractAngles(landmarkMap)
                        val bestRefIdx = comparisonEngine.findBestReferenceFrame(
                            userAngles, refAngles, dtwState
                        )
                        val refFrame = refAngles[bestRefIdx]
                        val comparison = comparisonEngine.compareAngles(userAngles, refFrame)
                        currentComparison = comparison.copy(refFrameIndex = bestRefIdx)

                        totalAccuracy += comparison.accuracy
                        accuracySamples++
                    }
                }

                // Yoi detection for start/stop
                when (trainingState) {
                    TrainingState.ARMING -> {
                        if (yoiDetector.isYoi(pose)) {
                            startTrainingRecording()
                        }
                    }
                    TrainingState.TRAINING -> {
                        val elapsed = System.currentTimeMillis() - trainingStartTimeMs
                        if (elapsed > 10_000L && yoiDetector.isYoi(pose)) {
                            finalScore = if (accuracySamples > 0) totalAccuracy / accuracySamples else 0f
                            stopTrainingRecording()
                        }
                    }
                    else -> {}
                }
            },
            onError = { e -> Log.e(TAG, "Pose detection error", e) }
        )
    }

    // Camera setup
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
                cameraProvider.bindToLifecycle(
                    lifecycleOwner, cameraSelector, preview, imageAnalysis, videoCapture
                )
                cameraStatus = "Camera ready"
                Log.i(TAG, "Camera bound for training")
            } catch (e: Exception) {
                cameraStatus = "Camera error: ${e.localizedMessage ?: e.javaClass.simpleName}"
                Toast.makeText(context, "Camera failed", Toast.LENGTH_LONG).show()
            }
        }
        cameraProviderFuture.addListener(cameraSetupListener, mainExecutor)
        onDispose {
            currentRecording.value?.stop()
            try {
                cameraProviderFuture.get().unbindAll()
            } catch (_: Exception) {}
        }
    }

    // ── UI ──
    if (trainingState == TrainingState.SUMMARY) {
        TrainingSummaryScreen(
            referenceName = reference.name,
            score = finalScore,
            durationMs = trainingDurationMs,
            hasRecording = lastTrainingFileName != null,
            onReview = {
                val name = lastTrainingFileName
                if (name != null) onReviewTraining(name)
            },
            onBack = onBack,
            onRetry = {
                trainingState = TrainingState.IDLE
                yoiDetector.reset()
                dtwState.reset()
                totalAccuracy = 0f
                accuracySamples = 0
                currentComparison = null
            }
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.weight(1f)) {
                // Camera preview
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { previewView }
                )

                // Skeleton overlay — colour-coded if training
                SkeletonOverlay(
                    landmarksMap = currentLandmarks,
                    comparison = currentComparison,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(scaleX = -1f)
                )

                // ── Top bar with score ──
                if (trainingState == TrainingState.TRAINING) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp, start = 12.dp, end = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Timer
                        Text(
                            text = formatDuration(trainingDurationMs),
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )

                        // Live accuracy
                        val liveScore = if (accuracySamples > 0)
                            (totalAccuracy / accuracySamples * 100).toInt() else 0
                        val scoreColour = when {
                            liveScore >= 80 -> Color(0xFF4CAF50)
                            liveScore >= 50 -> Color(0xFFFFC107)
                            else -> Color(0xFFF44336)
                        }
                        Text(
                            text = "$liveScore%",
                            color = scoreColour,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }

                // ── State overlays ──
                when (trainingState) {
                    TrainingState.IDLE -> {
                        // Start button + reference info
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = Color(0xDD000000)),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = reference.name,
                                        color = Color.White,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "${reference.frameCount} reference frames",
                                        color = Color(0xFF888888),
                                        fontSize = 13.sp
                                    )
                                    Spacer(modifier = Modifier.height(20.dp))
                                    Button(
                                        onClick = {
                                            trainingState = TrainingState.ARMING
                                            yoiDetector.reset()
                                            Toast.makeText(context, "Waiting for yoi…", Toast.LENGTH_SHORT).show()
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF4CAF50)
                                        ),
                                        modifier = Modifier.size(width = 160.dp, height = 48.dp)
                                    ) {
                                        Text(
                                            "START",
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 16.sp
                                        )
                                    }
                                }
                            }
                        }

                        // Back button
                        IconButton(
                            onClick = {
                                currentRecording.value?.stop()
                                onBack()
                            },
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(top = 12.dp, start = 12.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xBB000000))
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = Color.White
                            )
                        }
                    }

                    TrainingState.ARMING -> {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 60.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xBB000000))
                                .padding(horizontal = 20.dp, vertical = 10.dp)
                        ) {
                            Text(
                                text = "⏳ Waiting for yoi…",
                                color = Color(0xFFFFCC00),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    TrainingState.TRAINING -> {
                        // Hint at bottom
                        Text(
                            text = "Return to yoi to finish",
                            color = Color(0xFF888888),
                            fontSize = 12.sp,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 8.dp)
                        )
                    }

                    TrainingState.SAVING -> {
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xDD000000))
                                .padding(32.dp)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(color = Color(0xFF4CAF50))
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    "Saving training session…",
                                    color = Color.White,
                                    fontSize = 16.sp
                                )
                            }
                        }
                    }

                    else -> {}
                }
            }

            // Status bar
            Text(
                text = "Training vs ${reference.name} — $cameraStatus",
                modifier = Modifier.padding(8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF888888)
            )
        }
    }
}

@Composable
private fun TrainingSummaryScreen(
    referenceName: String,
    score: Float,
    durationMs: Long,
    hasRecording: Boolean,
    onReview: () -> Unit,
    onBack: () -> Unit,
    onRetry: () -> Unit
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E)),
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.padding(24.dp)
        ) {
            Column(
                modifier = Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = referenceName,
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )

                val scorePercent = (score * 100).toInt()
                val scoreColour = when {
                    scorePercent >= 80 -> Color(0xFF4CAF50)
                    scorePercent >= 50 -> Color(0xFFFFC107)
                    else -> Color(0xFFF44336)
                }

                Text(
                    text = "$scorePercent%",
                    color = scoreColour,
                    fontSize = 56.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    text = when {
                        scorePercent >= 80 -> "Excellent! 🥋"
                        scorePercent >= 50 -> "Good effort — keep practising!"
                        else -> "Keep training — you'll get there!"
                    },
                    color = Color(0xFFAAAAAA),
                    fontSize = 16.sp
                )

                Text(
                    text = "Duration: ${formatDuration(durationMs)}",
                    color = Color(0xFF666666),
                    fontSize = 13.sp
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(onClick = onBack) {
                        Text("Done", color = Color.White)
                    }
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4CAF50))
                    ) {
                        Text("Try Again")
                    }
                }

                // Review button — only shown once the recording has been saved
                if (hasRecording) {
                    Button(
                        onClick = onReview,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1565C0)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "Review with Side-by-Side",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%02d:%02d".format(min, sec)
}
