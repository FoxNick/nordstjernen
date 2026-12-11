/* Nordstjernen — tile client: parses the engine's layer/tile descriptor,
 * caches tile bitmaps and composites the page out of cached tiles. */

package org.nordstjernen.WebBrowser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The Android side of the engine's tile protocol (src/renderer_tiles.c, the
 * same one the GTK compositor drives): each render request reports which tile
 * rows, viewport layers and video frames it already holds, and the engine
 * paints only what is missing or changed into the shared framebuffer. Draw
 * composites the cached bitmaps, so scrolling only rasterizes the newly
 * exposed rows. Bitmaps are never recycled here: the published snapshot may
 * still be drawing on the UI thread while the render thread replaces entries,
 * and on modern Android bitmap memory is GC-managed.
 */
class TileRenderer {

    companion object {
        const val TILE_H = 256
        private const val TAG = "nordstjernen"
        private const val MAX_CACHE_BYTES = 48L * 1024 * 1024
        private const val MAX_VP_LAYERS = 4096
        private const val LAYER_KIND_STICKY = 2
    }

    class Part(val layer: Int, val x: Int, val y: Int, val bmp: Bitmap)

    class Tile(val index: Long, var gen: Int, val parts: ArrayList<Part>)

    class ViewLayer(
        val kind: Int,
        val origin: Int,
        val x: Int,
        val y: Int,
        val xOffset: Double,
        val hasTop: Boolean,
        val topStart: Double,
        val topCap: Double,
        val hasBottom: Boolean,
        val bottomStart: Double,
        val bottomCap: Double,
        val bmp: Bitmap?,
    )

    class VideoFrame(val serial: Long, val deadlineUs: Long, val bmp: Bitmap?)

    class Video(
        val id: Long,
        val x: Double,
        val y: Double,
        val w: Double,
        val h: Double,
        val slot: Int,
        val frames: ArrayList<VideoFrame>,
        var shown: Long,
    )

    class Snapshot(
        val nVp: Int,
        val tileH: Int,
        val scale: Double,
        val sx: Long,
        val canvasColor: Int,
        val vp: List<ViewLayer>,
        val tiles: Map<Long, List<Part>>,
        val videos: List<Video>,
        val fallback: Bitmap?,
    )

    class Outcome(
        val ok: Boolean,
        val animating: Boolean,
        val wakeMs: Int,
        val pageWidth: Int,
        val pageHeight: Int,
        val wantScrollX: Int,
        val wantScrollY: Int,
        val needsFill: Boolean,
    )

    private var gen = -1
    private var width = 0
    private var scale = 1.0
    private var sx = 0L
    private var nVp = 0
    private var active = false
    private var canvasColor = Color.WHITE

    private val tiles = LinkedHashMap<Long, Tile>()
    private val vp = ArrayList<ViewLayer>()
    private val videos = LinkedHashMap<Long, Video>()
    private var cacheBytes = 0L
    private var fallback: Bitmap? = null
    private var diagFrames = 0L

    @Volatile private var snapshot: Snapshot? = null
    @Volatile private var wantsFill = false

    fun reset() {
        snapshot = null
        synchronized(this) {
            tiles.clear()
            cacheBytes = 0
            vp.clear()
            videos.clear()
            fallback = null
            gen = -1
            width = 0
            scale = 1.0
            sx = 0
            nVp = 0
            active = false
            canvasColor = Color.WHITE
        }
        wantsFill = false
    }

    private fun <T> locked(block: () -> T): T = synchronized(this) { block() }

