package com.trailmind.app.ui

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.trailmind.app.R
import com.trailmind.app.location.Fix
import com.trailmind.app.nav.NavigationController
import com.trailmind.core.format.Units
import com.trailmind.core.geo.Geo
import com.trailmind.core.geo.LatLon
import com.trailmind.core.geo.OsGrid
import com.trailmind.core.geo.Sun
import java.text.DateFormat
import java.util.Date

private fun timeOf(ms: Long?): String = ms?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) } ?: "—"

// ====================================================================== compass

class CompassPage(host: MainActivity) : Page(host) {
    private var dial: CompassView? = null
    private var headingText: TextView? = null
    private var targetText: TextView? = null
    private var posText: TextView? = null
    private var gridText: TextView? = null
    private var sunText: TextView? = null
    private var calibrate: View? = null
    private var interference: View? = null

    private val onHeading: () -> Unit = { updateHeading() }
    private val onFix: (Fix) -> Unit = { update() }
    private val onNav: () -> Unit = { update() }

    override fun onShow() {
        host.addHeadingListener(onHeading)
        app.location.addListener(onFix)
        app.nav.addListener(onNav)
        update()
    }

    override fun onHide() {
        host.removeHeadingListener(onHeading)
        app.location.removeListener(onFix)
        app.nav.removeListener(onNav)
    }

    override fun render(): View = scaffold("Compass") {
        addView(ui.listItem("Satellites & telemetry", "Sky view and GPS quality", R.drawable.ic_my_location) { host.push(SatellitePage(host)) })
        if (!host.compass.available) addView(ui.banner("This device has no magnetometer, so the compass is unavailable. Use GPS bearing while moving.", danger = true))
        calibrate = ui.banner("Compass accuracy is low. Move the phone in a figure-of-eight away from metal, magnets and the phone case clasp.").also {
            it.visibility = View.GONE; addView(it)
        }
        interference = ui.banner("Magnetic interference: the compass may be wrong here. Move away from metal, magnets and electronics, then move the phone in a figure-of-eight.").also {
            it.visibility = View.GONE; addView(it)
        }
        addView(ui.card(padding = 12) {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(CompassView(host).also { dial = it })
            headingText = ui.text("", Ui.T.CAPTION).apply { gravity = Gravity.CENTER }
            addView(headingText, ui.lp())
        })
        targetText = ui.text("", Ui.T.BODY)
        addView(ui.card(spacing = 4) {
            addView(ui.text("Bearing to", Ui.T.LABEL))
            addView(targetText)
        })
        addView(ui.card(spacing = 4) {
            addView(ui.text("Your position", Ui.T.LABEL))
            gridText = ui.text("", Ui.T.HEADLINE).also { addView(it) }
            posText = ui.text("", Ui.T.CAPTION).also { addView(it) }
        })
        sunText = ui.text("", Ui.T.BODY)
        addView(ui.card(spacing = 4) {
            addView(ui.text("Daylight", Ui.T.LABEL))
            addView(sunText)
        })
        addView(ui.text("Hold the phone flat, or upright with its back facing the way you look. Headings are true north (magnetic declination from your GPS position is applied). Grid references are OSGB36 (±5 m conversion) and only valid in Great Britain.", Ui.T.CAPTION))
    }

    private fun TextView.show(value: CharSequence) {
        if (!android.text.TextUtils.equals(text, value)) text = value
    }

    private fun updateHeading() {
        val d = dial ?: return
        val heading = host.headingDeg
        d.headingDeg = heading
        d.unreliable = host.compassUnreliable || host.compassDisturbed
        calibrate?.visibility = if (host.compassUnreliable && heading != null) View.VISIBLE else View.GONE
        interference?.visibility = if (host.compassDisturbed && !host.compassUnreliable && heading != null) View.VISIBLE else View.GONE
        headingText?.show(heading?.let {
            "True ${Units.bearing(it)} · magnetic ${Units.bearing(Geo.normalizeDeg(it - host.compass.declinationDeg))} · declination ${"%.1f".format(host.compass.declinationDeg)}°"
        } ?: "Waiting for compass…")
    }

