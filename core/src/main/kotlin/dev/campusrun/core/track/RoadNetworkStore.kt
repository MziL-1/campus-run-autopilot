package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Disk cache + one-shot Overpass fetcher for the walkable road network around a set of
 * checkpoints (plan A of the 12-17 map review: route on real paths instead of a synthetic
 * ellipse).
 *
 * The cache file is keyed by the checkpoints' bounding box rounded to ~100 m, so a campus
 * is fetched once and reused by every later run ("离线预抓一次缓存"). `fetchIfMissing`
 * defaults to false: a normal run never talks to a third party unless the caller opts in
 * (CLI: `CAMPUS_ROADNET_FETCH=1`), and a missing cache simply falls back to the ellipse.
 */
class RoadNetworkStore(
    private val cacheDir: File,
    private val http: OkHttpClient = defaultHttpClient(),
    private val log: (String) -> Unit = {},
) {
    fun load(checkpoints: List<LatLng>, fetchIfMissing: Boolean = false): RoadNetwork? {
        if (checkpoints.isEmpty()) return null
        val box = BoundingBox.of(checkpoints)
        val cacheFile = File(cacheDir, "roadnet-${box.key()}.json")
        val cached = runCatching {
            if (cacheFile.isFile) cacheFile.readText(Charsets.UTF_8) else null
        }.getOrNull()
        if (cached != null) {
            val parsed = RoadNetwork.fromOverpassJson(cached)
            if (parsed != null) return parsed
            log("roadnet: cached ${cacheFile.name} is unusable")
        }
        if (!fetchIfMissing) return null
        val body = fetch(box) ?: return null
        val parsed = RoadNetwork.fromOverpassJson(body) ?: return null
        runCatching {
            cacheDir.mkdirs()
            cacheFile.writeText(body, Charsets.UTF_8)
        }.onFailure { log("roadnet: cache write failed (${it.message})") }
        log("roadnet: fetched ${parsed.edgeCount} walkable edges -> ${cacheFile.name}")
        return parsed
    }

    /** Reads a raw Overpass JSON file (e.g. an offline prefetch saved by hand). */
    fun loadFile(file: File): RoadNetwork? =
        runCatching { RoadNetwork.fromOverpassJson(file.readText(Charsets.UTF_8)) }.getOrNull()

    private fun fetch(box: BoundingBox): String? {
        val query = box.overpassQuery()
        for (endpoint in ENDPOINTS) {
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", USER_AGENT)
                    .post(
                        ("data=" + URLEncoder.encode(query, "UTF-8"))
                            .toRequestBody("application/x-www-form-urlencoded".toMediaType()),
                    )
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        log("roadnet: $endpoint HTTP ${response.code}")
                        return@use
                    }
                    val body = response.body?.string() ?: return@use
                    if (body.trimStart().startsWith("{")) return body
                    log("roadnet: $endpoint returned non-JSON")
                }
            } catch (e: Exception) {
                log("roadnet: $endpoint failed (${e.message})")
            }
        }
        return null
    }

    private data class BoundingBox(
        val minLat: Double,
        val minLng: Double,
        val maxLat: Double,
        val maxLng: Double,
    ) {
        fun key(): String {
            val raw = "%.3f,%.3f,%.3f,%.3f".format(minLat, minLng, maxLat, maxLng)
            val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(12)
        }

        fun overpassQuery(): String =
            "[out:json][timeout:25];" +
                "(way[\"highway\"](%.6f,%.6f,%.6f,%.6f););out body;>;out skel qt;"
                    .format(minLat, minLng, maxLat, maxLng)

        companion object {
            /** Padding around the checkpoints (~220 m) so nearby roads are included. */
            private const val PAD_DEG = 0.002

            fun of(checkpoints: List<LatLng>): BoundingBox {
                val latMin = checkpoints.minOf { it.lat } - PAD_DEG
                val latMax = checkpoints.maxOf { it.lat } + PAD_DEG
                val lngMin = checkpoints.minOf { it.lng } - PAD_DEG
                val lngMax = checkpoints.maxOf { it.lng } + PAD_DEG
                return BoundingBox(latMin, lngMin, latMax, lngMax)
            }
        }
    }

    companion object {
        private const val USER_AGENT = "campusrun-autopilot/0.1 (road-network prefetch)"

        /** Overpass mirrors tried in order; the first usable JSON wins. */
        private val ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
