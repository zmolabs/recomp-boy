package com.recompboy.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.recompboy.map.BackgroundDecoder
import com.recompboy.map.ExplorationMap
import com.recompboy.map.ExplorationMap.Area
import com.recompboy.map.ExplorationMap.Chunk
import com.recompboy.map.ExplorationMap.Companion.SIDE
import com.recompboy.map.MapProfile
import com.recompboy.map.MapSource
import com.recompboy.nativebridge.NativeEngine
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One pull at a time. The worker owns the atlas until it hands it to the UI for drawing. */
internal class MapPanel(
    context: Context, cartId: String, loadSource: () -> MapSource,
    importProfile: () -> Unit, close: () -> Unit
) : LinearLayout(context) {
    companion object {
        // Serialize a fast close/reopen with the preceding save. No thread until Map is opened.
        private val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) {
            Thread(it, "recomp-map").apply { isDaemon = true }
        }
    }

    private val key = MessageDigest.getInstance("SHA-256").digest(cartId.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val file = AtomicFile(File(context.noBackupFilesDir, "exploration/$key.rbm"))
    private val main = Handler(Looper.getMainLooper())
    private lateinit var sample: ByteArray
    private var profile: MapProfile? = null
    private var marker: MapProfile.Marker? = null
    private var stageRom: ByteArray? = null
    private var stageIndex = -1
    private var stageBitmap: Bitmap? = null
    private var world: MapProfile.Marker? = null
    private var preferStage = true
    private val switchView = button("Explore") {
        preferStage = !preferStage
        selected = null
        viewport.fit()
    }.apply { visibility = GONE }
    private val decoder = BackgroundDecoder()
    private var atlas = ExplorationMap()
    private val viewport = MapCanvas(context)
    private var selected: Int? = null
    private var knownIds = emptyList<Int>()
    private var liveId: Int? = null
    @Volatile private var closed = false
    private var changed = false
    private var lastFrame = -1L
    private var tracking = false
    private val previous = button("‹") { browse(-1) }.apply { contentDescription = "Previous area" }
    private val next = button("›") { browse(1) }.apply { contentDescription = "Next area" }
    private val status = TextView(context).apply {
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER
        setTextColor(0xffeae8dc.toInt())
        text = "Looking for a background…"
    }

    init {
        isClickable = true // consume taps in the gaps above the underlying menu
        orientation = VERTICAL
        setBackgroundColor(0xff161822.toInt())
        addView(LinearLayout(context).apply {
            isBaselineAligned = false
            addView(previous, dp(54), dp(50))
            addView(status, LayoutParams(0, dp(50), 1f))
            addView(next, dp(54), dp(50))
            addView(switchView, dp(92), dp(50))
        })
        addView(viewport, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(LinearLayout(context).apply {
            isBaselineAligned = false
            fun control(text: String, action: () -> Unit) {
                addView(button(text, action), LayoutParams(0, dp(54), 1f))
            }
            control("−") { viewport.zoomBy(0.67f) }
            control("+") { viewport.zoomBy(1.5f) }
            control("Fit") { viewport.fit() }
            control("Live") { selected = null; viewport.follow() }
            control("Import", importProfile)
            control("Menu", close)
        })
        worker.execute {
            if (closed) return@execute
            val source = loadSource()
            profile = source.profile
            stageRom = source.rom
            sample = ByteArray(BackgroundDecoder.SAMPLE_SIZE + (profile?.sampleAddresses?.size ?: 0))
            try {
                atlas = ExplorationMap.read(file.openRead())
            } catch (_: FileNotFoundException) {
                // First exploration of this cartridge.
            } catch (e: IOException) {
                Log.w("RecompMap", "Cannot read saved map", e)
            } catch (e: IllegalArgumentException) {
                Log.w("RecompMap", "Invalid saved map", e)
            }
        }
        poll()
    }

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    private fun button(label: String, action: () -> Unit) = Button(context).apply {
        text = label
        textSize = if (label.length == 1) 23f else 14f
        isAllCaps = false
        setPadding(0, 0, 0, 0)
        setTextColor(-1)
        if (label == "+") contentDescription = "Zoom in"
        if (label == "−") contentDescription = "Zoom out"
        backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (label == "Menu") 0xff95204b.toInt() else 0xff343952.toInt()
        )
        setOnClickListener { action() }
    }

    private fun browse(step: Int) {
        if (knownIds.size < 2) return
        val index = knownIds.indexOf(selected ?: liveId ?: return)
        selected = knownIds[(index + step + knownIds.size) % knownIds.size]
        viewport.fit()
    }

    // Keep at most one decoded stage. A missing selector hides it during menus
    // without re-decoding the same layout after every transition.
    private fun updateStage() {
        world = null
        val rom = stageRom ?: return
        val p = profile ?: return
        val index = p.stageIndex(sample) ?: return
        if (stageIndex != index) {
            stageIndex = index
            stageBitmap = p.stage?.decode(rom, index)?.let {
                Bitmap.createBitmap(it.pixels, it.width, it.height, Bitmap.Config.ARGB_8888)
                    .apply { density = Bitmap.DENSITY_NONE }
            }
        }
        val bitmap = stageBitmap ?: return
        world = p.worldMarker(sample).takeIf { it.x in 0 until bitmap.width && it.y in 0 until bitmap.height }
    }

    private fun poll() {
        worker.execute {
            if (closed) return@execute
            val frame = NativeEngine.nativeReadMapSample(sample, profile?.sampleAddresses)
            if (closed) return@execute
            if (frame >= 0 && frame != lastFrame) {
                lastFrame = frame
                val decoded = profile?.shouldMap(sample) != false && decoder.decode(sample)
                tracking = decoded && atlas.stitch(decoder.pixels, decoder.scrollX, decoder.scrollY)
                marker = if (decoded) profile?.marker(sample, decoder.scrollX, decoder.scrollY) else null
                updateStage()
                if (tracking) changed = true
            }
            main.post {
                if (closed) return@post
                knownIds = atlas.areas.map { it.id }.sorted()
                liveId = atlas.live?.id
                val bitmap = stageBitmap
                val position = world
                val available = bitmap != null && position != null
                switchView.visibility = if (available) VISIBLE else GONE
                val action = if (preferStage) "Explore" else "Stage"
                if (switchView.text != action) switchView.text = action
                val arrows = if (available && preferStage) GONE else if (knownIds.size > 1) VISIBLE else INVISIBLE
                previous.visibility = arrows
                next.visibility = arrows
                if (selected !in knownIds) selected = null
                val area = atlas.areas.find { it.id == selected } ?: atlas.live
                if (preferStage && bitmap != null && position != null) {
                    val label = "${profile?.game}  •  Full stage"
                    if (status.text != label) status.text = label
                    viewport.displayStage(bitmap, position, marker)
                } else if (area != null) {
                    val live = area === atlas.live && tracking
                    val mode = if (selected != null) "Saved" else if (live) "Live" else "Waiting"
                    val prefix = profile?.let { "${it.game}  •  " }.orEmpty()
                    val label = "$prefix$mode  •  Area ${area.id}  •  ${area.right - area.left} × ${area.bottom - area.top}"
                    if (status.text != label) status.text = label
                    viewport.display(area, live, if (live) marker else null)
                } else if (profile != null) {
                    viewport.clearStage()
                    val label = "${profile?.game}  •  Waiting for gameplay…"
                    if (status.text != label) status.text = label
                }
                main.postDelayed(::poll, 90L)
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        worker.execute {
            if (!changed) return@execute
            try {
                val stream = file.startWrite()
                try {
                    atlas.write(stream)
                    file.finishWrite(stream)
                } catch (e: IOException) {
                    file.failWrite(stream)
                    throw e
                }
            } catch (e: IOException) {
                Log.w("RecompMap", "Cannot save exploration map", e)
            }
        }
    }
}

private class MapCanvas(context: Context) : View(context) {
    private val bitmaps = mutableMapOf<Chunk, Bitmap>()
    private var stage: Bitmap? = null
    private val outline = Paint().apply { style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var player: MapProfile.Marker? = null
    private var areaId = 0
    private var showCamera = false
    private var x = 0f
    private var y = 0f
    private var centerX = 0f
    private var centerY = 0f
    private var scale = 1f
    private var fit = true
    private var follow = false
    private var lastX = 0f
    private var lastY = 0f
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomBy(detector.scaleFactor)
            return true
        }
    })

    fun clearStage() {
        if (stage == null) return
        stage = null
        player = null
        showCamera = false
        invalidate()
    }

    fun displayStage(bitmap: Bitmap, world: MapProfile.Marker, marker: MapProfile.Marker?) {
        if (stage !== bitmap && !follow) fit = true
        stage = bitmap
        areaId = 0
        bitmaps.clear()
        showCamera = marker != null
        player = marker ?: MapProfile.Marker(0, 0)
        x = (world.x - (marker?.x ?: 0)).toFloat()
        y = (world.y - (marker?.y ?: 0)).toFloat()
        if (follow) {
            centerX = world.x.toFloat()
            centerY = world.y.toFloat()
        } else if (fit) {
            frameBounds(0, 0, bitmap.width, bitmap.height)
        }
        invalidate()
    }

    fun display(area: Area, live: Boolean, marker: MapProfile.Marker?) {
        stage = null
        player = marker
        if (areaId != area.id && !follow) fit = true
        areaId = area.id
        x = area.x.toFloat()
        y = area.y.toFloat()
        showCamera = live
        bitmaps.keys.retainAll(area.chunks.toSet())
        for (chunk in area.chunks) {
            if (!chunk.dirty && chunk in bitmaps) continue
            val bitmap = bitmaps.getOrPut(chunk) {
                Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
            }
            bitmap.setPixels(chunk.pixels, 0, SIDE, 0, 0, SIDE, SIDE)
            chunk.dirty = false
        }
        if (fit) {
            frameBounds(area.left, area.top, area.right, area.bottom)
        } else if (follow) {
            centerX = x + 80
            centerY = y + 72
        }
        invalidate()
    }

    private fun frameBounds(left: Int, top: Int, right: Int, bottom: Int) {
        if (width == 0 || height == 0) return
        centerX = (left + right) * 0.5f
        centerY = (top + bottom) * 0.5f
        scale = minOf(width.toFloat() / (right - left), height.toFloat() / (bottom - top)) * 0.94f
    }

    fun fit() {
        fit = true
        follow = false
    }

    fun follow() {
        fit = false
        follow = true
        scale = minOf(width / 240f, height / 216f)
    }

    fun zoomBy(factor: Float) {
        fit = false
        scale = (scale * factor).coerceIn(0.05f, 12f)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (event.pointerCount == 1 && event.actionMasked == MotionEvent.ACTION_MOVE) {
            fit = false
            follow = false
            centerX -= (event.x - lastX) / scale
            centerY -= (event.y - lastY) / scale
            invalidate()
        }
        val remaining = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == 0) 1 else 0
        lastX = event.getX(remaining)
        lastY = event.getY(remaining)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xff0c0e16.toInt())
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        canvas.translate(-centerX, -centerY)
        stage?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        for ((chunk, bitmap) in bitmaps) canvas.drawBitmap(bitmap, chunk.x.toFloat(), chunk.y.toFloat(), null)
        val stroke = resources.displayMetrics.density / scale
        if (showCamera) {
            outline.strokeWidth = 3f * stroke
            outline.color = 0xb8000000.toInt()
            canvas.drawRect(x, y, x + 160, y + 144, outline)
            outline.strokeWidth = 1.5f * stroke
            outline.color = 0xffffd447.toInt()
            canvas.drawRect(x, y, x + 160, y + 144, outline)
        }
        player?.let {
            val px = x + it.x
            val py = y + it.y
            dot.color = 0xff191426.toInt()
            canvas.drawCircle(px, py, 8f * stroke, dot)
            dot.color = 0xffffffff.toInt()
            canvas.drawCircle(px, py, 6.5f * stroke, dot)
            dot.color = 0xffdc1553.toInt()
            canvas.drawCircle(px, py, 4.5f * stroke, dot)
        }
    }
}
