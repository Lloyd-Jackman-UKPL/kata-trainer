package com.katatrainer.camera

import android.util.Log
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseLandmark
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Detects the Shotokan karate yoi (ready) position from ML Kit pose landmarks.
 *
 * Yoi characteristics (Hachiji-dachi stance):
 * - Feet shoulder-width apart
 * - Fists at hip level, in front of the body
 * - Arms slightly bent (~150° at elbow)
 * - Body upright, shoulders level
 * - Position held steady for ~0.5s
 */
class YoiDetector(
    private val holdFrames: Int = 15  // ~0.5s at 30fps
) {
    private var steadyFrameCount = 0
    private var wasYoi = false

    /**
     * Returns true if the pose matches yoi position held steadily.
     */
    fun isYoi(pose: Pose): Boolean {
        val leftAnkle = pose.getPoseLandmark(PoseLandmark.LEFT_ANKLE) ?: return false
        val rightAnkle = pose.getPoseLandmark(PoseLandmark.RIGHT_ANKLE) ?: return false
        val leftWrist = pose.getPoseLandmark(PoseLandmark.LEFT_WRIST) ?: return false
        val rightWrist = pose.getPoseLandmark(PoseLandmark.RIGHT_WRIST) ?: return false
        val leftElbow = pose.getPoseLandmark(PoseLandmark.LEFT_ELBOW) ?: return false
        val rightElbow = pose.getPoseLandmark(PoseLandmark.RIGHT_ELBOW) ?: return false
        val leftHip = pose.getPoseLandmark(PoseLandmark.LEFT_HIP) ?: return false
        val rightHip = pose.getPoseLandmark(PoseLandmark.RIGHT_HIP) ?: return false
        val leftShoulder = pose.getPoseLandmark(PoseLandmark.LEFT_SHOULDER) ?: return false
        val rightShoulder = pose.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER) ?: return false

        // 1. Stance: feet shoulder-width apart
        val ankleDist = abs(leftAnkle.position.x - rightAnkle.position.x)
        val shoulderDist = abs(leftShoulder.position.x - rightShoulder.position.x)
        if (shoulderDist < 10f) return false  // Too close to camera, unreliable
        val stanceOk = ankleDist >= shoulderDist * 0.65f &&
                       ankleDist <= shoulderDist * 1.35f

        // 2. Hands at hip level: wrists slightly below hips
        val hipCenterY = (leftHip.position.y + rightHip.position.y) / 2f
        val wristsBelowHips = leftWrist.position.y > hipCenterY - 30f &&
                              rightWrist.position.y > hipCenterY - 30f
        val wristsNotTooLow = leftWrist.position.y < hipCenterY + 130f &&
                              rightWrist.position.y < hipCenterY + 130f

        // 3. Hands aligned with outer hips (X-axis)
        val wristLeftAtHip = leftWrist.position.x >= leftHip.position.x - 50f
        val wristRightAtHip = rightWrist.position.x <= rightHip.position.x + 50f

        // 4. Arms not raised: wrists below elbows
        val armsDown = leftWrist.position.y > leftElbow.position.y &&
                       rightWrist.position.y > rightElbow.position.y

        // 5. Elbows slightly bent (~145-170°, not locked straight, not fully bent)
        val leftElbowAngle = angleAt(leftElbow, leftShoulder, leftWrist)
        val rightElbowAngle = angleAt(rightElbow, rightShoulder, rightWrist)
        val elbowBendOk = leftElbowAngle > 130f && leftElbowAngle < 175f &&
                          rightElbowAngle > 130f && rightElbowAngle < 175f

        // 6. Body upright: shoulders roughly level
        val shouldersLevel = abs(leftShoulder.position.y - rightShoulder.position.y) < 35f

        val yoiDetected = stanceOk && wristsBelowHips && wristsNotTooLow &&
                          wristLeftAtHip && wristRightAtHip &&
                          armsDown && elbowBendOk && shouldersLevel

        if (yoiDetected) {
            steadyFrameCount++
        } else {
            steadyFrameCount = 0
        }

        val confirmed = steadyFrameCount >= holdFrames

        // Log transitions for debugging
        if (confirmed && !wasYoi) {
            wasYoi = true
            Log.i(TAG, "Yoi detected! (ankleDist=$ankleDist, shoulderDist=$shoulderDist, " +
                   "leftElbowAngle=%.1f, rightElbowAngle=%.1f)".format(leftElbowAngle, rightElbowAngle))
        } else if (!yoiDetected && wasYoi) {
            wasYoi = false
        }

        return confirmed
    }

    /** Reset frame counter (call between yoi-to-start and yoi-to-stop) */
    fun reset() {
        steadyFrameCount = 0
        wasYoi = false
    }

    /** Angle at [center] between vectors center→[a] and center→[b], in degrees */
    private fun angleAt(center: PoseLandmark, a: PoseLandmark, b: PoseLandmark): Float {
        val v1x = a.position.x - center.position.x
        val v1y = a.position.y - center.position.y
        val v2x = b.position.x - center.position.x
        val v2y = b.position.y - center.position.y
        val dot = v1x * v2x + v1y * v2y
        val mag1 = sqrt(v1x * v1x + v1y * v1y)
        val mag2 = sqrt(v2x * v2x + v2y * v2y)
        if (mag1 < 1f || mag2 < 1f) return 0f
        val cosTheta = (dot / (mag1 * mag2)).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(cosTheta.toDouble())).toFloat()
    }

    companion object {
        private const val TAG = "YoiDetector"
    }
}
