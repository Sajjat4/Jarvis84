package com.jarvis.assistant.teaching

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs

/**
 * Pure explicit coordinate transformation pipeline:
 * Target boundsInWindow() / Local -> Window -> Overlay Local.
 * Accounts for status bar, display cutout (notch), and safe area window offsets
 * so multi-window, split-screen, rotation, and keyboard resize introduce zero drift.
 */
object CoordinateTransformPipeline {

    /**
     * Converts a target's bounds inside [targetCoordinates] into the local coordinate space
     * of [overlayCoordinates] using Compose [boundsInWindow] when targeting the full element
     * (automatically incorporating status bar, notch, and safe area offsets), or mapping
     * [localBounds] through window space.
     */
    fun localToOverlayRect(
        targetCoordinates: LayoutCoordinates,
        overlayCoordinates: LayoutCoordinates,
        localBounds: Rect? = null
    ): Rect? {
        if (!targetCoordinates.isAttached || !overlayCoordinates.isAttached) return null
        if (localBounds == null) {
            val targetWindowBounds = targetCoordinates.boundsInWindow()
            if (targetWindowBounds.width <= 0f || targetWindowBounds.height <= 0f) return null
            val overlayTopLeft = overlayCoordinates.windowToLocal(targetWindowBounds.topLeft)
            val overlayBottomRight = overlayCoordinates.windowToLocal(targetWindowBounds.bottomRight)
            val overlayTopRight = overlayCoordinates.windowToLocal(targetWindowBounds.topRight)
            val overlayBottomLeft = overlayCoordinates.windowToLocal(targetWindowBounds.bottomLeft)
            val minX = minOf(overlayTopLeft.x, overlayBottomRight.x, overlayTopRight.x, overlayBottomLeft.x)
            val maxX = maxOf(overlayTopLeft.x, overlayBottomRight.x, overlayTopRight.x, overlayBottomLeft.x)
            val minY = minOf(overlayTopLeft.y, overlayBottomRight.y, overlayTopRight.y, overlayBottomLeft.y)
            val maxY = maxOf(overlayTopLeft.y, overlayBottomRight.y, overlayTopRight.y, overlayBottomLeft.y)
            if (maxX - minX <= 0f || maxY - minY <= 0f) return null
            return Rect(minX, minY, maxX, maxY)
        }

        val targetRect = localBounds
        if (targetRect.width <= 0f || targetRect.height <= 0f) return null

        // Step 1: Local -> Window
        val topLeftInWindow = targetCoordinates.localToWindow(targetRect.topLeft)
        val bottomRightInWindow = targetCoordinates.localToWindow(targetRect.bottomRight)
        val topRightInWindow = targetCoordinates.localToWindow(targetRect.topRight)
        val bottomLeftInWindow = targetCoordinates.localToWindow(targetRect.bottomLeft)

        // Step 2: Window -> Overlay Local (explicitly preserves rotation/scale)
        val overlayTopLeft = overlayCoordinates.windowToLocal(topLeftInWindow)
        val overlayBottomRight = overlayCoordinates.windowToLocal(bottomRightInWindow)
        val overlayTopRight = overlayCoordinates.windowToLocal(topRightInWindow)
        val overlayBottomLeft = overlayCoordinates.windowToLocal(bottomLeftInWindow)

        val minX = minOf(overlayTopLeft.x, overlayBottomRight.x, overlayTopRight.x, overlayBottomLeft.x)
        val maxX = maxOf(overlayTopLeft.x, overlayBottomRight.x, overlayTopRight.x, overlayBottomLeft.x)
        val minY = minOf(overlayTopLeft.y, overlayBottomRight.y, overlayTopRight.y, overlayBottomLeft.y)
        val maxY = maxOf(overlayTopLeft.y, overlayBottomRight.y, overlayTopRight.y, overlayBottomLeft.y)

        return Rect(minX, minY, maxX, maxY)
    }

    /**
     * Computes exact pixel delta between current marker position and resolved target center
     * for single-frame self-correction after scroll, rotation, or keyboard inset shifts.
     */
    fun computeCenterDeltaPx(markerCenter: Offset, targetBounds: Rect): Offset {
        if (targetBounds.width <= 0f || targetBounds.height <= 0f) return Offset.Zero
        return Offset(
            x = targetBounds.center.x - markerCenter.x,
            y = targetBounds.center.y - markerCenter.y
        )
    }

