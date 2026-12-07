package com.trailmind.app.ui

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.widget.TextView
import com.trailmind.app.Async
import com.trailmind.app.R
import com.trailmind.app.data.OpenMeteo
import com.trailmind.app.data.OsNames
import com.trailmind.app.data.PackKind
import com.trailmind.app.data.PackMeta
import com.trailmind.app.data.PackStatus
import com.trailmind.app.data.RouteData
import com.trailmind.app.data.RouteMeta
import com.trailmind.app.frontier.FallAlert
import com.trailmind.app.frontier.FallAlertActivity
import com.trailmind.app.location.Fix
import com.trailmind.app.location.TrackingState
import com.trailmind.app.location.TrackingService
import com.trailmind.app.location.CheckIn
import com.trailmind.app.map.DownloadService
import com.trailmind.app.map.DownloadState
import com.trailmind.app.map.LidarProvider
import com.trailmind.app.map.MbTiles
import com.trailmind.app.map.PremiumRenewal
import com.trailmind.app.map.TileProvider
import com.trailmind.app.map.TileSource
import com.trailmind.app.map.TileSources
import com.trailmind.app.map.TileGrid
import com.trailmind.core.ai.Briefing
import com.trailmind.core.ai.BriefingInput
import com.trailmind.core.format.Units
import com.trailmind.core.frontier.group.needsHelp
import com.trailmind.core.frontier.SosText
import com.trailmind.core.geo.BoundingBox
import com.trailmind.core.geo.LatLon
import com.trailmind.core.geo.OsGrid
import com.trailmind.core.geo.Sun
import com.trailmind.core.geo.TileKey
import com.trailmind.core.geo.WebMercator
import com.trailmind.core.map.Lidar
import com.trailmind.core.map.TileCoverage
import com.trailmind.core.map.TilePolicy
import com.trailmind.core.stats.HighPoint
import com.trailmind.core.stats.HikeEstimator
import com.trailmind.core.weather.PointForecast
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

// ====================================================================== offline maps

class OfflinePage(host: MainActivity, private val presetRouteId: Long? = null) : Page(host) {
    private var packs: List<PackMeta> = emptyList()
    private var routes: List<RouteMeta> = emptyList()
    private var routeId: Long? = presetRouteId
    private var routeData: RouteData? = null
    private var sourceId: String? = null
    private var maxZoom = 15
    private var premiumMaxZoom = 0
    private var bufferM = 500.0
    private var count: Long? = null
    private var countedArea: BoundingBox? = null
    private var premiumCount = 0L
    private var lidarMissing = 0
    private var lidarSquares = 0
    private var countJob = 0
    private var progressViews = HashMap<Long, Pair<android.widget.ProgressBar, TextView>>()
    private var premiumExpiries = emptyMap<Long, PremiumRenewal.Detail>()
    private var naming = false
    private val onDownload: () -> Unit = { updateProgress() }
    private val onTiles: () -> Unit = {
        if (packs != app.tiles.packs || premiumExpiries.values.any { it.expiresAtMs > 0 && it.expiresAtMs <= System.currentTimeMillis() }) reload()
    }

    override fun onShow() {
        DownloadState.addListener(onDownload)
        app.tiles.addListener(onTiles)
        reload()
        probePremium()
    }

    /** The Premium option needs to know the key's plan; one Premium tile answers that. */
    private fun probePremium() {
        if (app.prefs.osPremium || app.prefs.osApiKey.isBlank() || premiumProbed) return
        premiumProbed = true
        val os = TileSources.builtIns().first { it.id == TileSources.OS_OUTDOOR }
        Async.run({ app.tiles.fetchNetwork(os, TileKey(17, 64462, 41754)) }) { if (app.prefs.osPremium) recount() }
    }

    override fun onHide() {
        DownloadState.removeListener(onDownload)
        app.tiles.removeListener(onTiles)
    }

    private fun reload() = Async.run({
        val currentPacks = app.db.packs()
        val expiry = currentPacks.mapNotNull { pack -> PremiumRenewal.detail(app, pack, currentPacks)?.let { pack.id to it } }.toMap()
        Triple(currentPacks, app.db.routes(), expiry)
    }) { r ->
        r.getOrNull()?.let { (currentPacks, currentRoutes, expiry) ->
            packs = currentPacks; routes = currentRoutes; premiumExpiries = expiry
        }
        loadRoute()
    }

    private fun loadRoute() {
        val id = routeId
        if (id == null || routeData?.meta?.id == id) { recount(); refresh(); return }
        Async.run({ app.db.routeData(id) }) { r ->
            if (routeId == id) { routeData = r.getOrNull(); recount(); refresh() }
        }
    }

    private fun downloadable(): List<TileSource> = TileSources.all(app.prefs, packs).filter {
        it.isOnline && it.offlineDownloadAllowed && !TilePolicy.isBulkDownloadForbidden(it.template!!)
    }

    private fun source(): TileSource? {
        val list = downloadable()
        return list.firstOrNull { it.id == sourceId } ?: list.firstOrNull { it.id == app.prefs.baseSourceId } ?: list.firstOrNull()
    }

    private fun area(): BoundingBox = routeData?.let { BoundingBox.of(it.points.map { p -> p.latLon() })?.expandedByMetres(bufferM) }
        ?: host.map.mapView.visibleBounds()

    private fun minZoom(s: TileSource) = if (s.grid == TileGrid.BRITISH_NATIONAL_GRID) s.minZoom else maxOf(s.minZoom, 7)

    /** Premium zooms to pre-load for 24 hours, or an empty range when the key has no Premium or it is off. */
    private fun premiumZooms(s: TileSource): IntRange {
        val from = s.premiumFromZoom ?: return IntRange.EMPTY
        return if (app.prefs.osPremium && premiumMaxZoom >= from) from..premiumMaxZoom.coerceAtMost(s.maxZoom) else IntRange.EMPTY
    }

    private fun recount() {
        val s = source() ?: run { count = null; return }
        val job = ++countJob
        val rd = routeData
        val box = area()
        val corridorBuffer = bufferM
        val minZ = minZoom(s)
        val maxZ = maxZoom.coerceAtMost(s.downloadMaxZoom)
        val pz = premiumZooms(s)
        count = null
        Async.run({
            fun tiles(from: Int, to: Int) = if (from > to) 0L
                else if (s.grid == TileGrid.BRITISH_NATIONAL_GRID && rd != null)
                    TileCoverage.bngCorridorCount(rd.points.map { it.latLon() }, corridorBuffer, from, to)
                else if (s.grid == TileGrid.BRITISH_NATIONAL_GRID) TileCoverage.bngBox(box, from, to)
                    .take(TilePolicy.MAX_TILES_PER_DOWNLOAD + 1).count().toLong()
                else if (rd != null) TileCoverage.corridorCount(rd.points.map { it.latLon() }, corridorBuffer, from, to)
                else WebMercator.countTiles(box, from, to)
            val lidar = rd?.let { Lidar.corridor(it.points.map { p -> OsGrid.project(p.latLon()) }, LidarProvider.PACK_CORRIDOR_M) }.orEmpty()
            Triple(tiles(minZ, maxZ), if (pz.isEmpty()) 0L else tiles(pz.first, pz.last), lidar.size to app.lidar.missing(lidar))
        }) { r ->
            if (job == countJob) {
                r.getOrNull()?.let { (open, premium, lidar) ->
                    count = open + premium; premiumCount = premium; countedArea = box
                    lidarSquares = lidar.first; lidarMissing = lidar.second
                }
                refresh()
            }
        }
    }

