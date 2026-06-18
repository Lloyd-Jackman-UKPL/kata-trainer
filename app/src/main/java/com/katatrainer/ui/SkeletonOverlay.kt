package com.katatrainer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseLandmark
import com.katatrainer.data.JointScore
import com.katatrainer.data.FrameComparison

/**
 * Skeleton overlay rendered via Compose Canvas.
 * Draws body joints as dots and connections as lines.
 *
 * Three modes:
 * 1. Live camera (Pose) — uniform green skeleton
 * 2. Playback from saved data (Map) — uniform green skeleton
 * 3. Training comparison (Map + FrameComparison) — colour-coded by correctness
 */

@Composable
fun SkeletonOverlay(
    pose: Pose?,
    modifier: Modifier = Modifier
) {
    val landmarks = pose?.let { p ->
        mutableMapOf<Int, Pair<Float, Float>>().apply {
            for (landmarkType in ALL_LANDMARK_TYPES) {
                val lm = p.getPoseLandmark(landmarkType)
                if (lm != null && lm.position.x >= 0 && lm.position.y >= 0) {
                    put(landmarkType, lm.position.x to lm.position.y)
                }
            }
        }
    }
    SkeletonOverlay(landmarksMap = landmarks ?: emptyMap(), modifier = modifier)
}

/**
 * Skeleton overlay from a pre-collected map of landmark types to pixel positions.
 * Used during playback review from saved landmark data.
 */
@Composable
fun SkeletonOverlay(
    landmarksMap: Map<Int, Pair<Float, Float>>,
    modifier: Modifier = Modifier
) {
    SkeletonOverlay(
        landmarksMap = landmarksMap,
        comparison = null,
        modifier = modifier
    )
}

/**
 * Skeleton overlay from a pre-collected map of landmark types to pixel positions,
 * rendered with custom colours (e.g. dim white for reference skeleton overlay).
 * Used during training review side-by-side / overlay mode.
 */
@Composable
fun SkeletonOverlay(
    landmarksMap: Map<Int, Pair<Float, Float>>,
    lineColor: Color,
    jointColor: Color,
    modifier: Modifier = Modifier
) {
    SkeletonOverlay(
        landmarksMap = landmarksMap,
        comparison = null,
        modifier = modifier,
        defaultLineColor = lineColor,
        defaultJointColor = jointColor
    )
}

/**
 * Skeleton overlay with optional comparison-based colour coding.
 *
 * @param landmarksMap landmark type -> (x, y) position in raw camera coords
 * @param comparison If provided, joints/connections are coloured based on correctness
 * @param modifier
 * @param defaultLineColor Colour for skeleton lines when comparison is null (default green)
 * @param defaultJointColor Colour for joint dots when comparison is null (default cyan)
 */
@Composable
fun SkeletonOverlay(
    landmarksMap: Map<Int, Pair<Float, Float>>,
    comparison: FrameComparison?,
    modifier: Modifier = Modifier,
    defaultLineColor: Color = Color.Green,
    defaultJointColor: Color = Color.Cyan
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        if (landmarksMap.isEmpty()) return@Canvas

        val scaleX = size.width / 640f
        val scaleY = size.height / 480f

        fun pos(type: Int): Offset? {
            val pair = landmarksMap[type] ?: return null
            return Offset(pair.first * scaleX, pair.second * scaleY)
        }

        if (comparison != null) {
            // ── Training mode: colour-coded skeleton ──

            // Determine colour for each connection based on the joints it connects
            for ((a, b) in CONNECTIONS) {
                val p1 = pos(a) ?: continue
                val p2 = pos(b) ?: continue

                val colour = connectionColour(a, b, comparison)
                drawLine(
                    color = colour,
                    start = p1,
                    end = p2,
                    strokeWidth = 5f,
                    cap = StrokeCap.Round
                )
            }

            // Draw joints with colour based on their role in scored joints
            for ((type, pair) in landmarksMap) {
                val colour = jointColour(type, comparison)
                drawCircle(
                    color = colour,
                    radius = 9f,
                    center = Offset(pair.first * scaleX, pair.second * scaleY)
                )
            }
        } else {
            // ── Default mode: skeleton with customisable colours ──

            for ((a, b) in CONNECTIONS) {
                val p1 = pos(a) ?: continue
                val p2 = pos(b) ?: continue
                drawLine(
                    color = defaultLineColor,
                    start = p1,
                    end = p2,
                    strokeWidth = 4f,
                    cap = StrokeCap.Round
                )
            }

            for (pair in landmarksMap.values) {
                drawCircle(
                    color = defaultJointColor,
                    radius = 8f,
                    center = Offset(pair.first * scaleX, pair.second * scaleY)
                )
            }
        }
    }
}

