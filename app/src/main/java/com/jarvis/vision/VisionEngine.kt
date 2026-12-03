package com.jarvis.vision

import androidx.camera.core.ImageProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class DrawTarget(
    val id: Int, val num: Int,
    val shape: HlShape, val outline: List<Pt>,
    val cx: Float, val cy: Float, val w: Float, val h: Float,
    val alive: Boolean
)

private class Track(
    val id: Int, val num: Int, val label: String,
    var shape: HlShape, var outline: List<Pt>, val tracker: PatchTracker
) {
    var cx = 0f; var cy = 0f; var w = 0f; var h = 0f
    var sx = 0f; var sy = 0f; var sw = 0f; var sh = 0f
    var fx = OneEuro(1f, 25f)
    var fy = OneEuro(1f, 25f)
    var fw = OneEuro(0.6f, 0f)
    var fh = OneEuro(0.6f, 0f)
    var bad = 0
    var lost = false
    var lostAt = 0L
}

private class Pending(val snap: Gray, val token: Int) {
    val frames = ArrayList<Gray>()
}

class VisionEngine(
    private val scope: CoroutineScope,
    private val apiKeys: () -> List<String>,
    private val modelName: () -> String
) {
    val exec: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile var targets: List<DrawTarget> = emptyList()
    @Volatile var aspect = 0.75f
    @Volatile var mirrorX = false
    @Volatile private var wantQuery: String? = null

    private val tracks = ArrayList<Track>()
    private var pending: Pending? = null
    private var tokenSeq = 0
    private var nextId = 1
    private var lastQuery = ""
    private var lastLocateNs = 0L

    fun requestLocate(query: String) { wantQuery = query }

    fun clear() {
        wantQuery = null
        exec.execute { tracks.clear(); pending = null; targets = emptyList() }
    }

    fun shutdown() { exec.shutdown() }

    fun analyze(img: ImageProxy) {
        try {
            val now = System.nanoTime()
            val g = img.toGray()
            aspect = g.w.toFloat() / g.h
            val q = wantQuery
            val p = pending
            if (q != null && p == null) {
                wantQuery = null
                lastQuery = q
                lastLocateNs = now
                val jpeg = img.toJpeg()
                val np = Pending(g, ++tokenSeq)
                pending = np
                val token = np.token
                scope.launch {
                    val dets = GeminiLocator.locate(jpeg, q, apiKeys(), modelName())
                    exec.execute { onDetections(token, dets) }
                }
            } else if (p != null && p.frames.size < 90) {
                p.frames.add(g)
            }
            step(g, now)
        } finally {
            img.close()
        }
    }

    private fun step(g: Gray, nowNs: Long) {
        val ts = nowNs / 1e9
        var newlyLost = false
        for (t in tracks) {
            if (t.lost) continue
            val r = t.tracker.update(g)
            if (r == null || r.score > 38f) {
                if (++t.bad > 8) { t.lost = true; t.lostAt = nowNs; newlyLost = true }
            } else {
                t.bad = 0
                t.cx = r.x / g.w
                t.cy = r.y / g.h
            }
            t.sx = t.fx.filter(t.cx, ts)
            t.sy = t.fy.filter(t.cy, ts)
            t.sw = t.fw.filter(t.w, ts)
            t.sh = t.fh.filter(t.h, ts)
        }
        tracks.removeAll { it.lost && nowNs - it.lostAt > 1_000_000_000L }
        if (newlyLost && pending == null && wantQuery == null &&
            lastQuery.isNotBlank() && nowNs - lastLocateNs > 1_500_000_000L
        ) wantQuery = lastQuery
        publish()
    }

    private fun onDetections(token: Int, dets: List<Det>) {
        val p = pending?.takeIf { it.token == token } ?: return
        pending = null
        val snap = p.snap
        val old = tracks.toList()
        val fresh = ArrayList<Track>()
        dets.take(6).forEachIndexed { i, d ->
            val tr = PatchTracker()
            tr.init(snap, d.cx * snap.w, d.cy * snap.h, d.w * snap.w, d.h * snap.h)
            var rx = d.cx * snap.w
            var ry = d.cy * snap.h
            for (f in p.frames) {
                val r = tr.update(f)
                if (r != null) { rx = r.x; ry = r.y }
            }
            val prev = old.firstOrNull { o -> o.label.equals(d.label, true) && fresh.none { it.id == o.id } }
            val t = Track(prev?.id ?: nextId++, i + 1, d.label, d.shape, d.outline, tr)
            if (prev != null) { t.fx = prev.fx; t.fy = prev.fy; t.fw = prev.fw; t.fh = prev.fh }
            t.cx = rx / snap.w
            t.cy = ry / snap.h
            t.w = d.w
            t.h = d.h
            t.sx = prev?.sx ?: t.cx
            t.sy = prev?.sy ?: t.cy
            t.sw = prev?.sw ?: t.w
            t.sh = prev?.sh ?: t.h
            fresh.add(t)
        }
        tracks.clear()
        tracks.addAll(fresh)
        publish()
    }

    private fun publish() {
        targets = tracks.map {
            DrawTarget(it.id, it.num, it.shape, it.outline, it.sx, it.sy, it.sw, it.sh, !it.lost)
        }
    }
}
