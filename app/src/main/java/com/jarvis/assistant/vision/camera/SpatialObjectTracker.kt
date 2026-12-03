package com.jarvis.assistant.vision.camera

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Continuous Auto Verification Engine for tracked spatial objects.
 * Evaluates frame freshness, Kalman/predicted drift residual, appearance correlation,
 * geometric sanity, and occlusion status before confirming VERIFIED (Green).
 */
object TrackingVerifier {

    data class VerificationResult(
        val status: VerificationStatus,
        val verifiedScore: Float,
        val shouldRequestRedetect: Boolean,
        val issueReasonBn: String = ""
    )

    fun evaluate(
        mark: VisionMark,
        nowMs: Long,
        lastModelConfirmMs: Long,
        cameraMotionConfidence: Float,
        kalmanResidualNorm: Float,
        appearanceSim: Float
    ): VerificationResult {
        if (mark.trackingState == TrackingLifecycleState.LOST) {
            return VerificationResult(
                status = VerificationStatus.LOST,
                verifiedScore = 0f,
                shouldRequestRedetect = true,
                issueReasonBn = "${mark.label.ifBlank { "অবজেক্টটি" }} দৃশ্য থেকে হারিয়ে গেছে"
            )
        }
        if (mark.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
            mark.trackingState == TrackingLifecycleState.REACQUIRING
        ) {
            return VerificationResult(
                status = VerificationStatus.UNCERTAIN,
                verifiedScore = (mark.trackingConfidence * 0.65f).coerceIn(0.2f, 0.65f),
                shouldRequestRedetect = mark.occlusionDurationMs >= 650L,
                issueReasonBn = "${mark.label.ifBlank { "লক্ষ্যবস্তু" }} সাময়িকভাবে আড়াল হয়েছে — পুনরায় খোঁজা হচ্ছে"
            )
        }

        // Geometric validity checks
        val boxValid = mark.leftNorm.isFinite() && mark.topNorm.isFinite() &&
            mark.rightNorm.isFinite() && mark.bottomNorm.isFinite() &&
            mark.rightNorm > mark.leftNorm && mark.bottomNorm > mark.topNorm
        if (!boxValid) {
            return VerificationResult(
                status = VerificationStatus.UNCERTAIN,
                verifiedScore = 0.2f,
                shouldRequestRedetect = true,
                issueReasonBn = "আকৃতির সীমানা যাচাই করা যায়নি"
            )
        }

        val ageMs = if (lastModelConfirmMs > 0L) (nowMs - lastModelConfirmMs).coerceAtLeast(0L) else 0L
        val freshnessScore = when {
            ageMs <= 1_800L -> 1f
            ageMs <= 3_500L -> 0.85f
            ageMs <= 6_000L -> 0.65f
            else -> 0.42f
        }
        val driftScore = (1f - (kalmanResidualNorm / 0.14f)).coerceIn(0f, 1f)
        val total = (0.34f * mark.trackingConfidence +
            0.26f * appearanceSim +
            0.22f * freshnessScore +
            0.18f * min(driftScore, cameraMotionConfidence.coerceAtLeast(0.45f)))
            .coerceIn(0f, 1f)

        val status = when {
            mark.trackingState in setOf(
                TrackingLifecycleState.TRACKING_CONFIRMED,
                TrackingLifecycleState.TRACKING_RESTORED
            ) && total >= 0.70f && kalmanResidualNorm <= 0.08f -> VerificationStatus.VERIFIED
            total >= 0.56f && kalmanResidualNorm <= 0.11f -> VerificationStatus.ESTIMATING
            else -> VerificationStatus.UNCERTAIN
        }

        val redetect = status == VerificationStatus.UNCERTAIN || ageMs > 4_800L || kalmanResidualNorm > 0.095f
        return VerificationResult(
            status = status,
            verifiedScore = total,
            shouldRequestRedetect = redetect
        )
    }
}

/**
 * Decoupled real-time frame tracker combining:
 *  - 2D constant-velocity Kalman prediction [cx, cy, vx, vy, w, h]
 *  - Camera motion vs local independent object motion separation
 *  - Local 8x8 YUV luma appearance template search
 *  - Occlusion -> Reacquisition -> Restoration / Honest LOST lifecycle
 *  - Lightweight Sobel gradient principal-axis refinement for capsule shapes
 */
class SpatialObjectTracker {

    companion object {
        private const val OCCLUSION_REACQUIRE_DELAY_MS = 220L
        private const val OCCLUSION_LOST_TIMEOUT_MS = 1_650L
        private const val LOST_GRACE_REMOVE_MS = 550L
        private const val PROPOSAL_STALE_EXPIRE_MS = 450L
    }

    data class TrackingStepOutcome(
        val marks: List<VisionMark>,
        val restoredIds: List<String>,
        val lostLabels: List<String>,
        val shouldRequestModelRedetect: Boolean
    )

    private data class TrackRecord(
        var mark: VisionMark,
        var kalmanCx: Float,
        var kalmanCy: Float,
        var kalmanVx: Float,
        var kalmanVy: Float,
        var appearancePatch: FloatArray?,
        var lastConfirmedMs: Long,
        var lastModelSyncMs: Long,
        var occludedSinceMs: Long = 0L,
        var lostSinceMs: Long = 0L,
        var consecutivePatchHits: Int = 1,
        var consecutivePatchMisses: Int = 0
    )

