package com.jarvis.assistant.vision.camera

import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin body-contour and skeletal pose generator.
 * Replaces loose rectangular boxes on people with body-hugging head, shoulders,
 * arms, and torso silhouettes directly aligned over the detected person.
 */
object PersonContourBuilder {

    /**
     * Normalized skeletal landmarks & edges plus outer body silhouette polygon.
     */
    data class BodyPoseGeometry(
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val contourPointsNorm: List<Pair<Float, Float>>,
        val landmarks: List<VisionLandmark>,
        val landmarkEdges: List<VisionLandmarkEdge>
    )

    /**
     * Builds a smooth body silhouette polygon & clean upper/full body landmarks
     * from named normalized keypoints (compatible with ML Kit Pose landmarks or Gemini landmarks).
     */
    fun buildFromKeypoints(keypoints: Map<String, Pair<Float, Float>>): BodyPoseGeometry? {
        if (keypoints.isEmpty()) return null

        val nose = keypoints["nose"]
        val leftEar = keypoints["left_ear"]
        val rightEar = keypoints["right_ear"]
        val leftShoulder = keypoints["left_shoulder"]
        val rightShoulder = keypoints["right_shoulder"]
        val leftElbow = keypoints["left_elbow"]
        val rightElbow = keypoints["right_elbow"]
        val leftWrist = keypoints["left_wrist"]
        val rightWrist = keypoints["right_wrist"]
        val leftHip = keypoints["left_hip"]
        val rightHip = keypoints["right_hip"]
        val leftKnee = keypoints["left_knee"]
        val rightKnee = keypoints["right_knee"]
        val leftAnkle = keypoints["left_ankle"]
        val rightAnkle = keypoints["right_ankle"]

        // Require at least a clear upper torso or head signal
        val headAnchor = nose ?: leftEar ?: rightEar
        if (headAnchor == null && (leftShoulder == null || rightShoulder == null)) return null

        val shoulderSpan = if (leftShoulder != null && rightShoulder != null) {
            kotlin.math.abs(leftShoulder.first - rightShoulder.first).coerceIn(0.06f, 0.55f)
        } else {
            0.16f
        }
        val headHalfW = (shoulderSpan * 0.34f).coerceIn(0.035f, 0.14f)
        val headHeight = (shoulderSpan * 0.46f).coerceIn(0.045f, 0.18f)

        val headCenterX = when {
            nose != null -> nose.first
            leftEar != null && rightEar != null -> (leftEar.first + rightEar.first) * 0.5f
            leftShoulder != null && rightShoulder != null -> (leftShoulder.first + rightShoulder.first) * 0.5f
            else -> headAnchor!!.first
        }.coerceIn(0.02f, 0.98f)

        val headCenterY = when {
            nose != null -> nose.second
            leftEar != null && rightEar != null -> (leftEar.second + rightEar.second) * 0.5f
            else -> ((leftShoulder?.second ?: rightShoulder!!.second) - headHeight * 0.95f)
        }.coerceIn(0.02f, 0.96f)

        val headTop = (headCenterY - headHeight * 0.72f).coerceIn(0f, 0.96f)
        val earR = rightEar ?: ((headCenterX - headHalfW).coerceIn(0f, 1f) to headCenterY)
        val earL = leftEar ?: ((headCenterX + headHalfW).coerceIn(0f, 1f) to headCenterY)

        // Note: In anatomical viewer perspective, subject's right is typically smaller X on back cam,
        // so order vertices clockwise around (head top -> left/right ear -> shoulder -> arm -> hip -> leg -> other side).
        val contour = ArrayList<Pair<Float, Float>>(18)
        contour += (headCenterX to headTop)
        contour += (earL.first to (earL.second - headHeight * 0.15f).coerceIn(0f, 1f))

        leftShoulder?.let { s ->
            val padX = if (s.first >= headCenterX) 0.022f else -0.022f
            contour += ((s.first + padX).coerceIn(0f, 1f) to (s.second - 0.015f).coerceIn(0f, 1f))
        }
        leftElbow?.let { e ->
            val padX = if (e.first >= headCenterX) 0.020f else -0.020f
            contour += ((e.first + padX).coerceIn(0f, 1f) to e.second.coerceIn(0f, 1f))
        }
        leftWrist?.let { w ->
            val padX = if (w.first >= headCenterX) 0.018f else -0.018f
            contour += ((w.first + padX).coerceIn(0f, 1f) to (w.second + 0.015f).coerceIn(0f, 1f))
        }
        leftHip?.let { h ->
            val padX = if (h.first >= headCenterX) 0.020f else -0.020f
            contour += ((h.first + padX).coerceIn(0f, 1f) to h.second.coerceIn(0f, 1f))
        }
        leftKnee?.let { k -> contour += (k.first.coerceIn(0f, 1f) to k.second.coerceIn(0f, 1f)) }
        leftAnkle?.let { a -> contour += (a.first.coerceIn(0f, 1f) to (a.second + 0.015f).coerceIn(0f, 1f)) }
        rightAnkle?.let { a -> contour += (a.first.coerceIn(0f, 1f) to (a.second + 0.015f).coerceIn(0f, 1f)) }
        rightKnee?.let { k -> contour += (k.first.coerceIn(0f, 1f) to k.second.coerceIn(0f, 1f)) }
        rightHip?.let { h ->
            val padX = if (h.first <= headCenterX) -0.020f else 0.020f
            contour += ((h.first + padX).coerceIn(0f, 1f) to h.second.coerceIn(0f, 1f))
        }
        rightWrist?.let { w ->
            val padX = if (w.first <= headCenterX) -0.018f else 0.018f
            contour += ((w.first + padX).coerceIn(0f, 1f) to (w.second + 0.015f).coerceIn(0f, 1f))
        }
        rightElbow?.let { e ->
            val padX = if (e.first <= headCenterX) -0.020f else 0.020f
            contour += ((e.first + padX).coerceIn(0f, 1f) to e.second.coerceIn(0f, 1f))
        }
        rightShoulder?.let { s ->
            val padX = if (s.first <= headCenterX) -0.022f else 0.022f
            contour += ((s.first + padX).coerceIn(0f, 1f) to (s.second - 0.015f).coerceIn(0f, 1f))
        }
        contour += (earR.first to (earR.second - headHeight * 0.15f).coerceIn(0f, 1f))

        // Ensure valid torso bottom even if hips aren't visible in upper-body shot
        if (leftHip == null && rightHip == null && leftShoulder != null && rightShoulder != null) {
            val torsoBottom = max(leftShoulder.second, rightShoulder.second) + shoulderSpan * 0.72f
            val clampedB = torsoBottom.coerceIn(0.05f, 0.99f)
            val lS = leftShoulder.first.coerceIn(0f, 1f)
            val rS = rightShoulder.first.coerceIn(0f, 1f)
            val insertIdx = contour.indexOfFirst { it.first == rightShoulder.first || it.second >= leftShoulder.second }
                .takeIf { it >= 0 } ?: (contour.size / 2)
            if (contour.size >= 4) {
                contour.add(min(contour.size, insertIdx + 1), (lS to clampedB))
                contour.add(min(contour.size, insertIdx + 2), (rS to clampedB))
            }
        }

        val orderedLandmarks = mutableListOf<VisionLandmark>()
        val nameToIndex = HashMap<String, Int>()
        fun addLm(name: String, p: Pair<Float, Float>?) {
            if (p == null) return
            nameToIndex[name] = orderedLandmarks.size
            orderedLandmarks += VisionLandmark(name, p.first.coerceIn(0f, 1f), p.second.coerceIn(0f, 1f), 0.92f)
        }
        addLm("nose", nose)
        addLm("left_shoulder", leftShoulder)
        addLm("right_shoulder", rightShoulder)
        addLm("left_elbow", leftElbow)
        addLm("right_elbow", rightElbow)
        addLm("left_wrist", leftWrist)
        addLm("right_wrist", rightWrist)
        addLm("left_hip", leftHip)
        addLm("right_hip", rightHip)
        addLm("left_knee", leftKnee)
        addLm("right_knee", rightKnee)
        addLm("left_ankle", leftAnkle)
        addLm("right_ankle", rightAnkle)

        val edges = mutableListOf<VisionLandmarkEdge>()
        fun connect(a: String, b: String) {
            val ia = nameToIndex[a]
            val ib = nameToIndex[b]
            if (ia != null && ib != null) edges += VisionLandmarkEdge(ia, ib)
        }
        connect("left_shoulder", "right_shoulder")
        connect("left_shoulder", "left_elbow")
        connect("left_elbow", "left_wrist")
        connect("right_shoulder", "right_elbow")
        connect("right_elbow", "right_wrist")
        connect("left_shoulder", "left_hip")
        connect("right_shoulder", "right_hip")
        connect("left_hip", "right_hip")
        connect("left_hip", "left_knee")
        connect("left_knee", "left_ankle")
        connect("right_hip", "right_knee")
        connect("right_knee", "right_ankle")

        val allXs = contour.map { it.first } + orderedLandmarks.map { it.xNorm }
        val allYs = contour.map { it.second } + orderedLandmarks.map { it.yNorm }
        val left = (allXs.minOrNull() ?: 0f).coerceIn(0f, 0.98f)
        val top = (allYs.minOrNull() ?: 0f).coerceIn(0f, 0.98f)
        val right = (allXs.maxOrNull() ?: 1f).coerceIn((left + 0.02f).coerceAtMost(1f), 1f)
        val bottom = (allYs.maxOrNull() ?: 1f).coerceIn((top + 0.02f).coerceAtMost(1f), 1f)

        return BodyPoseGeometry(
            leftNorm = left,
            topNorm = top,
            rightNorm = right,
            bottomNorm = bottom,
            contourPointsNorm = contour,
            landmarks = orderedLandmarks,
            landmarkEdges = edges
        )
    }

    /**
     * Synthesizes a tight head-and-shoulders body silhouette polygon directly inside a
     * bounding box when a Person detection arrived without explicit contour vertices.
     */
    fun fallbackSilhouettePoints(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ): List<Pair<Float, Float>> {
        val w = (right - left).coerceAtLeast(0.02f)
        val h = (bottom - top).coerceAtLeast(0.02f)
        val cx = (left + right) * 0.5f
        val headHalfW = w * 0.21f
        val neckY = top + h * 0.27f
        val shoulderY = top + h * 0.36f
        val hipY = bottom
        return listOf(
            cx to top,
            (cx + headHalfW) to (top + h * 0.11f),
            (cx + headHalfW * 0.72f) to neckY,
            right to shoulderY,
            (right - w * 0.08f) to hipY,
            (left + w * 0.08f) to hipY,
            left to shoulderY,
            (cx - headHalfW * 0.72f) to neckY,
            (cx - headHalfW) to (top + h * 0.11f)
        )
    }
}