    override fun render(): View = scaffold("Offline maps") {
        val s = source()
        val now = System.currentTimeMillis()
        val stale = packs.filter { pk ->
            val detail = premiumExpiries[pk.id]
            pk.premiumMs > 0 && DownloadState.packId != pk.id && detail != null && (detail.expiresAtMs <= now || !detail.complete)
        }
        if (stale.isNotEmpty()) addView(ui.card(spacing = 8) {
            addView(ui.text("Download detail again", Ui.T.TITLE))
            addView(ui.text("24-hour detail is expired or incomplete on ${if (stale.size == 1) "this map" else "these maps"}. " +
                "Download it again for the same area without choosing it again. The overview maps are still on the phone.", Ui.T.CAPTION))
            stale.forEach { pk ->
                val gone = (premiumExpiries[pk.id]?.expiresAtMs ?: 0L) <= now
                addView(ui.text(pk.name, Ui.T.BODY))
                addView(ui.text("${PremiumRenewal.label(pk)} ${if (gone) "expired" else "partly expired"}", Ui.T.CAPTION))
                addView(ui.flow { addView(ui.button("Download again", R.drawable.ic_download, Ui.B.TONAL) { downloadAgain(pk, "Download again?") }) })
            }
        })
        addView(ui.card(spacing = 8) {
            addView(ui.text("What can be offline", Ui.T.LABEL))
            addView(ui.help("Save licensed maps before you leave.", "• OS Maps areas, downloaded with your own OS Data Hub key. Overview maps stay in your pack.\n" +
                "• Explorer 1:25k detail can be added for 24 hours, the longest OS allows. Add it on the day of the hike. TrailMind asks before it expires, and you choose whether to renew it.\n" +
                "• Any raster MBTiles file you have the right to use (e.g. made with QGIS, MOBAC or bought).\n" +
                "• OpenStreetMap's public tiles are never bulk-downloaded: their usage policy forbids it. Areas you browse are cached for a few days only.\n" +
                "Zoomed in beyond what is on the phone, the map enlarges the closest zoom it has."))
        })

        // --- new download
        addView(ui.card(spacing = 10) {
            addView(ui.text("Download an area", Ui.T.TITLE))
            if (s == null) {
                addView(ui.banner("No source that permits offline storage is set up. Add your free OS Data Hub key in Settings (or a custom source whose licence allows offline use)."))
                addView(ui.button("Open settings", R.drawable.ic_tune, Ui.B.TONAL) { host.push(SettingsPage(host)) })
                return@card
            }
            if (s.requiresKey && app.prefs.osApiKey.isBlank()) addView(ui.banner("${s.name} needs your OS Data Hub API key (Settings)."))
            addView(ui.text("Source", Ui.T.LABEL))
            addView(chipRow(downloadable().map { it.name.removePrefix("OS Maps – ") to it.id }, s.id) {
                sourceId = it
                val selected = source()
                maxZoom = selected?.downloadMaxZoom ?: maxZoom
                premiumMaxZoom = if (selected?.id == TileSources.OS_LEISURE && app.prefs.osPremium) 9 else 0
                recount(); refresh()
            })
            addView(ui.text("Area", Ui.T.LABEL))
            val options = listOf<Pair<String, Long?>>("Visible map area" to null) + routes.take(8).map { it.name to it.id }
            addView(chipRow(options.map { it.first to (it.second?.toString() ?: "") }, routeId?.toString() ?: "") { v ->
                routeId = v.toLongOrNull(); routeData = null; count = null; countJob++; refresh(); loadRoute()
            })
            if (routeId != null) {
                addView(ui.text("Corridor either side of the route", Ui.T.LABEL))
                addView(chipRow(listOf(250, 500, 1000, 2000).map { Units.distance(it.toDouble(), app.prefs.imperial) to "$it" }, bufferM.toInt().toString()) {
                    bufferM = it.toDouble(); recount(); refresh()
                })
            }
            addView(ui.text("Most detailed zoom", Ui.T.LABEL))
            val zs = ((if (s.grid == TileGrid.BRITISH_NATIONAL_GRID) 5 else 12)..s.downloadMaxZoom).map { z -> "$z" to "$z" }
            if (maxZoom > s.downloadMaxZoom) maxZoom = s.downloadMaxZoom
            addView(chipRow(zs, maxZoom.toString()) { maxZoom = it.toInt(); recount(); refresh() })
            addView(ui.text(if (s.grid == TileGrid.BRITISH_NATIONAL_GRID) "Overview maps (kept): zooms 0–5."
                else "Zoom 15 ≈ 1:18k detail, 16 ≈ 1:9k. Lower zooms (${minZoom(s)}+) are included for overview.", Ui.T.CAPTION))
            val from = s.premiumFromZoom
            if (from != null && app.prefs.osPremium) {
                addView(ui.text(if (s.id == TileSources.OS_LEISURE) "Explorer 1:25k detail — OS lets you keep this for 24 hours" else "Closer detail (kept 24 hours)", Ui.T.LABEL))
                val options = if (s.id == TileSources.OS_LEISURE)
                    listOf("Off" to "0", "Landranger (zoom 6)" to "6", "Explorer 1:25k (zooms 7–9)" to "9")
                else listOf("Off" to "0") + (from..minOf(from + 2, s.maxZoom)).map { z -> "to $z" to "$z" }
                addView(chipRow(options, premiumMaxZoom.toString()) { premiumMaxZoom = it.toInt(); recount(); refresh() })
                if (premiumMaxZoom >= from && count != null) addView(ui.text(
                    "$premiumCount detail tiles, about ${"%.1f".format(premiumCount * AVG_TILE_KB / 1024.0)} MB. " +
                        "These requests use OS Premium transactions from your plan's allowance. " +
                        "They expire 24 hours after download and are automatically cleaned up. TrailMind asks before then whether to renew them.", Ui.T.CAPTION))
            }
            val c = count
            val tooMany = c != null && c > TilePolicy.MAX_TILES_PER_DOWNLOAD
            addView(ui.text(when {
                c == null -> "Counting tiles…"
                tooMany -> "Too large: more than ${TilePolicy.MAX_TILES_PER_DOWNLOAD} tiles. Choose a smaller area, a narrower corridor or a lower zoom."
                c == 0L && s.grid == TileGrid.BRITISH_NATIONAL_GRID -> "Explorer and Landranger maps only cover Great Britain. Choose an area there."
                else -> "$c tiles · about ${"%.0f".format(c * AVG_TILE_KB / 1024.0)} MB"
            }, Ui.T.BODY, if (tooMany) p.danger else p.onSurface))
            if (routeId != null && lidarSquares > 0) {
                addView(ui.switch("Also save 1 m LiDAR near the route (England)", app.prefs.packLidar) { app.prefs.packLidar = it })
                addView(ui.text(if (lidarMissing == 0) "The LiDAR within 150 m of this route is already on the phone."
                    else "Hill shading, crags and ground heights within 150 m of the route: about " +
                        "${"%.0f".format(lidarMissing * LidarProvider.SQUARE_BYTES_ESTIMATE / 1_048_576.0)} MB more.", Ui.T.CAPTION))
            }
            addView(ui.text(s.note, Ui.T.CAPTION))
            addView(ui.text(s.attribution, Ui.T.CAPTION))
            addView(ui.button("Download", R.drawable.ic_download) {
                if (c == null || c == 0L || tooMany || naming) return@button
                if (DownloadState.packId != null) { host.toast("Another download is running."); return@button }
                val rd = routeData
                val box = countedArea
                val fallback = rd?.meta?.name ?: "Area ${java.text.DateFormat.getDateInstance().format(java.util.Date())}"
                val key = app.prefs.osApiKey
                if (rd != null || box == null || key.isBlank() || !app.tiles.networkAllowed()) { askName(s, fallback, c); return@button }
                naming = true
                Async.run({ OsNames.areaName(box, key) }) { r ->
                    naming = false
                    if (root.isAttachedToWindow) askName(s, r.getOrNull() ?: fallback, c)
                }
            }.apply { isEnabled = c != null && c > 0 && !tooMany; alpha = if (isEnabled) 1f else 0.5f })
        })

        // --- import
        addView(ui.card(spacing = 8) {
            addView(ui.text("Import an MBTiles file", Ui.T.TITLE))
            addView(ui.text("Raster PNG/JPEG/WebP MBTiles (Web Mercator, XYZ/TMS). The file is copied into app storage and works fully offline.", Ui.T.CAPTION))
            addView(ui.button("Choose .mbtiles file", R.drawable.ic_folder, Ui.B.TONAL) { host.pickMbtiles() })
        })

        // --- existing packs
        progressViews = HashMap()
        if (packs.isNotEmpty()) addView(ui.text("Your offline maps", Ui.T.LABEL))
        packs.forEach { pk -> addView(packCard(pk)) }
        addView(ui.card(spacing = 6) {
            addView(ui.text("Browse cache", Ui.T.LABEL))
            val cacheText = ui.text("Calculating…", Ui.T.CAPTION)
            addView(cacheText)
            Async.run({ app.tiles.diskCacheBytes() }) { r -> cacheText.text = "Browse and pre-loaded tiles: ${mb(r.getOrDefault(0))}. Premium expires within 24 hours. Other browse tiles refresh after 7 days; cache limit 300 MB." }
            addView(ui.button("Clear cache", R.drawable.ic_delete, Ui.B.TEXT) {
                ui.confirm("Clear cached maps?", "This also removes pre-loaded 24-hour detail. Saved overview packs stay on the phone.", "Clear") {
                    Async.run({ app.tiles.clearDiskCache(); PremiumRenewal.reschedule(host) }) { reload() }
                }
            })
        })
    }

