package com.katatrainer.ui

import android.net.Uri
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.katatrainer.data.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject
import java.io.File

private const val TAG = "TrainingReviewScreen"

/**
 * Side-by-side training review screen.
 *
 * Loads a training recording and its reference kata, then presents:
 * - Side-by-side view: reference skeleton (dim) on left, user video + colour-coded skeleton on right
 * - Overlay view: user video full-screen with both skeletons stacked
 * Both views share a synced seek bar.
 */
@Composable
fun TrainingReviewScreen(
    fileName: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current

    // ── Load recording data ──
    var poseRecording by remember { mutableStateOf<PoseRecording?>(null) }
    var reference by remember { mutableStateOf<KataReference?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(fileName) {
        // 1. Load the user's training recording
        val jsonFile = File(context.filesDir, "recordings/${fileName.replace(".mp4", ".json")}")
        if (!jsonFile.exists()) {
            loadError = "Training data not found: ${jsonFile.name}"
            Log.e(TAG, loadError!!)
            return@LaunchedEffect
        }
        val recording = try {
            PoseRecording.fromJson(JSONObject(jsonFile.readText()))
        } catch (e: Exception) {
            loadError = "Failed to load training data: ${e.localizedMessage}"
            Log.e(TAG, loadError!!, e)
            return@LaunchedEffect
        }
        poseRecording = recording

        // 2. Load the reference kata
        val refName = recording.referenceName
        if (refName.isBlank()) {
            loadError = "No reference kata linked to this recording"
            return@LaunchedEffect
        }
        val refManager = KataReferenceManager(context.filesDir)
        val kata = refManager.load(refName)
        if (kata == null) {
            loadError = "Reference kata \"$refName\" not found"
            Log.e(TAG, loadError!!)
            return@LaunchedEffect
        }
        reference = kata
        Log.i(TAG, "Loaded training: ${recording.frames.size} user frames vs ${kata.frameCount} ref frames")
    }

    // ── Pre-compute reference angle data ──
    val comparisonEngine = remember { PoseComparisonEngine() }
    val refAngles = remember(reference) {
        reference?.frames?.map { snapshot ->
            val landmarkMap = mutableMapOf<Int, Pair<Float, Float>>()
            for (lm in snapshot.landmarks) {
                // Normalize reference landmarks to 640x480 space for consistent rendering
                val scaleX = 640f / (reference!!.recording.sourceWidth.coerceAtLeast(1))
                val scaleY = 480f / (reference!!.recording.sourceHeight.coerceAtLeast(1))
                landmarkMap[lm.type] = lm.x * scaleX to lm.y * scaleY
            }
            comparisonEngine.extractAngles(landmarkMap)
        } ?: emptyList()
    }

    // Pre-compute the user → reference comparison results
    val frameComparisons = remember(poseRecording, refAngles) {
        val recording = poseRecording ?: return@remember emptyList()
        if (refAngles.isEmpty()) return@remember emptyList()

        val dtwState = DtwState()
        recording.frames.map { snapshot ->
            val landmarkMap = mutableMapOf<Int, Pair<Float, Float>>()
            for (lm in snapshot.landmarks) {
                landmarkMap[lm.type] = lm.x to lm.y
            }
            if (landmarkMap.isNotEmpty()) {
                val userAngles = comparisonEngine.extractAngles(landmarkMap)
                val bestRefIdx = comparisonEngine.findBestReferenceFrame(userAngles, refAngles, dtwState)
                val refFrame = refAngles[bestRefIdx.coerceIn(refAngles.indices)]
                val comp = comparisonEngine.compareAngles(userAngles, refFrame)
                comp.copy(refFrameIndex = bestRefIdx)
            } else null
        }
    }

    // ── Determine reference to user frame mapping for visual sync ──
    // Time-proportional: ref frame = (userPos / userDuration) * refFrameCount
    // This keeps both sides visually in sync for the viewer.
    val userFrames = poseRecording?.frames ?: emptyList()
    val refFrames = reference?.frames ?: emptyList()
    val userDuration = userFrames.lastOrNull()?.elapsedMs ?: 0L
    val refDuration = refFrames.lastOrNull()?.elapsedMs?.coerceAtLeast(1L) ?: 1L

    fun userPlaybackToRefFrame(userPlaybackMs: Long): PoseSnapshot? {
        if (userFrames.isEmpty() || refFrames.isEmpty() || userDuration <= 0L) return null
        val progress = userPlaybackMs.toFloat() / userDuration.toFloat()
        val refIdx = (progress * refFrames.lastIndex).toInt().coerceIn(0, refFrames.lastIndex)
        return refFrames[refIdx]
    }

    // ── ExoPlayer for user video ──
    val videoUri = remember(poseRecording) {
        val uriStr = poseRecording?.videoContentUri
        if (!uriStr.isNullOrBlank()) Uri.parse(uriStr) else null
    }

    val userPlayer = remember(videoUri) {
        if (videoUri == null) null
        else ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(videoUri))
            prepare()
            playWhenReady = true
        }
    }

    DisposableEffect(userPlayer) {
        onDispose { userPlayer?.release() }
    }

    // ── State ──
    var isSideBySide by remember { mutableStateOf(true) }
    var playbackPosition by remember { mutableLongStateOf(0L) }
    var videoDuration by remember { mutableLongStateOf(0L) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekTarget by remember { mutableFloatStateOf(0f) }

    // Poll playback position
    LaunchedEffect(userPlayer) {
        val player = userPlayer ?: return@LaunchedEffect
        while (isActive) {
            if (!isSeeking) {
                playbackPosition = player.currentPosition
                videoDuration = player.duration.coerceAtLeast(0L)
            }
            delay(33) // ~30fps
        }
    }

    // ── Current frame data ──
    val currentUserSnapshot = remember(playbackPosition) {
        if (userFrames.isEmpty()) null
        else findClosestFrame(userFrames, playbackPosition)
    }

    val currentRefSnapshot = remember(playbackPosition) {
        userPlaybackToRefFrame(playbackPosition)
    }

    // Capture local refs for smart-cast safety (mutable state has open getter)
    val currentRef = reference
    val refNormalizeScaleX = if (currentRef != null) 640f / currentRef.recording.sourceWidth.coerceAtLeast(1) else 1f
    val refNormalizeScaleY = if (currentRef != null) 480f / currentRef.recording.sourceHeight.coerceAtLeast(1) else 1f

    val currentRefMap = remember(currentRefSnapshot) {
        currentRefSnapshot?.landmarks?.associate { it.type to (it.x * refNormalizeScaleX to it.y * refNormalizeScaleY) }
            ?: emptyMap()
    }

    val currentUserMap = remember(currentUserSnapshot) {
        currentUserSnapshot?.landmarks?.associate { it.type to (it.x to it.y) }
            ?: emptyMap()
    }

    val currentComparison = remember(playbackPosition) {
        // Find the comparison that corresponds to the current user frame
        if (frameComparisons.isEmpty() || userFrames.isEmpty()) null
        else {
            val idx = findClosestFrameIndex(userFrames, playbackPosition)
            frameComparisons.getOrNull(idx)
        }
    }

    // Handle seek
    fun seekTo(fraction: Float) {
        val pos = (fraction * videoDuration).toLong().coerceAtLeast(0L)
        userPlayer?.seekTo(pos)
        playbackPosition = pos
    }

    // ── UI ──
    if (loadError != null) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(loadError!!, color = Color.Red, fontSize = 16.sp)
                Spacer(modifier = Modifier.height(16.dp))
                Button(onClick = onBack) {
                    Text("Back", color = Color.White)
                }
            }
        }
        return
    }

    if (poseRecording == null || reference == null || userPlayer == null) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(color = Color(0xFF4CAF50))
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (isSideBySide) {
            // ── Side-by-side layout ──
            Row(modifier = Modifier.fillMaxSize()) {
                // Left: reference skeleton
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Color(0xFF0A0A0A))
                ) {
                    SkeletonOverlay(
                        landmarksMap = currentRefMap,
                        lineColor = Color.White.copy(alpha = 0.25f),
                        jointColor = Color.White.copy(alpha = 0.4f),
                        modifier = Modifier.fillMaxSize()
                    )

                    // Reference label
                    Text(
                        text = currentRef?.name ?: "",
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                    )

                    // Playback progress on reference side
                    Text(
                        text = formatReviewTime(playbackPosition, videoDuration),
                        color = Color.White.copy(alpha = 0.4f),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp)
                    )
                }

                // Divider
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(Color(0xFF333333))
                )

                // Right: user video + coloured skeleton
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                player = userPlayer
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            }
                        }
                    )

                    SkeletonOverlay(
                        landmarksMap = currentUserMap,
                        comparison = currentComparison,
                        modifier = Modifier.fillMaxSize()
                    )

                    // "You" label
                    Text(
                        text = "YOU",
                        color = Color(0xFF4CAF50).copy(alpha = 0.7f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                    )
                }
            }
        } else {
            // ── Overlay mode: user full-screen + both skeletons ──
            Box(modifier = Modifier.fillMaxSize()) {
                // User video
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = userPlayer
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                    }
                )

                // Reference skeleton (dim, behind)
                SkeletonOverlay(
                    landmarksMap = currentRefMap,
                    lineColor = Color.White.copy(alpha = 0.15f),
                    jointColor = Color.White.copy(alpha = 0.25f),
                    modifier = Modifier.fillMaxSize()
                )

                // User skeleton (colour-coded, in front)
                SkeletonOverlay(
                    landmarksMap = currentUserMap,
                    comparison = currentComparison,
                    modifier = Modifier.fillMaxSize()
                )

                // Mode indicator
                Text(
                    text = "OVERLAY · ${currentRef?.name ?: ""}",
                    color = Color.White.copy(alpha = 0.5f),
                    fontSize = 11.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 12.dp)
                )
            }
        }

        // ── Bottom controls ──
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0xDD000000))
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            // Seek bar
            Slider(
                value = if (videoDuration > 0) {
                    (playbackPosition.toFloat() / videoDuration.toFloat()).coerceIn(0f, 1f)
                } else 0f,
                onValueChange = { fraction ->
                    isSeeking = true
                    seekTarget = fraction
                },
                onValueChangeFinished = {
                    seekTo(seekTarget)
                    isSeeking = false
                },
                colors = SliderDefaults.colors(
                    thumbColor = Color(0xFF4CAF50),
                    activeTrackColor = Color(0xFF4CAF50),
                    inactiveTrackColor = Color(0xFF555555)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            // Bottom row: back · play/pause · time · toggle
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Back button
                IconButton(
                    onClick = {
                        userPlayer?.stop()
                        onBack()
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Play/Pause
                IconButton(
                    onClick = {
                        val p = userPlayer
                        if (p != null) {
                            if (p.isPlaying) p.pause() else p.play()
                        }
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Text(
                        text = if (userPlayer.isPlaying) "⏸" else "▶️",
                        fontSize = 18.sp
                    )
                }

                // Time display
                Text(
                    text = formatReviewTime(playbackPosition, videoDuration),
                    color = Color(0xFFAAAAAA),
                    fontSize = 12.sp
                )

                // Toggle view mode
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { isSideBySide = !isSideBySide }
                        )
                        .background(if (isSideBySide) Color(0xFF1B5E20) else Color(0xFF37474F))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = if (isSideBySide) Icons.Default.Compare else Icons.Default.Layers,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isSideBySide) "SBS" else "OVERLAY",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

// ── Helpers ──

/**
 * Find the frame closest to a given playback position (milliseconds).
 */
private fun findClosestFrame(frames: List<PoseSnapshot>, playbackMs: Long): PoseSnapshot? {
    if (frames.isEmpty()) return null
    var best = frames[0]
    var bestDist = kotlin.math.abs(best.elapsedMs - playbackMs)
    for (i in 1 until frames.size) {
        val dist = kotlin.math.abs(frames[i].elapsedMs - playbackMs)
        if (dist < bestDist) {
            best = frames[i]
            bestDist = dist
        }
    }
    return best
}

/**
 * Find the index of the frame closest to a given playback position.
 */
private fun findClosestFrameIndex(frames: List<PoseSnapshot>, playbackMs: Long): Int {
    if (frames.isEmpty()) return 0
    var bestIdx = 0
    var bestDist = kotlin.math.abs(frames[0].elapsedMs - playbackMs)
    for (i in 1 until frames.size) {
        val dist = kotlin.math.abs(frames[i].elapsedMs - playbackMs)
        if (dist < bestDist) {
            bestIdx = i
            bestDist = dist
        }
    }
    return bestIdx
}

private fun formatReviewTime(pos: Long, duration: Long): String {
    val posStr = formatSec(pos / 1000)
    if (duration <= 0) return posStr
    return "$posStr / ${formatSec(duration / 1000)}"
}

private fun formatSec(totalSec: Long): String {
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}
