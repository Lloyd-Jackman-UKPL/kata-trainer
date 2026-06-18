package com.katatrainer.data

import android.util.Log
import com.google.mlkit.vision.pose.PoseLandmark
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Result of comparing a user's live pose against a reference kata at a specific frame.
 */
data class JointScore(
    /** The joint angle in the user's live pose */
    val userAngle: Float,
    /** The joint angle in the reference kata */
    val refAngle: Float,
    /** Absolute deviation in degrees */
    val deviationDeg: Float,
    /** Whether the deviation is within the acceptable threshold */
    val isCorrect: Boolean
)

/**
 * Complete frame-level comparison result.
 */
data class FrameComparison(
    /** The reference frame index that was matched to the current live frame */
    val refFrameIndex: Int,
    /** Per-joint-angle scores */
    val jointScores: Map<String, JointScore>,
    /** Overall accuracy: 0.0 (nothing correct) to 1.0 (perfect) */
    val accuracy: Float,
    /** Fraction of scored joints that are within tolerance */
    val correctFraction: Float
)

/**
 * Compares live pose landmarks against a recorded reference kata.
 *
 * Uses joint angles (invariant to body size, camera distance) rather than
 * raw coordinates. Uses Dynamic Time Warping (DTW) frame alignment so that
 * the user can perform the kata faster or slower and still get a fair comparison.
 */
class PoseComparisonEngine {

    /**
     * Compute all key joint angles from a landmark map.
     * Returns a map of joint name -> angle in degrees.
     *
     * @param landmarks Map of PoseLandmark type to (x, y) pixel position
     */
    fun extractAngles(landmarks: Map<Int, Pair<Float, Float>>): Map<String, Float> {
        val angles = mutableMapOf<String, Float>()

        // 8 key karate joints:
        // Elbows (important for arm techniques)
        angles["left_elbow"] = angleAt(landmarks, PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_ELBOW, PoseLandmark.LEFT_WRIST)
        angles["right_elbow"] = angleAt(landmarks, PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_ELBOW, PoseLandmark.RIGHT_WRIST)

        // Knees (important for stances)
        angles["left_knee"] = angleAt(landmarks, PoseLandmark.LEFT_HIP, PoseLandmark.LEFT_KNEE, PoseLandmark.LEFT_ANKLE)
        angles["right_knee"] = angleAt(landmarks, PoseLandmark.RIGHT_HIP, PoseLandmark.RIGHT_KNEE, PoseLandmark.RIGHT_ANKLE)

        // Shoulders (important for arm angle/hand position)
        angles["left_shoulder"] = angleAt(landmarks, PoseLandmark.LEFT_ELBOW, PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_HIP)
        angles["right_shoulder"] = angleAt(landmarks, PoseLandmark.RIGHT_ELBOW, PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_HIP)

        // Hip angle (important for stance width and torso orientation)
        angles["left_hip"] = angleAt(landmarks, PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_HIP, PoseLandmark.LEFT_KNEE)
        angles["right_hip"] = angleAt(landmarks, PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_HIP, PoseLandmark.RIGHT_KNEE)

        // Torso twist: angle between shoulder line and hip line
        val torsoTwist = computeTorsoTwist(landmarks)
        if (torsoTwist != null) {
            angles["torso_twist"] = torsoTwist
        }

        return angles.filterValues { it.isFinite() && it > 0f }
    }

    /**
     * Find the best-matching reference frame for the current live frame
     * using DTW (Dynamic Time Warping) alignment.
     *
     * @param userAngles Joint angles of the current live pose
     * @param refAngles List of reference angle maps (one per frame)
     * @param dtwState Mutable DTW state tracking alignment position
     * @return Index in [refAngles] of the best-matching frame
     */
    fun findBestReferenceFrame(
        userAngles: Map<String, Float>,
        refAngles: List<Map<String, Float>>,
        dtwState: DtwState
    ): Int {
        if (refAngles.isEmpty()) return 0

        // Search in a window around the current DTW position to find the closest match
        val searchRadius = 15  // search ±15 frames around expected position
        val center = dtwState.currentRefIndex.coerceIn(0, refAngles.size - 1)
        val start = (center - searchRadius).coerceAtLeast(0)
        val end = (center + searchRadius).coerceAtMost(refAngles.size - 1)

        var bestIdx = center
        var bestDist = Float.MAX_VALUE

        for (i in start..end) {
            val ref = refAngles[i]
            val dist = angleDistance(userAngles, ref)
            // Prefer closer frames to the expected position (smaller index)
            val penalty = abs(i - center) * 0.5f  // small penalty for distance from expected
            val score = dist + penalty
            if (score < bestDist) {
                bestDist = score
                bestIdx = i
            }
        }

        dtwState.currentRefIndex = bestIdx
        dtwState.liveFrameCount++

        return bestIdx
    }

