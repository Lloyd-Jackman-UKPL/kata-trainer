package com.katatrainer.data

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Processes a reference video file to extract pose landmarks frame by frame.
 *
 * Uses MediaMetadataRetriever to grab frames at a target FPS, then runs each
 * through ML Kit Pose Detection to produce a sequence of pose snapshots.
 *
 * This runs on-device (Android only, not on VPS) because ML Kit is an Android SDK.
 */
class ReferenceVideoProcessor(private val context: Context) {

    private val poseDetector: PoseDetector = PoseDetection.getClient(
        PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build()
    )

    /**
     * Process a video URI and produce a [KataReference].
     *
     * @param videoUri The video content URI (from SAF file picker)
     * @param kataName Name for this reference kata
     * @param targetFps Frames per second to extract (default 10 to balance quality vs processing time)
     * @param onProgress Called with 0.0..1.0 progress updates on the main thread
     * @return A [KataReference] with all extracted pose frames, or null on failure
     */
    suspend fun processVideo(
        videoUri: Uri,
        kataName: String,
        targetFps: Int = TARGET_FPS,
        onProgress: (Float) -> Unit = {}
    ): KataReference? = withContext(Dispatchers.IO) {
        Log.i(TAG, "Processing reference video: $videoUri at ${targetFps}fps")

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, videoUri)

            // Get video duration
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: run {
                Log.e(TAG, "Could not get video duration")
                return@withContext null
            }

            // Get video dimensions for landmark scaling
            val videoWidth = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val videoHeight = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            Log.i(TAG, "Video resolution: ${videoWidth}x$videoHeight")

            Log.i(TAG, "Video duration: ${durationMs}ms")

            val frameIntervalUs = 1_000_000L / targetFps  // microseconds between frames
            val frames = mutableListOf<PoseSnapshot>()
            var timestampUs = 0L
            val startTimeMs = System.currentTimeMillis()
            var processedCount = 0
            val totalFrames = (durationMs * targetFps / 1000).toInt()

            while (timestampUs < durationMs * 1000L) {
                val bitmap = try {
                    retriever.getFrameAtTime(
                        timestampUs,
                        MediaMetadataRetriever.OPTION_CLOSEST
                    )
                } catch (e: Exception) {
                    null
                }

                if (bitmap != null) {
                    val snapshot = detectPose(bitmap, timestampUs / 1000L)
                    if (snapshot != null) {
                        frames.add(snapshot)
                    }
                    bitmap.recycle()
                }

                processedCount++
                val progress = processedCount.toFloat() / totalFrames.toFloat()
                withContext(Dispatchers.Main) {
                    onProgress(progress.coerceIn(0f, 1f))
                }

                timestampUs += frameIntervalUs
            }

            val elapsed = System.currentTimeMillis() - startTimeMs
            Log.i(TAG, "Extracted ${frames.size}/$totalFrames frames in ${elapsed}ms for '$kataName'")

            if (frames.isEmpty()) {
                Log.w(TAG, "No poses detected in video — checked $totalFrames frames, found 0 with poses")
                return@withContext null
            }

            val recording = PoseRecording(
                videoFileName = "",
                videoContentUri = videoUri.toString(),
                frames = frames,
                sourceWidth = videoWidth,
                sourceHeight = videoHeight
            )

            KataReference(
                name = kataName,
                recording = recording
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error processing reference video", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    /**
     * Run ML Kit pose detection on a bitmap.
     */
    private suspend fun detectPose(bitmap: Bitmap, elapsedMs: Long): PoseSnapshot? {
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val pose = suspendCancellableCoroutine { cont ->
                poseDetector.process(image)
                    .addOnSuccessListener { result -> cont.resume(result) }
                    .addOnFailureListener { e -> cont.resumeWithException(e) }
                cont.invokeOnCancellation {
                    // ML Kit Tasks don't support cancellation, but at least we stop
                    // holding a reference to the bitmap
                }
            }
            if (pose.allPoseLandmarks.isNotEmpty()) {
                PoseSnapshot(
                    elapsedMs = elapsedMs,
                    landmarks = pose.toLandmarkData()
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Frame detection failed at ${elapsedMs}ms", e)
            null
        }
    }

    companion object {
        private const val TAG = "RefVideoProcessor"
        private const val TARGET_FPS = 10
    }
}
