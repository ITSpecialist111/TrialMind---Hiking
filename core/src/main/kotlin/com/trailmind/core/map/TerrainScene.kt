package com.trailmind.core.map

import com.trailmind.core.geo.Geo
import com.trailmind.core.geo.LatLon
import kotlin.math.*

/** A bounded, metric DEM patch. Unknown heights remain holes, never invented flat ground. */
class TerrainScene(val centre: LatLon, val spanM: Double, val size: Int, val heights: List<Double?>) {
    init {
        require(centre.isValid && abs(centre.lat) <= 80)
        require(spanM in 500.0..8000.0 && size in 2..81 && heights.size == size * size)
        require(heights.all { it == null || it.isFinite() })
    }

    val baseM = heights.filterNotNull().minOrNull() ?: 0.0
    val available = heights.count { it != null }
    val spacingM = spanM / (size - 1)

    fun point(row: Int, col: Int) = coordinate(centre, (col.toDouble() / (size - 1) - 0.5) * spanM,
        (0.5 - row.toDouble() / (size - 1)) * spanM)

    fun local(at: LatLon): Pair<Double, Double> {
        val dl = ((at.lon - centre.lon + 540) % 360) - 180
        return Math.toRadians(dl) * Geo.EARTH_RADIUS_M * cos(Math.toRadians(centre.lat)) to
            Math.toRadians(at.lat - centre.lat) * Geo.EARTH_RADIUS_M
    }

    fun height(at: LatLon): Double? {
        val (east, north) = local(at)
        val x = (east / spanM + 0.5) * (size - 1)
        val y = (0.5 - north / spanM) * (size - 1)
        if (x !in 0.0..(size - 1).toDouble() || y !in 0.0..(size - 1).toDouble()) return null
        val col = floor(x).toInt().coerceAtMost(size - 2)
        val row = floor(y).toInt().coerceAtMost(size - 2)
        val a = heights[row * size + col] ?: return null
        val b = heights[row * size + col + 1] ?: return null
        val c = heights[(row + 1) * size + col] ?: return null
        val d = heights[(row + 1) * size + col + 1] ?: return null
        val fx = x - col
        val fy = y - row
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
    }

    data class Projected(val x: Double, val y: Double, val depth: Double)

    /** Perspective camera looking at the patch centre, with true (1:1) vertical scale. */
    fun project(east: Double, north: Double, heightM: Double, bearing: Double, pitch: Double, zoom: Double): Projected? {
        require(pitch in 15.0..85.0 && zoom in 0.5..2.0)
        val b = Math.toRadians(bearing)
        val p = Math.toRadians(pitch)
        val right = east * cos(b) - north * sin(b)
        val forward = east * sin(b) + north * cos(b)
        val up = heightM - baseM
        val depth = spanM * 1.8 / zoom + forward * cos(p) - up * sin(p)
        if (depth < spanM * 0.05) return null
        return Projected(right / depth, (-forward * sin(p) - up * cos(p)) / depth, depth)
    }

    companion object {
        fun coordinate(centre: LatLon, east: Double, north: Double): LatLon {
            val lat = centre.lat + Math.toDegrees(north / Geo.EARTH_RADIUS_M)
            val lon = centre.lon + Math.toDegrees(east / (Geo.EARTH_RADIUS_M * cos(Math.toRadians(centre.lat))))
            return LatLon(lat, ((lon + 540) % 360) - 180)
        }

        fun load(centre: LatLon, spanM: Double, size: Int = 49, sample: (LatLon) -> Double?): TerrainScene {
            require(centre.isValid && abs(centre.lat) <= 80 && spanM in 500.0..8000.0 && size in 2..81)
            val heights = List(size * size) { i ->
                sample(coordinate(centre, ((i % size).toDouble() / (size - 1) - 0.5) * spanM,
                    (0.5 - (i / size).toDouble() / (size - 1)) * spanM))?.takeIf { it.isFinite() }
            }
            return TerrainScene(centre, spanM, size, heights)
        }
    }
}