    fun render(
        handle: Long,
        viewW: Int,
        viewH: Int,
        scrollXcss: Int,
        scrollYcss: Int,
        eff: Double,
        pageHeightCss: Int,
        caret: Boolean,
        scrollDir: Int,
    ): Outcome? {
        val vhCss = max(1.0, viewH / eff)
        val ahead = vhCss * 1.5
        val behind = vhCss * 0.5
        val y0 = max(scrollYcss - (if (scrollDir < 0) ahead else behind), 0.0)
        val y1 = scrollYcss + vhCss + (if (scrollDir < 0) behind else ahead)
        val lastTile = lastTileIndex(pageHeightCss, eff)
        val k0w = tileOf(y0, eff).coerceAtLeast(0)
        val k1w = tileOf(y1, eff).coerceAtMost(lastTile)

        var have = ""
        var hold = ""
        var vheld = ""
        locked {
            for (k in k0w..k1w) {
                val t = tiles[k] ?: continue
                hold = appendKey(hold, k)
                if (t.gen == gen) have = appendKey(have, k)
            }
            videos.values.forEach { v ->
                v.frames.forEach { f ->
                    if (f.bmp != null) vheld = appendKey(vheld, f.serial)
                }
            }
        }
        val vpHeld = locked { if (active && vp.size == nVp) nVp else -1 }
        val fill = wantsFill
        wantsFill = false
        if (++diagFrames % 10L == 0L) {
            NativeBrowser.nativeDiagStats(handle)?.let {
                RenderLog.i(TAG, "diag $it")
            }
        }

        val frame = NativeBrowser.renderTiles(
            handle, viewW, viewH, scrollXcss, scrollYcss, eff, caret,
            TILE_H, y0.toInt(), y1.toInt().coerceAtLeast(y0.toInt()),
            gen, vpHeld, fill, have.ifEmpty { null }, hold.ifEmpty { null },
            vheld.ifEmpty { null })

        if (frame == null || !frame.ok) return null
        if (frame.unchanged) return outcomeOf(frame, false)

        val desc = frame.desc
        if (desc == null) {
            if (!publishFallback(handle, viewW, viewH, frame.stride)) return null
            return outcomeOf(frame, false)
        }

        val update = parseDesc(desc, handle, vpHeld) ?: return outcomeOf(frame, false)
        val applied = locked { apply(update) }
        if (!applied) return outcomeOf(frame, false)
        val needsFill = locked {
            evict(scrollYcss.toDouble(), vhCss, eff, lastTile)
            missingVisible(scrollYcss.toDouble(), vhCss, eff, lastTile)
        }
        if (needsFill) wantsFill = true
        return outcomeOf(frame, needsFill)
    }

    private fun outcomeOf(frame: NativeBrowser.TileFrame, needsFill: Boolean) = Outcome(
        ok = true,
        animating = frame.animating,
        wakeMs = frame.wakeMs,
        pageWidth = frame.pageWidth,
        pageHeight = frame.pageHeight,
        wantScrollX = frame.scrollX,
        wantScrollY = frame.scrollY,
        needsFill = needsFill,
    )

    private fun publishFallback(handle: Long, viewW: Int, viewH: Int, stride: Int): Boolean {
        if (viewW <= 0 || viewH <= 0 || stride <= 0) return false
        val fbW = viewW.coerceAtMost(stride / 4)
        val bmp = locked { fallback?.takeIf { it.width == fbW && it.height == viewH } }
            ?: Bitmap.createBitmap(fbW, viewH, Bitmap.Config.ARGB_8888)
        if (!NativeBrowser.nativeTileCopy(handle, 0, stride, fbW, viewH, bmp)) return false
        RenderLog.i(TAG, "linear fallback published ${fbW}x$viewH stride=$stride")
        locked {
            fallback = bmp
            publishLocked()
        }
        return true
    }

