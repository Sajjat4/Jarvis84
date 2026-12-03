package com.jarvis.assistant.vision.camera

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Persistent Multi-Object Identity Manager.
 *
 * Maintains stable human-readable object IDs (e.g., pen_1, pen_2, phone_1, book_1, hand_1)
 * using greedy bipartite scoring over IoU, predicted center proximity, class compatibility,
 * aspect ratio consistency, and 8x8 local luma patch appearance correlation so similar nearby
 * objects do NOT swap identities across frames.
 */
object ObjectIdentityManager {

    const val PATCH_SIZE = 8
    const val PATCH_LEN = PATCH_SIZE * PATCH_SIZE

    data class TrackSignature(
        val stableId: String,
        val type: VisionObjectType,
        val label: String,
        val categoryTag: String,
        val leftNorm: Float,
        val topNorm: Float,
        val rightNorm: Float,
        val bottomNorm: Float,
        val predictedCxNorm: Float,
        val predictedCyNorm: Float,
        val appearancePatch: FloatArray? = null,
        val trackingState: TrackingLifecycleState = TrackingLifecycleState.TRACKING
    )

    data class AssignedDetection(
        val mark: VisionMark,
        val stableId: String,
        val matchedTrack: TrackSignature?,
        val matchScore: Float,
        val appearanceSimilarity: Float,
        val isRestoredFromOcclusion: Boolean
    )

    private val classCounters = mutableMapOf<String, Int>()

    fun resetCounters() {
        synchronized(classCounters) {
            classCounters.clear()
        }
    }

    fun nextStableId(mark: VisionMark, activeIds: Set<String>): String {
        val base = canonicalPrefix(mark)
        synchronized(classCounters) {
            var num = (classCounters[base] ?: 0) + 1
            var candidate = "${base}_$num"
            while (candidate in activeIds) {
                num++
                candidate = "${base}_$num"
            }
            classCounters[base] = num
            return candidate
        }
    }

    private fun canonicalPrefix(mark: VisionMark): String {
        val labelClean = mark.label.trim().lowercase()
        val catClean = mark.categoryTag.trim().lowercase()
        return when {
            mark.type == VisionObjectType.HAND || catClean.contains("hand") || labelClean == "hand" -> "hand"
            mark.type == VisionObjectType.FINGER_TIP -> "finger"
            mark.type == VisionObjectType.PERSON || catClean.contains("person") || labelClean == "person" -> "person"
            mark.type == VisionObjectType.ELONGATED_OBJECT || labelClean.contains("pen") || labelClean.contains("pencil") || labelClean.contains("কলম") -> "pen"
            mark.type == VisionObjectType.BOOK || labelClean.contains("book") || labelClean.contains("বই") -> "book"
            labelClean.contains("phone") || labelClean.contains("iphone") || catClean.contains("phone") -> "phone"
            labelClean.contains("key") || catClean.contains("key") -> "keys"
            labelClean.contains("plant") || catClean.contains("plant") -> "plant"
            mark.type == VisionObjectType.LINE -> "line"
            mark.type == VisionObjectType.MATH_EXPRESSION -> "math"
            mark.type == VisionObjectType.WORD -> "word"
            mark.type == VisionObjectType.DIGIT -> "digit"
            mark.type == VisionObjectType.SMALL_OBJECT -> "small"
            else -> "obj"
        }
    }

