package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * A closed walking loop assembled from Amap (高德) Web Service walking routes
 * (`/v3/direction/walking`) between consecutive checkpoints in declared order.
 *
 * Why Amap on top of the OSM network: OSM has only ~70 ways on a Chinese campus and no
 * mapped footpaths inside the track field, so checkpoints sit 9–41 m off the nearest road
 * and OSM routing needs straight connector spurs. Amap's walking route follows campus
 * footpaths and the track perimeter, and its GCJ02 coordinates line up with the run's
 * system-A (`gLat/gLng`) coordinates within a few metres. Each leg's polyline is still
 * closed through the checkpoint coordinates themselves (Amap snaps origin/destination to
 * the nearest walkable point, up to ~25 m off), so the route passes every checkpoint
 * exactly.
 */
class AmapRouteSource internal constructor(
    private val checkpoints: List<LatLng>,
    private val legs: List<List<LatLng>>,
) : WalkRouteSource {

    /** True when this cached loop belongs to [wanted] (same count, each within [tolM]). */
    internal fun matches(wanted: List<LatLng>, tolM: Double = 30.0): Boolean {
        if (wanted.size != checkpoints.size) return false
        for (i in wanted.indices) {
            if (Geo.distanceM(wanted[i], checkpoints[i]) > tolM) return false
        }
        return true
    }

    override fun routeLoop(checkpoints: List<LatLng>, targetDistanceM: Int, seed: Long): RoadRoute? {
        if (checkpoints.isEmpty() || legs.size != checkpoints.size) return null
        if (!matches(checkpoints)) return null
        val loop = ArrayList<LatLng>()
        val pinArcs = ArrayList<Double>()
        var total = 0.0
        fun append(p: LatLng) {
            if (loop.isNotEmpty()) {
                val d = Geo.distanceM(loop.last(), p)
                if (d <= 0.05) return
                total += d
            }
            loop += p
        }
        for (i in checkpoints.indices) {
            append(checkpoints[i])
            pinArcs += total
            for (p in legs[i]) append(p)
        }
        append(checkpoints[0]) // close the loop
        if (loop.size < 3 || total <= 0.0 || total > targetDistanceM) return null
        return RoadRoute(loop, total, pinArcs, seed)
    }

    internal fun encode(): String {
        fun pt(p: LatLng) = buildJsonArray {
            add(JsonPrimitive(p.lat))
            add(JsonPrimitive(p.lng))
        }
        val doc = buildJsonObject {
            put("source", JsonPrimitive("amap-walking-v3"))
            put("checkpoints", buildJsonArray { checkpoints.forEach { add(pt(it)) } })
            put("legs", buildJsonArray { legs.forEach { leg -> add(buildJsonArray { leg.forEach { add(pt(it)) } }) } })
        }
        return doc.toString()
    }

    companion object {
        internal fun decode(text: String): AmapRouteSource? {
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
            fun point(el: kotlinx.serialization.json.JsonElement): LatLng? {
                val arr = el as? JsonArray ?: return null
                if (arr.size != 2) return null
                val lat = arr[0].jsonPrimitive.doubleOrNullSafe() ?: return null
                val lng = arr[1].jsonPrimitive.doubleOrNullSafe() ?: return null
                return LatLng(lat, lng)
            }
            val cps = (root["checkpoints"] as? JsonArray)?.map { point(it) ?: return null } ?: return null
            val legs = (root["legs"] as? JsonArray)?.map { legEl ->
                val arr = legEl as? JsonArray ?: return null
                arr.map { point(it) ?: return null }
            } ?: return null
            if (cps.isEmpty() || legs.size != cps.size) return null
            return AmapRouteSource(cps, legs)
        }

        private fun JsonPrimitive.doubleOrNullSafe(): Double? =
            contentOrNull?.toDoubleOrNull()
    }
}

/**
 * Disk cache + one-shot fetcher for [AmapRouteSource] (Amap Web Service walking routes).
 *
 * Cache files live next to the OSM roadnet cache (`~/.campusrun/roadnet/` on the CLI,
 * `filesDir/roadnet/` on Android) and are keyed by the checkpoint sequence, so a campus is
 * fetched once and reused. The API key comes from the caller (CLI: `CAMPUS_AMAP_KEY` env
 * var) and is never written to the cache or the repository. Free personal keys enforce a
 * QPS limit (`CUQPS_HAS_EXCEEDED_THE_LIMIT`), so calls are spaced and retried with backoff.
 */