    private fun apply(update: Update): Boolean {
        if (!update.valid) return false
        if (update.fresh) {
            val sameGeometry = active && width == update.width &&
                scale == update.scale && sx == update.sx && nVp == update.nVp
            if (!sameGeometry) {
                tiles.clear()
                cacheBytes = 0
            }
            val newVp = ArrayList<ViewLayer>(update.vp.size)
            update.vp.forEachIndexed { j, l ->
                val bmp = if (l.at >= 0) {
                    copyBitmap(update.handle, l.at, l.w, l.h)
                } else {
                    if (sameGeometry && update.vpHeldSent == update.nVp)
                        vp.getOrNull(j)?.bmp else null
                }
                if (dumpEnabled && bmp != null && dumpRounds < 12) {
                    try {
                        val dir = java.io.File(
                            "${NativeBrowser.dataDir}/files/tiledump")
                        if (!dir.isDirectory) dir.mkdirs()
                        bmp.compress(Bitmap.CompressFormat.PNG, 100,
                            java.io.File(dir, "vp-${update.gen}-$j.png")
                                .outputStream())
                    } catch (_: Exception) { }
                }
                newVp.add(ViewLayer(l.kind, l.origin, l.x, l.y, l.xOffset,
                    l.hasTop, l.topStart, l.topCap, l.hasBottom, l.bottomStart,
                    l.bottomCap, bmp))
            }
            vp.clear()
            vp.addAll(newVp)
            active = true
        } else if (!active || update.gen != gen) {
            return false
        }
        gen = update.gen
        width = update.width
        scale = update.scale
        sx = update.sx
        nVp = update.nVp
        canvasColor = update.canvasColor
        fallback = null

        update.keeps.forEach { k -> tiles[k]?.let { it.gen = gen } }
        update.tileLines.forEach { line ->
            val entry = tiles[line.k] ?: Tile(line.k, gen, ArrayList())
                .also { tiles[line.k] = it }
            val parts = ArrayList<Part>(line.parts.size)
            var added = 0L
            line.parts.forEach { p ->
                val bmp = copyBitmap(update.handle, p.at, p.w, p.h)
                if (bmp != null) {
                    parts.add(Part(p.layer, p.x, p.y, bmp))
                    added += bmp.byteCount.toLong()
                }
            }
            entry.parts.forEach { cacheBytes -= it.bmp.byteCount.toLong() }
            entry.parts.clear()
            entry.parts.addAll(parts)
            entry.gen = gen
            cacheBytes += added
        }
        if (dumpEnabled) dumpClientTiles(update, gen)
        adoptVideos(update)
        trimCache()
        publishLocked()
        return true
    }

    private fun copyBitmap(handle: Long, at: Long, w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (NativeBrowser.nativeTileCopy(handle, at, w * 4, w, h, bmp)) return bmp
        return null
    }

    private var dumpRounds = 0
    private val dumpEnabled: Boolean
        get() = dumpRounds < 12 && NativeBrowser.dataDir.isNotEmpty()

    private fun dumpClientTiles(update: Update, gen: Int) {
        if (update.fresh && dumpRounds >= 0) dumpRounds++
        if (dumpRounds > 12) return
        val dir = java.io.File("${NativeBrowser.dataDir}/files/tiledump")
        if (!dir.isDirectory) dir.mkdirs()
        tiles.forEach { (k, entry) ->
            val bmp = entry.parts.firstOrNull()?.bmp ?: return@forEach
            if (entry.gen != gen) return@forEach
            try {
                val f = java.io.File(dir, "c-$gen-$k.png")
                bmp.compress(Bitmap.CompressFormat.PNG, 100, f.outputStream())
            } catch (_: Exception) { }
        }
        val export = NativeBrowser.exportDir
        if (export.isNotEmpty()) {
            try {
                val out = java.io.File("$export/tiledump")
                if (!out.isDirectory) out.mkdirs()
                dir.listFiles()?.forEach { f ->
                    val dst = java.io.File(out, f.name)
                    if (!dst.exists()) f.copyTo(dst, overwrite = false)
                }
            } catch (_: Exception) { }
        }
    }

    private fun adoptVideos(update: Update) {
        val nowUs = SystemClock.elapsedRealtimeNanos() / 1000
        val newVideos = LinkedHashMap<Long, Video>()
        update.videos.forEach { v ->
            val old = videos[v.id]
            val frames = ArrayList<VideoFrame>(v.frames.size)
            v.frames.forEach { f ->
                val bmp = if (f.at >= 0) {
                    copyBitmap(update.handle, f.at, f.w, f.h)
                } else {
                    old?.frames?.firstOrNull { it.serial == f.serial }?.bmp
                }
                frames.add(VideoFrame(f.serial, f.deadlineUs, bmp))
            }
            val video = Video(v.id, v.x, v.y, v.w, v.h, v.slot, frames,
                old?.shown ?: 0)
            if (frames.none { it.serial == video.shown && it.bmp != null }) {
                video.shown = dueFrame(frames, nowUs)
            }
            newVideos[v.id] = video
        }
        videos.clear()
        videos.putAll(newVideos)
    }