    /**
     * Pure deterministic math overload for unit testing and non-Compose window transforms:
     * Local -> Window -> Overlay Local.
     */
    fun localToOverlayRect(
        targetTopLeftInLocal: Offset,
        targetSizeInLocal: IntSize,
        targetOriginInWindow: Offset,
        overlayOriginInWindow: Offset
    ): Rect? {
        if (targetSizeInLocal.width <= 0 || targetSizeInLocal.height <= 0) return null
        val windowTopLeft = Offset(
            x = targetOriginInWindow.x + targetTopLeftInLocal.x,
            y = targetOriginInWindow.y + targetTopLeftInLocal.y
        )
        val windowBottomRight = Offset(
            x = windowTopLeft.x + targetSizeInLocal.width,
            y = windowTopLeft.y + targetSizeInLocal.height
        )
        val overlayTopLeft = Offset(
            x = windowTopLeft.x - overlayOriginInWindow.x,
            y = windowTopLeft.y - overlayOriginInWindow.y
        )
        val overlayBottomRight = Offset(
            x = windowBottomRight.x - overlayOriginInWindow.x,
            y = windowBottomRight.y - overlayOriginInWindow.y
        )
        return Rect(overlayTopLeft, overlayBottomRight)
    }

    /**
     * Converts a raw physical screen pixel offset (e.g. from View.getLocationOnScreen)
     * into this overlay's local pixel coordinates.
     */
    fun screenPointToOverlayOffset(
        screenPoint: Offset,
        overlayOriginInScreen: Offset
    ): Offset = Offset(
        x = screenPoint.x - overlayOriginInScreen.x,
        y = screenPoint.y - overlayOriginInScreen.y
    )

    /**
     * Converts a physical screen pixel rectangle (e.g. Accessibility boundsInScreen)
     * into this overlay's local pixel coordinates.
     */
    fun screenRectToOverlayRect(
        screenRect: Rect,
        overlayOriginInScreen: Offset
    ): Rect? {
        if (screenRect.width <= 0f || screenRect.height <= 0f) return null
        return Rect(
            left = screenRect.left - overlayOriginInScreen.x,
            top = screenRect.top - overlayOriginInScreen.y,
            right = screenRect.right - overlayOriginInScreen.x,
            bottom = screenRect.bottom - overlayOriginInScreen.y
        )
    }

    /**
     * Converts a normalized (0..1) rect inside the active window/viewport into overlay-local pixels.
     */
    fun normalizedToOverlayRect(
        normRect: NormalizedRect01,
        overlaySize: IntSize
    ): Rect? {
        if (overlaySize.width <= 0 || overlaySize.height <= 0) return null
        val left = (normRect.left * overlaySize.width).coerceIn(0f, overlaySize.width.toFloat())
        val top = (normRect.top * overlaySize.height).coerceIn(0f, overlaySize.height.toFloat())
        val right = (normRect.right * overlaySize.width).coerceIn(left, overlaySize.width.toFloat())
        val bottom = (normRect.bottom * overlaySize.height).coerceIn(top, overlaySize.height.toFloat())
        if (right - left < 2f || bottom - top < 2f) return null
        return Rect(left, top, right, bottom)
    }

    /**
     * Converts a full-screen normalized (0..1) rect into overlay-local pixels while
     * compensating for any non-zero overlay screen origin (status bar, notch, split screen).
     */
    fun normalizedScreenToOverlayRect(
        normRect: NormalizedRect01,
        screenSize: IntSize,
        overlayOriginInScreen: Offset,
        overlaySize: IntSize
    ): Rect? {
        if (overlaySize.width <= 0 || overlaySize.height <= 0) return null
        if (screenSize.width <= 0 || screenSize.height <= 0) {
            return normalizedToOverlayRect(normRect, overlaySize)
        }
        val screenRect = Rect(
            left = normRect.left * screenSize.width,
            top = normRect.top * screenSize.height,
            right = normRect.right * screenSize.width,
            bottom = normRect.bottom * screenSize.height
        )
        val shifted = screenRectToOverlayRect(screenRect, overlayOriginInScreen) ?: return null
        val maxW = overlaySize.width.toFloat()
        val maxH = overlaySize.height.toFloat()
        val l = shifted.left.coerceIn(0f, maxW)
        val t = shifted.top.coerceIn(0f, maxH)
        val r = shifted.right.coerceIn(l, maxW)
        val b = shifted.bottom.coerceIn(t, maxH)
        if (r - l < 2f || b - t < 2f) return null
        return Rect(l, t, r, b)
    }

