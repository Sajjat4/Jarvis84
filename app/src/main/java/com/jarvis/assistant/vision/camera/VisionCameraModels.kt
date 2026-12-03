package com.jarvis.assistant.vision.camera

/**
 * Explicit coordinate domain tag separating CameraX preview normalized space
 * from Screen Share / Accessibility overlay normalized space.
 */
enum class VisionCoordinateSpace {
    CAMERA_PREVIEW_NORM,
    SCREEN_OVERLAY_NORM
}

/**
 * Persistent tracking lifecycle states for each physical target.
 */
enum class TrackingLifecycleState {
    DETECTED,
    TRACKING,
    TRACKING_CONFIRMED,
    TEMPORARILY_OCCLUDED,
    REACQUIRING,
    TRACKING_RESTORED,
    LOST
}

/**
 * Auto verification engine status controlling Color Intelligence & re-verification triggers.
 */
enum class VerificationStatus {
    VERIFIED,
    ESTIMATING,
    UNCERTAIN,
    LOST
}

/**
 * Quick spatial filter categories shown on the glassmorphic left rail & controllable by voice.
 */
enum class VisionFilterCategory(val labelEn: String, val labelBn: String) {
    ALL("All", "সব"),
    HAND("Hand", "হাত"),
    PEN("Pen", "কলম"),
    OBJECTS("Objects", "বস্তু"),
    PERSON("Person", "মানুষ"),
    TEXT("Text", "লেখা");

    fun matches(mark: VisionMark): Boolean {
        if (this == ALL) return true
        val lowerLabel = mark.label.lowercase()
        val lowerCat = mark.categoryTag.lowercase()
        return when (this) {
            ALL -> true
            HAND -> mark.type == VisionObjectType.HAND ||
                mark.type == VisionObjectType.FINGER_TIP ||
                lowerCat.contains("hand") ||
                lowerLabel.contains("hand") ||
                lowerLabel.contains("finger") ||
                lowerLabel.contains("হাত") ||
                lowerLabel.contains("আঙ্গুল") ||
                lowerLabel.contains("আঙুল")
            PEN -> mark.type == VisionObjectType.ELONGATED_OBJECT ||
                lowerCat.contains("pen") ||
                lowerLabel.contains("pen") ||
                lowerLabel.contains("pencil") ||
                lowerLabel.contains("stylus") ||
                lowerLabel.contains("marker") ||
                lowerLabel.contains("কলম") ||
                lowerLabel.contains("পেন")
            PERSON -> mark.type == VisionObjectType.PERSON ||
                lowerCat.contains("person") ||
                lowerLabel.contains("person") ||
                lowerLabel.contains("face") ||
                lowerLabel.contains("human") ||
                lowerLabel.contains("মানুষ")
            TEXT -> mark.type in setOf(
                VisionObjectType.LINE,
                VisionObjectType.WORD,
                VisionObjectType.DIGIT,
                VisionObjectType.PAGE_NUMBER,
                VisionObjectType.MATH_EXPRESSION
            ) || lowerCat.contains("text") || lowerCat.contains("math")
            OBJECTS -> mark.type in setOf(
                VisionObjectType.BOOK,
                VisionObjectType.TABLE,
                VisionObjectType.OBJECT_BOX,
                VisionObjectType.SMALL_OBJECT,
                VisionObjectType.ELONGATED_OBJECT
            )
        }
    }
}

/**
 * Normalized (0..1) anatomical, corner, or structural landmark point attached to a tracked object.
 */
data class VisionLandmark(
    val name: String,
    val xNorm: Float,
    val yNorm: Float,
    val confidence: Float = 0.9f
)

/**
 * Connects two indices inside [VisionMark.landmarks] (e.g., hand finger joints or object edges).
 */
data class VisionLandmarkEdge(
    val fromIndex: Int,
    val toIndex: Int
)

/**
 * Strict synchronization envelope attached to every camera frame analyzed by CV or Gemini.
 */
data class FrameSyncMetadata(
    val frameId: Long,
    val timestampNs: Long,
    val cameraSessionEpoch: Long,
    val rotationDegrees: Int = 0,
    val isFrontCamera: Boolean = false,
    val sourceWidthPx: Int = 0,
    val sourceHeightPx: Int = 0
)