class AmapRouteStore(
    private val cacheDir: File,
    private val http: OkHttpClient = RoadNetworkStore.defaultHttpClient(),
    private val log: (String) -> Unit = {},
) {
    fun load(checkpoints: List<LatLng>, apiKey: String?, fetchIfMissing: Boolean = false): AmapRouteSource? {
        if (checkpoints.isEmpty()) return null
        val exact = File(cacheDir, fileName(checkpoints))
        readText(exact)?.let { AmapRouteSource.decode(it) }?.let { if (it.matches(checkpoints)) return it }
        // A cached loop for the same checkpoints (coordinates may jitter a few metres).
        val files = runCatching {
            cacheDir.listFiles { f -> f.isFile && f.name.startsWith("amap-") }
        }.getOrNull().orEmpty()
        for (f in files) {
            if (f.name == exact.name) continue
            val src = readText(f)?.let { AmapRouteSource.decode(it) } ?: continue
            if (src.matches(checkpoints)) return src
        }
        if (!fetchIfMissing || apiKey.isNullOrBlank()) return null
        val legs = fetchLegs(checkpoints, apiKey) ?: return null
        val source = AmapRouteSource(checkpoints, legs)
        runCatching {
            cacheDir.mkdirs()
            exact.writeText(source.encode(), Charsets.UTF_8)
        }.onFailure { log("amap: cache write failed (${it.message})") }
        log("amap: fetched ${legs.size} walking legs -> ${exact.name}")
        return source
    }

    private fun readText(file: File): String? =
        runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else null }.getOrNull()

    private fun fileName(checkpoints: List<LatLng>): String {
        val raw = checkpoints.joinToString(";") { "%.5f,%.5f".format(it.lat, it.lng) }
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return "amap-" + digest.joinToString("") { "%02x".format(it) }.take(12) + ".json"
    }

    private fun fetchLegs(checkpoints: List<LatLng>, apiKey: String): List<List<LatLng>>? {
        val legs = ArrayList<List<LatLng>>()
        for (i in checkpoints.indices) {
            val from = checkpoints[i]
            val to = checkpoints[(i + 1) % checkpoints.size]
            val polyline = fetchLeg(from, to, apiKey) ?: return null
            legs += polyline
            if (i + 1 < checkpoints.size) runCatching { Thread.sleep(700) }
        }
        return legs
    }

    private fun fetchLeg(from: LatLng, to: LatLng, apiKey: String): List<LatLng>? {
        val query = "origin=%.6f,%.6f&destination=%.6f,%.6f&key=%s".format(
            from.lng, from.lat, to.lng, to.lat, URLEncoder.encode(apiKey, "UTF-8"),
        )
        val url = "$WALKING_ENDPOINT?$query"
        for (attempt in 0..3) {
            try {
                val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).get().build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        log("amap: HTTP ${response.code} on leg ${from.lat},${from.lng} -> ${to.lat},${to.lng}")
                        return@use
                    }
                    val body = response.body?.string() ?: return@use
                    val status = (runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)
                        ?.get("status")?.jsonPrimitive?.contentOrNull
                    if (status == "1") {
                        parseWalkingPolyline(body)?.let { if (it.size >= 2) return it }
                        log("amap: empty walking polyline on leg")
                        return null
                    }
                    val info = (runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)
                        ?.get("info")?.jsonPrimitive?.contentOrNull
                    log("amap: leg rejected (${info ?: "status=$status"}) attempt=$attempt")
                }
            } catch (e: Exception) {
                log("amap: leg failed (${e.message}) attempt=$attempt")
            }
            runCatching { Thread.sleep(1200L * (attempt + 1)) }
        }
        return null
    }

    companion object {
        private const val WALKING_ENDPOINT = "https://restapi.amap.com/v3/direction/walking"
        private const val USER_AGENT = "campusrun-autopilot/0.1 (walking-route prefetch)"

        /**
         * Extracts the walking route's polyline from an Amap `/v3/direction/walking`
         * response: concatenates `route.paths[0].steps[].polyline` ("lng,lat;lng,lat;...")
         * in order, dropping consecutive duplicate points. Null when the response is not a
         * successful walking result.
         */
        fun parseWalkingPolyline(json: String): List<LatLng>? {
            val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
            if (root["status"]?.jsonPrimitive?.contentOrNull != "1") return null
            val route = root["route"] as? JsonObject ?: return null
            val paths = route["paths"] as? JsonArray ?: return null
            val first = paths.firstOrNull() as? JsonObject ?: return null
            val steps = first["steps"] as? JsonArray ?: return null
            val out = ArrayList<LatLng>()
            for (stepEl in steps) {
                val step = stepEl as? JsonObject ?: continue
                val poly = step["polyline"]?.jsonPrimitive?.contentOrNull ?: continue
                for (token in poly.split(";")) {
                    val parts = token.split(",")
                    if (parts.size != 2) continue
                    val lng = parts[0].toDoubleOrNull() ?: continue
                    val lat = parts[1].toDoubleOrNull() ?: continue
                    val p = LatLng(lat, lng)
                    if (out.isEmpty() || Geo.distanceM(out.last(), p) > 0.05) out += p
                }
            }
            return if (out.size >= 2) out else null
        }
    }
}