    /**
     * Converts a normalized (0..1) screen point into overlay-local coordinates, compensating
     * for non-zero overlay window origin (status bar, notch, split screen).
     */
    fun normalizedScreenPointToOverlayOffset(
        normPoint: Pair<Float, Float>,
        screenSize: IntSize,
        overlayOriginInScreen: Offset,
        overlaySize: IntSize
    ): Offset? {
        if (overlaySize.width <= 0 || overlaySize.height <= 0) return null
        val refW = if (screenSize.width > 0) screenSize.width else overlaySize.width
        val refH = if (screenSize.height > 0) screenSize.height else overlaySize.height
        val rawX = normPoint.first.coerceIn(0f, 1f) * refW - overlayOriginInScreen.x
        val rawY = normPoint.second.coerceIn(0f, 1f) * refH - overlayOriginInScreen.y
        return Offset(
            x = rawX.coerceIn(0f, overlaySize.width.toFloat()),
            y = rawY.coerceIn(0f, overlaySize.height.toFloat())
        )
    }

    /**
     * Computes true center of [bounds] and checks whether a re-measured center drifted
     * enough after layout/scroll settlement to warrant a single corrective update.
     */
    fun hasSettledDrift(
        previous: Rect?,
        current: Rect,
        tolerancePx: Float = 1.5f
    ): Boolean {
        if (previous == null) return true
        return abs(previous.center.x - current.center.x) > tolerancePx ||
            abs(previous.center.y - current.center.y) > tolerancePx ||
            abs(previous.width - current.width) > tolerancePx ||
            abs(previous.height - current.height) > tolerancePx
    }
}

/**
 * Parses bounding boxes emitted by Gemini Live, Vision REST, or local Qwen/Gemma models across:
 * - {left, top, right, bottom} in 0..1 or 0..1000
 * - {ymin, xmin, ymax, xmax} or box_2d: [ymin, xmin, ymax, xmax] in 0..1 or 0..1000
 * - {x, y, width, height} (auto-scales 0..1 vs 0..1000; supports point-only (x, y) center)
 * - {x1, y1, x2, y2}
 * - points: [[x, y], ...] or [{x, y}, ...] for polygons/contours + angle_deg for rotated capsules
 */
object TeachingCoordinateParser {

    private fun normalizeScalar(v: Double): Float {
        if (v.isNaN() || v.isInfinite() || v < 0.0) return -1f
        return if (v <= 1.0001) {
            v.toFloat().coerceIn(0f, 1f)
        } else {
            (v / 1000.0).toFloat().coerceIn(0f, 1f)
        }
    }

    fun parsePointsNorm01(obj: org.json.JSONObject): List<Pair<Float, Float>> {
        val arr = obj.optJSONArray("points") ?: obj.optJSONArray("polygon") ?: return emptyList()
        val parsed = mutableListOf<Pair<Float, Float>>()
        for (i in 0 until arr.length()) {
            when (val elem = arr.opt(i)) {
                is org.json.JSONArray -> if (elem.length() >= 2) {
                    val x = normalizeScalar(elem.optDouble(0, -1.0))
                    val y = normalizeScalar(elem.optDouble(1, -1.0))
                    if (x >= 0f && y >= 0f) parsed += (x to y)
                }
                is org.json.JSONObject -> {
                    val x = normalizeScalar(elem.optDouble("x", -1.0))
                    val y = normalizeScalar(elem.optDouble("y", -1.0))
                    if (x >= 0f && y >= 0f) parsed += (x to y)
                }
            }
        }
        return if (parsed.size >= 3) parsed else emptyList()
    }

    fun parseAngleDeg(obj: org.json.JSONObject): Float {
        val raw = if (obj.has("angle_deg")) {
            obj.optDouble("angle_deg", 0.0)
        } else {
            obj.optDouble("angle", 0.0)
        }
        if (raw.isNaN() || raw.isInfinite()) return 0f
        return raw.toFloat().coerceIn(-180f, 180f)
    }