/**
 * Determine the colour for a connection between two joints based on
 * whether the related scored joints are correct or not.
 */
private fun connectionColour(a: Int, b: Int, comparison: FrameComparison): Color {
    // Map connections to their associated scored joint
    val scoredJointName = connectionToScoredJoint(a, b) ?: return Color.Green

    val score = comparison.jointScores[scoredJointName]
    return when {
        score == null -> Color.Green   // no score for this connection
        score.isCorrect -> Color(0xFF4CAF50)  // green
        score.deviationDeg > 45f -> Color(0xFFF44336)  // red = way off
        else -> Color(0xFFFFC107)  // amber = close but not quite
    }
}

/**
 * Determine the colour for a joint dot based on correctness of scored joints.
 */
private fun jointColour(jointType: Int, comparison: FrameComparison): Color {
    val jointName = landmarkToJointName(jointType) ?: return Color.Cyan
    val score = comparison.jointScores[jointName] ?: return Color.Cyan

    return when {
        score.isCorrect -> Color(0xFF4CAF50)
        score.deviationDeg > 45f -> Color(0xFFF44336)
        else -> Color(0xFFFFC107)
    }
}

/**
 * Map a connection (pair of landmark types) to the scored joint it belongs to.
 */
private fun connectionToScoredJoint(a: Int, b: Int): String? {
    return when {
        // Elbow connections
        setOf(a, b).contains(PoseLandmark.LEFT_ELBOW) &&
            (setOf(a, b).contains(PoseLandmark.LEFT_SHOULDER) || setOf(a, b).contains(PoseLandmark.LEFT_WRIST))
                -> "left_elbow"

        setOf(a, b).contains(PoseLandmark.RIGHT_ELBOW) &&
            (setOf(a, b).contains(PoseLandmark.RIGHT_SHOULDER) || setOf(a, b).contains(PoseLandmark.RIGHT_WRIST))
                -> "right_elbow"

        // Knee connections
        setOf(a, b).contains(PoseLandmark.LEFT_KNEE) &&
            (setOf(a, b).contains(PoseLandmark.LEFT_HIP) || setOf(a, b).contains(PoseLandmark.LEFT_ANKLE))
                -> "left_knee"

        setOf(a, b).contains(PoseLandmark.RIGHT_KNEE) &&
            (setOf(a, b).contains(PoseLandmark.RIGHT_HIP) || setOf(a, b).contains(PoseLandmark.RIGHT_ANKLE))
                -> "right_knee"

        // Shoulder connections
        setOf(a, b).contains(PoseLandmark.LEFT_SHOULDER) &&
            (setOf(a, b).contains(PoseLandmark.LEFT_ELBOW) || setOf(a, b).contains(PoseLandmark.LEFT_HIP))
                -> "left_shoulder"

        setOf(a, b).contains(PoseLandmark.RIGHT_SHOULDER) &&
            (setOf(a, b).contains(PoseLandmark.RIGHT_ELBOW) || setOf(a, b).contains(PoseLandmark.RIGHT_HIP))
                -> "right_shoulder"

        // Hip connections
        setOf(a, b).contains(PoseLandmark.LEFT_HIP) &&
            (setOf(a, b).contains(PoseLandmark.LEFT_SHOULDER) || setOf(a, b).contains(PoseLandmark.LEFT_KNEE))
                -> "left_hip"

        setOf(a, b).contains(PoseLandmark.RIGHT_HIP) &&
            (setOf(a, b).contains(PoseLandmark.RIGHT_SHOULDER) || setOf(a, b).contains(PoseLandmark.RIGHT_KNEE))
                -> "right_hip"

        else -> null
    }
}