    private val records = LinkedHashMap<String, TrackRecord>()
    private var lastFrameStepMs: Long = 0L
    private var lastSceneStationary: Boolean = false

    @Synchronized
    fun clear() {
        records.clear()
        lastFrameStepMs = 0L
        lastSceneStationary = false
        ObjectIdentityManager.resetCounters()
    }

    @Synchronized
    fun clearUnconfirmedProposals(): Boolean {
        val before = records.size
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value.mark.isOnDeviceProposal) {
                it.remove()
            }
        }
        return records.size != before
    }

    @Synchronized
    fun pruneStaleUnconfirmedProposals(
        seenTrackIds: Set<String>,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val before = records.size
        val it = records.entries.iterator()
        while (it.hasNext()) {
            val (id, rec) = it.next()
            if (rec.mark.isOnDeviceProposal &&
                id !in seenTrackIds &&
                (nowMs - rec.lastModelSyncMs) >= PROPOSAL_STALE_EXPIRE_MS
            ) {
                it.remove()
            }
        }
        return records.size != before
    }

    @Synchronized
    fun currentMarks(): List<VisionMark> = records.values.map { it.mark }

    @Synchronized
    fun getTrack(stableId: String): VisionMark? = records[stableId]?.mark

    /**
     * Updates active tracks on every YUV camera frame independently of Gemini model latency.
     */
    @Synchronized
    fun trackFrame(
        yGrid: FloatArray?,
        gridW: Int,
        gridH: Int,
        frameMeta: FrameSyncMetadata,
        motionEstimate: CameraMotionEstimator.CameraMotionEstimate,
        nowMs: Long = System.currentTimeMillis()
    ): TrackingStepOutcome {
        if (records.isEmpty()) {
            lastFrameStepMs = nowMs
            return TrackingStepOutcome(emptyList(), emptyList(), emptyList(), false)
        }

        val dtSec = if (lastFrameStepMs > 0L) {
            ((nowMs - lastFrameStepMs) / 1000f).coerceIn(0.01f, 0.25f)
        } else {
            0.033f
        }
        lastFrameStepMs = nowMs

        if (motionEstimate.isSceneCut) {
            // Sudden scene cut -> trigger reacquisition instead of drifting old marks blindly
            val out = mutableListOf<VisionMark>()
            records.values.forEach { rec ->
                if (rec.occludedSinceMs == 0L) rec.occludedSinceMs = nowMs
                rec.mark = rec.mark.copy(
                    trackingState = TrackingLifecycleState.REACQUIRING,
                    verificationStatus = VerificationStatus.UNCERTAIN,
                    frameId = frameMeta.frameId,
                    timestampNs = frameMeta.timestampNs,
                    occlusionDurationMs = nowMs - rec.occludedSinceMs
                )
                out += rec.mark
            }
            return TrackingStepOutcome(out, emptyList(), emptyList(), shouldRequestModelRedetect = true)
        }

        lastSceneStationary = motionEstimate.isStationary
        val camDx = motionEstimate.camDxNorm
        val camDy = motionEstimate.camDyNorm
        val isStaticCam = motionEstimate.isStationary || (abs(camDx) < 0.0015f && abs(camDy) < 0.0015f)
        val restoredIds = mutableListOf<String>()
        val lostLabels = mutableListOf<String>()
        val toRemove = mutableListOf<String>()
        var needRedetect = false

        for ((id, rec) in records) {
            if (rec.mark.trackingState == TrackingLifecycleState.LOST) {
                if (nowMs - rec.lostSinceMs >= LOST_GRACE_REMOVE_MS) {
                    toRemove += id
                }
                continue
            }

            // 1. Apply global camera shift first, then predict local independent velocity
            val damp = when {
                motionEstimate.isStationary -> 0.45f
                rec.occludedSinceMs > 0L -> 0.72f
                else -> 0.86f
            }
            rec.kalmanVx *= damp
            rec.kalmanVy *= damp
            if (abs(rec.kalmanVx) < 0.012f) rec.kalmanVx = 0f
            if (abs(rec.kalmanVy) < 0.012f) rec.kalmanVy = 0f
            val predCx = if (motionEstimate.isStationary && rec.kalmanVx == 0f && rec.kalmanVy == 0f) {
                rec.kalmanCx
            } else {
                (rec.kalmanCx + camDx + rec.kalmanVx * dtSec).coerceIn(0.01f, 0.99f)
            }
            val predCy = if (motionEstimate.isStationary && rec.kalmanVx == 0f && rec.kalmanVy == 0f) {
                rec.kalmanCy
            } else {
                (rec.kalmanCy + camDy + rec.kalmanVy * dtSec).coerceIn(0.01f, 0.99f)
            }

            val w = rec.mark.widthNorm
            val h = rec.mark.heightNorm
            val isOccluded = rec.mark.trackingState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                rec.mark.trackingState == TrackingLifecycleState.REACQUIRING

            // 2. Local YUV appearance template matching around camera-predicted coordinate
            val patch = rec.appearancePatch
            val match = if (yGrid != null && patch != null) {
                searchLocalPatch(
                    yGrid = yGrid,
                    gridW = gridW,
                    gridH = gridH,
                    templatePatch = patch,
                    predCx = predCx,
                    predCy = predCy,
                    boxW = w,
                    boxH = h,
                    searchRadiusCells = if (isOccluded) 4 else 2
                )
            } else {
                null
            }

            var kalmanResidual = 0f
            var appSim = 0.78f

            if (match != null && match.similarity >= 0.71f) {
                // Strong local patch lock: separate camera motion from genuine object motion,
                // while locking stationary targets cleanly against micro sensor/compression noise!
                val measCx = match.centerXNorm
                val measCy = match.centerYNorm
                val dispFromMark = hypot(measCx - rec.mark.centerXNorm, measCy - rec.mark.centerYNorm)
                val beatCenterByHysteresis = match.similarity >= match.zeroSimilarity + 0.022f
                val genuineLocalMove = dispFromMark >= 0.015f || (dispFromMark >= 0.006f && beatCenterByHysteresis)

                if (isStaticCam && !genuineLocalMove) {
                    // Stationary lock: zero velocity & hold exact coordinates still (no self-drift)
                    rec.kalmanVx = 0f
                    rec.kalmanVy = 0f
                    rec.kalmanCx = rec.mark.centerXNorm
                    rec.kalmanCy = rec.mark.centerYNorm
                    val prevState = rec.mark.trackingState
                    val nextState = when {
                        prevState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                            prevState == TrackingLifecycleState.REACQUIRING -> {
                            restoredIds += id
                            TrackingLifecycleState.TRACKING_RESTORED
                        }
                        rec.consecutivePatchHits >= 2 -> TrackingLifecycleState.TRACKING_CONFIRMED
                        else -> TrackingLifecycleState.TRACKING
                    }
                    rec.consecutivePatchHits++
                    rec.consecutivePatchMisses = 0
                    rec.occludedSinceMs = 0L
                    rec.lastConfirmedMs = nowMs
                    val nextConf = (rec.mark.trackingConfidence * 0.7f + match.similarity * 0.3f).coerceIn(0.6f, 0.99f)
                    val verified = TrackingVerifier.evaluate(
                        mark = rec.mark.copy(trackingState = nextState, trackingConfidence = nextConf),
                        nowMs = nowMs,
                        lastModelConfirmMs = rec.lastModelSyncMs,
                        cameraMotionConfidence = motionEstimate.confidence,
                        kalmanResidualNorm = 0f,
                        appearanceSim = match.similarity
                    )
                    if (verified.shouldRequestRedetect) needRedetect = true
                    rec.mark = rec.mark.copy(
                        trackingState = nextState,
                        verificationStatus = verified.status,
                        trackingConfidence = nextConf,
                        velocityXNorm = 0f,
                        velocityYNorm = 0f,
                        frameId = frameMeta.frameId,
                        timestampNs = frameMeta.timestampNs,
                        occlusionDurationMs = 0L
                    )
                    continue
                }

                kalmanResidual = hypot(measCx - predCx, measCy - predCy)
                appSim = match.similarity

                // Kalman update (alpha-beta gain for smooth tracking)
                val alphaPos = 0.64f
                val betaVel = 0.34f
                val updCx = predCx + alphaPos * (measCx - predCx)
                val updCy = predCy + alphaPos * (measCy - predCy)
                val instVx = ((measCx - (rec.kalmanCx + camDx)) / dtSec).coerceIn(-0.85f, 0.85f)
                val instVy = ((measCy - (rec.kalmanCy + camDy)) / dtSec).coerceIn(-0.85f, 0.85f)
                rec.kalmanVx = rec.kalmanVx + betaVel * (instVx - rec.kalmanVx)
                rec.kalmanVy = rec.kalmanVy + betaVel * (instVy - rec.kalmanVy)
                rec.kalmanCx = updCx
                rec.kalmanCy = updCy

                val netShiftX = updCx - rec.mark.centerXNorm
                val netShiftY = updCy - rec.mark.centerYNorm

                val prevState = rec.mark.trackingState
                val nextState = when {
                    prevState == TrackingLifecycleState.TEMPORARILY_OCCLUDED ||
                        prevState == TrackingLifecycleState.REACQUIRING -> {
                        restoredIds += id
                        TrackingLifecycleState.TRACKING_RESTORED
                    }
                    rec.consecutivePatchHits >= 2 -> TrackingLifecycleState.TRACKING_CONFIRMED
                    else -> TrackingLifecycleState.TRACKING
                }

                rec.consecutivePatchHits++
                rec.consecutivePatchMisses = 0
                rec.occludedSinceMs = 0L
                rec.lastConfirmedMs = nowMs

                var movedMark = rec.mark.withTranslation(netShiftX, netShiftY)
                if (movedMark.shape == VisionShapeKind.CAPSULE && yGrid != null) {
                    val refinedAngle = refineElongatedAngleDeg(
                        yGrid = yGrid,
                        gridW = gridW,
                        gridH = gridH,
                        leftNorm = movedMark.leftNorm,
                        topNorm = movedMark.topNorm,
                        rightNorm = movedMark.rightNorm,
                        bottomNorm = movedMark.bottomNorm,
                        currentAngleDeg = movedMark.angleDeg
                    )
                    movedMark = movedMark.copy(angleDeg = refinedAngle)
                }

                // Refresh appearance patch slowly when high-confidence lock holds
                if (appSim >= 0.82f && yGrid != null && patch != null) {
                    ObjectIdentityManager.extractPatch8x8(
                        yGrid, gridW, gridH,
                        movedMark.leftNorm, movedMark.topNorm, movedMark.rightNorm, movedMark.bottomNorm
                    )?.let { fresh -> rec.appearancePatch = blendPatches(patch, fresh, 0.18f) }
                }

                val nextConf = (rec.mark.trackingConfidence * 0.7f + appSim * 0.3f).coerceIn(0.45f, 0.99f)
                val verified = TrackingVerifier.evaluate(
                    mark = movedMark.copy(trackingState = nextState, trackingConfidence = nextConf),
                    nowMs = nowMs,
                    lastModelConfirmMs = rec.lastModelSyncMs,
                    cameraMotionConfidence = motionEstimate.confidence,
                    kalmanResidualNorm = kalmanResidual,
                    appearanceSim = appSim
                )
                if (verified.shouldRequestRedetect) needRedetect = true

                rec.mark = movedMark.copy(
                    trackingState = nextState,
                    verificationStatus = verified.status,
                    trackingConfidence = nextConf,
                    velocityXNorm = rec.kalmanVx,
                    velocityYNorm = rec.kalmanVy,
                    frameId = frameMeta.frameId,
                    timestampNs = frameMeta.timestampNs,
                    occlusionDurationMs = 0L
                )
            } else if (match != null && match.similarity < 0.56f && rec.consecutivePatchMisses >= 1) {
                // Occluded or gone out of predicted area
                rec.consecutivePatchHits = 0
                rec.consecutivePatchMisses++
                if (rec.occludedSinceMs == 0L) rec.occludedSinceMs = nowMs
                val occDur = nowMs - rec.occludedSinceMs
                appSim = match.similarity

                val shiftX = predCx - rec.mark.centerXNorm
                val shiftY = predCy - rec.mark.centerYNorm
                rec.kalmanCx = predCx
                rec.kalmanCy = predCy
                val movedMark = rec.mark.withTranslation(shiftX, shiftY)

                if (occDur >= OCCLUSION_LOST_TIMEOUT_MS) {
                    rec.lostSinceMs = nowMs
                    val label = rec.mark.label.ifBlank { rec.mark.type.wireName }
                    lostLabels += label
                    needRedetect = true
                    rec.mark = movedMark.copy(
                        trackingState = TrackingLifecycleState.LOST,
                        verificationStatus = VerificationStatus.LOST,
                        trackingConfidence = 0.05f,
                        velocityXNorm = 0f,
                        velocityYNorm = 0f,
                        frameId = frameMeta.frameId,
                        timestampNs = frameMeta.timestampNs,
                        occlusionDurationMs = occDur
                    )
                } else {
                    val occState = if (occDur >= OCCLUSION_REACQUIRE_DELAY_MS) {
                        TrackingLifecycleState.REACQUIRING
                    } else {
                        TrackingLifecycleState.TEMPORARILY_OCCLUDED
                    }
                    if (occState == TrackingLifecycleState.REACQUIRING) needRedetect = true
                    rec.mark = movedMark.copy(
                        trackingState = occState,
                        verificationStatus = VerificationStatus.UNCERTAIN,
                        trackingConfidence = (rec.mark.trackingConfidence * 0.85f).coerceIn(0.20f, 0.55f),
                        velocityXNorm = rec.kalmanVx,
                        velocityYNorm = rec.kalmanVy,
                        frameId = frameMeta.frameId,
                        timestampNs = frameMeta.timestampNs,
                        occlusionDurationMs = occDur
                    )
                }
            } else {
                // Weak texture / boundary motion: shift cleanly by global camera + damped prediction
                if (match != null && match.similarity < 0.56f) {
                    rec.consecutivePatchMisses++
                }
                val shiftX = predCx - rec.mark.centerXNorm
                val shiftY = predCy - rec.mark.centerYNorm
                rec.kalmanCx = predCx
                rec.kalmanCy = predCy
                val movedMark = rec.mark.withTranslation(shiftX, shiftY)

                val outOfBounds = predCx <= 0.02f || predCx >= 0.98f || predCy <= 0.02f || predCy >= 0.98f
                if (outOfBounds) {
                    if (rec.occludedSinceMs == 0L) rec.occludedSinceMs = nowMs
                    val occDur = nowMs - rec.occludedSinceMs
                    if (occDur >= OCCLUSION_LOST_TIMEOUT_MS) {
                        rec.lostSinceMs = nowMs
                        lostLabels += rec.mark.label.ifBlank { rec.mark.type.wireName }
                        rec.mark = movedMark.copy(
                            trackingState = TrackingLifecycleState.LOST,
                            verificationStatus = VerificationStatus.LOST,
                            trackingConfidence = 0.05f,
                            frameId = frameMeta.frameId,
                            timestampNs = frameMeta.timestampNs,
                            occlusionDurationMs = occDur
                        )
                    } else {
                        rec.mark = movedMark.copy(
                            trackingState = TrackingLifecycleState.REACQUIRING,
                            verificationStatus = VerificationStatus.UNCERTAIN,
                            frameId = frameMeta.frameId,
                            timestampNs = frameMeta.timestampNs,
                            occlusionDurationMs = occDur
                        )
                    }
                } else {
                    val stateNow = if (rec.occludedSinceMs > 0L) {
                        TrackingLifecycleState.TEMPORARILY_OCCLUDED
                    } else if (rec.mark.trackingState == TrackingLifecycleState.DETECTED) {
                        TrackingLifecycleState.TRACKING
                    } else {
                        rec.mark.trackingState
                    }
                    val verified = TrackingVerifier.evaluate(
                        mark = movedMark.copy(trackingState = stateNow),
                        nowMs = nowMs,
                        lastModelConfirmMs = rec.lastModelSyncMs,
                        cameraMotionConfidence = motionEstimate.confidence,
                        kalmanResidualNorm = 0.01f,
                        appearanceSim = match?.similarity ?: 0.72f
                    )
                    if (verified.shouldRequestRedetect) needRedetect = true
                    rec.mark = movedMark.copy(
                        trackingState = stateNow,
                        verificationStatus = verified.status,
                        velocityXNorm = rec.kalmanVx,
                        velocityYNorm = rec.kalmanVy,
                        frameId = frameMeta.frameId,
                        timestampNs = frameMeta.timestampNs
                    )
                }
            }
        }

        toRemove.forEach { records.remove(it) }
        return TrackingStepOutcome(
            marks = records.values.map { it.mark },
            restoredIds = restoredIds,
            lostLabels = lostLabels,
            shouldRequestModelRedetect = needRedetect
        )
    }

    /**
     * Reconciles authoritative detections from Gemini Vision REST or Gemini Live against active tracks,
     * preserving persistent stable IDs, smoothing contours, and restoring occluded tracks.
     */
    @Synchronized
    fun reconcileDetections(
        incoming: List<VisionMark>,
        frameMeta: FrameSyncMetadata,
        replaceExisting: Boolean,
        yGrid: FloatArray? = null,
        gridW: Int = CameraMotionEstimator.DEFAULT_GRID_W,
        gridH: Int = CameraMotionEstimator.DEFAULT_GRID_H,
        nowMs: Long = System.currentTimeMillis()
    ): TrackingStepOutcome {
        val signatures = records.values
            .filter { it.mark.trackingState != TrackingLifecycleState.LOST }
            .map { rec ->
                ObjectIdentityManager.TrackSignature(
                    stableId = rec.mark.stableId,
                    type = rec.mark.type,
                    label = rec.mark.label,
                    categoryTag = rec.mark.categoryTag,
                    leftNorm = rec.mark.leftNorm,
                    topNorm = rec.mark.topNorm,
                    rightNorm = rec.mark.rightNorm,
                    bottomNorm = rec.mark.bottomNorm,
                    predictedCxNorm = rec.kalmanCx,
                    predictedCyNorm = rec.kalmanCy,
                    appearancePatch = rec.appearancePatch,
                    trackingState = rec.mark.trackingState
                )
            }

        val assignments = ObjectIdentityManager.assignIdentities(
            detections = incoming,
            activeTracks = signatures,
            yGrid = yGrid,
            gridW = gridW,
            gridH = gridH
        )

        val restoredIds = mutableListOf<String>()
        val lostLabels = mutableListOf<String>()
        val matchedIds = HashSet<String>(assignments.size)
        val dtSec = ((nowMs - (records.values.firstOrNull()?.lastModelSyncMs ?: nowMs)) / 1000f)
            .coerceIn(0.05f, 2.0f)

        val updatedMap = LinkedHashMap<String, TrackRecord>()
        for (a in assignments) {
            val sid = a.stableId
            matchedIds.add(sid)
            val existing = records[sid] ?: a.matchedTrack?.let { records[it.stableId] }
            val incomingMark = a.mark.copy(id = sid, stableId = sid)
            val smoothed = CameraTransformMath.stabilizeMarkTransition(
                previous = if (incomingMark.correctionOfId.isNotBlank()) null else existing?.mark,
                incoming = incomingMark,
                isStationaryScene = lastSceneStationary
            )
            val nextState = when {
                a.isRestoredFromOcclusion -> {
                    restoredIds += sid
                    TrackingLifecycleState.TRACKING_RESTORED
                }
                existing != null -> TrackingLifecycleState.TRACKING_CONFIRMED
                else -> TrackingLifecycleState.DETECTED
            }
            val refinedAngle = if (smoothed.shape == VisionShapeKind.CAPSULE && yGrid != null) {
                refineElongatedAngleDeg(
                    yGrid, gridW, gridH,
                    smoothed.leftNorm, smoothed.topNorm, smoothed.rightNorm, smoothed.bottomNorm,
                    smoothed.angleDeg
                )
            } else {
                smoothed.angleDeg
            }

            val vx = if (existing != null) {
                ((smoothed.centerXNorm - existing.kalmanCx) / dtSec).coerceIn(-0.6f, 0.6f) * 0.4f +
                    existing.kalmanVx * 0.6f
            } else 0f
            val vy = if (existing != null) {
                ((smoothed.centerYNorm - existing.kalmanCy) / dtSec).coerceIn(-0.6f, 0.6f) * 0.4f +
                    existing.kalmanVy * 0.6f
            } else 0f

            val freshPatch = ObjectIdentityManager.extractPatch8x8(
                yGrid, gridW, gridH,
                smoothed.leftNorm, smoothed.topNorm, smoothed.rightNorm, smoothed.bottomNorm
            ) ?: existing?.appearancePatch

            val verified = TrackingVerifier.evaluate(
                mark = smoothed.copy(
                    trackingState = nextState,
                    trackingConfidence = max(smoothed.confidence, 0.72f)
                ),
                nowMs = nowMs,
                lastModelConfirmMs = nowMs,
                cameraMotionConfidence = 0.9f,
                kalmanResidualNorm = if (existing != null) {
                    hypot(smoothed.centerXNorm - existing.kalmanCx, smoothed.centerYNorm - existing.kalmanCy)
                } else 0f,
                appearanceSim = a.appearanceSimilarity
            )

            val finalMark = smoothed.copy(
                id = sid,
                stableId = sid,
                angleDeg = refinedAngle,
                trackingState = nextState,
                verificationStatus = if (nextState == TrackingLifecycleState.TRACKING_CONFIRMED ||
                    nextState == TrackingLifecycleState.TRACKING_RESTORED
                ) VerificationStatus.VERIFIED else verified.status,
                trackingConfidence = max(smoothed.confidence, 0.78f),
                velocityXNorm = vx,
                velocityYNorm = vy,
                prevCenterXNorm = existing?.mark?.centerXNorm ?: smoothed.centerXNorm,
                prevCenterYNorm = existing?.mark?.centerYNorm ?: smoothed.centerYNorm,
                frameId = frameMeta.frameId,
                timestampNs = frameMeta.timestampNs,
                occlusionDurationMs = 0L
            )

            updatedMap[sid] = TrackRecord(
                mark = finalMark,
                kalmanCx = finalMark.centerXNorm,
                kalmanCy = finalMark.centerYNorm,
                kalmanVx = vx,
                kalmanVy = vy,
                appearancePatch = freshPatch,
                lastConfirmedMs = nowMs,
                lastModelSyncMs = nowMs,
                occludedSinceMs = 0L,
                lostSinceMs = 0L,
                consecutivePatchHits = (existing?.consecutivePatchHits ?: 0) + 1,
                consecutivePatchMisses = 0
            )
        }

        val replacedIds = incoming.mapNotNull { it.correctionOfId.takeIf(String::isNotBlank) }.toSet()

        // Retain unmatched tracks carefully: if replaceExisting=true, put active tracks into brief occlusion/reacquiring
        // grace (NOT instant delete unless timed out) so temporarily occluded objects recover their ID!
        for ((oldId, rec) in records) {
            if (oldId in matchedIds || oldId in replacedIds) continue
            if (!replaceExisting) {
                updatedMap[oldId] = rec
            } else {
                val occStart = if (rec.occludedSinceMs > 0L) rec.occludedSinceMs else nowMs
                val occDur = nowMs - occStart
                if (occDur < OCCLUSION_LOST_TIMEOUT_MS && rec.mark.trackingState != TrackingLifecycleState.LOST) {
                    rec.occludedSinceMs = occStart
                    rec.mark = rec.mark.copy(
                        trackingState = if (occDur >= OCCLUSION_REACQUIRE_DELAY_MS) {
                            TrackingLifecycleState.REACQUIRING
                        } else {
                            TrackingLifecycleState.TEMPORARILY_OCCLUDED
                        },
                        verificationStatus = VerificationStatus.UNCERTAIN,
                        occlusionDurationMs = occDur
                    )
                    updatedMap[oldId] = rec
                } else if (rec.mark.trackingState != TrackingLifecycleState.LOST) {
                    lostLabels += rec.mark.label.ifBlank { rec.mark.type.wireName }
                    rec.lostSinceMs = nowMs
                    rec.mark = rec.mark.copy(
                        trackingState = TrackingLifecycleState.LOST,
                        verificationStatus = VerificationStatus.LOST,
                        trackingConfidence = 0.05f,
                        occlusionDurationMs = occDur
                    )
                    updatedMap[oldId] = rec
                } else if (nowMs - rec.lostSinceMs < LOST_GRACE_REMOVE_MS) {
                    updatedMap[oldId] = rec
                }
            }
        }

        records.clear()
        records.putAll(updatedMap)
        return TrackingStepOutcome(
            marks = records.values.map { it.mark },
            restoredIds = restoredIds,
            lostLabels = lostLabels,
            shouldRequestModelRedetect = false
        )
    }

    /**
     * Merges low-latency on-device detections (ML Kit Person body contour/pose + Stream objects)
     * into active tracks in real time without overwriting richer semantic labels from Gemini.
     */
    @Synchronized
    fun mergeOnDeviceProposals(
        proposals: List<VisionMark>,
        frameMeta: FrameSyncMetadata,
        yGrid: FloatArray? = null,
        gridW: Int = CameraMotionEstimator.DEFAULT_GRID_W,
        gridH: Int = CameraMotionEstimator.DEFAULT_GRID_H,
        nowMs: Long = System.currentTimeMillis()
    ): List<VisionMark> {
        if (proposals.isEmpty()) return currentMarks()

        val activeList = records.values.filter { it.mark.trackingState != TrackingLifecycleState.LOST }
        val activeIds = records.keys.toMutableSet()

        // First process Person pose proposals so any redundant object-box proposals on the same person can be filtered out
        val personProposals = proposals.filter { it.type == VisionObjectType.PERSON }
        val otherProposals = proposals.filter { it.type != VisionObjectType.PERSON }
        val ordered = personProposals + otherProposals

        for (prop in ordered) {
            if (prop.type == VisionObjectType.OBJECT_BOX) {
                val overlapsPerson = personProposals.any { p ->
                    ObjectIdentityManager.computeIoU(
                        prop.leftNorm, prop.topNorm, prop.rightNorm, prop.bottomNorm,
                        p.leftNorm, p.topNorm, p.rightNorm, p.bottomNorm
                    ) >= 0.42f ||
                        (prop.centerXNorm in p.leftNorm..p.rightNorm &&
                            prop.centerYNorm in p.topNorm..p.bottomNorm &&
                            (prop.widthNorm * prop.heightNorm) > (p.widthNorm * p.heightNorm) * 0.45f)
                }
                if (overlapsPerson) continue
            }

            // Find best compatible active track by ID/category/IoU/proximity
            val bestRec = activeList.firstOrNull { rec ->
                val m = rec.mark
                val sameId = prop.stableId.isNotBlank() && prop.stableId == m.stableId
                val compatType = prop.type == m.type ||
                    (prop.type == VisionObjectType.OBJECT_BOX &&
                        m.type in setOf(
                            VisionObjectType.OBJECT_BOX,
                            VisionObjectType.BOOK,
                            VisionObjectType.ELONGATED_OBJECT,
                            VisionObjectType.SMALL_OBJECT
                        ))
                if (!compatType) return@firstOrNull false
                if (sameId) return@firstOrNull true
                val iou = ObjectIdentityManager.computeIoU(
                    m.leftNorm, m.topNorm, m.rightNorm, m.bottomNorm,
                    prop.leftNorm, prop.topNorm, prop.rightNorm, prop.bottomNorm
                )
                val dist = hypot(m.centerXNorm - prop.centerXNorm, m.centerYNorm - prop.centerYNorm)
                iou >= 0.28f || dist <= 0.14f
            }

            if (bestRec != null) {
                val prevMark = bestRec.mark
                // Preserve richer Gemini semantic label & specialized shape (e.g. CAPSULE for Pen, Polygon Hand)
                val keepLabel = if (!prevMark.isOnDeviceProposal && prevMark.label.isNotBlank()) {
                    prevMark.label
                } else {
                    prop.label.ifBlank { prevMark.label }
                }
                val mergedIncoming = prop.copy(
                    id = prevMark.id,
                    stableId = prevMark.stableId,
                    label = keepLabel,
                    type = if (!prevMark.isOnDeviceProposal) prevMark.type else prop.type,
                    shape = if (!prevMark.isOnDeviceProposal && prevMark.type != VisionObjectType.PERSON) {
                        prevMark.shape
                    } else {
                        prop.shape
                    },
                    angleDeg = if (abs(prevMark.angleDeg) > 4f) prevMark.angleDeg else prop.angleDeg,
                    isOnDeviceProposal = prevMark.isOnDeviceProposal
                )
                val smoothed = CameraTransformMath.stabilizeMarkTransition(
                    previous = prevMark,
                    incoming = mergedIncoming,
                    alpha = 0.58f,
                    isStationaryScene = lastSceneStationary
                )
                bestRec.kalmanCx = smoothed.centerXNorm
                bestRec.kalmanCy = smoothed.centerYNorm
                if (lastSceneStationary) {
                    bestRec.kalmanVx = 0f
                    bestRec.kalmanVy = 0f
                }
                bestRec.occludedSinceMs = 0L
                bestRec.consecutivePatchHits++
                bestRec.consecutivePatchMisses = 0
                bestRec.lastConfirmedMs = nowMs
                bestRec.lastModelSyncMs = nowMs
                bestRec.mark = smoothed.copy(
                    trackingState = if (bestRec.consecutivePatchHits >= 2) {
                        TrackingLifecycleState.TRACKING_CONFIRMED
                    } else {
                        TrackingLifecycleState.TRACKING
                    },
                    verificationStatus = if (bestRec.consecutivePatchHits >= 2) {
                        VerificationStatus.VERIFIED
                    } else {
                        VerificationStatus.ESTIMATING
                    },
                    frameId = frameMeta.frameId,
                    timestampNs = frameMeta.timestampNs,
                    occlusionDurationMs = 0L
                )
            } else {
                val newId = ObjectIdentityManager.nextStableId(prop, activeIds)
                activeIds.add(newId)
                val patch = ObjectIdentityManager.extractPatch8x8(
                    yGrid, gridW, gridH,
                    prop.leftNorm, prop.topNorm, prop.rightNorm, prop.bottomNorm
                )
                val newMark = prop.copy(
                    id = newId,
                    stableId = newId,
                    trackingState = TrackingLifecycleState.DETECTED,
                    verificationStatus = VerificationStatus.ESTIMATING,
                    frameId = frameMeta.frameId,
                    timestampNs = frameMeta.timestampNs,
                    isOnDeviceProposal = true
                )
                records[newId] = TrackRecord(
                    mark = newMark,
                    kalmanCx = newMark.centerXNorm,
                    kalmanCy = newMark.centerYNorm,
                    kalmanVx = 0f,
                    kalmanVy = 0f,
                    appearancePatch = patch,
                    lastConfirmedMs = nowMs,
                    lastModelSyncMs = nowMs
                )
            }
        }
        return records.values.map { it.mark }
    }

    private data class PatchSearchResult(
        val centerXNorm: Float,
        val centerYNorm: Float,
        val similarity: Float,
        val zeroSimilarity: Float
    )

    private fun searchLocalPatch(
        yGrid: FloatArray,
        gridW: Int,
        gridH: Int,
        templatePatch: FloatArray,
        predCx: Float,
        predCy: Float,
        boxW: Float,
        boxH: Float,
        searchRadiusCells: Int
    ): PatchSearchResult? {
        if (yGrid.size < gridW * gridH) return null
        val stepX = 1f / gridW.toFloat()
        val stepY = 1f / gridH.toFloat()
        var bestSim = -1f
        var zeroSim = -1f
        var bestCx = predCx
        var bestCy = predCy

        for (dy in -searchRadiusCells..searchRadiusCells) {
            for (dx in -searchRadiusCells..searchRadiusCells) {
                val candCx = (predCx + dx * stepX).coerceIn(boxW * 0.5f, 1f - boxW * 0.5f)
                val candCy = (predCy + dy * stepY).coerceIn(boxH * 0.5f, 1f - boxH * 0.5f)
                val candPatch = ObjectIdentityManager.extractPatch8x8(
                    yGrid = yGrid,
                    gridW = gridW,
                    gridH = gridH,
                    leftNorm = candCx - boxW * 0.5f,
                    topNorm = candCy - boxH * 0.5f,
                    rightNorm = candCx + boxW * 0.5f,
                    bottomNorm = candCy + boxH * 0.5f
                ) ?: continue
                val sim = ObjectIdentityManager.patchSimilarity(templatePatch, candPatch)
                if (dx == 0 && dy == 0) {
                    zeroSim = sim
                }
                if (sim > bestSim) {
                    bestSim = sim
                    bestCx = candCx
                    bestCy = candCy
                }
            }
        }
        return if (bestSim >= 0f) {
            PatchSearchResult(
                centerXNorm = bestCx,
                centerYNorm = bestCy,
                similarity = bestSim,
                zeroSimilarity = if (zeroSim >= 0f) zeroSim else bestSim
            )
        } else null
    }

    /**
     * Refines capsule orientation using gradient tensor eigen-axis inside the object's YUV window
     * when local contrast edges are strong, keeping adjustments bounded to avoid erratic jumps.
     */
    private fun refineElongatedAngleDeg(
        yGrid: FloatArray,
        gridW: Int,
        gridH: Int,
        leftNorm: Float,
        topNorm: Float,
        rightNorm: Float,
        bottomNorm: Float,
        currentAngleDeg: Float
    ): Float {
        if (yGrid.size < gridW * gridH) return currentAngleDeg
        val x0 = (min(leftNorm, rightNorm) * (gridW - 1)).toInt().coerceIn(1, gridW - 2)
        val x1 = (max(leftNorm, rightNorm) * (gridW - 1)).toInt().coerceIn(x0, gridW - 2)
        val y0 = (min(topNorm, bottomNorm) * (gridH - 1)).toInt().coerceIn(1, gridH - 2)
        val y1 = (max(topNorm, bottomNorm) * (gridH - 1)).toInt().coerceIn(y0, gridH - 2)
        if ((x1 - x0) < 2 && (y1 - y0) < 2) return currentAngleDeg

        var sxx = 0f
        var syy = 0f
        var sxy = 0f
        for (y in y0..y1) {
            val row = y * gridW
            val rowPrev = (y - 1) * gridW
            val rowNext = (y + 1) * gridW
            for (x in x0..x1) {
                val gx = yGrid[row + (x + 1)] - yGrid[row + (x - 1)]
                val gy = yGrid[rowNext + x] - yGrid[rowPrev + x]
                // Tangent perpendicular to gradient points along the elongated axis
                val tx = -gy
                val ty = gx
                sxx += tx * tx
                syy += ty * ty
                sxy += tx * ty
            }
        }
        val energy = sxx + syy
        if (energy < 0.04f) return currentAngleDeg
        val coherence = hypot(sxx - syy, 2f * sxy) / energy.coerceAtLeast(1e-5f)
        if (coherence < 0.42f) return currentAngleDeg

        val rawDeg = Math.toDegrees(0.5 * atan2(2.0 * sxy, (sxx - syy).toDouble())).toFloat()
        // Resolve 180-deg ambiguity cleanly near currentAngleDeg
        var delta = (rawDeg - currentAngleDeg) % 180f
        if (delta > 90f) delta -= 180f
        if (delta < -90f) delta += 180f
        return if (abs(currentAngleDeg) < 0.5f) {
            rawDeg.coerceIn(-180f, 180f)
        } else {
            val clampedDelta = delta.coerceIn(-8f, 8f)
            (currentAngleDeg + clampedDelta * 0.35f).coerceIn(-180f, 180f)
        }
    }

    private fun blendPatches(oldPatch: FloatArray, newPatch: FloatArray, alpha: Float): FloatArray {
        val out = FloatArray(ObjectIdentityManager.PATCH_LEN)
        var normSq = 0f
        val k = alpha.coerceIn(0f, 1f)
        for (i in 0 until ObjectIdentityManager.PATCH_LEN) {
            val v = oldPatch[i] * (1f - k) + newPatch[i] * k
            out[i] = v
            normSq += v * v
        }
        val norm = sqrt(normSq)
        if (norm > 1e-4f) {
            for (i in 0 until ObjectIdentityManager.PATCH_LEN) out[i] /= norm
        }
        return out
    }
}
