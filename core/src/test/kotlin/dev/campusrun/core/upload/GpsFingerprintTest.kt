package dev.campusrun.core.upload

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.track.Geo
import dev.campusrun.core.track.TrackSynthesizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * Wire-level GPS/motion fingerprints of a synthesized run (retro-anomaly diagnosis §1
 * rows 1,2, 7, 8): what `allLocJson` / `speedPerTenSec` / `stepsPerTenSec` — and the
 * OBS `run_data` / `speed_json` / `step_freq_json` copies of the same functions —
 * actually publish. Every property is seeded (seed 42) and asserted with exact bounds,
 * never a flaky range.
 *
 * The central invariant is rows 7/8: **single source of truth** — the 10 s buckets must
 * summarize the SAME per-point data `allLocJson` carries (upstream `consistency.py
 * time_buckets` window semantics, fed by realistic points), so the old contradiction
 * (constant 26.71 m buckets vs ±12 % run_data speeds) can no longer be cross-checked
 * out of existence.
 */
class GpsFingerprintTest {

    private val policy = RunPolicy(
        requiredPoints = listOf(
            LatLng(34.7018, 113.7021),
            LatLng(34.7042, 113.7055),
        ),
        optionalPoints = listOf(LatLng(34.7030, 113.7037)),
        fence = listOf(
            LatLng(34.7000, 113.7000),
            LatLng(34.7000, 113.7075),
            LatLng(34.7060, 113.7075),
            LatLng(34.7060, 113.7000),
        ),
        paceMinSecPerKm = 210,
        paceMaxSecPerKm = 600,
        validFromHour = 10,
        validToHour = 22,
        maxDistancePerRunM = 5000,
        dailyRunLimit = 1,
        faceWindow = null,
    )

    private val startMs = 1_750_123_456_000L

    private val track by lazy {
        TrackSynthesizer.synthesize(policy, targetDistanceM = 2000, durationSec = 900, seed = 42L)
    }

    private val body by lazy {
        val handle = UploadHandle(
            uid = "90001",
            unid = "55001",
            uuid ="0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
            startTimeMs = startMs,
            stopTimeMs = startMs + 900_000L,
        )
        val params = ProtocolParams(
            aesKey = ByteArray(16){ 1 },
            kdfSalt = ByteArray(40) { 2 },
            rsaPublicKey = "",
            endpointBase ="https://offline.invalid",
            signSalt = "2slhe02lsfiwowlcixisla_sls-_slaor",
            versionTag = 1,
        )
        Json.parseToJsonElement(
            String(Settlement.buildRequest(policy, track, handle, params), Charsets.UTF_8),
        ).jsonObject
    }

    // --- diagnosis row 2: jittered, occasionally lossy timeline ---

    @Test
    fun `allLocJson times jitter around the 1 Hz grid with exact anchors`() {
        val points = wirePoints()
        val times = points.map { it.timeMs }

        assertEquals(startMs, times.first(), "first sample must anchor the run start")
        assertEquals(startMs + 900_000L, times.last(), "last sample must anchor the stop time")
        val deltas = times.zipWithNext { a, b ->
            assertTrue(b > a, "allLocJson times must strictly increase: $a -> $b")
            b - a
        }
        assertTrue(
            deltas.any { it != 1000L },
            "an exact integer-second grid is the machine fingerprint — every delta was 1000 ms",
        )
        assertTrue(
            // Envelope alignment: up to THREE consecutive missed seconds (4 s elapsed
            // gap) + ±300 ms jitter at BOTH ends ⇒ Δ ≤ 4600 ms. TrackRealismTest pins
            // the same 3-miss tail on the elapsedSec grid (gap ≤ 4). The generator has
            // no hard miss cap (i.i.d. p=0.02); this bounds its practical tail, and no
            // seeded test produces a longer run.
            deltas.all { it in 400L..4600L },
            "sample spacing must stay inside the 1 Hz envelope (up to three consecutive " +
                "missed seconds), got ${deltas.filter { it !in 400L..4600L }}",
        )
    }

    // --- diagnosis rows 1 + 3: drifting accuracy, isValid policy ---

    @Test
    fun `run_data carries drifting accuracy and only valid points`() {
        val points = wirePoints()

        points.forEach {
            assertTrue(it.accuracy in 4.0..18.0, "wire accuracy out of the 4-18 m band: ${it.accuracy}")
        }
        assertTrue(
            points.map { it.accuracy }.distinct().size > 50,
            "wire accuracy must differ between points, got ${points.map { it.accuracy }.distinct().size} distinct",
        )
        // Deliberate policy (documented in Settlement.allLocJson): point-level isValid
                // stays true — a server-side invalid-point drop could skip a pinned checkpoint
        // (type 9), so realism is carried by accuracy drift instead.
        assertTrue(points.all { it.isValid }, "isValid must stay true on every point")
    }

    // --- diagnosis row 7: buckets are derived from the run_data points ---

    @Test
    fun `speed buckets match the run_data points they summarize`() {
        val points = wirePoints()
        val bucketArray = body.getValue("speedPerTenSec").jsonArray
        val totalDis = body.getValue("totalDis").jsonPrimitive.int

        bucketArray.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            val begin = bucket.getValue("beginTime").jsonPrimitive.long
            val end = bucket.getValue("endTime").jsonPrimitive.long
            val reported = bucket.getValue("distance").jsonPrimitive.double
            val recomputed = distanceIn(points, begin, end)
            assertTrue(
                abs(recomputed - reported) <= 0.05,
"bucket $index reports $reported m but run_data moves $recomputed m in " +
                    "[$begin, $end) — buckets and points must share one source of truth",
            )
        }