/**
 * Map a landmark type to its scored joint name.
 */
private fun landmarkToJointName(type: Int): String? {
    return when (type) {
        PoseLandmark.LEFT_ELBOW -> "left_elbow"
        PoseLandmark.RIGHT_ELBOW -> "right_elbow"
        PoseLandmark.LEFT_KNEE -> "left_knee"
        PoseLandmark.RIGHT_KNEE -> "right_knee"
        PoseLandmark.LEFT_SHOULDER -> "left_shoulder"
        PoseLandmark.RIGHT_SHOULDER -> "right_shoulder"
        PoseLandmark.LEFT_HIP -> "left_hip"
        PoseLandmark.RIGHT_HIP -> "right_hip"
        else -> null
    }
}

internal val ALL_LANDMARK_TYPES = listOf(
    PoseLandmark.LEFT_EAR,
    PoseLandmark.RIGHT_EAR,
    PoseLandmark.LEFT_EYE,
    PoseLandmark.RIGHT_EYE,
    PoseLandmark.NOSE,
    PoseLandmark.LEFT_SHOULDER,
    PoseLandmark.RIGHT_SHOULDER,
    PoseLandmark.LEFT_ELBOW,
    PoseLandmark.RIGHT_ELBOW,
    PoseLandmark.LEFT_WRIST,
    PoseLandmark.RIGHT_WRIST,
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

internal val CONNECTIONS = listOf(
    // Torso
    PoseLandmark.LEFT_SHOULDER to PoseLandmark.RIGHT_SHOULDER,
    PoseLandmark.LEFT_SHOULDER to PoseLandmark.LEFT_HIP,
    PoseLandmark.RIGHT_SHOULDER to PoseLandmark.RIGHT_HIP,
    PoseLandmark.LEFT_HIP to PoseLandmark.RIGHT_HIP,
    // Left arm
    PoseLandmark.LEFT_SHOULDER to PoseLandmark.LEFT_ELBOW,
    PoseLandmark.LEFT_ELBOW to PoseLandmark.LEFT_WRIST,
    // Right arm
    PoseLandmark.RIGHT_SHOULDER to PoseLandmark.RIGHT_ELBOW,
    PoseLandmark.RIGHT_ELBOW to PoseLandmark.RIGHT_WRIST,
    // Left leg
    PoseLandmark.LEFT_HIP to PoseLandmark.LEFT_KNEE,
    PoseLandmark.LEFT_KNEE to PoseLandmark.LEFT_ANKLE,
    PoseLandmark.LEFT_ANKLE to PoseLandmark.LEFT_HEEL,
    PoseLandmark.LEFT_ANKLE to PoseLandmark.LEFT_FOOT_INDEX,
    // Right leg
    PoseLandmark.RIGHT_HIP to PoseLandmark.RIGHT_KNEE,
    PoseLandmark.RIGHT_KNEE to PoseLandmark.RIGHT_ANKLE,
    PoseLandmark.RIGHT_ANKLE to PoseLandmark.RIGHT_HEEL,
    PoseLandmark.RIGHT_ANKLE to PoseLandmark.RIGHT_FOOT_INDEX,
    // Face
    PoseLandmark.NOSE to PoseLandmark.LEFT_EYE,
    PoseLandmark.NOSE to PoseLandmark.RIGHT_EYE,
    PoseLandmark.LEFT_EYE to PoseLandmark.LEFT_EAR,
    PoseLandmark.RIGHT_EYE to PoseLandmark.RIGHT_EAR
)
