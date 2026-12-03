package com.jarvis.assistant.vision.camera

import android.graphics.Bitmap
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.ObjectDetector
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Low-latency on-device multi-target vision engine powered by ML Kit Pose Detection &
 * Stream Object Detection.
 *
 * Produces real-time (~18-25fps) body-contour Person polygons + pose skeletons + hand tips +
 * compact object boxes directly from cropped upright bitmaps matching PreviewView viewport 1:1.
 * Calls never block CameraX ImageAnalysis and fall back cleanly if ML Kit is unavailable.
 */
class OnDeviceVisionEngine {

    companion object {
        private const val TAG = "OnDeviceVisionEngine"
        private const val MIN_LIKELIHOOD = 0.58f
        private const val MIN_PATCH_LUMA_VARIANCE = 0.0022f
        private const val MIN_PATCH_EDGE_CONTRAST = 0.045f

        @Volatile
        var lastRecognizedPageText: String = ""
            internal set

        @Volatile
        internal var focusTextQuery: String = ""

        @Volatile
        internal var forceNextTextOcr: Boolean = false

        fun setFocusTextQuery(query: String) {
            focusTextQuery = query.trim()
            forceNextTextOcr = true
        }
    }

    private val poseDetector: PoseDetector? by lazy {
        runCatching {
            val options = PoseDetectorOptions.Builder()
                .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
                .build()
            PoseDetection.getClient(options)
        }.onFailure {
            Log.w(TAG, "PoseDetector init skipped: ${it.message}")
        }.getOrNull()
    }

    private val objectDetector: ObjectDetector? by lazy {
        runCatching {
            val options = ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
                .enableMultipleObjects()
                .enableClassification()
                .build()
            ObjectDetection.getClient(options)
        }.onFailure {
            Log.w(TAG, "ObjectDetector init skipped: ${it.message}")
        }.getOrNull()
    }

    private val textRecognizer: TextRecognizer? by lazy {
        runCatching {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }.onFailure {
            Log.w(TAG, "TextRecognizer init skipped: ${it.message}")
        }.getOrNull()
    }

    @Volatile
    private var lastTextOcrAtMs: Long = 0L

    @Volatile
    private var cachedTextMarks: List<VisionMark> = emptyList()



    @Volatile
    private var closed = false

