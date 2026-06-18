package com.katatrainer.ui

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.katatrainer.data.OverlayRenderer
import com.katatrainer.data.PoseRecording
import com.katatrainer.data.PoseSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "ReviewScreen"

private enum class RenderState {
    IDLE, RENDERING, DONE, ERROR
}

/**
 * Review screen for watching a recorded kata with synchronised skeleton overlay.
 * Also supports re-rendering the video with the skeleton baked in.
 */
@Composable
fun ReviewScreen(
    fileName: String,
    onBack: () -> Unit = {}
) {
    val context = LocalContext.current

    // ── Load landmark data ──
    var poseRecording by remember { mutableStateOf<PoseRecording?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(fileName) {
        val jsonFile = File(context.filesDir, "recordings/${fileName.replace(".mp4", ".json")}")
        if (!jsonFile.exists()) {
            loadError = "Pose data not found: ${jsonFile.name}"
            Log.w(TAG, loadError!!)
            return@LaunchedEffect
        }
        try {
            val json = jsonFile.readText()
            poseRecording = PoseRecording.fromJson(JSONObject(json))
            Log.i(TAG, "Loaded ${poseRecording?.frames?.size ?: 0} pose frames")
        } catch (e: Exception) {
            loadError = "Failed to load pose data: ${e.localizedMessage}"
            Log.e(TAG, "Error loading pose data", e)
        }
    }

    // ── ExoPlayer ──
    val videoUri = remember(poseRecording) {
        val uriStr = poseRecording?.videoContentUri
        if (!uriStr.isNullOrBlank()) Uri.parse(uriStr) else null
    }

    val player = remember(videoUri) {
        if (videoUri == null) null
        else ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(videoUri))
            prepare()
            playWhenReady = true
        }
    }

    // Clean up player on dispose
    DisposableEffect(player) {
        onDispose {
            player?.release()
        }
    }

    // ── Sync skeleton to playback position ──
    var currentLandmarks by remember { mutableStateOf<Map<Int, Pair<Float, Float>>>(emptyMap()) }
    val showOverlay = remember { mutableStateOf(true) }
    var elapsedText by remember { mutableStateOf("0:00") }

    LaunchedEffect(player, poseRecording) {
        val p = player ?: return@LaunchedEffect
        val frames = poseRecording?.frames ?: return@LaunchedEffect
        if (frames.isEmpty()) return@LaunchedEffect

        while (isActive) {
            delay(33) // ~30 fps check
            val playbackPos = p.currentPosition
            val duration = p.duration.coerceAtLeast(0L)

            val closest = findClosestFrame(frames, playbackPos)
            if (closest != null) {
                currentLandmarks = closest.landmarks.associate {
                    it.type to (it.x to it.y)
                }
            }

            elapsedText = formatPlaybackTime(playbackPos, duration)
        }
    }

    // ── Render overlay into video ──
    var renderState by remember { mutableStateOf(RenderState.IDLE) }
    var renderProgress by remember { mutableFloatStateOf(0f) }
    var renderedFilePath by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(renderState) {
        if (renderState != RenderState.RENDERING) return@LaunchedEffect

        val recording = poseRecording ?: run {
            renderState = RenderState.ERROR
            return@LaunchedEffect
        }
        val uri = videoUri ?: run {
            renderState = RenderState.ERROR
            return@LaunchedEffect
        }
        val frames = recording.frames
        if (frames.isEmpty()) {
            renderState = RenderState.ERROR
            return@LaunchedEffect
        }

        // Use app's cache dir for temporary output
        val cacheDir = File(context.cacheDir, "rendered")
        cacheDir.mkdirs()
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outputFile = File(cacheDir, "overlaid_${timestamp}.mp4")

        try {
            val renderer = OverlayRenderer(
                inputUri = uri,
                landmarks = frames,
                outputPath = outputFile.absolutePath
            )
            val result = withContext(Dispatchers.IO) {
                renderer.render(context) { progress ->
                    renderProgress = progress.coerceIn(0f, 1f)
                }
            }

            if (result != null && result.exists()) {
                // Save to MediaStore so it appears in gallery
                saveToMediaStore(context, outputFile, "overlaid_${timestamp}.mp4")
                renderedFilePath = outputFile.absolutePath
                renderState = RenderState.DONE
                Toast.makeText(context, "Rendered with skeleton ✓", Toast.LENGTH_LONG).show()
            } else {
                renderState = RenderState.ERROR
                Toast.makeText(context, "Render failed — no output file", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Render exception", e)
            renderState = RenderState.ERROR
            Toast.makeText(context, "Render error: ${e.localizedMessage ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    // ── UI ──
    Box(
        modifier = Modifier.fillMaxSize().background(Color.Black)
    ) {
        if (player == null) {
            // Error / loading state
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = loadError ?: "Loading recording...",
                    color = Color.White,
                    fontSize = 16.sp
                )
            }
        } else {
            // Video player
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        this.player = player
                        useController = true
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                }
            )

            // Skeleton overlay on top (for preview — not baked into video)
            if (showOverlay.value && currentLandmarks.isNotEmpty() && renderState != RenderState.RENDERING) {
                SkeletonOverlay(
                    landmarksMap = currentLandmarks,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // ── Bottom controls ──
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 76.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (renderState) {
                    RenderState.IDLE -> {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Toggle overlay (preview only)
                            Button(
                                onClick = { showOverlay.value = !showOverlay.value },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (showOverlay.value) Color(0xFF1B5E20) else Color(0xCC666666),
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Icon(
                                    imageVector = if (showOverlay.value) Icons.Default.Visibility
                                                  else Icons.Default.VisibilityOff,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = if (showOverlay.value) "  Skeleton ON" else "  Skeleton OFF",
                                    modifier = Modifier.padding(start = 4.dp)
                                )
                            }

                            // Render with skeleton
                            Button(
                                onClick = {
                                    renderState = RenderState.RENDERING
                                    renderProgress = 0f
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF1565C0),
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text("Render with skeleton", fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    RenderState.RENDERING -> {
                        // Progress bar
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "Rendering... ${(renderProgress * 100).toInt()}%",
                                color = Color(0xFF90CAF9),
                                fontSize = 14.sp
                            )
                            LinearProgressIndicator(
                                progress = { renderProgress },
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .width(240.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = Color(0xFF42A5F5),
                                trackColor = Color(0xFF263238)
                            )
                        }
                    }

                    RenderState.DONE -> {
                        // Success indicator
                        Button(
                            onClick = { renderState = RenderState.IDLE },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF1B5E20),
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(20.dp)
                        ) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Text("  Rendered ✓", fontWeight = FontWeight.Bold)
                        }
                    }

                    RenderState.ERROR -> {
                        // Retry
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Render failed",
                                color = Color(0xFFEF5350),
                                fontSize = 14.sp
                            )
                            Button(
                                onClick = {
                                    renderState = RenderState.IDLE
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF37474F),
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(20.dp)
                            ) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }

            // ── Back button (top-left) ──
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp),
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = Color(0xBB000000),
                    contentColor = Color.White
                )
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to camera")
            }

            // ── Elapsed / duration (top-right) ──
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 12.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xBB000000))
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = elapsedText,
                    color = Color(0xCCCCCC),
                    fontSize = 14.sp
                )
            }
        }
    }
}