    private fun askName(s: TileSource, defaultName: String, tiles: Long) {
        ui.prompt("Name this offline map", defaultName) { name ->
            val chosenName = name.ifBlank { defaultName }
            if (premiumCount > 0) ui.confirm("Use OS Premium transactions?",
                "Downloading $premiumCount detail tiles uses transactions from your OS Data Hub plan. Detail expires within 24 hours; overview maps stay saved.",
                "Download") { startDownload(s, chosenName, tiles) }
            else startDownload(s, chosenName, tiles)
        }
    }

    /** Resumes, renews or downloads again the area [pk] already covers, so nothing has to be selected again. */
    private fun downloadAgain(pk: PackMeta, title: String) {
        if (DownloadState.packId != null) { host.toast("Another download is running."); return }
        val start = { host.requestNotificationPermissionIfNeeded(); DownloadService.start(host, pk.id) }
        val tiles = premiumExpiries[pk.id]?.toFetch ?: 0
        if (tiles == 0) { start(); return }
        ui.confirm(title, "This downloads $tiles tiles of ${PremiumRenewal.label(pk)} using OS Premium transactions from your plan. " +
            "They expire 24 hours after download, and TrailMind asks before then.", "Download") { start() }
    }

    private fun chipRow(items: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit): View =
        ui.flow { items.forEach { (label, value) -> addView(ui.chip(label, value == selected, wrap = true) { onPick(value) }) } }

    private fun packCard(pk: PackMeta): View = ui.card(spacing = 6) {
        val active = DownloadState.packId == pk.id
        val retired = TileSources.isRetired(pk.sourceId) && pk.kind == PackKind.DOWNLOAD
        addView(ui.row(spacing = 8) {
            addView(ui.text(pk.name, Ui.T.TITLE), ui.lp(0, weight = 1f))
            addView(ui.chip(if (active) "Downloading" else pk.status.name.lowercase().replaceFirstChar { it.uppercase() }, pk.status == PackStatus.COMPLETE || pk.status == PackStatus.READY))
        })
        val srcName = if (retired) "Retired Japan map (delete when no longer needed)" else if (pk.kind == PackKind.IMPORT) "Imported ${pk.format.uppercase()}" else TileSources.byId(pk.sourceId, app.prefs, packs).name
        addView(ui.text("$srcName · zoom ${pk.minZoom}–${pk.maxZoom} · ${mb(pk.bytes)}", Ui.T.CAPTION))
        if (pk.kind == PackKind.DOWNLOAD) {
            val bar = ui.progress().apply { progress = if (pk.tileTotal > 0) (pk.tileDone * 1000 / pk.tileTotal).toInt() else 0 }
            val label = ui.text("${pk.tileDone} / ${pk.tileTotal} tiles" + if (pk.tileFailed > 0) " · ${pk.tileFailed} failed" else "", Ui.T.CAPTION)
            addView(bar, ui.lp()); addView(label)
            progressViews[pk.id] = bar to label
        }
        pk.message?.let { addView(ui.text(it, Ui.T.CAPTION, p.danger)) }
        val detail = premiumExpiries[pk.id]
        val premiumUntil = detail?.expiresAtMs ?: 0L
        val premiumExpired = pk.premiumMaxZoom > 0 && System.currentTimeMillis() >= premiumUntil
        val premiumPartial = pk.premiumMaxZoom > 0 && !premiumExpired && detail?.complete != true
        val premiumAgeing = pk.premiumMaxZoom > 0 && !premiumExpired && (detail?.toFetch ?: 0) > 0
        val detailLabel = PremiumRenewal.label(pk)
        if (pk.sourceId == TileSources.OS_LEISURE) addView(ui.text("The map outline marks saved overview tiles, not 24-hour detail.", Ui.T.CAPTION))
        if (pk.premiumMaxZoom > 0) addView(ui.text(when {
            !premiumExpired -> "$detailLabel${if (premiumPartial) " (partly loaded)" else ""} until ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(premiumUntil))}"
            pk.premiumMs > 0 -> "$detailLabel has expired. Download it again for another 24 hours."
            else -> "$detailLabel: not loaded"
        }, Ui.T.CAPTION))
        addView(ui.flow(spacing = 4) {
            if (pk.kind == PackKind.DOWNLOAD) {
                val again = when {
                    pk.status != PackStatus.COMPLETE -> "Resume"
                    premiumExpired || premiumPartial -> "Download again"
                    premiumAgeing -> "Renew"
                    else -> null
                }
                if (active) addView(ui.button("Pause", R.drawable.ic_pause, Ui.B.TEXT) { DownloadService.pause(host) })
                else if (again != null && !retired) addView(ui.button(again, if (again == "Resume") R.drawable.ic_play else R.drawable.ic_download, Ui.B.TEXT) {
                    downloadAgain(pk, when (again) {
                        "Renew" -> "Renew for 24 hours?"
                        "Download again" -> "Download again?"
                        else -> "Use OS Premium transactions?"
                    })
                })
            } else {
                addView(ui.button("Use as map", R.drawable.ic_map, Ui.B.TEXT) { host.map.setSource("pack:${pk.id}"); host.showMap() })
            }
            pk.bounds?.let { b -> addView(ui.button("Show", null, Ui.B.TEXT) {
                host.map.setSource(if (pk.kind == PackKind.IMPORT) "pack:${pk.id}" else pk.sourceId)
                host.map.fit(b)
            }) }
            addView(ui.button("Delete", R.drawable.ic_delete, Ui.B.TEXT) {
                if (active) { host.toast("Pause the download first."); return@button }
                ui.confirm("Delete offline map?", "\"${pk.name}\" (${mb(pk.bytes)}) will be removed from this phone.", "Delete") {
                    Async.run({
                        app.tiles.closePack(pk.id)
                        TileProvider.packFile(host, pk.fileName).delete()
                        app.db.deletePack(pk.id)
                        if (app.prefs.baseSourceId == "pack:${pk.id}") app.prefs.baseSourceId = TileSources.OSM
                        app.tiles.reloadPacks()
                        PremiumRenewal.dismiss(host, pk.id)
                        PremiumRenewal.reschedule(host)
                    }) { reload() }
                }
            })
        })
    }

    private fun updateProgress() {
        val id = DownloadState.packId
        if (id == null) { reload(); return }
        val (bar, label) = progressViews[id] ?: run { reload(); return }
        val total = DownloadState.total.coerceAtLeast(1)
        bar.progress = (DownloadState.done * 1000 / total).toInt()
        label.text = "${DownloadState.done} / ${DownloadState.total} tiles" + if (DownloadState.failed > 0) " · ${DownloadState.failed} failed" else ""
    }

    private fun startDownload(s: TileSource, name: String, tiles: Long) {
        val rd = routeData
        val box = countedArea ?: return
        val minZ = minZoom(s)
        val maxZ = maxZoom.coerceAtMost(s.downloadMaxZoom)
        val detailZoom = premiumZooms(s).let { if (it.isEmpty()) 0 else it.last }
        val corridorBuffer = if (rd != null) bufferM else 0.0
        Async.run({
            val fileName = "dl_${System.currentTimeMillis()}.mbtiles"
            MbTiles.create(TileProvider.packFile(host, fileName), name, box, minZ, maxZ, s.attribution, s.grid).close()
            val id = app.db.insertPack(name, PackKind.DOWNLOAD, s.id, fileName, minZ, maxZ, box, rd?.meta?.id,
                corridorBuffer, tiles, PackStatus.QUEUED, "png", s.attribution, detailZoom)
            app.tiles.reloadPacks()
            id
        }) { r ->
            r.onSuccess { id ->
                host.requestNotificationPermissionIfNeeded()
                DownloadService.start(host, id)
                host.toast("Downloading $name in the background")
                reload()
            }.onFailure { host.toast("Could not start download: ${it.message}") }
        }
    }

    companion object {
        /** Typical OS raster PNG tile size; real sizes vary 5–40 KB. */
        const val AVG_TILE_KB = 18.0
        private var premiumProbed = false
        fun mb(bytes: Long) = if (bytes < 1_048_576) "${bytes / 1024} KB" else "%.1f MB".format(bytes / 1_048_576.0)
    }
}

// ====================================================================== assistant

class AssistantPage(host: MainActivity, private val presetRouteId: Long? = null) : Page(host) {
    private var routes: List<RouteMeta> = emptyList()
    private var routeId: Long? = presetRouteId
    private var data: RouteData? = null
    private var startMs: Long = nextQuarterHour()
    private var forecast: PointForecast? = null
    private var facilities: com.trailmind.app.data.SavedFacilities? = null
    private var fetching = false

    override fun onShow() {
        Async.run({ app.db.routes() }) { r ->
            routes = r.getOrDefault(emptyList())
            if (routeId == null) routeId = app.nav.active?.data?.meta?.id ?: routes.firstOrNull()?.id
            load()
        }
    }