    fun processUprightBitmap(bitmap: Bitmap): List<VisionMark> {
        if (closed || bitmap.isRecycled || bitmap.width <= 8 || bitmap.height <= 8) {
            return emptyList()
        }
        // Quick global frame variance check: if the entire frame is blank/uniform (wall, dark lens, empty desk),
        // avoid hallucinating any phantom on-device marks.
        if (!hasSufficientVisualTexture(bitmap, 0.05f, 0.05f, 0.95f, 0.95f)) {
            return emptyList()
        }

        val image = runCatching { InputImage.fromBitmap(bitmap, 0) }.getOrNull() ?: return emptyList()
        val invW = 1f / bitmap.width.toFloat()
        val invH = 1f / bitmap.height.toFloat()

        val proposals = ArrayList<VisionMark>(8)

        val nowMs = android.os.SystemClock.elapsedRealtime()
        val shouldRunOcr = textRecognizer != null && (forceNextTextOcr || nowMs - lastTextOcrAtMs >= 380L)
        val poseTask = runCatching { poseDetector?.process(image) }.getOrNull()
        val objTask = runCatching { objectDetector?.process(image) }.getOrNull()
        val textTask = if (shouldRunOcr) runCatching { textRecognizer?.process(image) }.getOrNull() else null

        val pose: Pose? = if (poseTask != null) {
            runCatching { Tasks.await(poseTask, 180L, TimeUnit.MILLISECONDS) }.getOrNull()
        } else null

        val objects: List<DetectedObject> = if (objTask != null) {
            runCatching { Tasks.await(objTask, 180L, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
        } else emptyList()

        // 1. Person body silhouette & skeleton + wrist hand anchor proposals
        var personBounds: VisionMark? = null
        if (pose != null && pose.allPoseLandmarks.isNotEmpty()) {
            val keypointMap = LinkedHashMap<String, Pair<Float, Float>>(16)
            fun capture(type: Int, name: String) {
                val lm = pose.getPoseLandmark(type) ?: return
                if (lm.inFrameLikelihood < MIN_LIKELIHOOD) return
                val nx = (lm.position.x * invW).coerceIn(0f, 1f)
                val ny = (lm.position.y * invH).coerceIn(0f, 1f)
                keypointMap[name] = nx to ny
            }
            capture(PoseLandmark.NOSE, "nose")
            capture(PoseLandmark.LEFT_EAR, "left_ear")
            capture(PoseLandmark.RIGHT_EAR, "right_ear")
            capture(PoseLandmark.LEFT_SHOULDER, "left_shoulder")
            capture(PoseLandmark.RIGHT_SHOULDER, "right_shoulder")
            capture(PoseLandmark.LEFT_ELBOW, "left_elbow")
            capture(PoseLandmark.RIGHT_ELBOW, "right_elbow")
            capture(PoseLandmark.LEFT_WRIST, "left_wrist")
            capture(PoseLandmark.RIGHT_WRIST, "right_wrist")
            capture(PoseLandmark.LEFT_HIP, "left_hip")
            capture(PoseLandmark.RIGHT_HIP, "right_hip")
            capture(PoseLandmark.LEFT_KNEE, "left_knee")
            capture(PoseLandmark.RIGHT_KNEE, "right_knee")
            capture(PoseLandmark.LEFT_ANKLE, "left_ankle")
            capture(PoseLandmark.RIGHT_ANKLE, "right_ankle")

            val coreUpperCount = listOf("nose", "left_shoulder", "right_shoulder", "left_hip", "right_hip")
                .count { keypointMap.containsKey(it) }
            val body = if (keypointMap.size >= 3 && coreUpperCount >= 2) {
                PersonContourBuilder.buildFromKeypoints(keypointMap)
            } else {
                null
            }
            if (body != null && hasSufficientVisualTexture(
                    bitmap,
                    body.leftNorm,
                    body.topNorm,
                    body.rightNorm,
                    body.bottomNorm
                )
            ) {
                personBounds = VisionMark(
                    id = "ml_person_1",
                    stableId = "ml_person_1",
                    leftNorm = body.leftNorm,
                    topNorm = body.topNorm,
                    rightNorm = body.rightNorm,
                    bottomNorm = body.bottomNorm,
                    label = "Person",
                    type = VisionObjectType.PERSON,
                    shape = VisionShapeKind.POLYGON,
                    confidence = 0.90f,
                    pointsNorm = body.contourPointsNorm,
                    categoryTag = "person",
                    landmarks = body.landmarks,
                    landmarkEdges = body.landmarkEdges,
                    isOnDeviceProposal = true
                )
                proposals += personBounds
            }

            // Detect visible hand clusters via wrist + thumb + index + pinky landmarks
            addHandProposalFromPose(pose, bitmap, invW, invH, isLeft = true, proposals = proposals)
            addHandProposalFromPose(pose, bitmap, invW, invH, isLeft = false, proposals = proposals)
        }

        // 2. Compact General Objects (deduplicated against Person silhouette & strictly verified for texture)
        objects.forEachIndexed { idx, det ->
            val box = det.boundingBox
            val l = (box.left * invW).coerceIn(0f, 0.98f)
            val t = (box.top * invH).coerceIn(0f, 0.98f)
            val r = (box.right * invW).coerceIn((l + 0.02f).coerceAtMost(1f), 1f)
            val b = (box.bottom * invH).coerceIn((t + 0.02f).coerceAtMost(1f), 1f)
            val w = r - l
            val h = b - t
            val area = w * h
            val firstLabel = det.labels.maxByOrNull { it.confidence }
            val rawCategory = firstLabel?.text?.trim().orEmpty()
            val labelConf = firstLabel?.confidence ?: 0f

            // Reject giant unlabeled background boxes or empty/flat walls
            if (area > 0.72f || area < 0.0008f) return@forEachIndexed
            if (firstLabel == null && area > 0.45f) return@forEachIndexed
            if ((firstLabel == null || labelConf < 0.58f) && !hasSufficientVisualTexture(bitmap, l, t, r, b)) {
                return@forEachIndexed
            }

            val mappedLabel = when (rawCategory.lowercase()) {
                "fashion good" -> "Item"
                "home good" -> "Object"
                "food" -> "Food"
                "plant" -> "Plant"
                "place" -> "Surface"
                else -> rawCategory.ifBlank { "Object" }
            }
            if (personBounds != null) {
                val iou = ObjectIdentityManager.computeIoU(
                    l, t, r, b,
                    personBounds.leftNorm, personBounds.topNorm, personBounds.rightNorm, personBounds.bottomNorm
                )
                if (iou >= 0.38f) return@forEachIndexed
            }

            val aspect = maxOf(w / h.coerceAtLeast(0.01f), h / w.coerceAtLeast(0.01f))
            val isElongated = aspect >= 3.0f && minOf(w, h) <= 0.14f
            val trackId = det.trackingId?.let { "ml_obj_$it" } ?: "ml_obj_$idx"

            proposals += VisionMark(
                id = trackId,
                stableId = trackId,
                leftNorm = l,
                topNorm = t,
                rightNorm = r,
                bottomNorm = b,
                label = mappedLabel,
                type = if (isElongated) VisionObjectType.ELONGATED_OBJECT else VisionObjectType.OBJECT_BOX,
                shape = if (isElongated) VisionShapeKind.CAPSULE else VisionShapeKind.ROUNDED_RECT,
                confidence = labelConf.takeIf { it > 0f } ?: 0.72f,
                angleDeg = if (isElongated && w > h) 0f else if (isElongated) 90f else 0f,
                categoryTag = rawCategory.lowercase().ifBlank { "object" },
                isOnDeviceProposal = true
            )
        }

        if (textTask != null) {
            lastTextOcrAtMs = nowMs
            forceNextTextOcr = false
            val vt = runCatching { Tasks.await(textTask, 180L, TimeUnit.MILLISECONDS) }.getOrNull()
            if (vt != null) {
                cachedTextMarks = extractTextMarks(vt, invW, invH)
            }
        }
        if (cachedTextMarks.isNotEmpty() && personBounds == null) {
            proposals.addAll(cachedTextMarks)
        }
        return proposals
    }

    internal fun hasSufficientVisualTexture(
        bitmap: Bitmap,
        leftNorm: Float,
        topNorm: Float,
        rightNorm: Float,
        bottomNorm: Float
    ): Boolean {
        val bw = bitmap.width
        val bh = bitmap.height
        if (bw <= 4 || bh <= 4) return false
        val x0 = (leftNorm * bw).toInt().coerceIn(0, bw - 1)
        val x1 = (rightNorm * bw).toInt().coerceIn(x0, bw - 1)
        val y0 = (topNorm * bh).toInt().coerceIn(0, bh - 1)
        val y1 = (bottomNorm * bh).toInt().coerceIn(y0, bh - 1)
        if ((x1 - x0) < 3 || (y1 - y0) < 3) return false

        val samples = 8
        val grid = FloatArray(samples * samples)
        var sum = 0f
        var idx = 0
        for (sy in 0 until samples) {
            val py = y0 + ((y1 - y0) * sy) / (samples - 1).coerceAtLeast(1)
            for (sx in 0 until samples) {
                val px = x0 + ((x1 - x0) * sx) / (samples - 1).coerceAtLeast(1)
                val pixel = bitmap.getPixel(px.coerceIn(0, bw - 1), py.coerceIn(0, bh - 1))
                val r = ((pixel ushr 16) and 0xFF) / 255f
                val g = ((pixel ushr 8) and 0xFF) / 255f
                val b = (pixel and 0xFF) / 255f
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                grid[idx++] = luma
                sum += luma
            }
        }
        val mean = sum / grid.size
        var varSum = 0f
        var maxEdge = 0f
        for (y in 0 until samples) {
            for (x in 0 until samples) {
                val v = grid[y * samples + x]
                val d = v - mean
                varSum += d * d
                if (x + 1 < samples) {
                    val dx = abs(v - grid[y * samples + (x + 1)])
                    if (dx > maxEdge) maxEdge = dx
                }
                if (y + 1 < samples) {
                    val dy = abs(v - grid[(y + 1) * samples + x])
                    if (dy > maxEdge) maxEdge = dy
                }
            }
        }
        val variance = varSum / grid.size
        return variance >= MIN_PATCH_LUMA_VARIANCE || maxEdge >= MIN_PATCH_EDGE_CONTRAST
    }

    private fun addHandProposalFromPose(
        pose: Pose,
        bitmap: Bitmap,
        invW: Float,
        invH: Float,
        isLeft: Boolean,
        proposals: MutableList<VisionMark>
    ) {
        val wrist = pose.getPoseLandmark(if (isLeft) PoseLandmark.LEFT_WRIST else PoseLandmark.RIGHT_WRIST) ?: return
        val thumb = pose.getPoseLandmark(if (isLeft) PoseLandmark.LEFT_THUMB else PoseLandmark.RIGHT_THUMB)
        val index = pose.getPoseLandmark(if (isLeft) PoseLandmark.LEFT_INDEX else PoseLandmark.RIGHT_INDEX)
        val pinky = pose.getPoseLandmark(if (isLeft) PoseLandmark.LEFT_PINKY else PoseLandmark.RIGHT_PINKY)

        if (wrist.inFrameLikelihood < 0.66f) return
        val pts = listOfNotNull(
            wrist.takeIf { it.inFrameLikelihood >= 0.64f },
            thumb?.takeIf { it.inFrameLikelihood >= 0.56f },
            index?.takeIf { it.inFrameLikelihood >= 0.56f },
            pinky?.takeIf { it.inFrameLikelihood >= 0.56f }
        )
        if (pts.size < 3) return

        val normPts = pts.map { lm ->
            (lm.position.x * invW).coerceIn(0f, 1f) to (lm.position.y * invH).coerceIn(0f, 1f)
        }
        val minX = (normPts.minOf { it.first } - 0.018f).coerceIn(0f, 0.96f)
        val minY = (normPts.minOf { it.second } - 0.018f).coerceIn(0f, 0.96f)
        val maxX = (normPts.maxOf { it.first } + 0.018f).coerceIn(minX + 0.03f, 1f)
        val maxY = (normPts.maxOf { it.second } + 0.018f).coerceIn(minY + 0.03f, 1f)
        if (abs(maxX - minX) > 0.45f || abs(maxY - minY) > 0.45f) return
        if (!hasSufficientVisualTexture(bitmap, minX, minY, maxX, maxY)) return

        val sideTag = if (isLeft) "ml_hand_l" else "ml_hand_r"
        val lms = listOfNotNull(
            pts.getOrNull(0)?.let { VisionLandmark("wrist", normPts[0].first, normPts[0].second, it.inFrameLikelihood) },
            pts.getOrNull(1)?.let { VisionLandmark("thumb_tip", normPts[1].first, normPts[1].second, it.inFrameLikelihood) },
            pts.getOrNull(2)?.let { VisionLandmark("index_tip", normPts[2].first, normPts[2].second, it.inFrameLikelihood) },
            pts.getOrNull(3)?.let { VisionLandmark("pinky_tip", normPts[3].first, normPts[3].second, it.inFrameLikelihood) }
        )
        val edges = (1 until lms.size).map { VisionLandmarkEdge(0, it) }
        val poly = listOf(
            minX to minY,
            maxX to minY,
            maxX to maxY,
            minX to maxY
        )

        proposals += VisionMark(
            id = sideTag,
            stableId = sideTag,
            leftNorm = minX,
            topNorm = minY,
            rightNorm = maxX,
            bottomNorm = maxY,
            label = "Hand",
            type = VisionObjectType.HAND,
            shape = VisionShapeKind.POLYGON,
            confidence = wrist.inFrameLikelihood,
            pointsNorm = poly,
            categoryTag = "hand",
            landmarks = lms,
            landmarkEdges = edges,
            isOnDeviceProposal = true
        )
    }

    private fun extractTextMarks(visionText: Text, invW: Float, invH: Float): List<VisionMark> {
        val fullText = visionText.text.trim()
        if (fullText.isNotBlank()) {
            lastRecognizedPageText = fullText
        }
        val queryLower = focusTextQuery.lowercase()
        val out = ArrayList<VisionMark>(12)
        var lineIdx = 0
        var wordIdx = 0
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val l = (box.left * invW).coerceIn(0f, 0.99f)
                val t = (box.top * invH).coerceIn(0f, 0.99f)
                val r = (box.right * invW).coerceIn((l + 0.01f).coerceAtMost(1f), 1f)
                val b = (box.bottom * invH).coerceIn((t + 0.01f).coerceAtMost(1f), 1f)
                val lineText = line.text.trim()
                if (lineText.isBlank()) continue

                val lineCorners = line.cornerPoints?.map { pt ->
                    (pt.x * invW).coerceIn(0f, 1f) to (pt.y * invH).coerceIn(0f, 1f)
                }.orEmpty()

                val matchesWordQuery = queryLower.isNotBlank() && lineText.lowercase().contains(queryLower)
                if (matchesWordQuery) {
                    for (element in line.elements) {
                        val elText = element.text.trim()
                        val elBox = element.boundingBox ?: continue
                        if (elText.isNotBlank() && (queryLower.contains(elText.lowercase()) || elText.lowercase().contains(queryLower))) {
                            wordIdx++
                            val wl = (elBox.left * invW).coerceIn(0f, 0.99f)
                            val wt = (elBox.top * invH).coerceIn(0f, 0.99f)
                            val wr = (elBox.right * invW).coerceIn((wl + 0.01f).coerceAtMost(1f), 1f)
                            val wb = (elBox.bottom * invH).coerceIn((wt + 0.01f).coerceAtMost(1f), 1f)
                            val wordCorners = element.cornerPoints?.map { pt ->
                                (pt.x * invW).coerceIn(0f, 1f) to (pt.y * invH).coerceIn(0f, 1f)
                            }.orEmpty()
                            out += VisionMark(
                                id = "ml_word_$wordIdx",
                                stableId = "ml_word_${elText.lowercase().take(16)}_$wordIdx",
                                leftNorm = wl,
                                topNorm = wt,
                                rightNorm = wr,
                                bottomNorm = wb,
                                label = elText.take(22),
                                type = VisionObjectType.WORD,
                                shape = if (wordCorners.size >= 3) VisionShapeKind.POLYGON else VisionShapeKind.CAPSULE,
                                confidence = 0.92f,
                                pointsNorm = wordCorners,
                                categoryTag = "text",
                                isOnDeviceProposal = true
                            )
                        }
                    }
                }

                if (out.size < 14 && (matchesWordQuery || lineIdx < 6)) {
                    lineIdx++
                    out += VisionMark(
                        id = "ml_line_$lineIdx",
                        stableId = "ml_line_$lineIdx",
                        leftNorm = l,
                        topNorm = t,
                        rightNorm = r,
                        bottomNorm = b,
                        label = lineText.take(24),
                        type = VisionObjectType.LINE,
                        shape = if (lineCorners.size >= 3) VisionShapeKind.POLYGON else VisionShapeKind.LINE_HIGHLIGHT,
                        confidence = 0.88f,
                        pointsNorm = lineCorners,
                        categoryTag = "text",
                        isOnDeviceProposal = true
                    )
                }
            }
        }
        return out
    }

    fun close() {
        closed = true
        runCatching { poseDetector?.close() }
        runCatching { objectDetector?.close() }
        runCatching { textRecognizer?.close() }
    }
}
