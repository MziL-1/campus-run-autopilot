package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Disk cache + one-shot Overpass fetcher for the walkable road network around a set of
 * checkpoints (plan A of the 12-17 map review: route on real paths instead of a synthetic
 * ellipse).
 *
 * The cache file is named after the checkpoints' bounding box (padded by [PAD_DEG]), so a
 * campus is fetched once and reused by every later run ("离线预抓一次缓存"). When the
 * school rotates its five checkpoints, the bbox shifts a little: [load] also accepts any
 * cached graph whose box contains the new checkpoints and whose roads cover them.
 * `fetchIfMissing` defaults to false: a normal run never talks to a third party unless
 * the caller opts in (CLI: `CAMPUS_ROADNET_FETCH=1`), and a missing cache simply falls
 * back to the ellipse.
 */
class RoadNetworkStore(
    private val cacheDir: File,
    private val http: OkHttpClient = defaultHttpClient(),
    private val log: (String) -> Unit = {},
) {
    fun load(checkpoints: List<LatLng>, fetchIfMissing: Boolean = false): RoadNetwork? {
        if (checkpoints.isEmpty()) return null
        val box = BoundingBox.of(checkpoints)
        val raw = BoundingBox.raw(checkpoints)
        val exact = File(cacheDir, box.fileName())
        val exactParsed = readNetwork(exact)
        if (exactParsed != null && exactParsed.covers(checkpoints)) return exactParsed
        // Any cached campus graph that contains these checkpoints (the school rotates its
        // five checkpoints day to day, so the bbox key can drift a few hundred metres).
        val files = runCatching {
            cacheDir.listFiles { f -> f.isFile && f.name.startsWith("roadnet-") }
        }.getOrNull().orEmpty()
        for (f in files) {
            if (f.name == exact.name) continue
            val cachedBox = BoundingBox.fromFileName(f.name) ?: continue
            if (!cachedBox.contains(raw)) continue
            val net = readNetwork(f) ?: continue
            if (net.covers(checkpoints)) return net
        }
        if (!fetchIfMissing) return null
        val body = fetch(box) ?: return null
        val parsed = RoadNetwork.fromOverpassJson(body) ?: return null
        runCatching {
            cacheDir.mkdirs()
            exact.writeText(body, Charsets.UTF_8)
        }.onFailure { log("roadnet: cache write failed (${it.message})") }
        log("roadnet: fetched ${parsed.edgeCount} walkable edges -> ${exact.name}")
        return parsed
    }

    private fun readNetwork(file: File): RoadNetwork? {
        val text = runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else null }.getOrNull()
            ?: return null
        val parsed = RoadNetwork.fromOverpassJson(text)
        if (parsed == null) log("roadnet: cached ${file.name} is unusable")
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
        fun fileName(): String =
            "roadnet-%.3f_%.3f_%.3f_%.3f.json".format(minLat, minLng, maxLat, maxLng)

        fun contains(other: BoundingBox): Boolean =
            other.minLat >= minLat && other.maxLat <= maxLat &&
                other.minLng >= minLng && other.maxLng <= maxLng

        fun overpassQuery(): String =
            "[out:json][timeout:25];" +
                "(way[\"highway\"](%.6f,%.6f,%.6f,%.6f););out body;>;out skel qt;"
                    .format(minLat, minLng, maxLat, maxLng)

        companion object {
            /** Padding around the checkpoints (~220 m) so nearby roads are included. */
            const val PAD_DEG = 0.002

            fun of(checkpoints: List<LatLng>): BoundingBox {
                val r = raw(checkpoints)
                return BoundingBox(r.minLat - PAD_DEG, r.minLng - PAD_DEG, r.maxLat + PAD_DEG, r.maxLng + PAD_DEG)
            }

            fun raw(checkpoints: List<LatLng>): BoundingBox = BoundingBox(
                checkpoints.minOf { it.lat },
                checkpoints.minOf { it.lng },
                checkpoints.maxOf { it.lat },
                checkpoints.maxOf { it.lng },
            )

            fun fromFileName(name: String): BoundingBox? {
                val m = Regex("""roadnet-(-?[0-9.]+)_(-?[0-9.]+)_(-?[0-9.]+)_(-?[0-9.]+)\.json""")
                    .matchEntire(name) ?: return null
                return BoundingBox(
                    m.groupValues[1].toDoubleOrNull() ?: return null,
                    m.groupValues[2].toDoubleOrNull() ?: return null,
                    m.groupValues[3].toDoubleOrNull() ?: return null,
                    m.groupValues[4].toDoubleOrNull() ?: return null,
                )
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