    private fun dueFrame(frames: List<VideoFrame>, nowUs: Long): Long {
        var due = 0L
        for (f in frames) {
            if (f.bmp == null) continue
            if (due == 0L || f.deadlineUs <= nowUs) due = f.serial
            if (f.deadlineUs > nowUs) break
        }
        return due
    }

    private fun trimCache() {
        if (cacheBytes <= MAX_CACHE_BYTES) return
        val it = tiles.entries.iterator()
        while (it.hasNext() && cacheBytes > MAX_CACHE_BYTES) {
            val entry = it.next()
            entry.value.parts.forEach { cacheBytes -= it.bmp.byteCount.toLong() }
            it.remove()
        }
    }

    private fun evict(scrollYcss: Double, vhCss: Double, eff: Double, lastTile: Long) {
        val k0 = tileOf(scrollYcss - vhCss * 1.5, eff).coerceAtLeast(0)
        val k1 = tileOf(scrollYcss + vhCss * 2.5, eff).coerceAtMost(lastTile)
        val it = tiles.entries.iterator()
        while (it.hasNext()) {
            val k = it.next().key
            if (k < k0 || k > k1) {
                tiles[k]?.parts?.forEach { cacheBytes -= it.bmp.byteCount.toLong() }
                it.remove()
            }
        }
    }

    private fun missingVisible(
        scrollYcss: Double,
        vhCss: Double,
        eff: Double,
        lastTile: Long,
    ): Boolean {
        val v0 = tileOf(scrollYcss, eff).coerceAtLeast(0)
        val v1 = tileOf(scrollYcss + vhCss, eff).coerceAtMost(lastTile)
        for (k in v0..v1) {
            val t = tiles[k] ?: return true
            if (t.gen != gen) return true
        }
        return false
    }

    private fun publishLocked() {
        val tilesSnapshot = HashMap<Long, List<Part>>(tiles.size)
        tiles.forEach { (k, t) -> tilesSnapshot[k] = ArrayList(t.parts) }
        snapshot = Snapshot(
            nVp = nVp,
            tileH = TILE_H,
            scale = scale,
            sx = sx,
            canvasColor = canvasColor,
            vp = ArrayList(vp),
            tiles = tilesSnapshot,
            videos = videos.values.toList(),
            fallback = fallback,
        )
        RenderLog.i(TAG, "publish gen=$gen fresh-tiles=${tilesSnapshot.size} nVp=$nVp " +
            "vpTex=${vp.count { it.bmp != null }} videos=${videos.size} " +
            "fallback=${fallback != null} bytes=${cacheBytes / 1024}KB")
    }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun draw(
        canvas: Canvas,
        scrollXpx: Int,
        scrollYpx: Int,
        eff: Double,
        viewH: Int,
        scrollXcss: Double,
        scrollYcss: Double,
    ) {
        val st = snapshot ?: return
        st.fallback?.let {
            canvas.drawBitmap(it, 0f, 0f, null)
            return
        }
        canvas.drawColor(st.canvasColor)
        val oy = scrollYpx.toDouble()
        val ox = scrollXpx - st.sx * eff
        if (viewH <= 0) return
        val k0 = floor(oy / st.tileH).toLong().coerceAtLeast(0)
        val k1 = floor((oy + viewH - 1) / st.tileH).toLong()
        for (layer in 0..st.nVp) {
            if (layer > 0 && layer <= st.vp.size) {
                drawViewLayer(canvas, st.vp[layer - 1], st, ox, oy, scrollYcss,
                    paint)
            }
            st.videos.forEach { v ->
                if (min(v.slot, st.nVp) != layer) return@forEach
                val bmp = v.frames.firstOrNull { it.serial == v.shown && it.bmp != null }
                    ?.bmp ?: v.frames.lastOrNull { it.bmp != null }?.bmp
                    ?: return@forEach
                val left = (v.x - ox).toFloat()
                val top = (v.y - oy).toFloat()
                canvas.drawBitmap(bmp, null,
                    RectF(left, top, left + v.w.toFloat(), top + v.h.toFloat()),
                    paint)
            }
            for (k in k0..k1) {
                val parts = st.tiles[k] ?: continue
                parts.forEach { p ->
                    if (p.layer != layer) return@forEach
                    canvas.drawBitmap(p.bmp, (p.x - ox).toFloat(),
                        (k * st.tileH + p.y - oy).toFloat(), null)
                }
            }
        }
    }