    /**
     * Extracts an 8x8 zero-mean normalized appearance patch from [yGrid] inside the normalized bounding region.
     * Returns null if region has negligible contrast or empty grid.
     */
    fun extractPatch8x8(
        yGrid: FloatArray?,
        gridW: Int,
        gridH: Int,
        leftNorm: Float,
        topNorm: Float,
        rightNorm: Float,
        bottomNorm: Float
    ): FloatArray? {
        if (yGrid == null || yGrid.size < gridW * gridH || gridW < 4 || gridH < 4) return null
        val l = min(leftNorm, rightNorm).coerceIn(0f, 0.99f)
        val t = min(topNorm, bottomNorm).coerceIn(0f, 0.99f)
        val r = max(leftNorm, rightNorm).coerceIn(l + 0.01f, 1f)
        val b = max(topNorm, bottomNorm).coerceIn(t + 0.01f, 1f)

        val patch = FloatArray(PATCH_LEN)
        var sum = 0f
        var minV = 1f
        var maxV = 0f
        for (py in 0 until PATCH_SIZE) {
            val ny = t + ((py + 0.5f) / PATCH_SIZE.toFloat()) * (b - t)
            val gy = (ny * (gridH - 1)).toInt().coerceIn(0, gridH - 1)
            val rowOffset = gy * gridW
            for (px in 0 until PATCH_SIZE) {
                val nx = l + ((px + 0.5f) / PATCH_SIZE.toFloat()) * (r - l)
                val gx = (nx * (gridW - 1)).toInt().coerceIn(0, gridW - 1)
                val v = yGrid[rowOffset + gx]
                patch[py * PATCH_SIZE + px] = v
                sum += v
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
        }
        if ((maxV - minV) < 0.025f) return null
        val mean = sum / PATCH_LEN.toFloat()
        var normSq = 0f
        for (i in 0 until PATCH_LEN) {
            val z = patch[i] - mean
            patch[i] = z
            normSq += z * z
        }
        val norm = sqrt(normSq)
        if (norm < 1e-4f) return null
        for (i in 0 until PATCH_LEN) {
            patch[i] /= norm
        }
        return patch
    }

    /**
     * Zero-mean normalized cosine similarity mapped to 0..1.
     */
    fun patchSimilarity(a: FloatArray?, b: FloatArray?): Float {
        if (a == null || b == null || a.size != PATCH_LEN || b.size != PATCH_LEN) return 0.5f
        var dot = 0f
        for (i in 0 until PATCH_LEN) {
            dot += a[i] * b[i]
        }
        return ((dot + 1f) * 0.5f).coerceIn(0f, 1f)
    }

    /**
     * One-to-one bipartite assignment matching incoming detections against existing tracks.
     */
    fun assignIdentities(
        detections: List<VisionMark>,
        activeTracks: List<TrackSignature>,
        yGrid: FloatArray? = null,
        gridW: Int = CameraMotionEstimator.DEFAULT_GRID_W,
        gridH: Int = CameraMotionEstimator.DEFAULT_GRID_H
    ): List<AssignedDetection> {
        if (detections.isEmpty()) return emptyList()

        val detPatches = Array(detections.size) { idx ->
            val d = detections[idx]
            extractPatch8x8(yGrid, gridW, gridH, d.leftNorm, d.topNorm, d.rightNorm, d.bottomNorm)
        }

        val usedTrackIndices = HashSet<Int>(activeTracks.size)
        val assigned = arrayOfNulls<AssignedDetection>(detections.size)
        val takenIds = activeTracks.map { it.stableId }.toMutableSet()

        // First honor explicit correctionOfId or exact ID match when compatible
        for (dIdx in detections.indices) {
            val det = detections[dIdx]
            val explicitTarget = det.correctionOfId.ifBlank { det.stableId.ifBlank { det.id } }
            val matchIdx = activeTracks.indexOfFirst { track ->
                track.stableId == explicitTarget &&
                    compatibleTypes(track.type, det.type) &&
                    hypot(track.predictedCxNorm - det.centerXNorm, track.predictedCyNorm - det.centerYNorm) < 0.30f
            }
            if (matchIdx >= 0 && matchIdx !in usedTrackIndices) {
                usedTrackIndices.add(matchIdx)
                val tr = activeTracks[matchIdx]
                val resolvedId = if (det.correctionOfId.isNotBlank() &&
                    det.id.isNotBlank() &&
                    det.id != det.correctionOfId
                ) {
                    takenIds.remove(tr.stableId)
                    takenIds.add(det.id)
                    det.id
                } else {
                    tr.stableId
                }
                val appSim = patchSimilarity(tr.appearancePatch, detPatches[dIdx])
                val restored = tr.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                    tr.trackingState == TrackingLifecycleState.REACQUIRING
                assigned[dIdx] = AssignedDetection(
                    mark = det,
                    stableId = resolvedId,
                    matchedTrack = tr,
                    matchScore = 1f,
                    appearanceSimilarity = appSim,
                    isRestoredFromOcclusion = restored
                )
            }
        }

        // Build all compatible candidate pairs sorted descending by affinity score
        data class PairScore(
            val detIdx: Int,
            val trackIdx: Int,
            val score: Float,
            val appSim: Float
        )
        val candidates = ArrayList<PairScore>(detections.size * activeTracks.size.coerceAtLeast(1))
        for (dIdx in detections.indices) {
            if (assigned[dIdx] != null) continue
            val det = detections[dIdx]
            for (tIdx in activeTracks.indices) {
                if (tIdx in usedTrackIndices) continue
                val tr = activeTracks[tIdx]
                if (!compatibleTypes(tr.type, det.type)) continue

                val dist = hypot(tr.predictedCxNorm - det.centerXNorm, tr.predictedCyNorm - det.centerYNorm)
                val maxGate = if (tr.trackingState == TrackingLifecycleState.REACQUIRING ||
                    tr.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED
                ) 0.34f else 0.24f
                if (dist > maxGate) continue

                val iou = computeIoU(
                    tr.leftNorm, tr.topNorm, tr.rightNorm, tr.bottomNorm,
                    det.leftNorm, det.topNorm, det.rightNorm, det.bottomNorm
                )
                val distScore = (1f - (dist / maxGate)).coerceIn(0f, 1f)
                val appSim = patchSimilarity(tr.appearancePatch, detPatches[dIdx])
                val labelMatch = if (tr.label.isNotBlank() && det.label.isNotBlank() &&
                    (tr.label.equals(det.label, ignoreCase = true) ||
                        tr.label.lowercase() in det.label.lowercase() ||
                        det.label.lowercase() in tr.label.lowercase())
                ) 1f else 0.3f

                val trAspect = ((tr.rightNorm - tr.leftNorm) / (tr.bottomNorm - tr.topNorm).coerceAtLeast(0.01f))
                val detAspect = (det.widthNorm / det.heightNorm.coerceAtLeast(0.01f))
                val aspectSim = (min(trAspect, detAspect) / max(trAspect, detAspect).coerceAtLeast(0.01f)).coerceIn(0f, 1f)

                val totalScore = 0.35f * iou +
                    0.29f * distScore +
                    0.19f * appSim +
                    0.11f * labelMatch +
                    0.06f * aspectSim

                val minAccept = if (iou > 0.08f) 0.28f else 0.38f
                if (totalScore >= minAccept) {
                    candidates += PairScore(dIdx, tIdx, totalScore, appSim)
                }
            }
        }

        candidates.sortByDescending { it.score }
        for (c in candidates) {
            if (assigned[c.detIdx] != null || c.trackIdx in usedTrackIndices) continue
            usedTrackIndices.add(c.trackIdx)
            val tr = activeTracks[c.trackIdx]
            val restored = tr.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                tr.trackingState == TrackingLifecycleState.REACQUIRING
            assigned[c.detIdx] = AssignedDetection(
                mark = detections[c.detIdx],
                stableId = tr.stableId,
                matchedTrack = tr,
                matchScore = c.score,
                appearanceSimilarity = c.appSim,
                isRestoredFromOcclusion = restored
            )
        }

        // Unmatched detections get unique stable IDs
        val result = ArrayList<AssignedDetection>(detections.size)
        for (dIdx in detections.indices) {
            val done = assigned[dIdx]
            if (done != null) {
                result += done
            } else {
                val det = detections[dIdx]
                val preferred = det.id.takeIf { it.isNotBlank() && it !in takenIds && !it.startsWith("vision_") && !it.startsWith("vm_") }
                val newId = preferred ?: nextStableId(det, takenIds)
                takenIds.add(newId)
                result += AssignedDetection(
                    mark = det,
                    stableId = newId,
                    matchedTrack = null,
                    matchScore = det.confidence,
                    appearanceSimilarity = 1f,
                    isRestoredFromOcclusion = false
                )
            }
        }
        return result
    }

    /**
     * Resolves spoken selection queries like "pen", "পেন", "book", "হাত" cleanly against active marks.
     */
    fun findMatchingMarks(marks: List<VisionMark>, query: String): List<VisionMark> {
        val q = query.trim().lowercase()
        if (q.isBlank()) return emptyList()
        val wantsPen = q.contains("pen") || q.contains("কলম") || q.contains("পেন") || q.contains("pencil")
        val wantsPhone = q.contains("phone") || q.contains("ফোন") || q.contains("মোবাইল")
        val wantsBook = q.contains("book") || q.contains("বই") || q.contains("খাতা") || q.contains("notebook")
        val wantsHand = q.contains("hand") || q.contains("হাত") || q.contains("finger") || q.contains("আঙ্গুল") || q.contains("আঙুল")
        val wantsKeys = q.contains("key") || q.contains("চাবি")
        val wantsPerson = q.contains("person") || q.contains("মানুষ") || q.contains("people")

        return marks.filter { m ->
            val lbl = m.label.lowercase()
            val cat = m.categoryTag.lowercase()
            when {
                wantsPen -> m.type == VisionObjectType.ELONGATED_OBJECT || lbl.contains("pen") || lbl.contains("কলম") || cat.contains("pen")
                wantsPhone -> lbl.contains("phone") || lbl.contains("iphone") || cat.contains("phone")
                wantsBook -> m.type == VisionObjectType.BOOK || lbl.contains("book") || lbl.contains("বই") || cat.contains("book")
                wantsHand -> m.type == VisionObjectType.HAND || m.type == VisionObjectType.FINGER_TIP || lbl.contains("hand") || lbl.contains("হাত")
                wantsKeys -> lbl.contains("key") || lbl.contains("চাবি") || cat.contains("key")
                wantsPerson -> m.type == VisionObjectType.PERSON || lbl.contains("person") || lbl.contains("মানুষ")
                else -> lbl.contains(q) || m.type.wireName.contains(q)
            }
        }
    }

    /**
     * Cycles to the next similar object for commands like "অন্য পেনটা সিলেক্ট করো" / "select the other pen".
     */
    fun findNextSimilarMark(
        marks: List<VisionMark>,
        selectedIds: Set<String>,
        query: String = ""
    ): VisionMark? {
        if (marks.isEmpty()) return null
        val currentSelected = marks.firstOrNull { it.id in selectedIds || it.stableId in selectedIds }
        val pool = when {
            query.isNotBlank() && findMatchingMarks(marks, query).isNotEmpty() ->
                findMatchingMarks(marks, query)
            currentSelected != null ->
                marks.filter { compatibleTypes(it.type, currentSelected.type) }
            else -> marks
        }.sortedWith(compareBy({ it.leftNorm }, { it.topNorm }))
        if (pool.isEmpty()) return null
        if (currentSelected == null) return pool.first()
        val idx = pool.indexOfFirst { it.id == currentSelected.id || it.stableId == currentSelected.stableId }
        return if (idx >= 0) pool[(idx + 1) % pool.size] else pool.first()
    }

    internal fun compatibleTypes(a: VisionObjectType, b: VisionObjectType): Boolean {
        if (a == b) return true
        val smallGroup = setOf(VisionObjectType.SMALL_OBJECT, VisionObjectType.FINGER_TIP)
        val rectGroup = setOf(VisionObjectType.BOOK, VisionObjectType.OBJECT_BOX, VisionObjectType.TABLE)
        val textGroup = setOf(VisionObjectType.LINE, VisionObjectType.WORD, VisionObjectType.DIGIT, VisionObjectType.MATH_EXPRESSION)
        return (a in smallGroup && b in smallGroup) ||
            (a in rectGroup && b in rectGroup) ||
            (a in textGroup && b in textGroup)
    }

    internal fun computeIoU(
        l1: Float, t1: Float, r1: Float, b1: Float,
        l2: Float, t2: Float, r2: Float, b2: Float
    ): Float {
        val ixL = max(l1, l2)
        val ixT = max(t1, t2)
        val ixR = min(r1, r2)
        val ixB = min(b1, b2)
        val iw = (ixR - ixL).coerceAtLeast(0f)
        val ih = (ixB - ixT).coerceAtLeast(0f)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val area1 = (r1 - l1).coerceAtLeast(0f) * (b1 - t1).coerceAtLeast(0f)
        val area2 = (r2 - l2).coerceAtLeast(0f) * (b2 - t2).coerceAtLeast(0f)
        val union = (area1 + area2 - inter).coerceAtLeast(1e-6f)
        return (inter / union).coerceIn(0f, 1f)
    }
}
