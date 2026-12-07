package com.trailmind.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.SeekBar
import com.trailmind.app.Async
import com.trailmind.app.map.TerrainProvider
import com.trailmind.core.geo.LatLon
import com.trailmind.core.geo.TileKey
import com.trailmind.core.geo.TrackPoint
import com.trailmind.core.map.Terrain
import com.trailmind.core.map.TerrainScene
import kotlin.math.*

class TerrainPage(host: MainActivity, private val route: List<TrackPoint> = host.app.nav.active?.data?.points.orEmpty(),
    private val centre: LatLon = LatLon(host.map.mapView.centerLat, host.map.mapView.centerLon)) : Page(host) {
    private var scene: TerrainScene? = null
    private var span = 4000.0
    private var loading = false
    private var generation = 0
    private var message = "Uses saved terrain first. Load terrain to fetch missing data."
    private var bearing = 0.0
    private var pitch = 45.0
    private var zoom = 1.0
    private var expanded: android.app.Dialog? = null

    override fun onShow() { if (scene == null && !loading) load(false) }
    override fun onHide() { expanded?.dismiss(); expanded = null }
    override fun dispose() { generation++ }

    private fun load(network: Boolean) {
        if (loading) return
        if (abs(centre.lat) > 80) { message = "3D preview supports latitudes from 80 S to 80 N."; refresh(); return }
        loading = true
        message = "Loading terrain..."
        refresh()
        val job = ++generation
        val range = span
        Async.run({
            val tiles = HashMap<TileKey, FloatArray?>()
            TerrainScene.load(centre, range) { at ->
                Terrain.heightAt(at.lat, at.lon) { key ->
                    if (!tiles.containsKey(key)) tiles[key] = app.terrain.grid(key, network)
                    tiles[key]
                }
            }
        }) { result ->
            if (job != generation) return@run
            loading = false
            result.onSuccess {
                scene = it
                message = if (it.available == 0) "No terrain saved here. Load terrain with a connection, or return to the 2D map."
                else "${it.available * 100 / it.heights.size}% terrain available. Gaps are missing data, not flat ground."
            }.onFailure { message = "Terrain failed: ${it.message}" }
            refresh()
        }
    }

    override fun render(): View = scaffold("3D terrain & route") {
        addView(ui.text("Elevation-based preview centred on the 2D map. Drag to rotate; vertical scale is 1:1. The route is an overlay, visible through hills, not a visibility or passability prediction.", Ui.T.CAPTION))
        val snapshot = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date())
        addView(ui.text("Contact overlay snapshot at $snapshot, not live navigation. Reopen this preview to refresh positions and ages.", Ui.T.CAPTION))
        addView(ui.button("Expand 3D view", null, Ui.B.TONAL) { expand() }.apply { isEnabled = (scene?.available ?: 0) > 0 })
        val terrainView = createPreview()
        addView(terrainView, ui.lp(h = host.dp(360)))
        addView(ui.text(message, Ui.T.CAPTION))
        addView(ui.text("Tilt", Ui.T.LABEL))
        addView(SeekBar(host).apply {
            max = 70; progress = pitch.toInt() - 15
            contentDescription = "3D tilt"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                    if (user) { pitch = value + 15.0; terrainView.pitch = pitch; terrainView.invalidate() }
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        })
        addView(ui.actionRow {
            addView(ui.button("Zoom in", null, Ui.B.TONAL) {
                zoom = (zoom * 1.2).coerceAtMost(2.0); terrainView.zoom = zoom; terrainView.invalidate()
            }, ui.lp(0, weight = 1f))
            addView(ui.button("Zoom out", null, Ui.B.TONAL) {
                zoom = (zoom / 1.2).coerceAtLeast(.5); terrainView.zoom = zoom; terrainView.invalidate()
            }, ui.lp(0, weight = 1f))
        })
        addView(ui.flow {
            for (km in listOf(2, 4, 8)) addView(ui.chip("$km km", selected = span == km * 1000.0) {
                if (!loading) { span = km * 1000.0; load(false) }
            })
        })
        addView(ui.button(if (loading) "Loading..." else "Load / refresh terrain", null) { load(true) }.apply { isEnabled = !loading })
        addView(ui.button("Return to 2D map", null, Ui.B.TONAL) { host.showTab(MainActivity.Tab.MAP) })
        addView(ui.text("No buildings, trees, satellite imagery or NOCTVRN data. Terrain resolution varies by source; cached tiles work offline. Routes outside this patch are clipped. Select a route to display it here.", Ui.T.CAPTION))
        addView(ui.text(TerrainProvider.CREDIT, Ui.T.CAPTION))
        addView(ui.button("Terrain credits", null, Ui.B.TEXT) {
            ui.dialog().setTitle("Terrain sources").setMessage(TerrainProvider.REQUIRED_ATTRIBUTION).setPositiveButton("OK", null).show()
        })
    }

    private fun createPreview() = TerrainView(host).apply {
        scene = this@TerrainPage.scene
        route = this@TerrainPage.route
        bearing = this@TerrainPage.bearing
        pitch = this@TerrainPage.pitch
        zoom = this@TerrainPage.zoom
        onBearing = { this@TerrainPage.bearing = it }
        markers = (host.map.mapView.hikers + host.map.mapView.radioHikers).map { it.position to "${it.label} (${it.age.name.lowercase()})" } +
            listOfNotNull(host.app.location.latest?.let { LatLon(it.lat, it.lon) to "GPS (last fix)" })
    }

    private fun expand() {
        val dialog = android.app.Dialog(host, if (p.night) android.R.style.Theme_DeviceDefault_NoActionBar
            else android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        val preview = createPreview()
        val content = ui.column(padding = 12, spacing = 8) {
            setBackgroundColor(p.bg)
            addView(ui.header("3D terrain", { dialog.dismiss() }))
            addView(ui.text("Drag to rotate. Route overlays are visible through terrain. Contacts are a snapshot, not live navigation.", Ui.T.CAPTION))
            addView(preview, ui.lp(h = 0, weight = 1f))
            addView(ui.actionRow {
                addView(ui.button("Zoom out", null, Ui.B.TONAL) { preview.zoom = (preview.zoom / 1.2).coerceAtLeast(.5); preview.invalidate() }, ui.lp(0, weight = 1f))
                addView(ui.button("Tilt", null, Ui.B.TONAL) { preview.pitch = if (preview.pitch >= 65) 25.0 else preview.pitch + 20; preview.invalidate() }, ui.lp(0, weight = 1f))
                addView(ui.button("Zoom in", null, Ui.B.TONAL) { preview.zoom = (preview.zoom * 1.2).coerceAtMost(2.0); preview.invalidate() }, ui.lp(0, weight = 1f))
            })
            addView(ui.text(TerrainProvider.CREDIT, Ui.T.CAPTION))
        }
        if (Build.VERSION.SDK_INT >= 30) content.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val padding = host.dp(12)
            view.setPadding(padding + bars.left, padding + bars.top, padding + bars.right, padding + bars.bottom)
            insets
        }
        dialog.setContentView(content)
        ui.applyDialogTheme(dialog)
        dialog.setOnDismissListener { expanded = null }
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        expanded = dialog
    }
}