/**
 * Detected visual element categories returned by Gemini Live / Vision REST.
 */
enum class VisionObjectType(val wireName: String) {
    PAGE_NUMBER("page_number"),
    LINE("line"),
    WORD("word"),
    DIGIT("digit"),
    MATH_EXPRESSION("math_expression"),
    SMALL_OBJECT("small_object"),
    FINGER_TIP("finger_tip"),
    ELONGATED_OBJECT("elongated_object"),
    BOOK("book"),
    TABLE("table"),
    OBJECT_BOX("object_box"),
    HAND("hand"),
    PERSON("person");

    fun defaultShape(): VisionShapeKind = when (this) {
        WORD, DIGIT -> VisionShapeKind.CIRCLE
        LINE -> VisionShapeKind.LINE_HIGHLIGHT
        PAGE_NUMBER, MATH_EXPRESSION, BOOK, TABLE, OBJECT_BOX -> VisionShapeKind.ROUNDED_RECT
        SMALL_OBJECT, FINGER_TIP -> VisionShapeKind.DOT_WITH_RING
        ELONGATED_OBJECT -> VisionShapeKind.CAPSULE
        HAND, PERSON -> VisionShapeKind.POLYGON
    }

    companion object {
        fun fromWire(raw: String?): VisionObjectType {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireName == clean } ?: when {
                clean in setOf("hand", "palm", "হাত") -> HAND
                clean in setOf("person", "human", "man", "woman", "face", "people", "body", "মানুষ") -> PERSON
                clean in setOf("fingertip", "finger", "fingers", "nail", "joint", "tip", "tiny", "tiny_object", "dot", "point") ->
                    if (clean.contains("finger") || clean == "nail" || clean == "tip") FINGER_TIP else SMALL_OBJECT
                clean in setOf("pen", "pencil", "marker", "stylus", "ruler", "brush", "spoon", "stick", "cable", "elongated", "elongated_object") ->
                    ELONGATED_OBJECT
                clean in setOf("book", "notebook", "textbook", "copy", "diary", "document", "paper", "card", "sheet") ->
                    BOOK
                clean in setOf("table", "desk", "surface", "board") ->
                    TABLE
                clean in setOf("box", "object", "rect", "rectangle", "square", "laptop", "phone", "screen", "container", "keys", "key", "plant", "cup", "earbuds") ->
                    OBJECT_BOX
                clean in setOf("paragraph", "sentence", "equation", "formula", "problem") ->
                    MATH_EXPRESSION
                clean in setOf("number", "digits") ->
                    DIGIT
                clean in setOf("underline", "row", "text_line") ->
                    LINE
                else -> OBJECT_BOX
            }
        }
    }
}

enum class VisionShapeKind {
    CIRCLE,
    ROUNDED_RECT,
    DOT_WITH_RING,
    LINE_HIGHLIGHT,
    CAPSULE,
    POLYGON;

    companion object {
        fun fromWire(raw: String?): VisionShapeKind? {
            return when (raw?.trim()?.lowercase()) {
                "circle", "oval" -> CIRCLE
                "rounded_rect", "rect", "rectangle", "square", "box" -> ROUNDED_RECT
                "dot_with_ring", "dot", "ring", "point" -> DOT_WITH_RING
                "line_highlight", "line", "underline" -> LINE_HIGHLIGHT
                "capsule", "pill", "pen", "elongated" -> CAPSULE
                "polygon", "contour", "poly", "outline", "hand" -> POLYGON
                else -> null
            }
        }
    }
}

enum class CameraControlAction(val wireName: String) {
    OPEN("open"),
    CLOSE("close"),
    CAPTURE("capture");

    companion object {
        fun fromWire(raw: String?): CameraControlAction {
            return when (raw?.trim()?.lowercase()) {
                "open" -> OPEN
                "close" -> CLOSE
                "capture" -> CAPTURE
                else -> OPEN
            }
        }
    }
}

/**
 * Normalized (0..1) spatial tracked visual object representation.
 */