    private fun drawViewLayer(
        canvas: Canvas,
        l: ViewLayer,
        st: Snapshot,
        ox: Double,
        oy: Double,
        scrollYcss: Double,
        paint: Paint,
    ) {
        val bmp = l.bmp ?: return
        if (l.kind != LAYER_KIND_STICKY) {
            canvas.drawBitmap(bmp, l.x.toFloat(), (l.origin + l.y).toFloat(),
                paint)
            return
        }
        var dy = 0.0
        if (l.hasTop && scrollYcss > l.topStart)
            dy = min(scrollYcss - l.topStart, l.topCap)
        if (l.hasBottom && dy == 0.0 && scrollYcss < l.bottomStart)
            dy = max(scrollYcss - l.bottomStart, l.bottomCap)
        val dyPx = (dy * st.scale).toInt().toDouble()
        val dxPx = (l.xOffset * st.scale).toInt().toDouble()
        canvas.drawBitmap(bmp, (l.x + dxPx - ox).toFloat(),
            (l.origin + l.y + dyPx - oy).toFloat(), paint)
    }

    private fun tileOf(yCss: Double, eff: Double): Long =
        floor(yCss * eff / TILE_H).toLong()

    private fun lastTileIndex(pageHeightCss: Int, eff: Double): Long =
        max(floor(pageHeightCss * eff / TILE_H) - 1.0, 0.0).toLong()

    private fun appendKey(out: String, key: Long): String =
        if (out.isEmpty()) key.toString() else "$out,$key"

    private class TileLinePart(
        val layer: Int, val x: Int, val y: Int, val w: Int, val h: Int,
        val at: Long,
    )

    private class TileLine(val k: Long, val parts: ArrayList<TileLinePart>)

    private class VpLine(
        val kind: Int, val origin: Int, val x: Int, val y: Int, val w: Int,
        val h: Int, val at: Long, val xOffset: Double, val hasTop: Boolean,
        val topStart: Double, val topCap: Double, val hasBottom: Boolean,
        val bottomStart: Double, val bottomCap: Double,
    )

    private class VideoLineParsed(
        val id: Long,
        val x: Double,
        val y: Double,
        val w: Double,
        val h: Double,
        val slot: Int,
        val frames: ArrayList<VfLine>,
    )

    private class VfLine(
        val serial: Long, val deadlineUs: Long, val w: Int, val h: Int,
        val at: Long,
    )

    private class Update(
        val handle: Long,
        val valid: Boolean,
        val fresh: Boolean,
        val gen: Int,
        val width: Int,
        val scale: Double,
        val sx: Long,
        val nVp: Int,
        val canvasColor: Int,
        val vp: List<VpLine>,
        val tileLines: List<TileLine>,
        val keeps: List<Long>,
        val videos: List<VideoLineParsed>,
        val videosListed: Boolean,
        val vpHeldSent: Int,
    )