@SuppressLint("ViewConstructor")
class TerrainView(context: Context) : View(context) {
    var scene: TerrainScene? = null
    var route: List<TrackPoint> = emptyList()
    var markers: List<Pair<LatLon, String>> = emptyList()
    var bearing = 0.0
    var pitch = 45.0
    var zoom = 1.0
    var onBearing: (Double) -> Unit = {}
    private val p = Palette.of(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var downX = 0f
    private var startBearing = 0.0

    init { contentDescription = "3D elevation terrain preview. Drag horizontally to rotate."; isFocusable = true }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; startBearing = bearing; parent.requestDisallowInterceptTouchEvent(true) }
            MotionEvent.ACTION_MOVE -> { bearing = (startBearing + (event.x - downX) * .4 + 360) % 360; onBearing(bearing); invalidate() }
            MotionEvent.ACTION_UP -> { parent.requestDisallowInterceptTouchEvent(false); performClick() }
            MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(p.bg)
        val s = scene ?: return
        fun projected(e: Double, n: Double, h: Double) = s.project(e, n, h, bearing, pitch, zoom)
        fun sx(v: TerrainScene.Projected) = (width / 2 + v.x * width * 1.3).toFloat()
        fun sy(v: TerrainScene.Projected) = (height * .65 + v.y * width * 1.3).toFloat()
        val vertices = s.heights.mapIndexed { i, h ->
            h?.let { projected((i % s.size - (s.size - 1) / 2.0) * s.spacingM,
                ((s.size - 1) / 2.0 - i / s.size) * s.spacingM, it) }
        }
        data class Face(val points: List<TerrainScene.Projected>, val shade: Int)
        val faces = ArrayList<Face>()
        for (row in 0 until s.size - 1) for (col in 0 until s.size - 1) {
            val a = row * s.size + col
            for (indices in listOf(listOf(a, a + 1, a + s.size), listOf(a + 1, a + s.size + 1, a + s.size))) {
                val points = indices.map { vertices[it] ?: return@map null }
                if (points.any { it == null }) continue
                val rise = s.heights[indices[1]]!! - s.heights[indices[0]]!!
                val shade = (110 + rise / s.spacingM * 75).toInt().coerceIn(45, 185)
                faces.add(Face(points.filterNotNull(), shade))
            }
        }
        paint.style = Paint.Style.FILL
        for (face in faces.sortedByDescending { f -> f.points.sumOf { it.depth } }) {
            path.rewind()
            face.points.forEachIndexed { i, v -> if (i == 0) path.moveTo(sx(v), sy(v)) else path.lineTo(sx(v), sy(v)) }
            path.close()
            paint.color = Color.rgb(face.shade * 3 / 4, face.shade, face.shade * 4 / 5)
            canvas.drawPath(path, paint)
        }
        paint.color = p.accent; paint.style = Paint.Style.STROKE; paint.strokeWidth = context.dp(3).toFloat()
        path.rewind()
        var previous: TerrainScene.Projected? = null
        // Keep the preview bounded for very large imports; never bridge over an out-of-patch or missing sample.
        val stride = max(1, ceil(route.size / 5000.0).toInt())
        route.forEachIndexed { i, point ->
            val at = point.latLon()
            val h = s.height(at)
            if (h == null) { previous = null; return@forEachIndexed }
            if (i % stride != 0 && i != route.lastIndex) return@forEachIndexed
            val (e, n) = s.local(at)
            val v = projected(e, n, h + 4)
            if (v == null) { previous = null; return@forEachIndexed }
            if (previous == null) path.moveTo(sx(v), sy(v)) else path.lineTo(sx(v), sy(v))
            previous = v
        }
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL; paint.color = p.onSurface; paint.textSize = context.dp(12).toFloat()
        for ((at, label) in markers.take(64)) {
            val h = s.height(at) ?: continue
            val (e, n) = s.local(at)
            val v = projected(e, n, h + 8) ?: continue
            canvas.drawCircle(sx(v), sy(v), context.dp(4).toFloat(), paint)
            canvas.drawText(label.take(32), sx(v) + context.dp(6), sy(v), paint)
        }
        canvas.drawText("Bearing ${bearing.toInt()} deg  |  ${(s.spanM / 1000).toInt()} km  |  height 1:1",
            context.dp(8).toFloat(), context.dp(20).toFloat(), paint)
    }
}