        val distances = bucketArray.map { it.jsonObject.getValue("distance").jsonPrimitive.double }
        assertTrue(
            distances.max() - distances.min() >0.5,
            "bucket distances must reflect the varying per-point speeds, spread was only " +
"${distances.max() - distances.min()} m (constant buckets = row 7 fingerprint)",
        )
        assertEquals(
            totalDis.toDouble(),
            distances.sum(),
            0.01,
            "bucket distances must still telescope to totalDis (T8)",
        )
    }

    // --- diagnosis row 8: per-cadence step accumulation, non-zero diffs ---

    @Test
    fun `step buckets accumulate per-point cadence with non-zero diffs`() {
        val bucketArray = body.getValue("stepsPerTenSec").jsonArray
        val totalSteps = body.getValue("totalSteps").jsonPrimitive.int

        // stepsNum follows the per-point cadence instead of an integer split of the total.
        val counts = bucketArray.map { it.jsonObject.getValue("stepsNum").jsonPrimitive.long }
        assertTrue(
            counts.distinct().size >= 5,
            "step buckets must vary with cadence, got ${counts.distinct().size} distinct " +
                "values (constant split = row 8 fingerprint)",
        )
        assertEquals(
            totalSteps.toLong(),
            counts.sum(),
            "bucket step counts must telescope to totalSteps (T8)",
        )

        // The diff triple carries the within-bucket per-second cadence deltas: a real
        // pedometer's max/min/avg differ; upstream's linear split pins all three at 0.0.
        val maxima = bucketArray.map { it.jsonObject.getValue("maxDiff").jsonPrimitive.double }
        val minima = bucketArray.map { it.jsonObject.getValue("minDiff").jsonPrimitive.double }
        assertTrue(
            maxima.max()> 0.0 && minima.min() < 0.0,
            "step diff triple must be non-zero for a varying cadence " +
                "(max=${maxima.max()}, min=${minima.min()}) — 0.0 everywhere is row 8",
        )

        // Per-bucket counts must match the cadence carried in the track.
        bucketArray.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            val reported = bucket.getValue("stepsNum").jsonPrimitive.long
            val recomputed = stepsIn(
                bucket.getValue("beginTime").jsonPrimitive.long,
                bucket.getValue("endTime").jsonPrimitive.long,
            )
            assertTrue(
                abs(recomputed - reported) <= 1.5,
                "bucket $index reports $reported steps but the track's cadence gives " +
                    "$recomputed — steps must come from stepRateHz, not a linear split",
            )
        }
    }

    // --- fixture sanity ---

    @Test
    fun `the fixture track is the seeded synthesis`() {
        assertTrue(track.size in 800..901, "expected an almost-full 1 Hz track, got ${track.size}")
        assertEquals(0, track.first().elapsedSec)
        assertEquals(900, track.last().elapsedSec)
    }

    // --- helpers ---

    /** One parsed `allLocJson` sample: wire time, position, accuracy, validity. */
    private data class WirePoint(val timeMs: Long, val lat: Double, val lng: Double, val accuracy: Double, val isValid: Boolean)

    private fun wirePoints(): List<WirePoint> {
        val array = Json.parseToJsonElement(body.getValue("allLocJson").jsonPrimitive.content).jsonArray
        return array.map {
            val point = it.jsonObject
            WirePoint(
                timeMs = point.getValue("time").jsonPrimitive.long,
                lat = point.getValue("lat").jsonPrimitive.double,
                lng = point.getValue("lon").jsonPrimitive.double,
                accuracy = point.getValue("accuracy").jsonPrimitive.double,
                isValid = point.getValue("isValid").jsonPrimitive.boolean,
            )
        }
    }

        /** Haversine distance the wire samples move inside the absolute window. */
    private fun distanceIn(points: List<WirePoint>, beginMs: Long, endMs: Long): Double {
        fun cumAt(timeMs: Long): Double {
            if (timeMs <= points.first().timeMs) return 0.0
            var cum = 0.0
            for (i in 1 until points.size) {
                val a = points[i - 1]
                val b = points[i]
                val segment = Geo.distanceM(LatLng(a.lat, a.lng), LatLng(b.lat, b.lng))
                if (b.timeMs >= timeMs) {
                    val span = b.timeMs - a.timeMs
val fraction = if (span == 0L) 1.0 else (timeMs - a.timeMs).toDouble() / span
                    return cum + segment * fraction.coerceIn(0.0, 1.0)
                }
                cum += segment
            }
            return cum
        }
        return cumAt(endMs) - cumAt(beginMs)
    }

    /** Steps the track's cadence assigns to the absolute window, by wire time. */
    private fun stepsIn(beginMs: Long, endMs: Long): Double {
        var steps = 0.0
        for (i in 0 until track.size - 1) {
            val ta = startMs + track[i].elapsedSec * 1000L + track[i].timeJitterMs
            val tb = startMs + track[i + 1].elapsedSec * 1000L + track[i + 1].timeJitterMs
            val overlap = (minOf(tb, endMs) - maxOf(ta, beginMs)).coerceAtLeast(0L)
            steps += track[i].stepRateHz * overlap / 60_000.0
        }
        return steps
    }
}
