package com.katatrainer.data

import org.json.JSONArray
import org.json.JSONObject
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseLandmark

/** Session type constants for PoseRecording.sessionType */
const val SESSION_FREESTYLE = 1
const val SESSION_TRAINING = 2

/**
 * Serializable landmark captured at a single point in time.
 */
data class PoseLandmarkData(
    val type: Int,
    val x: Float,
    val y: Float,
    val z: Float,
    val inFrameLikelihood: Float
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("z", z.toDouble())
        put("inFrameLikelihood", inFrameLikelihood.toDouble())
    }

    companion object {
        fun fromJson(json: JSONObject) = PoseLandmarkData(
            type = json.getInt("type"),
            x = json.getDouble("x").toFloat(),
            y = json.getDouble("y").toFloat(),
            z = json.getDouble("z").toFloat(),
            inFrameLikelihood = json.getDouble("inFrameLikelihood").toFloat()
        )
    }
}

/**
 * A snapshot of all landmarks at a given moment during recording.
 */
data class PoseSnapshot(
    val elapsedMs: Long,
    val landmarks: List<PoseLandmarkData>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("elapsedMs", elapsedMs)
        put("landmarks", JSONArray(landmarks.map { it.toJson() }))
    }

    companion object {
        fun fromJson(json: JSONObject) = PoseSnapshot(
            elapsedMs = json.getLong("elapsedMs"),
            landmarks = (0 until json.getJSONArray("landmarks").length()).map { i ->
                PoseLandmarkData.fromJson(json.getJSONArray("landmarks").getJSONObject(i))
            }
        )
    }
}

/**
 * Complete recording with metadata and all frames.
 */
data class PoseRecording(
    val version: Int = 2,
    val videoFileName: String,
    val videoContentUri: String = "",
    val frames: List<PoseSnapshot>,
    /** SESSION_FREESTYLE (1) or SESSION_TRAINING (2) */
    val sessionType: Int = SESSION_FREESTYLE,
    /** Name of the reference kata used (training sessions only) */
    val referenceName: String = "",
    /** Width of the source camera/video frame (for landmark scaling in comparison) */
    val sourceWidth: Int = 640,
    /** Height of the source camera/video frame */
    val sourceHeight: Int = 480
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("version", version)
        put("videoFileName", videoFileName)
        put("videoContentUri", videoContentUri)
        put("frames", JSONArray(frames.map { it.toJson() }))
        if (sessionType != SESSION_FREESTYLE || referenceName.isNotEmpty()) {
            put("sessionType", sessionType)
            put("referenceName", referenceName)
        }
        if (sourceWidth != 640 || sourceHeight != 480) {
            put("sourceWidth", sourceWidth)
            put("sourceHeight", sourceHeight)
        }
    }

    companion object {
        fun fromJson(json: JSONObject) = PoseRecording(
            version = json.optInt("version", 1),
            videoFileName = json.getString("videoFileName"),
            videoContentUri = json.optString("videoContentUri", ""),
            frames = (0 until json.getJSONArray("frames").length()).map { i ->
                PoseSnapshot.fromJson(json.getJSONArray("frames").getJSONObject(i))
            },
            sessionType = json.optInt("sessionType", SESSION_FREESTYLE),
            referenceName = json.optString("referenceName", ""),
            sourceWidth = json.optInt("sourceWidth", 640),
            sourceHeight = json.optInt("sourceHeight", 480)
        )
    }
}

/**
 * Convert a live ML Kit Pose into a list of PoseLandmarkData.
 * Only includes landmarks that are actually detected (non-null, valid position).
 */
fun Pose.toLandmarkData(): List<PoseLandmarkData> {
    val result = mutableListOf<PoseLandmarkData>()
    for (type in ALL_LANDMARK_TYPES) {
        val lm = getPoseLandmark(type) ?: continue
        if (lm.position.x >= 0 && lm.position.y >= 0) {
            result.add(
                PoseLandmarkData(
                    type = type,
                    x = lm.position.x,
                    y = lm.position.y,
                    z = lm.position3D.z,
                    inFrameLikelihood = lm.inFrameLikelihood
                )
            )
        }
    }
    return result
}

/** The full set of 33 ML Kit pose landmark types. */
val ALL_LANDMARK_TYPES = listOf(
    PoseLandmark.NOSE,
    PoseLandmark.LEFT_EYE_INNER,
    PoseLandmark.LEFT_EYE,
    PoseLandmark.LEFT_EYE_OUTER,
    PoseLandmark.RIGHT_EYE_INNER,
    PoseLandmark.RIGHT_EYE,
    PoseLandmark.RIGHT_EYE_OUTER,
    PoseLandmark.LEFT_EAR,
    PoseLandmark.RIGHT_EAR,
    // MOUTH_LEFT/MOUTH_RIGHT not available in ML Kit 18.0.0-beta5
    PoseLandmark.LEFT_SHOULDER,
    PoseLandmark.RIGHT_SHOULDER,
    PoseLandmark.LEFT_ELBOW,
    PoseLandmark.RIGHT_ELBOW,
    PoseLandmark.LEFT_WRIST,
    PoseLandmark.RIGHT_WRIST,
    PoseLandmark.LEFT_PINKY,
    PoseLandmark.RIGHT_PINKY,
    PoseLandmark.LEFT_INDEX,
    PoseLandmark.RIGHT_INDEX,
    PoseLandmark.LEFT_THUMB,
    PoseLandmark.RIGHT_THUMB,
    PoseLandmark.LEFT_HIP,
    PoseLandmark.RIGHT_HIP,
    PoseLandmark.LEFT_KNEE,
    PoseLandmark.RIGHT_KNEE,
    PoseLandmark.LEFT_ANKLE,
    PoseLandmark.RIGHT_ANKLE,
    PoseLandmark.LEFT_HEEL,
    PoseLandmark.RIGHT_HEEL,
    PoseLandmark.LEFT_FOOT_INDEX,
    PoseLandmark.RIGHT_FOOT_INDEX
)