    private fun load() {
        val id = routeId ?: run { refresh(); return }
        Async.run({ Triple(app.db.routeData(id), OpenMeteo.saved(host, id), com.trailmind.app.data.OverpassFacilities.saved(host, id)) }) { r ->
            data = r.getOrNull()?.first
            forecast = r.getOrNull()?.second
            facilities = r.getOrNull()?.third
            refresh()
        }
    }

    private fun input(d: RouteData): BriefingInput {
        val start = d.points.first().latLon()
        val date = Instant.ofEpochMilli(startMs).atZone(ZoneId.systemDefault()).toLocalDate()
        return BriefingInput(
            routeName = d.meta.name,
            estimate = HikeEstimator.estimate(d.points, app.prefs.pace),
            start = start,
            end = d.points.last().latLon(),
            maxEleM = d.meta.maxEleM,
            waypointNames = d.waypoints.map { it.name },
            sun = Sun.times(date, start),
            plannedStartMs = startMs,
            imperial = app.prefs.imperial,
            highPoint = HikeEstimator.highPoint(d.points, app.prefs.pace),
            forecast = forecast,
            facilities = facilities?.items.orEmpty(),
            facilitiesPartial = facilities?.partial == true,
        )
    }

    private fun weatherCard(id: Long, hp: HighPoint?): View = ui.card(spacing = 8) {
        addView(ui.text("Mountain weather", Ui.T.TITLE))
        val f = forecast
        addView(ui.text(when {
            hp == null -> "This route has no heights, so there's no high point to forecast."
            fetching -> "Getting the forecast…"
            f == null -> "Get the forecast for the high point (${Units.elevation(hp.eleM, app.prefs.imperial)}) before you go. " +
                "It's saved on the phone, so the briefing below still has it without signal."
            else -> "Saved ${DateUtils.getRelativeTimeSpanString(f.fetchedMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)}. " +
                "The briefing below uses the hour you'd reach the high point."
        }, Ui.T.CAPTION))
        if (hp != null && !fetching) addView(ui.button(if (f == null) "Get forecast" else "Update forecast", R.drawable.ic_download, Ui.B.TONAL) { fetchForecast(id, hp) })
        addView(ui.link(OpenMeteo.ATTRIBUTION) { host.openUrl(OpenMeteo.URL) })
    }

    private fun fetchForecast(id: Long, hp: HighPoint) {
        fetching = true
        refresh()
        Async.run({ OpenMeteo.fetch(host, id, hp.position, hp.eleM) }) { r ->
            fetching = false
            r.onSuccess { if (id == routeId) forecast = it }
                .onFailure { host.toast("Couldn't get the forecast: ${it.message ?: "no connection"}") }
            refresh()
        }
    }