data class VisionMark(
    val id: String,
    val leftNorm: Float,
    val topNorm: Float,
    val rightNorm: Float,
    val bottomNorm: Float,
    val label: String,
    val type: VisionObjectType,
    val shape: VisionShapeKind = type.defaultShape(),
    val confidence: Float = 0.9f,
    val isTinyObject: Boolean = type == VisionObjectType.SMALL_OBJECT ||
        type == VisionObjectType.FINGER_TIP ||
        ((rightNorm - leftNorm) < 0.035f && (bottomNorm - topNorm) < 0.035f),
    val correctionOfId: String = "",
    val pointsNorm: List<Pair<Float, Float>> = emptyList(),
    val angleDeg: Float = 0f,
    val stableId: String = id,
    val categoryTag: String = "",
    val trackingState: TrackingLifecycleState = TrackingLifecycleState.DETECTED,
    val verificationStatus: VerificationStatus = VerificationStatus.ESTIMATING,
    val trackingConfidence: Float = confidence,
    val velocityXNorm: Float = 0f,
    val velocityYNorm: Float = 0f,
    val prevCenterXNorm: Float = (leftNorm + rightNorm) * 0.5f,
    val prevCenterYNorm: Float = (topNorm + bottomNorm) * 0.5f,
    val frameId: Long = 0L,
    val timestampNs: Long = 0L,
    val landmarks: List<VisionLandmark> = emptyList(),
    val landmarkEdges: List<VisionLandmarkEdge> = emptyList(),
    val occlusionDurationMs: Long = 0L,
    val coordinateSpace: VisionCoordinateSpace = VisionCoordinateSpace.CAMERA_PREVIEW_NORM,
    val isOnDeviceProposal: Boolean = false
) {
    val widthNorm: Float get() = (rightNorm - leftNorm).coerceAtLeast(0.004f)
    val heightNorm: Float get() = (bottomNorm - topNorm).coerceAtLeast(0.004f)
    val centerXNorm: Float get() = (leftNorm + rightNorm) * 0.5f
    val centerYNorm: Float get() = (topNorm + bottomNorm) * 0.5f
    val isCompactObject: Boolean
        get() = type in setOf(
            VisionObjectType.OBJECT_BOX,
            VisionObjectType.SMALL_OBJECT,
            VisionObjectType.BOOK,
            VisionObjectType.ELONGATED_OBJECT,
            VisionObjectType.FINGER_TIP
        )

    fun withTranslation(dxNorm: Float, dyNorm: Float): VisionMark {
        val prevCx = centerXNorm
        val prevCy = centerYNorm
        val nl = (leftNorm + dxNorm).coerceIn(0f, 1f)
        val nt = (topNorm + dyNorm).coerceIn(0f, 1f)
        val nr = (rightNorm + dxNorm).coerceIn(nl, 1f)
        val nb = (bottomNorm + dyNorm).coerceIn(nt, 1f)
        return copy(
            leftNorm = nl,
            topNorm = nt,
            rightNorm = nr,
            bottomNorm = nb,
            prevCenterXNorm = prevCx,
            prevCenterYNorm = prevCy,
            pointsNorm = pointsNorm.map { (px, py) ->
                (px + dxNorm).coerceIn(0f, 1f) to (py + dyNorm).coerceIn(0f, 1f)
            },
            landmarks = landmarks.map { lm ->
                lm.copy(
                    xNorm = (lm.xNorm + dxNorm).coerceIn(0f, 1f),
                    yNorm = (lm.yNorm + dyNorm).coerceIn(0f, 1f)
                )
            }
        )
    }
}

data class MathStep(
    val stepNumber: Int,
    val expression: String,
    val explanation: String
)

enum class CameraScaleMode {
    FILL_CENTER,
    FIT_CENTER
}

/**
 * Exact preview geometry needed to map normalized (0..1) image boxes into preview pixels.
 */
data class CameraPreviewMetrics(
    val previewWidthPx: Float,
    val previewHeightPx: Float,
    val sourceImageWidthPx: Float,
    val sourceImageHeightPx: Float,
    val rotationDegrees: Int = 0,
    val density: Float = 1f,
    val isFrontCamera: Boolean = false,
    val scaleMode: CameraScaleMode = CameraScaleMode.FILL_CENTER
)