    private fun parseDesc(desc: String, handle: Long, vpHeldSent: Int): Update? {
        var valid = false
        var fresh = false
        var genV = -1
        var widthV = 0
        var scaleV = 1.0
        var sxV = 0L
        var nVpV = 0
        var canvasV = Color.WHITE
        val vpLines = ArrayList<VpLine>()
        val tileLines = ArrayList<TileLine>()
        val keeps = ArrayList<Long>()
        val videoLines = ArrayList<VideoLineParsed>()
        var videosListed = false

        val lines = desc.split('\n')
        val header = lines.firstOrNull()?.trim().orEmpty()
        val h = header.split(' ')
        if (h.size >= 10 && h[0] == "gen") {
            genV = h[1].toIntOrNull() ?: -1
            widthV = h[2].toIntOrNull() ?: 0
            val tileH = h[3].toIntOrNull() ?: 0
            scaleV = h[4].toDoubleOrNull() ?: 0.0
            sxV = h[5].toLongOrNull() ?: 0L
            fresh = h[6] == "1"
            nVpV = h[7].toIntOrNull() ?: -1
            val r = (h.getOrNull(8)?.toIntOrNull() ?: 255).coerceIn(0, 255)
            val g = (h.getOrNull(9)?.toIntOrNull() ?: 255).coerceIn(0, 255)
            val b = (h.getOrNull(10)?.toIntOrNull() ?: 255).coerceIn(0, 255)
            canvasV = Color.rgb(r, g, b)
            valid = widthV > 0 && tileH == TILE_H && scaleV > 0 &&
                nVpV in 0..MAX_VP_LAYERS
        }
        if (!valid) return null
        RenderLog.i(TAG, "desc gen=$genV fresh=$fresh width=$widthV scale=$scaleV " +
            "sx=$sxV nVp=$nVpV lines=${lines.size - 1}")

        for (i in 1 until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            val t = line.split(' ')
            when {
                t[0] == "tile" && t.size >= 8 -> {
                    val k = t[1].toLongOrNull() ?: continue
                    val layer = t[2].toIntOrNull() ?: continue
                    if (layer < 0 || layer > nVpV) continue
                    val x = t[3].toIntOrNull() ?: continue
                    val y = t[4].toIntOrNull() ?: continue
                    val w = t[5].toIntOrNull() ?: continue
                    val hh = t[6].toIntOrNull() ?: continue
                    val at = t[7].toLongOrNull() ?: continue
                    val entry = tileLines.firstOrNull { it.k == k }
                        ?: TileLine(k, ArrayList()).also { tileLines.add(it) }
                    entry.parts.add(TileLinePart(layer, x, y, w, hh, at))
                }
                t[0] == "keep" && t.size >= 2 -> {
                    t[1].toLongOrNull()?.let { keeps.add(it) }
                }
                t[0] == "vp" && t.size >= 16 -> {
                    val at = t[8].toLongOrNull() ?: continue
                    vpLines.add(VpLine(
                        kind = t[2].toIntOrNull() ?: 0,
                        origin = t[3].toIntOrNull() ?: 0,
                        x = t[4].toIntOrNull() ?: 0,
                        y = t[5].toIntOrNull() ?: 0,
                        w = t[6].toIntOrNull() ?: 0,
                        h = t[7].toIntOrNull() ?: 0,
                        at = at,
                        xOffset = t[9].toDoubleOrNull() ?: 0.0,
                        hasTop = t[10] == "1",
                        topStart = t[11].toDoubleOrNull() ?: 0.0,
                        topCap = t[12].toDoubleOrNull() ?: 0.0,
                        hasBottom = t[13] == "1",
                        bottomStart = t[14].toDoubleOrNull() ?: 0.0,
                        bottomCap = t[15].toDoubleOrNull() ?: 0.0,
                    ))
                }
                t[0] == "video" && t.size >= 7 -> {
                    val id = t[1].toLongOrNull() ?: continue
                    val x = t[2].toDoubleOrNull() ?: continue
                    val y = t[3].toDoubleOrNull() ?: continue
                    val w = t[4].toDoubleOrNull() ?: continue
                    val hh = t[5].toDoubleOrNull() ?: continue
                    if (w <= 0 || hh <= 0) continue
                    val slot = (t[6].toIntOrNull() ?: 0).coerceAtLeast(0)
                    videoLines.add(VideoLineParsed(id, x, y, w, hh, slot,
                        ArrayList()))
                }
                t[0] == "vf" && t.size >= 6 -> {
                    val target = videoLines.lastOrNull() ?: continue
                    val serial = t[1].toLongOrNull() ?: continue
                    val deadline = t[2].toLongOrNull() ?: continue
                    val w = t[3].toIntOrNull() ?: continue
                    val hh = t[4].toIntOrNull() ?: continue
                    val at = t[5].toLongOrNull() ?: continue
                    target.frames.add(VfLine(serial, deadline, w, hh, at))
                }
                t[0] == "videos" -> videosListed = true
            }
        }
        if (fresh && vpLines.size != nVpV) return null
        return Update(
            handle = handle,
            valid = valid,
            fresh = fresh,
            gen = genV,
            width = widthV,
            scale = scaleV,
            sx = sxV,
            nVp = nVpV,
            canvasColor = canvasV,
            vp = vpLines,
            tileLines = tileLines,
            keeps = keeps,
            videos = videoLines,
            videosListed = videosListed,
            vpHeldSent = vpHeldSent,
        )
    }
}