    override fun render(): View = scaffold("Beacon") {
        addView(ui.card(spacing = 8) {
            addView(ui.text("How this works", Ui.T.LABEL))
            addView(ui.text("Beacon builds a briefing on-device from your route, pace settings and sunset time using fixed rules (no AI). " +
                "Only the mountain forecast needs internet, and it's saved for use without signal. " +
                "For a richer write-up, it can hand a prompt to Google AI Edge Gallery, which runs Gemma locally. Edge Gallery has no app-to-app API, so the prompt is copied for you to paste. " +
                "AI output can be wrong – never rely on it for safety decisions.", Ui.T.CAPTION))
        })
        if (routes.isEmpty()) {
            addView(ui.card(spacing = 8) {
                addView(ui.text("Import a route first", Ui.T.TITLE))
                addView(ui.button("Import GPX", R.drawable.ic_upload) { host.pickGpx() })
            })
            return@scaffold
        }
        addView(ui.text("Route", Ui.T.LABEL))
        addView(ui.flow {
            routes.take(12).forEach { r -> addView(ui.chip(r.name, r.id == routeId, wrap = true) { routeId = r.id; load() }) }
        })
        addView(ui.text("Planned start", Ui.T.LABEL))
        addView(ui.flow {
            addView(ui.chip(java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(startMs)), true) { pickTime() })
            addView(ui.chip("Now") { startMs = nextQuarterHour(); refresh() })
            addView(ui.chip("Tomorrow 09:00") { startMs = tomorrowAt(9); refresh() })
        })
        val d = data
        if (d == null || d.meta.id != routeId) { addView(ui.text("Loading…", Ui.T.CAPTION)); return@scaffold }
        val inp = input(d)
        addView(ui.text(startByText(host, d.points, app.prefs.pace, app.prefs.daylightMarginMinutes, startMs), Ui.T.BODY))
        addView(weatherCard(d.meta.id, inp.highPoint))
        addView(ui.card(spacing = 8) {
            addView(ui.text("Offline briefing", Ui.T.TITLE))
            Briefing.ruleBased(inp).forEach { line ->
                val warn = line.startsWith("⚠") || line.contains("after sunset", true) || line.contains("dark", true)
                addView(ui.text("•  $line", Ui.T.BODY, if (warn) p.danger else p.onSurface))
            }
            if (inp.facilities.isNotEmpty()) addView(ui.text(com.trailmind.app.data.OverpassFacilities.ATTRIBUTION, Ui.T.CAPTION))
        })
        val prompt = Briefing.gemmaPrompt(inp)
        addView(ui.card(spacing = 10) {
            addView(ui.text("Ask Gemma on-device", Ui.T.TITLE))
            addView(ui.text(if (host.edgeGalleryInstalled()) "AI Edge Gallery is installed. Tap below, choose AI Chat with a Gemma model, and paste." else
                "AI Edge Gallery isn't installed. You can still copy the prompt into any assistant you trust.", Ui.T.CAPTION))
            addView(ui.button("Copy prompt & open Edge Gallery", R.drawable.ic_sparkle) { host.openEdgeGallery(prompt) })
            addView(ui.actionRow {
                addView(ui.button("Copy", null, Ui.B.TONAL) { host.copy("Beacon prompt", prompt) }, ui.lp(0, weight = 1f))
                addView(ui.button("Share…", R.drawable.ic_share, Ui.B.TONAL) { host.shareText("Hike briefing prompt", prompt) }, ui.lp(0, weight = 1f))
            })
            addView(ui.text(prompt, Ui.T.CAPTION).apply { setTextIsSelectable(true) })
        })
    }

    private fun pickTime() {
        val cal = Calendar.getInstance().apply { timeInMillis = startMs }
        val theme = if (p.night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        android.app.DatePickerDialog(host, theme, { _, y, m, day ->
            android.app.TimePickerDialog(host, theme, { _, h, min ->
                cal.set(y, m, day, h, min, 0)
                startMs = cal.timeInMillis
                refresh()
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), android.text.format.DateFormat.is24HourFormat(host)).also(ui::applyDialogTheme).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).also(ui::applyDialogTheme).show()
    }

    private fun nextQuarterHour(): Long {
        val q = 15 * 60_000L
        return (System.currentTimeMillis() / q + 1) * q
    }

    private fun tomorrowAt(hour: Int): Long = LocalDate.now().plusDays(1).atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}

// ====================================================================== safety

class SafetyPage(host: MainActivity) : Page(host) {
    private val onFix: (Fix) -> Unit = { update() }
    private val onFrontier: () -> Unit = { refresh() }
    // The group reports often; re-render only when what this page shows about it changes.
    private val onGroup: () -> Unit = { if (groupShown != groupSignature()) refresh() }
    private var groupShown: String? = null
    private var grid: TextView? = null
    private var detail: TextView? = null
    private var wordsLabel: TextView? = null
    private var wordsRequest: com.trailmind.app.data.OsNames.Request? = null
    private var wordsJob = 0
    private var wordsError: String? = null
    private val freshnessTick = object : Runnable {
        override fun run() { update(); Async.main.postDelayed(this, 1000) }
    }

    override fun onShow() {
        app.location.addListener(onFix)
        app.frontier.addListener(onFrontier)
        FallAlert.addListener(onFrontier)
        app.group.addListener(onGroup)
        update()
        refresh()
        Async.main.removeCallbacks(freshnessTick)
        Async.main.post(freshnessTick)
    }

    override fun onHide() {
        wordsJob++
        wordsRequest?.cancel()
        wordsRequest = null
        Async.main.removeCallbacks(freshnessTick)
        app.location.removeListener(onFix)
        app.frontier.removeListener(onFrontier)
        FallAlert.removeListener(onFrontier)
        app.group.removeListener(onGroup)
    }

    private fun groupSignature(): String = app.group.let { s ->
        "${s.group?.id}|${s.statusLine()}|${s.members.filter { it.position?.status?.needsHelp == true }.joinToString { s.nameOf(it) }}"
    }

    private fun locationText(f: Fix?): String? {
        f ?: return null
        val ll = LatLon(f.lat, f.lon)
        return buildString {
            OsGrid.fromWgs84(ll)?.format(10)?.let { append("OS grid ref: ").append(it).append('\n') }
            append("Lat/Lon: ").append(Units.latLon(f.lat, f.lon)).append(" (±").append(Units.distance(f.accuracyM.toDouble(), app.prefs.imperial)).append(")\n")
            f.altitudeM?.let { append("Altitude: ").append(Units.elevation(it, app.prefs.imperial)).append('\n') }
            append("Fix time: ").append(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(f.location.time))).append('\n')
            com.trailmind.app.data.What3words.current(f)?.let { append("what3words: ///").append(it.words).append('\n') }
            append(String.format(java.util.Locale.ROOT, "https://www.openstreetmap.org/?mlat=%.5f&mlon=%.5f#map=16/%.5f/%.5f", f.lat, f.lon, f.lat, f.lon))
        }
    }

    override fun render(): View = scaffold("Safety & location") {
        addView(ui.card(spacing = 6) {
            addView(ui.text("Your grid reference", Ui.T.LABEL))
            grid = ui.text("—", Ui.T.DISPLAY).also { it.setTextIsSelectable(true); addView(it) }
            detail = ui.text("", Ui.T.CAPTION).also { addView(it) }
        })
        addView(ui.actionRow {
            addView(ui.button("Copy", null, Ui.B.TONAL) {
                locationText(app.location.latest)?.let { host.copy("My location", it) } ?: host.toast("No GPS fix yet")
            }, ui.lp(0, weight = 1f))
            addView(ui.button("Share", R.drawable.ic_share, Ui.B.TONAL) {
                locationText(app.location.latest)?.let { host.shareText("My location", it) } ?: host.toast("No GPS fix yet")
            }, ui.lp(0, weight = 1f))
        })
        addView(ui.card(spacing = 6) {
            addView(ui.text("what3words", Ui.T.TITLE))
            addView(ui.help("Three words for your current position.", "Lookup sends this GPS position to what3words. It needs internet and your API key. GPS uncertainty may span several 3 m squares. Read back all three words and also give your grid reference or coordinates. Sharing only includes a lookup still in the same square and less than a minute old; emergency actions never wait for the network."))
            wordsLabel = ui.text("", Ui.T.BODY).also { it.setTextIsSelectable(true); addView(it) }
            addView(ui.button(if (wordsRequest == null) "Look up three words" else "Looking up...", R.drawable.ic_search, Ui.B.TONAL) {
                val fix = app.location.latest
                if (fix == null) { host.toast("Wait for a GPS fix first."); return@button }
                val request = com.trailmind.app.data.OsNames.Request()
                wordsRequest = request
                wordsError = null
                val job = ++wordsJob
                refresh()
                Async.run({ com.trailmind.app.data.What3words.locate(fix, app.prefs.what3wordsKey, request) }) { result ->
                    if (job != wordsJob) return@run
                    wordsRequest = null
                    wordsError = result.exceptionOrNull()?.message
                    refresh()
                    update()
                }
            }.apply { isEnabled = wordsRequest == null })
        })
        addView(ui.listItem("Satellites & telemetry", "Live sky view and GPS quality", R.drawable.ic_my_location) { host.push(SatellitePage(host)) })
        addView(frontierCard())
        addView(groupCard())
        addView(sosCard())
        val due = app.prefs.checkInDueMs
        addView(ui.card(spacing = 6) {
            addView(ui.text("Check-in", Ui.T.TITLE))
            addView(ui.text(if (due > 0) "Check-in ${clockTime(host, due)} · ${app.prefs.checkInRoute}" else "No check-in set", Ui.T.BODY))
            addView(ui.text("TrailMind reminds you on this phone. It does not send an SMS for you; Text opens your SMS app for you to send it.", Ui.T.CAPTION))
            addView(ui.actionRow {
                addView(ui.button(if (due > 0) "Edit" else "Set check-in", null, Ui.B.TONAL) {
                    pickCheckIn(host, app.prefs.checkInRoute.ifBlank { app.nav.active?.data?.meta?.name ?: "my walk" }, 60.0,
                        app.prefs.checkInRouteId.takeIf { due > 0 } ?: app.nav.active?.data?.meta?.id ?: 0L) { refresh() }
                }, ui.lp(0, weight = 1f))
                if (due > 0) addView(ui.button("Cancel", R.drawable.ic_close, Ui.B.TEXT) { CheckIn.clear(host); refresh() }, ui.lp(0, weight = 1f))
            })
        })
        val contact = app.prefs.emergencyContact
        addView(ui.button(if (contact.isBlank()) "Text my location…" else "Text location to $contact", R.drawable.ic_sos, Ui.B.OUTLINED) {
            val text = locationText(app.location.latest) ?: "I need help – no GPS fix available."
            val uri = Uri.parse("smsto:" + Uri.encode(contact))
            runCatching { host.startActivity(Intent(Intent.ACTION_SENDTO, uri).putExtra("sms_body", text)) }
                .onFailure { host.toast("No SMS app available") }
        })
        addView(ui.button("Call 999", R.drawable.ic_sos, Ui.B.DANGER) {
            host.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:999")))
        })
        if (TrackingState.status != TrackingState.Status.IDLE) addView(ui.button("Retrace my steps", R.drawable.ic_route, Ui.B.TONAL) {
            if (app.nav.traceBack()) {
                host.toast("Guiding you back along your track to where the hike started.")
                host.showTab(MainActivity.Tab.MAP)
            } else host.toast("Not enough track recorded yet.")
        })
        addView(ui.card(color = p.dangerContainer, spacing = 6) {
            addView(ui.text("In an emergency (UK)", Ui.T.TITLE))
            addView(ui.text("• Call 999 or 112 and ask for Police, then Mountain Rescue.\n" +
                "• Give your grid reference, what happened, number of people and injuries.\n" +
                "• No signal for calls? Register in advance for emergencySMS by texting 'register' to 999.\n" +
                "• Stay put, keep warm, and save battery once help is on the way.\n" +
                "Android also sends your location to UK 999 automatically when you call (Emergency Location Service), where supported.", Ui.T.CAPTION, p.onSurface))
        })
        if (contact.isBlank()) addView(ui.button("Set emergency contact", R.drawable.ic_tune, Ui.B.TEXT) { host.push(SettingsPage(host)) })
    }

    private fun frontierCard(): View = ui.card(spacing = 8) {
        val prefs = app.prefs
        val enabled = prefs.frontierEnabled
        addView(ui.text("Frontier group safety", Ui.T.TITLE))
        addView(ui.text(app.frontier.statusText(), Ui.T.BODY, if (enabled) p.primary else p.muted))
        addView(ui.text(
            "${app.frontier.heartbeatText()} · ${app.frontier.emergencyText()}",
            Ui.T.CAPTION,
        ))
        if (app.frontier.satelliteState.textsOverSatellite || app.frontier.satelliteState.dataAvailable) {
            addView(ui.text(
                "Satellite carries texts, location sharing and some apps. It doesn't carry calls, including 999 calls: text instead.",
                Ui.T.CAPTION,
            ))
        }
        addView(ui.switch("Frontier safety features", enabled) {
            prefs.frontierEnabled = it
            applyFrontierSettings()
        })
        addView(ui.switch("Share my position with my trip group", prefs.frontierHeartbeatsEnabled) {
            prefs.frontierHeartbeatsEnabled = it
            applyFrontierSettings()
        }.apply { isEnabled = enabled })
        addView(ui.switch("Detect falls while recording", prefs.frontierFallDetectionEnabled) {
            prefs.frontierFallDetectionEnabled = it
            applyFrontierSettings()
        }.apply {
            isEnabled = enabled && app.fallMonitor.available
        })
        if (!app.fallMonitor.available) {
            addView(ui.text("Fall detection is unavailable because this phone has no accelerometer and gyroscope pair.", Ui.T.CAPTION))
        }
        addView(ui.switch("Watch for satellite (O2 Satellite)", prefs.frontierSatelliteDataEnabled) {
            prefs.frontierSatelliteDataEnabled = it
            applyFrontierSettings()
        }.apply { isEnabled = enabled })
        addView(ui.text(
            "Where there's no mobile signal, O2 Satellite connects on its own. On satellite TrailMind keeps to texts and small updates: maps, terrain and route search wait for normal signal.",
            Ui.T.CAPTION,
        ))
        if (app.frontier.emergencyText() != "No active emergency") {
            // Same as "I'm OK" on the fall alarm: it also stops the alarm and tells the contact if an SOS went.
            addView(ui.button("Clear Frontier emergency", R.drawable.ic_close, Ui.B.OUTLINED) {
                FallAlert.ok(host)
            })
        }
    }

    private fun applyFrontierSettings() {
        app.frontier.applySettings()
        app.group.settingsChanged()
        TrackingService.send(host, TrackingService.ACTION_REFRESH_FRONTIER)
        refresh()
    }

    private fun groupCard(): View {
        groupShown = groupSignature()
        val sharing = app.group
        val g = sharing.group ?: return groupIntroCard(host) { host.push(GroupPage(host)) }
        return ui.card(spacing = 8) {
            addView(ui.text("Trip group · ${g.name}", Ui.T.TITLE))
            addView(ui.text(sharing.statusLine(), Ui.T.BODY,
                if (sharing.readiness() == com.trailmind.app.frontier.group.GroupSharing.Readiness.READY) p.primary else p.danger))
            sharing.members.filter { it.position?.status?.needsHelp == true }.forEach {
                addView(ui.banner("${sharing.nameOf(it)} needs help. Open the trip group to see where.", danger = true))
            }
            addView(ui.button("Open trip group", null, Ui.B.TONAL) { host.push(GroupPage(host)) })
        }
    }

    private fun sosCard(): View = ui.card(spacing = 8) {
        val prefs = app.prefs
        val contact = prefs.emergencyContact
        val name = FallAlert.contactName(host).ifBlank { "your emergency contact" }
        addView(ui.text("SOS text", Ui.T.TITLE))
        addView(ui.text("After a possible fall TrailMind sounds an alarm and asks if you're OK for ${FallAlert.COUNTDOWN_MS / 1000} seconds. " +
            "Then it texts $name your grid reference, a map link and your battery. One plain text, so it also goes over satellite.", Ui.T.CAPTION))
        if (prefs.frontierEnabled && prefs.frontierFallDetectionEnabled) {
            val nm = Notifications.manager(host)
            if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(Notifications.CH_FALL)?.importance == NotificationManager.IMPORTANCE_NONE)
                addView(ui.banner("Notifications are off, so the fall alarm can't sound.", danger = true))
            else if (Build.VERSION.SDK_INT >= 34 && !nm.canUseFullScreenIntent()) {
                addView(ui.banner("Allow full-screen alerts so the fall alarm shows over the lock screen."))
                addView(ui.button("Allow full-screen alerts", null, Ui.B.TEXT) {
                    runCatching { host.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${host.packageName}"))) }
                })
            }
            if (CheckIn.delayedAlarm(host)) {
                addView(ui.banner("Allow alarms & reminders so the fall alarm acts on time when its countdown ends."))
                addView(ui.button("Allow alarms & reminders", null, Ui.B.TEXT) { requestExactAlarms(host) })
            }
        }
        if (FallAlert.stage(host) != FallAlert.Stage.NONE) addView(ui.button("Open the fall alarm", R.drawable.ic_warning, Ui.B.DANGER) {
            host.startActivity(Intent(host, FallAlertActivity::class.java))
        })
        addView(ui.switch("Send it without asking me", prefs.sosAutoSend && FallAlert.hasSmsPermission(host)) { on ->
            if (!on) { prefs.sosAutoSend = false; refresh() }
            else host.withSmsPermission { prefs.sosAutoSend = true; refresh() }
        }.apply { isEnabled = contact.isNotBlank() })
        addView(ui.text(when {
            contact.isBlank() -> "Set an emergency contact to use this."
            SosText.isEmergencyNumber(contact) -> "Your emergency contact is an emergency number. TrailMind never texts it by itself: use Text 999 below."
            FallAlert.canSendItself(host) -> "On: if you don't answer, TrailMind sends the text itself and keeps trying until it goes."
            else -> "Off: TrailMind gets the text ready and you tap Send in your messages app."
        }, Ui.T.CAPTION))
        if (contact.isNotBlank()) addView(ui.button("Send SOS text to $name", R.drawable.ic_sos, Ui.B.OUTLINED) {
            val text = FallAlert.message(host, FallAlert.HELP)
            if (!FallAlert.canSendItself(host)) { compose(contact, text); return@button }
            ui.confirm("Send SOS text to $name?", text, "Send", danger = true) {
                FallAlert.sendNow(host, FallAlert.HELP)
                host.startActivity(Intent(host, FallAlertActivity::class.java))
            }
        })
        addView(ui.divider())
        addView(ui.text("999 by text (emergencySMS)", Ui.T.TITLE))
        addView(ui.text("Satellite can't carry 999 calls. Register this phone for emergencySMS before you go, and you can text 999 instead.", Ui.T.CAPTION))
        addView(ui.switch("Registered for emergencySMS", prefs.emergencySmsRegistered) {
            prefs.emergencySmsRegistered = it
            refresh()
        })
        addView(if (prefs.emergencySmsRegistered) ui.button("Text 999", null, Ui.B.TONAL) { compose("999", FallAlert.emergencyMessage(host)) }
        else ui.button("Register: text 'register' to 999", null, Ui.B.TONAL) { compose("999", "register") })
    }

    private fun compose(number: String, body: String) {
        runCatching { host.startActivity(FallAlert.composeIntent(number, body)) }.onFailure { host.toast("No SMS app available") }
    }

    private fun update() {
        val f = app.location.latest
        wordsLabel?.setIfChanged(com.trailmind.app.data.What3words.current(f)?.let { "///${it.words}" }
            ?: wordsError ?: if (wordsRequest != null) "Looking up..." else "Not looked up, moved square, or expired. Tap to refresh.")
        if (f == null) { grid?.setIfChanged("No fix"); detail?.setIfChanged("Waiting for GPS. Move to open ground for a better signal."); return }
        val ll = LatLon(f.lat, f.lon)
        grid?.setIfChanged(OsGrid.fromWgs84(ll)?.format(10) ?: Units.latLon(f.lat, f.lon))
        detail?.setIfChanged(buildString {
            append(Units.latLon(f.lat, f.lon)).append(" · ±").append(Units.distance(f.accuracyM.toDouble(), app.prefs.imperial))
            f.altitudeM?.let { append(" · ${Units.elevation(it, app.prefs.imperial)}"); if (f.baroAltitudeM != null) append(" (barometric)") }
            val age = (System.currentTimeMillis() - f.location.time) / 1000
            append(" · ${if (age < 90) "${age}s" else "${age / 60} min"} ago")
            app.baro.summary()?.let { append("\n").append(it) }
        })
    }

    // Setting the same text again every fix would clear a selection made to copy the grid reference.
    private fun TextView.setIfChanged(s: String) { if (text.toString() != s) text = s }
}