    /**
     * Compare live angles against reference angles and produce per-joint scores.
     */
    fun compareAngles(
        userAngles: Map<String, Float>,
        refAngles: Map<String, Float>,
        toleranceDeg: Float = DEFAULT_TOLERANCE_DEG
    ): FrameComparison {
        val scores = mutableMapOf<String, JointScore>()
        var correctCount = 0
        var scoredCount = 0

        for ((jointName, refAngle) in refAngles) {
            val userAngle = userAngles[jointName] ?: continue
            val deviation = angleDifference(userAngle, refAngle)
            val isCorrect = deviation <= toleranceDeg

            scores[jointName] = JointScore(
                userAngle = userAngle,
                refAngle = refAngle,
                deviationDeg = deviation,
                isCorrect = isCorrect
            )

            scoredCount++
            if (isCorrect) correctCount++
        }

        val accuracy = if (scoredCount > 0) {
            scores.values.sumOf { (1f - (it.deviationDeg / 180f).coerceIn(0f, 1f)).toDouble() } / scoredCount
        } else 0f

        val correctFraction = if (scoredCount > 0) correctCount.toFloat() / scoredCount else 0f

        return FrameComparison(
            refFrameIndex = 0,         // set by caller
            jointScores = scores,
            accuracy = accuracy.toFloat(),
            correctFraction = correctFraction
        )
    }

    private fun angleDifference(a: Float, b: Float): Float {
        val diff = abs(a - b)
        return if (diff > 180f) 360f - diff else diff
    }

    private fun angleDistance(angles1: Map<String, Float>, angles2: Map<String, Float>): Float {
        var sumSq = 0f
        var count = 0
        for ((key, a1) in angles1) {
            val a2 = angles2[key] ?: continue
            val diff = angleDifference(a1, a2)
            sumSq += diff * diff
            count++
        }
        return if (count > 0) sqrt(sumSq / count) else Float.MAX_VALUE
    }

    private fun angleAt(
        landmarks: Map<Int, Pair<Float, Float>>,
        a: Int,
        center: Int,
        b: Int
    ): Float {
        val pA = landmarks[a] ?: return 0f
        val pC = landmarks[center] ?: return 0f
        val pB = landmarks[b] ?: return 0f

        val v1x = pA.first - pC.first
        val v1y = pA.second - pC.second
        val v2x = pB.first - pC.first
        val v2y = pB.second - pC.second

        val dot = v1x * v2x + v1y * v2y
        val mag1 = sqrt(v1x * v1x + v1y * v1y)
        val mag2 = sqrt(v2x * v2x + v2y * v2y)
        if (mag1 < 1f || mag2 < 1f) return 0f

        val cosTheta = (dot / (mag1 * mag2)).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(cosTheta.toDouble())).toFloat()
    }

    private fun computeTorsoTwist(landmarks: Map<Int, Pair<Float, Float>>): Float? {
        val leftShoulder = landmarks[PoseLandmark.LEFT_SHOULDER] ?: return null
        val rightShoulder = landmarks[PoseLandmark.RIGHT_SHOULDER] ?: return null
        val leftHip = landmarks[PoseLandmark.LEFT_HIP] ?: return null
        val rightHip = landmarks[PoseLandmark.RIGHT_HIP] ?: return null

        // Shoulder line angle from horizontal
        val shoulderAngle = Math.toDegrees(
            kotlin.math.atan2(
                (rightShoulder.second - leftShoulder.second).toDouble(),
                (rightShoulder.first - leftShoulder.first).toDouble()
            )
        ).toFloat()

        // Hip line angle from horizontal
        val hipAngle = Math.toDegrees(
            kotlin.math.atan2(
                (rightHip.second - leftHip.second).toDouble(),
                (rightHip.first - leftHip.first).toDouble()
            )
        ).toFloat()

        val twist = abs(shoulderAngle - hipAngle)
        return if (twist > 180f) 360f - twist else twist
    }

    companion object {
        private const val TAG = "PoseComparison"
        const val DEFAULT_TOLERANCE_DEG = 25f  // degrees of acceptable deviation
    }
}

/**
 * Mutable state tracking DTW alignment progress across frames.
 */
class DtwState {
    var currentRefIndex: Int = 0
    var liveFrameCount: Int = 0

    fun reset() {
        currentRefIndex = 0
        liveFrameCount = 0
    }
}
