package com.katatrainer.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A named reference kata — a recorded sequence of pose snapshots that represents
 * the "correct" way to perform a kata. Stored as JSON in app internal storage.
 *
 * Delegates frame data to [PoseRecording] internally so we reuse the same
 * serialization format.
 */
data class KataReference(
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    val recording: PoseRecording
) {
    val frames: List<PoseSnapshot> get() = recording.frames
    val frameCount: Int get() = frames.size
    val durationMs: Long get() = frames.lastOrNull()?.elapsedMs ?: 0L

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("createdAt", createdAt)
        put("recording", recording.toJson())
    }

    companion object {
        fun fromJson(json: JSONObject) = KataReference(
            name = json.getString("name"),
            createdAt = json.optLong("createdAt", 0L),
            recording = PoseRecording.fromJson(json.getJSONObject("recording"))
        )
    }
}

/**
 * Manages reference kata files stored in app internal storage.
 * JSON metadata lives under <filesDir>/references/
 * Video copies live under <filesDir>/reference_videos/
 */
class KataReferenceManager(private val filesDir: File) {

    private val refDir: File get() = File(filesDir, "references").also { it.mkdirs() }
    val videoDir: File get() = File(filesDir, "reference_videos").also { it.mkdirs() }

    fun listKatas(): List<KataReference> {
        val files = refDir.listFiles { f -> f.extension == "json" } ?: return emptyList()
        return files.mapNotNull { file ->
            try {
                KataReference.fromJson(JSONObject(file.readText()))
            } catch (e: Exception) {
                null
            }
        }.sortedBy { it.name.lowercase() }
    }

    fun load(name: String): KataReference? {
        val file = refFile(name) ?: return null
        if (!file.exists()) return null
        return try {
            KataReference.fromJson(JSONObject(file.readText()))
        } catch (e: Exception) {
            null
        }
    }

    fun save(reference: KataReference) {
        val file = File(refDir, safeFileName(reference.name) + ".json")
        file.writeText(reference.toJson().toString(2))
    }

    fun delete(name: String): Boolean {
        val jsonFile = refFile(name) ?: return false
        val deleted = jsonFile.delete()
        deleteVideo(name)
        return deleted
    }

    fun rename(oldName: String, newName: String): Boolean {
        val kata = load(oldName) ?: return false
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == oldName) return false

        // Rename video file too
        val oldVideo = getVideoFile(oldName)
        if (oldVideo.exists()) {
            val newVideo = getVideoFile(trimmed)
            oldVideo.renameTo(newVideo)
        }

        // Delete old JSON file
        refFile(oldName)?.delete()
        // Save with new name (videoContentUri still points to internal file, path unchanged)
        val updatedRecording = if (kata.recording.videoContentUri.startsWith("file://")) {
            // Update the URI to reflect new name
            kata.recording.copy(videoContentUri = "file://${getVideoFile(trimmed).absolutePath}")
        } else {
            kata.recording
        }
        val renamed = kata.copy(name = trimmed, recording = updatedRecording)
        save(renamed)
        return true
    }

    // ── Video file management ──

    /** Get the internal video file for a reference kata (may not exist). */
    fun getVideoFile(kataName: String): File {
        return File(videoDir, safeFileName(kataName) + ".mp4")
    }

    /** Copy a video from a content URI to internal storage for a reference kata. */
    fun copyVideo(context: Context, sourceUri: Uri, kataName: String): Boolean {
        return try {
            val dest = getVideoFile(kataName)
            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                dest.outputStream().use { output ->
                    input.copyTo(output, bufferSize = DEFAULT_BUFFER_SIZE)
                }
            } ?: run {
                Log.w(TAG, "Could not open input stream for $sourceUri")
                return false
            }
            Log.i(TAG, "Copied reference video to ${dest.absolutePath} (${dest.length()} bytes)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy reference video", e)
            false
        }
    }

    /** Delete the internal video file for a reference kata. */
    fun deleteVideo(kataName: String) {
        val file = getVideoFile(kataName)
        if (file.exists() && file.delete()) {
            Log.i(TAG, "Deleted video file: ${file.absolutePath}")
        }
    }

    /**
     * Get a playable URI for a reference kata's video.
     * Prefers the local internal copy via FileProvider; falls back to the stored content URI.
     */
    fun getPlayUri(context: Context, kataName: String, videoContentUri: String): Uri? {
        // Check if we have a local copy
        val localFile = getVideoFile(kataName)
        if (localFile.exists()) {
            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                localFile
            )
        }
        // Fall back to the stored URI (may not have permission — caller handles the error)
        if (videoContentUri.isNotBlank()) {
            return Uri.parse(videoContentUri)
        }
        return null
    }

    /** Get the internal file:// URI string for a reference kata's local video. */
    fun getLocalVideoUriString(kataName: String): String {
        return "file://${getVideoFile(kataName).absolutePath}"
    }

    private fun refFile(name: String): File? {
        val safe = safeFileName(name) ?: return null
        return File(refDir, "$safe.json")
    }

    private fun safeFileName(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.replace(Regex("[^a-zA-Z0-9 _-]"), "_")
    }

    companion object {
        private const val TAG = "KataRefManager"
        private const val DEFAULT_BUFFER_SIZE = 8192
    }
}
