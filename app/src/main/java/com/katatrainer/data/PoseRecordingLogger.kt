package com.katatrainer.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import com.google.mlkit.vision.pose.Pose
import java.io.File

/**
 * Accumulates pose snapshots during a recording session and saves them
 * as a JSON file alongside the recorded video.
 *
 * The JSON file is saved to [context.filesDir]/recordings/ and contains
 * all landmark data for every frame plus the video's content URI so the
 * review screen can open both together.
 */
class PoseRecordingLogger(
    private val videoFileName: String,
    private val recordingStartMs: Long
) {
    private val frames = mutableListOf<PoseSnapshot>()

    /** Call on every frame that has a pose detected. */
    fun logPose(pose: Pose) {
        val elapsedMs = System.currentTimeMillis() - recordingStartMs
        frames.add(PoseSnapshot(elapsedMs = elapsedMs, landmarks = pose.toLandmarkData()))
    }

    /** Return the accumulated frames (for augmented-saving with training metadata). */
    fun getFrames(): List<PoseSnapshot> = frames.toList()

    /**
     * Save the recorded landmarks and look up the video URI from MediaStore.
     * Returns the absolute path to the JSON file, or null on failure.
     *
     * Call this AFTER the video recording has been fully written to MediaStore
     * (i.e. in the VideoRecordEvent.Finalize success handler).
     */
    fun save(context: Context): File? {
        // Look up the video URI from MediaStore by filename
        val videoUri = queryVideoUri(context, videoFileName)

        val recording = PoseRecording(
            videoFileName = videoFileName,
            videoContentUri = videoUri?.toString() ?: "",
            frames = frames.toList()
        )

        return try {
            val dir = File(context.filesDir, "recordings")
            dir.mkdirs()
            val jsonFile = File(dir, videoFileName.replace(".mp4", ".json"))
            jsonFile.writeText(recording.toJson().toString(2))
            Log.i(TAG, "Saved ${frames.size} pose frames to ${jsonFile.absolutePath}")
            jsonFile
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save pose recording", e)
            null
        }
    }

    private fun queryVideoUri(context: Context, fileName: String): Uri? {
        val collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Video.Media._ID)
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(fileName)

        return try {
            context.contentResolver.query(
                collectionUri, projection, selection, selectionArgs, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(
                        cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    )
                    ContentUris.withAppendedId(collectionUri, id)
                } else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query video URI for $fileName", e)
            null
        }
    }

    companion object {
        private const val TAG = "PoseRecordingLogger"
    }
}