    private fun update() {
        val d = dial ?: return
        updateHeading()
        val f = app.location.latest
        val imperial = app.prefs.imperial
        if (f == null) {
            gridText?.show("No GPS fix")
            posText?.show(if (host.hasLocationPermission()) "Go outside with a clear view of the sky." else "Location permission is off.")
        } else {
            val here = LatLon(f.lat, f.lon)
            gridText?.show(OsGrid.fromWgs84(here)?.format(10) ?: Units.latLon(f.lat, f.lon))
            posText?.show(buildString {
                append(Units.latLon(f.lat, f.lon)).append(" · ±").append(Units.distance(f.accuracyM.toDouble(), imperial))
                f.altitudeM?.let {
                    append(" · alt ${Units.elevation(it, imperial)}")
                    if (f.baroAltitudeM != null) append(" (barometric)")
                    if (!f.altitudeIsMsl) append(" (GPS ellipsoid, ~50 m high)")
                }
                append(" · fix ${timeOf(f.location.time)}")
            })
            val sun = Sun.today(here)
            sunText?.show(when {
                sun.polarDay -> "Sun up all day"
                sun.polarNight -> "Sun down all day"
                else -> {
                    val left = sun.sunsetMs?.let { it - System.currentTimeMillis() }
                    "Sunrise ${timeOf(sun.sunriseMs)} · sunset ${timeOf(sun.sunsetMs)}" +
                        (left?.let { if (it > 0) " · ${Units.duration(it)} of daylight left" else " · after sunset" } ?: "")
                }
            })
        }

        val target = app.nav.target
        val next = app.nav.fix?.nextWaypoint
        val route = app.nav.active
        targetText?.show(when {
            f == null -> "Needs a GPS fix."
            target != null -> {
                val b = Geo.bearingDeg(LatLon(f.lat, f.lon), target)
                d.targetBearingDeg = b
                "Map target: ${Units.bearing(b)} ${Geo.cardinal(b)} · ${Units.distance(Geo.distanceM(LatLon(f.lat, f.lon), target), imperial)} (straight line)"
            }
            next != null -> {
                d.targetBearingDeg = next.bearingDeg
                "${next.waypoint.name}: ${Units.bearing(next.bearingDeg)} ${Geo.cardinal(next.bearingDeg)} · ${Units.distance(next.directM, imperial)} direct"
            }
            route != null && app.nav.fix != null -> {
                val fx = app.nav.fix!!
                d.targetBearingDeg = fx.routeBearingDeg
                "Route heads ${Units.bearing(fx.routeBearingDeg)} ${Geo.cardinal(fx.routeBearingDeg)} here" +
                    if (app.nav.offRoute) " · you are ${Units.distance(fx.offRouteM, imperial)} off route" else ""
            }
            else -> { d.targetBearingDeg = null; "Long-press the map to set a target, or follow a route." }
        })
        if (target == null && next == null && (route == null || app.nav.fix == null)) d.targetBearingDeg = null
    }
}

// ====================================================================== more (cover screen)

class MorePage(host: MainActivity) : Page(host) {
    override fun render(): View = scaffold("More") {
        addView(ui.listItem("Field communications", "LAN push-to-talk, chat and radio links", R.drawable.ic_share) { host.push(CommsPage(host)) })
        addView(ui.listItem("LoRa / Meshtastic", "Your own radio, or isolated protocol simulation", R.drawable.ic_share) { host.push(MeshRadioPage(host)) })
        addView(ui.listItem("3D terrain & route", "Elevation-based view of the current map area", R.drawable.ic_map) { host.push(TerrainPage(host)) })
        addView(ui.listItem("Offline maps", "Maps for use without signal", R.drawable.ic_download, info = "Download licensed OS areas or route corridors, or import MBTiles. Some premium detail expires after 24 hours. OpenStreetMap cannot be bulk downloaded.") { host.push(OfflinePage(host)) })
        addView(ui.listItem("Beacon", "Prepare for your walk", R.drawable.ic_sparkle, info = "A rule-based hike briefing with mountain weather and a prompt you can use with an on-device Gemma model. Weather needs a connection to refresh; saved briefings remain available offline.") { host.push(AssistantPage(host)) })
        addView(ui.listItem("Safety & location", "Your position and emergency tools", R.drawable.ic_sos, info = "Read or share coordinates, grid references and optional what3words. Set a check-in, manage fall alerts or prepare an emergency message. Emergency information remains visible without opening help.") { host.push(SafetyPage(host)) })
        addView(ui.listItem("Satellites & telemetry", "Live sky view", R.drawable.ic_my_location, info = "See satellites reported by the GNSS receiver, those used in the fix, signal strength, accuracy and available altitude or pressure data. Requires precise location permission.") { host.push(SatellitePage(host)) })
        addView(ui.listItem("Settings", "Personalise TrailMind", R.drawable.ic_tune, info = "Set API keys, menu transparency, units, pace, route alerts, recording preferences and your emergency contact.") { host.push(SettingsPage(host)) })
        if (!host.wide) addView(ui.text("Unfold your phone for a side-by-side map and panel layout.", Ui.T.CAPTION))
    }
}

// ====================================================================== dashboard (wide layout, map tab)

class DashboardPage(host: MainActivity) : Page(host) {
    private var shown: String? = null
    private var profile: ElevationProfileView? = null
    // Every GPS fix notifies; only rebuild when something on this page would actually change.
    private val onNav: () -> Unit = {
        profile?.cursorM = app.nav.fix?.alongM
        if (signature() != shown) refresh()
    }
    override fun onShow() { app.nav.addListener(onNav) }
    override fun onHide() { app.nav.removeListener(onNav) }

    private fun signature(): String {
        val f = app.location.latest
        return listOf(app.nav.active?.data?.meta?.id, app.prefs.imperial, f?.accuracyM?.toInt(), f?.altitudeM?.toInt(),
            f?.let { OsGrid.fromWgs84(LatLon(it.lat, it.lon))?.format(8) }).joinToString("|")
    }