    fun parseNormalizedBox(
        obj: org.json.JSONObject,
        treatMissingSizeAsPoint: Boolean = true
    ): NormalizedRect01? {
        // 1. box_2d: [ymin, xmin, ymax, xmax]
        obj.optJSONArray("box_2d")?.let { arr ->
            if (arr.length() >= 4) {
                val ymin = normalizeScalar(arr.optDouble(0, -1.0))
                val xmin = normalizeScalar(arr.optDouble(1, -1.0))
                val ymax = normalizeScalar(arr.optDouble(2, -1.0))
                val xmax = normalizeScalar(arr.optDouble(3, -1.0))
                if (ymin >= 0f && xmin >= 0f && ymax > ymin && xmax > xmin) {
                    return NormalizedRect01(xmin, ymin, xmax, ymax)
                }
            }
        }

        // 2. ymin/xmin/ymax/xmax
        if (obj.has("ymin") && obj.has("xmin") && obj.has("ymax") && obj.has("xmax")) {
            val ymin = normalizeScalar(obj.optDouble("ymin", -1.0))
            val xmin = normalizeScalar(obj.optDouble("xmin", -1.0))
            val ymax = normalizeScalar(obj.optDouble("ymax", -1.0))
            val xmax = normalizeScalar(obj.optDouble("xmax", -1.0))
            if (ymin >= 0f && xmin >= 0f && ymax > ymin && xmax > xmin) {
                return NormalizedRect01(xmin, ymin, xmax, ymax)
            }
        }

        // 3. left/top/right/bottom
        if (obj.has("left") && obj.has("top") && obj.has("right") && obj.has("bottom")) {
            val l = normalizeScalar(obj.optDouble("left", -1.0))
            val t = normalizeScalar(obj.optDouble("top", -1.0))
            val r = normalizeScalar(obj.optDouble("right", -1.0))
            val b = normalizeScalar(obj.optDouble("bottom", -1.0))
            if (l >= 0f && t >= 0f && r > l && b > t) {
                return NormalizedRect01(l, t, r, b)
            }
        }

        // 4. x1/y1/x2/y2
        if (obj.has("x1") && obj.has("y1") && obj.has("x2") && obj.has("y2")) {
            val x1 = normalizeScalar(obj.optDouble("x1", -1.0))
            val y1 = normalizeScalar(obj.optDouble("y1", -1.0))
            val x2 = normalizeScalar(obj.optDouble("x2", -1.0))
            val y2 = normalizeScalar(obj.optDouble("y2", -1.0))
            if (x1 >= 0f && y1 >= 0f && x2 >= 0f && y2 >= 0f) {
                val l = minOf(x1, x2)
                val t = minOf(y1, y2)
                val r = maxOf(x1, x2).coerceAtLeast(l + 0.02f).coerceAtMost(1f)
                val b = maxOf(y1, y2).coerceAtLeast(t + 0.02f).coerceAtMost(1f)
                return NormalizedRect01(l, t, r, b)
            }
        }

        // 5. x/y/(width/height)
        if (obj.has("x") && obj.has("y")) {
            val rawX = obj.optDouble("x", -1.0)
            val rawY = obj.optDouble("y", -1.0)
            val x = normalizeScalar(rawX)
            val y = normalizeScalar(rawY)
            if (x < 0f || y < 0f) return null

            val rawW = obj.optDouble("width", -1.0)
            val rawH = obj.optDouble("height", -1.0)
            // Keep consistent scale with (x, y) if both small decimals (<= 1.0) vs 0..1000 ints
            val w = if (rawW > 0.0) {
                if (rawW <= 1.0001 && rawX <= 1.0001) rawW.toFloat() else (rawW / 1000.0).toFloat()
            } else -1f
            val h = if (rawH > 0.0) {
                if (rawH <= 1.0001 && rawY <= 1.0001) rawH.toFloat() else (rawH / 1000.0).toFloat()
            } else -1f

            if (w > 0f && h > 0f) {
                val r = (x + w).coerceAtMost(1f)
                val b = (y + h).coerceAtMost(1f)
                if (r > x && b > y) {
                    return NormalizedRect01(x, y, r, b)
                }
            } else if (treatMissingSizeAsPoint) {
                val halfW = 0.032f
                val halfH = 0.022f
                val l = (x - halfW).coerceIn(0f, 0.96f)
                val t = (y - halfH).coerceIn(0f, 0.97f)
                val r = (x + halfW).coerceIn(l + 0.02f, 1f)
                val b = (y + halfH).coerceIn(t + 0.02f, 1f)
                return NormalizedRect01(l, t, r, b)
            }
        }

        // 6. Derive bounding rect from polygon points if box coords omitted
        val pts = parsePointsNorm01(obj)
        if (pts.size >= 3) {
            val minX = pts.minOf { it.first }
            val minY = pts.minOf { it.second }
            val maxX = pts.maxOf { it.first }.coerceAtLeast((minX + 0.02f).coerceAtMost(1f))
            val maxY = pts.maxOf { it.second }.coerceAtLeast((minY + 0.02f).coerceAtMost(1f))
            return NormalizedRect01(minX, minY, maxX, maxY)
        }
        return null
    }