// ====================================================================== settings

class SettingsPage(host: MainActivity) : Page(host) {
    private var watchStatus: TextView? = null
    private val onWatch: () -> Unit = { watchStatus?.text = app.watch.statusText() }

    override fun onShow() { app.watch.addListener(onWatch) }
    override fun onHide() { app.watch.removeListener(onWatch) }

    override fun render(): View = scaffold("Settings") {
        val prefs = app.prefs

        addView(ui.card(spacing = 6) {
            addView(ui.text("what3words API", Ui.T.TITLE))
            addView(ui.help("Optional three-word location lookup.", "Use your own what3words API key with convert-to-coordinates and convert-to-3wa access. Pricing and allowances depend on your plan. Requests are made only when you search three words or tap Look up three words in Safety. Keys stay in app-private settings and are not included in backups."))
            val key = ui.input("what3words API key", prefs.what3wordsKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            addView(key, ui.lp())
            addView(ui.button("Save what3words key", null, Ui.B.TONAL) { prefs.what3wordsKey = key.text.toString(); host.toast("what3words key saved") })
            addView(ui.button("Get a what3words key", null, Ui.B.TEXT) { host.openUrl("https://developer.what3words.com/") })
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Appearance", Ui.T.TITLE))
            addView(ui.switch("Red / black night mode", prefs.redNightMode) { host.setRedNightMode(it) })
            addView(ui.text("Reduces coloured light in TrailMind, including maps. System prompts, keyboard and other apps may remain bright. Set screen brightness yourself; this is not a night-vision safety guarantee.", Ui.T.CAPTION))
            addView(ui.help("Menu transparency", "On unfolded phones and wide windows, the rounded menu floats over the map. Text and controls stay opaque. Choose 100% opacity for maximum contrast."))
            val label = ui.text("Menu opacity: ${prefs.menuOpacityPercent}%", Ui.T.LABEL)
            addView(label)
            addView(android.widget.SeekBar(host).apply {
                max = 30
                minimumHeight = host.dp(48)
                progress = prefs.menuOpacityPercent - 70
                contentDescription = "Menu opacity, 70 to 100 percent"
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: android.widget.SeekBar?, value: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        prefs.menuOpacityPercent = value + 70
                        label.text = "Menu opacity: ${value + 70}%"
                        host.updateMenuAppearance()
                    }
                    override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                    override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
                })
            }, ui.lp())
        })

        addView(ui.card(spacing = 10) {
            addView(ui.text("Ordnance Survey maps", Ui.T.TITLE))
            addView(ui.help("Use your own OS maps key.", "Create a free account and API project on the OS Data Hub, add the OS Maps API, and paste the project API key here. The key is stored only on this phone. " +
                "Overview maps (zooms 7–16) stay saved; closer detail uses your plan's allowance and is kept for 24 hours."))
            val key = ui.input("OS Data Hub API key", prefs.osApiKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            addView(key, ui.lp())
            val status = ui.text("", Ui.T.CAPTION)
            addView(ui.actionRow {
                addView(ui.button("Save & test", null) {
                    prefs.osApiKey = key.text.toString().trim()
                    app.tiles.clearErrors()
                    status.text = "Testing…"
                    testKey(status)
                }, ui.lp(0, weight = 1f))
                addView(ui.button("Get a key", null, Ui.B.TONAL) { host.openUrl("https://osdatahub.os.uk/") }, ui.lp(0, weight = 1f))
            })
            addView(status)
        })

        addView(ui.card(spacing = 10) {
            addView(ui.text("Old maps (MapTiler key)", Ui.T.TITLE))
            addView(ui.help("Historic maps with your MapTiler key.", "Scanned Ordnance Survey maps of Great Britain from 1885–1961, including every sheet of the Forest of Dean and the lower Wye, " +
                "are served free by MapTiler Cloud with your own key. Create a free MapTiler account, copy a key from your account page and paste it here: " +
                "the free plan is for personal, non-commercial use. The key is stored only on this phone. " +
                "Then open Map layers → Old maps."))
            val key = ui.input("MapTiler key", prefs.mapTilerKey, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            addView(key, ui.lp())
            val status = ui.text("", Ui.T.CAPTION)
            addView(ui.actionRow {
                addView(ui.button("Save & test", null) {
                    prefs.mapTilerKey = key.text.toString().trim()
                    app.tiles.clearErrors()
                    status.text = "Testing…"
                    testMapTilerKey(status)
                }, ui.lp(0, weight = 1f))
                addView(ui.button("Get a key", null, Ui.B.TONAL) { host.openUrl(TileSources.MAPTILER_CLOUD_URL) }, ui.lp(0, weight = 1f))
            })
            addView(status)
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Strava", Ui.T.TITLE))
            val who = app.strava.athlete()
            addView(ui.text(when {
                app.strava.linked -> "Linked as ${who?.display ?: "your account"}. " +
                    if (prefs.stravaAuto) "Finished hikes are posted automatically." else "Automatic posting is off."
                app.strava.needsReconnect -> "Strava stopped accepting TrailMind. Connect again to carry on posting."
                else -> "Post each finished hike to your Strava account automatically. This needs a Strava subscription; without one, every hike's page has Upload to Strava."
            }, Ui.T.CAPTION))
            addView(ui.button(if (app.strava.linked) "Manage Strava" else "Set up Strava", R.drawable.ic_upload, Ui.B.TONAL) { host.push(StravaPage(host)) })
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Recording", Ui.T.TITLE))
            addView(ui.switch("Pause the hike when I get in a vehicle", prefs.autoPauseInVehicle) { prefs.autoPauseInVehicle = it })
            addView(ui.help("Leave vehicle journeys out of hikes.", "If the phone keeps moving faster than about 22 km/h (14 mph) for half a minute, TrailMind pauses the hike, " +
                "leaves the drive out of your track and time, switches the GPS off and tells you. Tap Resume when you are back on foot. " +
                "Turn it off if you cycle or ski."))
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Units & pace", Ui.T.TITLE))
            addView(ui.help("Choose units and walking estimates.", "Flat speed is your normal walking pace. The conditions/group factor increases estimated time for rough ground, bad weather or a slower party. Estimates are not guarantees; allow extra time for stops."))
            addView(ui.switch("Miles and feet", prefs.imperial) { prefs.imperial = it; app.nav.settingsChanged(); host.map.refreshPlannerDisplay(); refresh() })
            addView(ui.text("Flat walking speed", Ui.T.LABEL))
            addView(chips(listOf(3.5, 4.0, 4.5, 5.0, 5.5, 6.0).map { Units.speedKmh(it / 3.6, prefs.imperial) to it }, prefs.flatSpeedKmh) {
                prefs.flatSpeedKmh = it; app.nav.settingsChanged(); host.map.refreshPlannerDisplay(); refresh()
            })
            addView(ui.text("Conditions / group factor", Ui.T.LABEL))
            addView(chips(listOf("Good ×1.0" to 1.0, "Wet ×1.15" to 1.15, "Rough ×1.3" to 1.3, "Snow/slow ×1.5" to 1.5), prefs.conditionsFactor) {
                prefs.conditionsFactor = it; app.nav.settingsChanged(); host.map.refreshPlannerDisplay(); refresh()
            })
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Navigation", Ui.T.TITLE))
            addView(ui.text("Off-route alert distance", Ui.T.LABEL))
            addView(chips(listOf(30, 60, 100, 150).map { Units.distance(it.toDouble(), prefs.imperial) to it.toDouble() }, prefs.offRouteThresholdM.toDouble()) {
                prefs.offRouteThresholdM = it.toInt(); app.nav.settingsChanged(); refresh()
            })
            addView(ui.help("Alert when you leave the route.", "Alerts need 3 consecutive GPS fixes beyond this distance (after allowing for GPS accuracy), then vibrate and notify."))
            addView(ui.text("Daylight margin", Ui.T.LABEL))
            addView(ui.help("Allow time before sunset.", "Adds a daylight safety margin when checking your likely finish time. This does not account for local shade or poor visibility; carry a torch."))
            addView(chips(listOf(0, 30, 60).map { "$it min" to it.toDouble() }, prefs.daylightMarginMinutes.toDouble()) {
                prefs.daylightMarginMinutes = it.toInt(); app.nav.settingsChanged(); refresh()
            })
            addView(ui.switch("Offline only (never use mobile data for maps)", prefs.offlineOnly) { prefs.offlineOnly = it; app.tiles.clearErrors() })
        })

        addView(ui.card(spacing = 8) {
            addView(ui.text("Watch companion", Ui.T.TITLE))
            addView(ui.help("Maps and guidance on your Wear OS watch.", "Shows the map, hike stats, route guidance and off-route alerts on a Wear OS watch such as a Galaxy Watch4, " +
                "over Bluetooth with no Google services. Install TrailMind on the watch too. It works while this app is open or a hike is recording."))
            addView(ui.switch("Connect to my watch", prefs.watchEnabled) { on ->
                if (!on) { prefs.watchEnabled = false; app.watch.refresh(); refresh() }
                else host.withBluetoothPermission { prefs.watchEnabled = true; app.watch.refresh(); refresh() }
            })
            if (prefs.watchEnabled) {
                val devices = app.watch.bondedDevices()
                addView(ui.text("Your watch", Ui.T.LABEL))
                if (devices.isEmpty()) addView(ui.text("No paired Bluetooth devices. Pair the watch with this phone first (Galaxy Wearable app).", Ui.T.CAPTION))
                else addView(ui.flow {
                    devices.forEach { (name, address) ->
                        addView(ui.chip(name, address.equals(prefs.watchAddress, ignoreCase = true), wrap = true) {
                            prefs.watchAddress = address; app.watch.refresh(); refresh()
                        })
                    }
                })
                watchStatus = ui.text(app.watch.statusText(), Ui.T.CAPTION).also { addView(it) }
            }
        })

        addView(ui.card(spacing = 8) {
            addView(ui.text("Emergency contact", Ui.T.TITLE))
            val name = ui.input("Contact name", prefs.emergencyContactName)
            val phone = ui.input("Phone number for location SMS", prefs.emergencyContact, InputType.TYPE_CLASS_PHONE)
            addView(name, ui.lp())
            addView(phone, ui.lp())
            addView(ui.button("Save contact", null, Ui.B.TONAL) {
                prefs.emergencyContactName = name.text.toString().trim()
                prefs.emergencyContact = phone.text.toString().trim()
                host.toast("Saved")
            })
        })

        addView(ui.card(spacing = 8) {
            addView(ui.text("Custom tile source (advanced)", Ui.T.TITLE))
            addView(ui.text("An XYZ raster template such as https://example.com/{z}/{x}/{y}.png ({s}, {-y} and {key} are supported). You must follow the provider's terms. " +
                "Hosts whose policies forbid bulk downloads (e.g. openstreetmap.org, OpenTopoMap) can be browsed but never downloaded.", Ui.T.CAPTION))
            val name = ui.input("e.g. My local map", prefs.customName)
            val template = ui.input("https://…/{z}/{x}/{y}.png", prefs.customTemplate, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            val attribution = ui.input("e.g. © Provider name", prefs.customAttribution)
            val maxZ = ui.input("18", prefs.customMaxZoom.toString(), InputType.TYPE_CLASS_NUMBER)
            listOf("Name" to name, "URL template" to template, "Attribution (required by most licences)" to attribution, "Max zoom" to maxZ).forEach { (label, input) ->
                addView(ui.text(label, Ui.T.LABEL))
                addView(input, ui.lp())
            }
            var allow = prefs.customOfflineAllowed
            addView(ui.switch("Its licence allows me to store tiles offline", allow) { allow = it })
            val err = ui.text("", Ui.T.CAPTION, p.danger)
            addView(err)
            addView(ui.row {
                addView(ui.button("Save source", null, Ui.B.TONAL) {
                    val t = template.text.toString().trim()
                    val problem = if (t.isBlank()) null else TilePolicy.validateTemplate(t)
                    if (problem != null) { err.text = problem; return@button }
                    prefs.customName = name.text.toString().trim()
                    prefs.customTemplate = t
                    prefs.customAttribution = attribution.text.toString().trim()
                    prefs.customMaxZoom = maxZ.text.toString().toIntOrNull()?.coerceIn(1, TilePolicy.MAX_ZOOM) ?: 18
                    prefs.customOfflineAllowed = allow
                    err.text = if (t.isNotBlank() && TilePolicy.isBulkDownloadForbidden(t)) "Saved. This host forbids bulk downloads, so it's browse-only." else ""
                    host.toast(if (t.isBlank()) "Custom source removed" else "Saved – pick it from the map layers button")
                }, ui.lp(0, weight = 1f))
            })
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("About", Ui.T.TITLE))
            addView(ui.text("TrailMind ${app.versionName} · personal offline-first hiking app.\n" +
                "Map data: © OpenStreetMap contributors (ODbL); Contains OS data © Crown copyright and database rights (OS OpenData under the Open Government Licence; OS Premium under your OS Data Hub plan).\n" +
                "Old maps: Ordnance Survey, scanned by the National Library of Scotland (maps.nls.uk), CC BY 3.0, hosted by MapTiler.\n" +
                "Routes found with Waymarked Trails; their heights: ASTER GDEM is a product of METI and NASA.\n" +
                "Weather data by Open-Meteo.com (CC BY 4.0).\n" +
                "1 m LiDAR terrain for England, under the Open Government Licence: © Environment Agency copyright and/or database right 2022. All rights reserved.\n" +
                "Icons: Material Symbols (Apache 2.0).\n" +
                "Estimates use Naismith's rule with Langmuir corrections and Tobler's hiking function; they exclude breaks.", Ui.T.CAPTION))
            addView(ui.actionRow {
                addView(ui.button("OS terms", null, Ui.B.TEXT) { host.openUrl(TileSources.OS_TERMS_URL) }, ui.lp(0, weight = 1f))
                addView(ui.button("Report an OS map error", null, Ui.B.TEXT) { host.openUrl(TileSources.OS_ERRORS_URL) }, ui.lp(0, weight = 1f))
            })
            addView(ui.actionRow {
                addView(ui.button("OpenStreetMap copyright", null, Ui.B.TEXT) { host.openUrl(TileSources.OSM_COPYRIGHT_URL) }, ui.lp(0, weight = 1f))
                addView(ui.button("Report an OpenStreetMap issue", null, Ui.B.TEXT) { host.openUrl(TileSources.OSM_FIX_THE_MAP_URL) }, ui.lp(0, weight = 1f))
            })
            addView(ui.button("Weather data licence (CC BY 4.0)", null, Ui.B.TEXT) { host.openUrl(OpenMeteo.LICENCE_URL) })
            addView(ui.button("Old maps: National Library of Scotland", null, Ui.B.TEXT) { host.openUrl(TileSources.NLS_MAPS_URL) })
            addView(ui.button("LiDAR licence (Open Government Licence)", null, Ui.B.TEXT) { host.openUrl(LidarProvider.LICENCE_URL) })
            addView(ui.button("Show safety introduction", null, Ui.B.TEXT) { host.push(OnboardingPage(host).also { app.prefs.onboardingAccepted = true }) })
        })

        addView(ui.card(spacing = 6) {
            addView(ui.text("Privacy", Ui.T.TITLE))
            addView(ui.text("No accounts, ads or analytics, and no backups: your routes, hikes, emergency contact and OS key stay on this phone. " +
                "To show maps, terrain, place names, forecasts, routes and facilities, TrailMind sends the map area or points involved to that service: " +
                "Ordnance Survey, OpenStreetMap, MapTiler (old maps, with your own key), what3words (only on explicit lookup with your own key), Mapzen terrain tiles on Amazon Web Services, the Environment Agency (LiDAR), Open-Meteo, BRouter, Waymarked Trails, Overpass or your custom map source. " +
                "Your location is texted only to the contact you choose: when you send it or, if you turn it on, after an unanswered fall alarm. " +
                "In a trip group it also goes, encrypted with the group's code, straight to the group's phones over Bluetooth, never to a server. " +
                "The watch link is Bluetooth between your own devices.", Ui.T.CAPTION))
        })
    }

    private fun chips(items: List<Pair<String, Double>>, selected: Double, onPick: (Double) -> Unit): View =
        ui.flow { items.forEach { (label, v) -> addView(ui.chip(label, kotlin.math.abs(v - selected) < 1e-6) { onPick(v) }) } }

    private fun testMapTilerKey(status: TextView) {
        val source = TileSources.historic().first { it.id == TileSources.NLS_1900S }
        Async.run({ app.tiles.fetchNetwork(source, TileKey(6, 31, 20)) }) { r ->
            status.text = when (val result = r.getOrNull()) {
                is TileProvider.Fetch.Ok -> "✓ Key works. Choose an old map under Map layers → Old maps."
                is TileProvider.Fetch.Http -> when (result.code) {
                    401, 403 -> "✗ Key rejected (HTTP ${result.code}). Check you copied the whole key from MapTiler Cloud."
                    429 -> "✗ Over MapTiler's free allowance (HTTP 429). Try again later."
                    else -> "✗ MapTiler returned HTTP ${result.code}."
                }
                TileProvider.Fetch.NoKey -> "No key entered."
                TileProvider.Fetch.NoNetwork -> "No internet connection (or offline-only mode is on)."
                is TileProvider.Fetch.Error -> "✗ ${result.message}"
                null -> "✗ ${r.exceptionOrNull()?.message}"
            }
            host.map.setSource(app.prefs.baseSourceId)
        }
    }

    private fun testKey(status: TextView) {
        val source = TileSources.builtIns().first { it.id == TileSources.OS_OUTDOOR }
        Async.run({
            // One overview tile over Great Britain (zoom 7, OpenData), then one Premium tile to learn the plan.
            val open = app.tiles.fetchNetwork(source, TileKey(7, 63, 41))
            val premium = if (open is TileProvider.Fetch.Ok) app.tiles.fetchNetwork(source, TileKey(17, 64462, 41754)) else null
            open to premium
        }) { r ->
            val (open, premium) = r.getOrNull() ?: (null to null)
            if (premium is TileProvider.Fetch.Ok) app.prefs.osPremium = true
            else if (premium is TileProvider.Fetch.Http && premium.code == 403) app.prefs.osPremium = false
            status.text = when (open) {
                is TileProvider.Fetch.Ok -> when {
                    premium is TileProvider.Fetch.Ok -> "✓ Key works, with OS Premium: every zoom. Choose an OS map from the layers button."
                    premium is TileProvider.Fetch.Http && premium.code == 403 ->
                        "✓ Key works for overview maps: zooms 7–16. Closer zooms show zoom 16 enlarged. Choose an OS map from the layers button."
                    else -> "✓ Key works. Choose an OS map from the layers button."
                }
                is TileProvider.Fetch.Http -> when (open.code) {
                    401, 403 -> "✗ Key rejected (HTTP ${open.code}). Check the OS Maps API is added to your Data Hub project."
                    429 -> "✗ Rate limited (HTTP 429). Try again later."
                    else -> "✗ OS server returned HTTP ${open.code}."
                }
                TileProvider.Fetch.NoKey -> "No key entered."
                TileProvider.Fetch.NoNetwork -> "No internet connection (or offline-only mode is on)."
                is TileProvider.Fetch.Error -> "✗ ${open.message}"
                null -> "✗ ${r.exceptionOrNull()?.message}"
            }
            host.map.setSource(app.prefs.baseSourceId)
        }
    }
}
