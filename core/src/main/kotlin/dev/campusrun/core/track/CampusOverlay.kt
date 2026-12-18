package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File

/**
 * Campus overlay (12-18 field review): an enclosed track field whose interior may only be
 * entered through its gates and traversed on the 400 m track loop, plus the loop itself.
 *
 * - [fieldPolygon] — the field boundary (the red box on the map): road edges touching it
 *   are removed from the route graph, so no path cuts through the field.
 * - [trackLoop] — closed polyline of the track loop (counter-clockwise), used for the
 *   final distance-filling laps.
 * - [entrances] — the field's gates; each connects the outside road network to the loop.
 *
 * Stored as `campus-*.json` next to the roadnet cache (`~/.campusrun/roadnet/` on the CLI,
 * `filesDir/roadnet/` on Android) and matched to a run by the distance from the checkpoints
 * to the field centre. Schools without an overlay keep the plain road/Amap routing.
 */
class CampusOverlay(
    val fieldPolygon: List<LatLng>,
    val trackLoop: List<LatLng>,
    val entrances: List<LatLng>,
) {
    init {
        require(fieldPolygon.size >= 3) { "fieldPolygon needs at least 3 points" }
        require(trackLoop.size >= 3) { "trackLoop needs at least 3 points" }
        require(entrances.isNotEmpty()) { "entrances must not be empty" }
    }

    /** True when [p] lies inside the field polygon (boundary counts as inside). */
    fun insideField(p: LatLng): Boolean = Geo.insidePolygon(p, fieldPolygon)

    /** True when the segment [a]-[b] touches the field polygon anywhere (2 m sampling). */
    fun segmentCrossesField(a: LatLng, b: LatLng): Boolean {
        if (insideField(a) || insideField(b)) return true
        val len = Geo.distanceM(a, b)
        val steps = maxOf(1, (len / 2.0).toInt())
        for (i in 1 until steps) {
            val t = i.toDouble() / steps
            val p = LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)
            if (insideField(p)) return true
        }
        return false
    }

    /** True when this overlay is plausibly the campus of [checkpoints]. */
    fun matches(checkpoints: List<LatLng>, withinM: Double = 1200.0): Boolean {
        if (checkpoints.isEmpty()) return false
        val cLat = fieldPolygon.sumOf { it.lat } / fieldPolygon.size
        val cLng = fieldPolygon.sumOf { it.lng } / fieldPolygon.size
        val centre = LatLng(cLat, cLng)
        return checkpoints.any { Geo.distanceM(it, centre) <= withinM }
    }

    fun encode(): String {
        fun pt(p: LatLng) = buildJsonArray {
            add(JsonPrimitive(p.lat))
            add(JsonPrimitive(p.lng))
        }
        return buildJsonObject {
            put("fieldPolygon", buildJsonArray { fieldPolygon.forEach { add(pt(it)) } })
            put("trackLoop", buildJsonArray { trackLoop.forEach { add(pt(it)) } })
            put("entrances", buildJsonArray { entrances.forEach { add(pt(it)) } })
        }.toString()
    }

    companion object {
        fun decode(text: String): CampusOverlay? {
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
            fun points(el: kotlinx.serialization.json.JsonElement?): List<LatLng>? {
                val arr = el as? JsonArray ?: return null
                val out = ArrayList<LatLng>(arr.size)
                for (item in arr) {
                    val pair = item as? JsonArray ?: return null
                    if (pair.size != 2) return null
                    val lat = (pair[0] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null
                    val lng = (pair[1] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: return null
                    out += LatLng(lat, lng)
                }
                return out
            }
            val field = points(root["fieldPolygon"]) ?: return null
            val loop = points(root["trackLoop"]) ?: return null
            val gates = points(root["entrances"]) ?: return null
            return runCatching { CampusOverlay(field, loop, gates) }.getOrNull()
        }
    }
}

/**
 * [WalkRouteSource] backed by the OSM [RoadNetwork] plus a [CampusOverlay]: the route
 * stays off the field except through its gates and the track loop, then fills the
 * distance with track laps (see [RoadNetwork.routeWithOverlay]).
 */
class OverlayRouteSource(
    private val network: RoadNetwork,
    private val overlay: CampusOverlay,
) : WalkRouteSource {
    override fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoutePlan? =
        network.routeWithOverlay(checkpoints, targetDistanceM, seed, overlay)
}

/** Loads a [CampusOverlay] cached in [cacheDir] (`campus-*.json`) matching [checkpoints]. */
class CampusOverlayStore(private val cacheDir: File) {
    fun load(checkpoints: List<LatLng>): CampusOverlay? {
        val files = runCatching {
            cacheDir.listFiles { f -> f.isFile && f.name.startsWith("campus-") && f.name.endsWith(".json") }
        }.getOrNull().orEmpty()
        for (f in files) {
            val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val overlay = CampusOverlay.decode(text) ?: continue
            if (overlay.matches(checkpoints)) return overlay
        }
        return null
    }
}