    fun parseLandmarks01(obj: org.json.JSONObject): List<com.jarvis.assistant.vision.camera.VisionLandmark> {
        val arr = obj.optJSONArray("landmarks") ?: return emptyList()
        val parsed = mutableListOf<com.jarvis.assistant.vision.camera.VisionLandmark>()
        for (i in 0 until arr.length()) {
            when (val elem = arr.opt(i)) {
                is org.json.JSONObject -> {
                    val x = normalizeScalar(elem.optDouble("x", -1.0))
                    val y = normalizeScalar(elem.optDouble("y", -1.0))
                    if (x >= 0f && y >= 0f) {
                        val name = elem.optString("name", "lm_$i").trim().ifBlank { "lm_$i" }
                        val conf = elem.optDouble("confidence", 0.9).toFloat().coerceIn(0.1f, 1f)
                        parsed += com.jarvis.assistant.vision.camera.VisionLandmark(name, x, y, conf)
                    }
                }
                is org.json.JSONArray -> if (elem.length() >= 2) {
                    val x = normalizeScalar(elem.optDouble(0, -1.0))
                    val y = normalizeScalar(elem.optDouble(1, -1.0))
                    if (x >= 0f && y >= 0f) {
                        parsed += com.jarvis.assistant.vision.camera.VisionLandmark("lm_$i", x, y, 0.9f)
                    }
                }
            }
        }
        return parsed
    }

    fun inferLandmarkEdges(
        landmarks: List<com.jarvis.assistant.vision.camera.VisionLandmark>,
        type: com.jarvis.assistant.vision.camera.VisionObjectType
    ): List<com.jarvis.assistant.vision.camera.VisionLandmarkEdge> {
        if (landmarks.size < 2) return emptyList()
        if (type == com.jarvis.assistant.vision.camera.VisionObjectType.HAND ||
            landmarks.any { it.name.contains("wrist", ignoreCase = true) || it.name.contains("tip", ignoreCase = true) }
        ) {
            val idxByName = landmarks.withIndex().associate { it.value.name.lowercase() to it.index }
            val wristIdx = idxByName["wrist"] ?: idxByName.entries.firstOrNull { "wrist" in it.key || "palm" in it.key }?.value ?: 0
            val edges = mutableListOf<com.jarvis.assistant.vision.camera.VisionLandmarkEdge>()
            val chains = listOf(
                listOf("thumb_cmc", "thumb_mcp", "thumb_ip", "thumb_tip"),
                listOf("index_mcp", "index_pip", "index_dip", "index_tip"),
                listOf("middle_mcp", "middle_pip", "middle_dip", "middle_tip"),
                listOf("ring_mcp", "ring_pip", "ring_dip", "ring_tip"),
                listOf("pinky_mcp", "pinky_pip", "pinky_dip", "pinky_tip")
            )
            for (chain in chains) {
                var prev = wristIdx
                for (joint in chain) {
                    val jIdx = idxByName[joint]
                    if (jIdx != null && jIdx != prev) {
                        edges += com.jarvis.assistant.vision.camera.VisionLandmarkEdge(prev, jIdx)
                        prev = jIdx
                    }
                }
            }
            if (edges.isNotEmpty()) return edges
            // Fallback fan from wristIdx to all finger points
            for (i in landmarks.indices) {
                if (i != wristIdx) {
                    edges += com.jarvis.assistant.vision.camera.VisionLandmarkEdge(wristIdx, i)
                }
            }
            return edges
        }
        if (type == com.jarvis.assistant.vision.camera.VisionObjectType.PERSON ||
            landmarks.any {
                val n = it.name.lowercase()
                "shoulder" in n || "elbow" in n || "hip" in n
            }
        ) {
            val idxByName = landmarks.withIndex().associate { it.value.name.lowercase() to it.index }
            val bodyPairs = listOf(
                "left_shoulder" to "right_shoulder",
                "left_shoulder" to "left_elbow",
                "left_elbow" to "left_wrist",
                "right_shoulder" to "right_elbow",
                "right_elbow" to "right_wrist",
                "left_shoulder" to "left_hip",
                "right_shoulder" to "right_hip",
                "left_hip" to "right_hip",
                "left_hip" to "left_knee",
                "left_knee" to "left_ankle",
                "right_hip" to "right_knee",
                "right_knee" to "right_ankle"
            )
            val bodyEdges = bodyPairs.mapNotNull { (a, b) ->
                val ia = idxByName[a]
                val ib = idxByName[b]
                if (ia != null && ib != null) {
                    com.jarvis.assistant.vision.camera.VisionLandmarkEdge(ia, ib)
                } else null
            }
            if (bodyEdges.isNotEmpty()) return bodyEdges
        }
        return (0 until landmarks.lastIndex).map { i ->
            com.jarvis.assistant.vision.camera.VisionLandmarkEdge(i, i + 1)
        }
    }
}
