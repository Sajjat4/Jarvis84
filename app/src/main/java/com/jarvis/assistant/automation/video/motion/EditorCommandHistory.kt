package com.jarvis.assistant.automation.video.motion

import com.google.gson.Gson
import java.util.UUID

/**
 * Non-destructive Timeline Editing & Undo/Redo Snapshot History Manager.
 * Guarantees zero-gap contiguous scenes and full state restoration across edits.
 */
class EditorCommandHistory(
    private val maxHistory: Int = 30
) {
    private data class Snapshot(val label: String, val json: String)

    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()
    fun peekUndoLabel(): String? = undoStack.lastOrNull()?.label
    fun peekRedoLabel(): String? = redoStack.lastOrNull()?.label

    fun clear() {
        undoStack.clear()
        redoStack.clear()
    }

    fun pushSnapshot(bundle: MotionProjectBundle, actionLabel: String) {
        val serialized = gson.toJson(bundle)
        if (undoStack.lastOrNull()?.json == serialized) return
        undoStack.addLast(Snapshot(actionLabel, serialized))
        while (undoStack.size > maxHistory) {
            undoStack.removeFirst()
        }
        redoStack.clear()
    }

    fun undo(current: MotionProjectBundle): Pair<MotionProjectBundle, String>? {
        val prev = undoStack.removeLastOrNull() ?: return null
        redoStack.addLast(Snapshot(prev.label, gson.toJson(current)))
        val restored = gson.fromJson(prev.json, MotionProjectBundle::class.java)
        return restored to prev.label
    }

    fun redo(current: MotionProjectBundle): Pair<MotionProjectBundle, String>? {
        val next = redoStack.removeLastOrNull() ?: return null
        undoStack.addLast(Snapshot(next.label, gson.toJson(current)))
        val restored = gson.fromJson(next.json, MotionProjectBundle::class.java)
        return restored to next.label
    }

    companion object {
        fun recalculateTimeline(bundle: MotionProjectBundle) {
            var cursorMs = 0L
            bundle.scenes.forEachIndexed { idx, scene ->
                val dur = scene.durationMs.coerceAtLeast(1000L)
                val updatedLayers = scene.layers.map { layer ->
                    val startOff = layer.startOffsetMs.coerceIn(0L, (dur - 200L).coerceAtLeast(0L))
                    val endOff = layer.endOffsetMs.coerceIn(startOff + 200L, dur)
                    layer.copy(startOffsetMs = startOff, endOffsetMs = endOff)
                }.toMutableList()
                bundle.scenes[idx] = scene.copy(
                    sceneIndex = idx,
                    startMs = cursorMs,
                    endMs = cursorMs + dur,
                    durationMs = dur,
                    layers = updatedLayers,
                    isRendered = false
                )
                cursorMs += dur
            }
            bundle.metadata.targetDurationSec = (cursorMs / 1000L).toInt().coerceAtLeast(1)
            bundle.metadata.updatedAtMs = System.currentTimeMillis()
        }

        fun splitSceneAtMs(bundle: MotionProjectBundle, timelineMs: Long): StoryboardScene? {
            val targetIdx = bundle.scenes.indexOfFirst { timelineMs >= it.startMs && timelineMs < it.endMs }
            if (targetIdx < 0) return null
            val scene = bundle.scenes[targetIdx]
            val localSplitMs = timelineMs - scene.startMs
            if (localSplitMs < 1000L || (scene.durationMs - localSplitMs) < 1000L) {
                return null
            }

            val firstDur = localSplitMs
            val secondDur = scene.durationMs - localSplitMs
            val firstLayers = scene.layers.map { l ->
                l.copy(
                    startOffsetMs = l.startOffsetMs.coerceIn(0L, (firstDur - 200L).coerceAtLeast(0L)),
                    endOffsetMs = l.endOffsetMs.coerceIn(200L, firstDur)
                )
            }.toMutableList()

            val secondLayers = scene.layers.map { l ->
                l.copy(
                    layerId = "${l.layerId}_sp_${UUID.randomUUID().toString().take(4)}",
                    startOffsetMs = 0L,
                    endOffsetMs = secondDur
                )
            }.toMutableList()

            val firstHalf = scene.copy(
                durationMs = firstDur,
                endMs = scene.startMs + firstDur,
                layers = firstLayers,
                sourceVideoEndMs = if (scene.useSourceVideoBackground && scene.sourceVideoEndMs > scene.sourceVideoStartMs) {
                    scene.sourceVideoStartMs + firstDur
                } else scene.sourceVideoEndMs,
                isRendered = false
            )
            val secondHalf = scene.copy(
                sceneId = "${scene.sceneId}_b_${UUID.randomUUID().toString().take(3)}",
                title = "${scene.title} (Part 2)",
                startMs = scene.startMs + firstDur,
                durationMs = secondDur,
                endMs = scene.startMs + firstDur + secondDur,
                layers = secondLayers,
                sourceVideoStartMs = if (scene.useSourceVideoBackground) scene.sourceVideoStartMs + firstDur else scene.sourceVideoStartMs,
                isRendered = false
            )

            bundle.scenes[targetIdx] = firstHalf
            bundle.scenes.add(targetIdx + 1, secondHalf)
            recalculateTimeline(bundle)
            return secondHalf
        }

        fun duplicateScene(bundle: MotionProjectBundle, sceneId: String): StoryboardScene? {
            val idx = bundle.scenes.indexOfFirst { it.sceneId == sceneId }
            if (idx < 0) return null
            val src = bundle.scenes[idx]
            val newId = "scene_${UUID.randomUUID().toString().take(6)}"
            val copy = src.copy(
                sceneId = newId,
                title = "${src.title} (Copy)",
                layers = src.layers.map {
                    it.copy(
                        layerId = "${it.layerId}_c_${UUID.randomUUID().toString().take(3)}",
                        keyframes = it.keyframes.toMutableList(),
                        vfxPresetIds = it.vfxPresetIds.toMutableList()
                    )
                }.toMutableList(),
                secondaryMediaPaths = src.secondaryMediaPaths.toMutableList(),
                vfxPresetIds = src.vfxPresetIds.toMutableList(),
                isRendered = false
            )
            bundle.scenes.add(idx + 1, copy)
            recalculateTimeline(bundle)
            return copy
        }

        fun deleteScene(bundle: MotionProjectBundle, sceneId: String): Boolean {
            if (bundle.scenes.size <= 1) return false
            val removed = bundle.scenes.removeAll { it.sceneId == sceneId }
            if (removed) recalculateTimeline(bundle)
            return removed
        }

        fun trimScene(bundle: MotionProjectBundle, sceneId: String, newDurationMs: Long): Boolean {
            val idx = bundle.scenes.indexOfFirst { it.sceneId == sceneId }
            if (idx < 0) return false
            val clamped = newDurationMs.coerceIn(1500L, 60_000L)
            bundle.scenes[idx] = bundle.scenes[idx].copy(durationMs = clamped)
            recalculateTimeline(bundle)
            return true
        }

        fun duplicateLayer(scene: StoryboardScene, layerId: String): TimelineLayer? {
            val idx = scene.layers.indexOfFirst { it.layerId == layerId }
            if (idx < 0) return null
            val src = scene.layers[idx]
            val copy = src.copy(
                layerId = "${src.layerId}_dup_${UUID.randomUUID().toString().take(3)}",
                name = "${src.name} Copy",
                offsetX = (src.offsetX + 0.04f).coerceIn(-0.6f, 0.6f),
                offsetY = (src.offsetY + 0.04f).coerceIn(-0.6f, 0.6f),
                zIndex = (scene.layers.maxOfOrNull { it.zIndex } ?: src.zIndex) + 1,
                keyframes = src.keyframes.toMutableList(),
                vfxPresetIds = src.vfxPresetIds.toMutableList()
            )
            scene.layers.add(copy)
            scene.isRendered = false
            return copy
        }

        fun deleteLayer(scene: StoryboardScene, layerId: String): Boolean {
            if (scene.layers.size <= 1) return false
            val removed = scene.layers.removeAll { it.layerId == layerId }
            if (removed) scene.isRendered = false
            return removed
        }

        fun moveLayerToTrack(scene: StoryboardScene, layerId: String, trackType: TimelineTrackType): Boolean {
            val idx = scene.layers.indexOfFirst { it.layerId == layerId }
            if (idx < 0) return false
            val current = scene.layers[idx]
            val newZ = when (trackType) {
                TimelineTrackType.MAIN_VIDEO -> 0
                TimelineTrackType.SECONDARY_VIDEO -> 1
                TimelineTrackType.IMAGES -> 2
                TimelineTrackType.GRAPHICS -> 3
                TimelineTrackType.TEXT -> 5
                TimelineTrackType.VISUAL_EFFECTS -> 6
                TimelineTrackType.TRANSITIONS -> 7
                else -> current.zIndex
            }
            scene.layers[idx] = current.copy(trackType = trackType, zIndex = newZ)
            scene.isRendered = false
            return true
        }

        fun ensureTracksInitialized(bundle: MotionProjectBundle) {
            if (bundle.tracks.size < TimelineTrackType.entries.size) {
                val existing = bundle.tracks.associateBy { it.trackType }
                bundle.tracks = TimelineTrackType.entries.map { type ->
                    existing[type] ?: TimelineTrack(trackId = "trk_${type.name.lowercase()}", trackType = type)
                }.toMutableList()
            }
        }

        fun toggleTrackMute(bundle: MotionProjectBundle, trackType: TimelineTrackType): Boolean {
            ensureTracksInitialized(bundle)
            val trk = bundle.tracks.firstOrNull { it.trackType == trackType } ?: return false
            trk.muted = !trk.muted
            return trk.muted
        }

        fun toggleTrackVisible(bundle: MotionProjectBundle, trackType: TimelineTrackType): Boolean {
            ensureTracksInitialized(bundle)
            val trk = bundle.tracks.firstOrNull { it.trackType == trackType } ?: return true
            trk.visible = !trk.visible
            return trk.visible
        }

        fun toggleTrackLocked(bundle: MotionProjectBundle, trackType: TimelineTrackType): Boolean {
            ensureTracksInitialized(bundle)
            val trk = bundle.tracks.firstOrNull { it.trackType == trackType } ?: return false
            trk.locked = !trk.locked
            return trk.locked
        }

        fun addMarker(bundle: MotionProjectBundle, timeMs: Long, label: String): TimelineMarker {
            val marker = TimelineMarker(
                markerId = "mrk_${UUID.randomUUID().toString().take(5)}",
                timeMs = timeMs.coerceAtLeast(0L),
                label = label.ifBlank { "Marker ${bundle.markers.size + 1}" }
            )
            bundle.markers.add(marker)
            bundle.markers.sortBy { it.timeMs }
            return marker
        }

        fun removeMarker(bundle: MotionProjectBundle, markerId: String): Boolean {
            return bundle.markers.removeAll { it.markerId == markerId }
        }
    }
}