/**
 * Copy a rendered file to MediaStore so it appears in the gallery / Movies/KataTrainer/.
 */
private fun saveToMediaStore(context: android.content.Context, file: File, displayName: String) {
    try {
        val contentValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/KataTrainer")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }

        val uri = context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, contentValues
        )

        if (uri != null) {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                file.inputStream().use { input ->
                    input.copyTo(os)
                }
            }

            // Mark as finalised so gallery shows it
            contentValues.clear()
            contentValues.put(MediaStore.Video.Media.IS_PENDING, 0)
            context.contentResolver.update(uri, contentValues, null, null)

            Log.i(TAG, "Saved rendered video to MediaStore: $displayName")
        }
    } catch (e: Exception) {
        Log.w(TAG, "Failed to save rendered video to MediaStore", e)
        // The file still exists in cache — user can retrieve it
    }
}

private fun findClosestFrame(frames: List<PoseSnapshot>, playbackPos: Long): PoseSnapshot? {
    if (frames.isEmpty()) return null
    var best = frames[0]
    var bestDist = kotlin.math.abs(best.elapsedMs - playbackPos)
    for (i in 1 until frames.size) {
        val dist = kotlin.math.abs(frames[i].elapsedMs - playbackPos)
        if (dist < bestDist) {
            best = frames[i]
            bestDist = dist
        }
    }
    return best
}

private fun formatPlaybackTime(pos: Long, duration: Long): String {
    val posStr = formatSec(pos / 1000)
    if (duration <= 0) return posStr
    return "$posStr / ${formatSec(duration / 1000)}"
}

private fun formatSec(totalSec: Long): String {
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}