    override fun render(): View = scaffold("TrailMind", back = false) {
        shown = signature()
        profile = null
        val imperial = app.prefs.imperial
        val route = app.nav.active
        val f = app.location.latest
        addView(ui.card(spacing = 6) {
            addView(ui.text("Now", Ui.T.LABEL))
            if (f != null) {
                val here = LatLon(f.lat, f.lon)
                addView(ui.text(OsGrid.fromWgs84(here)?.format(8) ?: Units.latLon(f.lat, f.lon), Ui.T.TITLE))
                val sun = Sun.today(here)
                addView(ui.text("±" + Units.distance(f.accuracyM.toDouble(), imperial) + (f.altitudeM?.let { " · ${Units.elevation(it, imperial)}" } ?: "") +
                    " · sunset ${timeOf(sun.sunsetMs)}", Ui.T.CAPTION))
            } else addView(ui.text("Waiting for GPS…", Ui.T.CAPTION))
        })
        if (route != null) {
            addView(ui.card(spacing = 8) {
                addView(ui.text("Following", Ui.T.LABEL))
                addView(ui.text(route.data.meta.name, Ui.T.TITLE))
                addView(ui.statGrid(listOf(
                    "Distance" to Units.distance(route.guide.totalM, imperial),
                    "Ascent" to "↑" + Units.elevation(route.estimate.ascentM, imperial),
                    "Plan" to Units.minutes(route.estimate.planningMinutes),
                )))
                addView(ElevationProfileView(host, imperial).also { it.setPoints(route.data.points); it.cursorM = app.nav.fix?.alongM; profile = it })
                if (route.data.meta.id == NavigationController.TRACBACK_ID) {
                    addView(ui.button("Stop retracing", R.drawable.ic_close, Ui.B.TONAL) { app.nav.stopFollowing() })
                } else {
                    addView(ui.button("Route details", R.drawable.ic_route, Ui.B.TONAL) { host.push(RouteDetailPage(host, route.data.meta.id)) })
                }
            })
        } else {
            addView(ui.card(spacing = 10) {
                addView(ui.text("No route loaded", Ui.T.TITLE))
                addView(ui.text("Import a GPX to follow it, or just start recording.", Ui.T.CAPTION))
                addView(ui.button("Import GPX", R.drawable.ic_upload) { host.pickGpx() })
            })
        }
        addView(ui.column(spacing = 8) {
            addView(ui.button("Offline maps", R.drawable.ic_download, Ui.B.OUTLINED) { host.push(OfflinePage(host)) }, ui.lp())
            addView(ui.button("Briefing", R.drawable.ic_sparkle, Ui.B.OUTLINED) { host.push(AssistantPage(host)) }, ui.lp())
        })
        addView(ui.help("Map shortcuts", "Long-press the map to set a go-to point. Tap the GPS chip for your grid reference and safety tools."))
    }
}

// ====================================================================== onboarding

class OnboardingPage(host: MainActivity) : Page(host) {
    override fun render(): View = scaffold("Welcome to TrailMind", back = false) {
        addView(ui.text("A personal, offline-first hiking companion.", Ui.T.TITLE))
        addView(ui.card(spacing = 10) {
            listOf(
                R.drawable.ic_map to "Maps: OpenStreetMap for browsing, Ordnance Survey maps with your own free OS Data Hub key, and offline map packs.",
                R.drawable.ic_route to "Import GPX routes, see time and climb estimates, and get off-route alerts while following them.",
                R.drawable.ic_walk to "Record hikes with GPS (works with the screen off), then export GPX for Strava or anything else.",
                R.drawable.ic_compass to "Compass, OS grid references and sunset times — all on-device.",
            ).forEach { (icon, text) ->
                addView(ui.row(spacing = 12, gravity = Gravity.TOP) {
                    addView(android.widget.ImageView(host).apply { setImageDrawable(host.getDrawable(icon)?.mutate()?.apply { setTint(p.primary) }) },
                        LinearLayout.LayoutParams(host.dp(24), host.dp(24)))
                    addView(ui.text(text), ui.lp(0, weight = 1f))
                })
            }
        })
        addView(ui.banner("Safety: TrailMind is an aid, not a replacement for a paper map, compass and the skills to use them. GPS, batteries and phone signal fail. " +
            "Check the weather, tell someone your plans, and in the UK call 999 or 112 and ask for Police, then Mountain Rescue.", danger = true))
        addView(ui.text("Privacy: no accounts, ads or analytics. Your routes, hikes and contacts stay on this phone. Maps, search, weather and route tools send only the area or points they need to their provider. " +
            "Your location is texted only to your chosen contact: when you send it, or after a fall alarm if you turn that on. " +
            "If you join a trip group, it is also shared, encrypted, with the group's phones over Bluetooth.", Ui.T.CAPTION))
        addView(ui.button("I understand – continue", R.drawable.ic_play) {
            app.prefs.onboardingAccepted = true
            host.pop()
            host.handlePendingIntent()
            host.withLocationPermission { host.map.locate() }
        })
    }
}
