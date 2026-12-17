package dev.campusrun.core.upload

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.track.Geo
import dev.campusrun.core.track.TrackSynthesizer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs

/**
 * Wire-level GPS/motion fingerprints of a synthesized run, asserted against the official
 * App's OBS structure captured from rrid=1393052063 (see `reference/out/track-investigation/`):
 *
 * - `allLocJson` is a list of 27-field alphabetical points, ordered by `id`, sampled every
 *   5 s around `startTime` with the `type=5` / `type=0` / `type=2` / `type=6` markers.
 * - `speedPerTenSec` / `stepsPerTenSec` are contiguous 10 s windows shared between the two
 *   arrays, anchored at `flag+2069`, with the official `id` / `queueNum` / `flag` fields.
 * - bucket distances telescope to the last run_data point's `totalDis`, and step buckets
 *   telescope to `totalSteps`.
 *
 * Every property is seeded (seed 42) and asserted with exact bounds, never a flaky range.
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
    private val flagMs = runFlagMs(startMs)

    private val track by lazy {
        TrackSynthesizer.synthesize(policy, targetDistanceM = 2000, durationSec = 900, seed = 42L)
    }

    private val body by lazy {
        val handle = UploadHandle(
            uid = "90001",
            unid = "55001",
            uuid = "0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
            startTimeMs = startMs,
            stopTimeMs = startMs + 900_000L,
        )
        val params = ProtocolParams(
            aesKey = ByteArray(16) { 1 },
            kdfSalt = ByteArray(40) { 2 },
            rsaPublicKey = "",
            endpointBase = "https://offline.invalid",
            signSalt = "2slhe02lsfiwowlcixisla_sls-_slaor",
            versionTag = 1,
        )
        Json.parseToJsonElement(
            String(Settlement.buildRequest(policy, track, handle, params), Charsets.UTF_8),
        ).jsonObject
    }

    // --- allLocJson: official 27-field 5 s point timeline ---

    @Test
    fun `allLocJson is the official 27-field 5 s point list ordered by id`() {
        val points = wirePoints()
        val expectedKeys = listOf(
            "avgSpeed", "bdA", "bdD", "bdG", "bdS", "coorType", "count", "dtr", "flag",
            "gLat", "gLng", "gainTime", "id", "lat", "lng", "locType", "locationId",
            "queueNum", "radius", "speed", "state", "stepDistance", "totalDis", "totalTime",
            "type", "validDis", "validTime",
        )
        points.forEach {
            assertEquals(expectedKeys, it.raw.keys.toList(), "official alphabetical 27-field layout")
            assertEquals(flagMs, it.flag, "every point shares the run flag")
            assertEquals(1, it.state)
            assertEquals(1, it.locType)
            assertEquals("gcj02", it.coorType)
            assertEquals(1, it.bdG)
            assertEquals(0.0, it.dtr, 0.0)
            assertEquals(0.0, it.stepDistance, 0.0)
            assertEquals("", it.locationId)
            assertEquals(-1.0, it.lat, 0.0)
            assertEquals(-1.0, it.lng, 0.0)
            assertTrue(it.radius == 3.7900925 || it.radius == 9.935046, "official radius ${it.radius}")
            assertTrue(it.count in 46..82, "satellite count outside 46..82: ${it.count}")
            assertTrue(it.bdA in 80.0..110.0, "altitude outside plausible band: ${it.bdA}")
            assertTrue(it.gLat in 34.699..34.707 && it.gLng in 113.699..113.708, "gLat/gLng off-track")
            assertTrue(Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""").matches(it.gainTime), it.gainTime)
        }

        assertEquals((1..points.size).toList(), points.map { it.id }, "ids are the array order 1..N")
        assertEquals(listOf(0, 5), points.take(2).map { it.type }, "id1=type0, id2=type5")
        assertEquals(6, points.last().type, "last point is the type=6 marker")
        val regular = points.drop(2).dropLast(1)
        assertEquals(180, regular.size, "900 s at 5 s sampling = 180 regular points")
        assertTrue(regular.all { it.type == 0 || it.type == 2 }, "only checkpoint hits may be type 2")

        // totalTime starts at 0 for both start markers, then +3 +5k, last = duration.
        assertEquals(0, points[0].totalTime)
        assertEquals(0, points[1].totalTime)
        assertEquals(3, points[2].totalTime)
        for (i in 3 until points.size - 1) {
            assertEquals(5, points[i].totalTime - points[i - 1].totalTime, "5 s sampling cadence")
        }
        assertEquals(900, points.last().totalTime)
        points.forEach {
            assertEquals(it.totalTime, it.validTime)
            assertEquals(it.totalDis, it.validDis, 1e-9)
            assertEquals(if (it.totalTime < 5) 0 else (it.totalTime - 5) / 10, it.queueNum, "queueNum rule")
            assertTrue(it.speed >= 0.0 && it.speed < 45.0, "pace out of band: ${it.speed}")
            assertTrue(it.bdS >= 0.0 && it.bdS <= 8.0, "smoothed speed out of band: ${it.bdS}")
        }
        // `speed` is the instantaneous PACE (min/km) of the emitted hop, not a m/s reading:
        // real rrid=1393052063 satisfies speed == round2(16.6667 / avgSpeed) on every point,
        // and the odd 34.01 (start marker, 3.43 m over 7 s) / 14.67 (drift marker) readings
        // are just slow hops.
        assertEquals(0.0, points[1].speed, 0.0, "the type=5 first row has no previous fix")
        points.forEach { p ->
            if (p.avgSpeed > 0.0) {
                // avgSpeed (m/s) x speed (min/km) == 1000/60 for every official point
                // (real id1: 0.49 x 34.01 = 16.66, id3: 1.13 x 14.72 = 16.63). The tolerance
                // is relative because both factors carry their own 2-decimal rounding, and a
                // slow hop rounds away a larger share of 16.6667.
                assertEquals(
                    1000.0 / 60.0,
                    p.avgSpeed * p.speed,
                    0.02 * (1000.0 / 60.0),
                    "speed must be the pace of avgSpeed at id=${p.id} (${p.avgSpeed} m/s vs ${p.speed})",
                )
            } else {
                assertEquals(0.0, p.speed, 0.0, "no hop means no pace at id=${p.id}")
            }
        }
        // The start marker sits ~3.4 m behind the first sample (7 s hop → pace ~34 min/km),
        // and the type=6 drift marker is a short hop too — both land far above the running
        // pace, exactly like the real record.
        assertTrue(points[0].speed > 20.0, "start-marker pace ${points[0].speed} must reflect the 3.4 m hop")
        // The official pace band is tight: real rrid=1393052063 runs 3.61..8.59 min/km with a
        // 5.26 median against its own 5.21 average. Near-zero dwell used to blow this out.
        val regularPaces = points.drop(2).dropLast(1).map { it.speed }.sorted()
        val medianPace = regularPaces[regularPaces.size / 2]
        val inBand = regularPaces.count { it in (medianPace * 0.7)..(medianPace * 1.65) }
        assertTrue(
            inBand >= regularPaces.size * 0.85,
            "pace band too loose: $inBand/${regularPaces.size} inside " +
                "%.2f..%.2f min/km (median %.2f)".format(medianPace * 0.7, medianPace * 1.65, medianPace),
        )
        val lastRegular = points[points.size - 2]
        val finalDrift = Geo.distanceM(
            LatLng(lastRegular.gLat, lastRegular.gLng),
            LatLng(points.last().gLat, points.last().gLng),
        )
        assertTrue(finalDrift in 3.0..8.0, "final marker drift should resemble ~5.6 m, got $finalDrift")
        assertEquals(lastRegular.totalDis, points.last().totalDis, 0.0, "type 6 does not add distance")
        assertTrue(points.last().avgSpeed > 0.0, "type 6 avgSpeed reflects the drift")
    }

    @Test
    fun `run_data carries realistic motion fingerprints`() {
        val points = wirePoints()
        assertTrue(points.map { it.count }.distinct().size >= 10, "satellite count must vary")
        // ...but as a drifting walk, not independent noise (real lag-1 autocorrelation 0.72).
        val counts = points.map { it.count.toDouble() }
        val mean = counts.average()
        val covariance = counts.zip(counts.drop(1)).sumOf { (a, b) -> (a - mean) * (b - mean) }
        val variance = counts.sumOf { (it - mean) * (it - mean) }
        val autocorrelation = if (variance > 0.0) covariance / variance else 0.0
        assertTrue(
            autocorrelation > 0.4,
            "satellite count must drift like a real sky (lag-1 $autocorrelation, real 0.72)",
        )
        assertTrue(points.all { it.count in 46..82 }, "satellite count outside the device band")
        assertTrue(points.map { it.bdA }.distinct().size >= 10, "altitude must vary")
        // Heading sweeps a real loop, not a constant.
        assertTrue(points.map { it.bdD }.distinct().size >= 10, "bearing must vary")
        // Cumulative distance is monotonic along the chronological path (type5 first,
        // then the start-point type0, then the 5 s samples, then type6).
        val chrono = points.sortedBy { it.gainMs }
        for (i in 1 until chrono.size) {
            assertTrue(chrono[i].totalDis >= chrono[i - 1].totalDis, "totalDis must not decrease")
        }
        assertTrue(chrono.last().totalDis > 1500.0, "run_data must span the run distance")
        // avgSpeed is the haversine delta over the time delta, rounded to 2 decimals.
        for (i in 1 until chrono.size) {
            val a = chrono[i - 1]
            val b = chrono[i]
            val dt = (b.gainMs - a.gainMs) / 1000.0
            val dist = Geo.distanceM(LatLng(a.gLat, a.gLng), LatLng(b.gLat, b.gLng))
            assertEquals(Math.round(dist / dt * 100.0) / 100.0, b.avgSpeed, 0.011, "avgSpeed at id=${b.id}")
        }
    }

    // --- diagnosis row 7: buckets are derived from the run_data points ---

    @Test
    fun `speed buckets match the official cumulative-distance rule`() {
        val points = wirePoints()
        // Chronological order: type5 first, then type0, then ids 3..N.
        val chrono = listOf(points[1]) + points[0] + points.drop(2).dropLast(1) + points.last()
        val chronoMs = chrono.map { it.gainMs }
        val bucketArray = body.getValue("speedPerTenSec").jsonArray
        assertEquals(90, bucketArray.size, "floor(900/10) = 90 windows")
        var previousCumulative = 0.0
        val distances = ArrayList<Double>()
        bucketArray.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            assertEquals(index + 1, bucket.getValue("id").jsonPrimitive.int)
            assertEquals(index, bucket.getValue("queueNum").jsonPrimitive.int)
            assertEquals(flagMs, bucket.getValue("flag").jsonPrimitive.long)
            assertEquals(0, bucket.getValue("state").jsonPrimitive.int)
            val begin = bucket.getValue("beginTime").jsonPrimitive.long
            val end = bucket.getValue("endTime").jsonPrimitive.long
            if (index == 0) {
                assertEquals(flagMs + 2069L, begin, "first window opens at flag+2069")
            } else {
                assertEquals(bucketArray[index - 1].jsonObject.getValue("endTime").jsonPrimitive.long, begin)
            }
            // Deterministic ±15 ms jitter around the 10 s grid.
            val expectedBoundary = flagMs + 2069L + (index + 1) * 10_000L
            assertTrue(abs(end - expectedBoundary) <= 15L, "window end jitter out of ±15 ms: $end")
            // Official rule: cumulative totalDis of the last point with gainTime <= endTime.
            var cumulative = 0.0
            for (i in chrono.indices) if (chronoMs[i] <= end) cumulative = chrono[i].totalDis
            val reported = bucket.getValue("distance").jsonPrimitive.double
            assertEquals(cumulative - previousCumulative, reported, 1e-9, "bucket $index distance rule")
            previousCumulative = cumulative
            distances += reported
        }
        assertEquals(chrono.last().totalDis, previousCumulative, 1e-9)
        assertEquals(chrono.last().totalDis, distances.sum(), 1e-6)
        val settlementTotalDis = body.getValue("totalDis").jsonPrimitive.int
        assertTrue(
            abs(chrono.last().totalDis - settlementTotalDis) <= settlementTotalDis * 0.02,
            "wire cumulative distance must line up with the settlement totalDis " +
                "(${chrono.last().totalDis} vs $settlementTotalDis)",
        )
        assertTrue(
            distances.max() - distances.min() > 0.5,
            "bucket distances must reflect the varying per-point speeds, spread was only " +
                "${distances.max() - distances.min()} m",
        )
    }

    // --- diagnosis row 8: per-cadence step accumulation ---

    @Test
    fun `step buckets share the speed windows and follow the official constants`() {
        val speedArray = body.getValue("speedPerTenSec").jsonArray
        val bucketArray = body.getValue("stepsPerTenSec").jsonArray
        val totalSteps = body.getValue("totalSteps").jsonPrimitive.int
        assertEquals(speedArray.size, bucketArray.size)

        val counts = bucketArray.map { it.jsonObject.getValue("stepsNum").jsonPrimitive.long }
        assertTrue(counts.all { it > 0 }, "every 10 s window carries cadence: $counts")
        assertEquals(totalSteps.toLong(), counts.sum(), "bucket step counts must telescope to totalSteps")
        assertTrue(
            counts.distinct().size >= 5,
            "step buckets must vary with cadence, got ${counts.distinct().size} distinct values",
        )

        bucketArray.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            val speedBucket = speedArray[index].jsonObject
            assertEquals(speedBucket.getValue("beginTime").jsonPrimitive.long, bucket.getValue("beginTime").jsonPrimitive.long)
            assertEquals(speedBucket.getValue("endTime").jsonPrimitive.long, bucket.getValue("endTime").jsonPrimitive.long)
            assertEquals(
                listOf("avgDiff", "beginTime", "endTime", "flag", "id", "maxDiff", "minDiff", "queueNum", "state", "stepsNum"),
                bucket.keys.toList(),
                "official alphabetical step-bucket layout",
            )
            assertEquals(0.0, bucket.getValue("avgDiff").jsonPrimitive.double)
            assertEquals(0.0, bucket.getValue("maxDiff").jsonPrimitive.double)
            assertEquals(1000.0, bucket.getValue("minDiff").jsonPrimitive.double)
            assertEquals(index + 1, bucket.getValue("id").jsonPrimitive.int)
            assertEquals(index, bucket.getValue("queueNum").jsonPrimitive.int)
            assertEquals(flagMs, bucket.getValue("flag").jsonPrimitive.long)
            assertEquals(0, bucket.getValue("state").jsonPrimitive.int)

            val reported = bucket.getValue("stepsNum").jsonPrimitive.long
            val recomputed = stepsIn(
                bucket.getValue("beginTime").jsonPrimitive.long,
                bucket.getValue("endTime").jsonPrimitive.long,
            )
            assertTrue(
                abs(recomputed - reported) <= 2.0,
                "bucket $index reports $reported steps but the track's cadence gives $recomputed",
            )
        }
    }

    // --- segment_json and laps_json: official boundaries and telescoping totals ---

    @Test
    fun `segmentJson follows the official boundaries and cumulative-distance rule`() {
        val segments = Json.parseToJsonElement(body.getValue("segmentJson").jsonPrimitive.content).jsonArray
        assertEquals(90, segments.size, "900 s run -> 90 segments")
        val points = wirePoints()
        val chrono = points.sortedBy { it.gainMs }
        fun cumulativeAt(timeMs: Long): Double =
            chrono.lastOrNull { it.gainMs <= timeMs }?.totalDis ?: 0.0

        val expectedKeys = listOf(
            "avgSpeed", "avgStep", "distance", "endTime", "flag", "id",
            "intervalStepModel", "originAvgStep", "speedStandard", "startTime", "state",
        )
        var previousEnd = startMs - 6000L
        var previousDistanceSum = 0.0
        segments.forEachIndexed { index, element ->
            val seg = element.jsonObject
            assertEquals(expectedKeys, seg.keys.toList(), "official alphabetical segment layout")
            assertEquals(index + 1, seg.getValue("id").jsonPrimitive.int)
            assertEquals(flagMs, seg.getValue("flag").jsonPrimitive.long)
            assertEquals(900, seg.getValue("speedStandard").jsonPrimitive.int)
            assertEquals(0, seg.getValue("intervalStepModel").jsonPrimitive.int)
            assertEquals(0, seg.getValue("state").jsonPrimitive.int)
            val begin = seg.getValue("startTime").jsonPrimitive.long
            val end = seg.getValue("endTime").jsonPrimitive.long
            assertEquals(previousEnd, begin, "segments must be contiguous")
            if (index == 0) {
                assertEquals(startMs - 6000L, begin, "first segment opens at startTime-6s")
                assertEquals(startMs + 13_000L, end, "first segment closes at startTime+13s")
            } else if (index < segments.size - 1) {
                assertEquals(10_000L, end - begin, "regular segments span 10 s")
            } else {
                assertEquals(startMs + 900_000L, end, "last segment clamps to startTime+duration")
            }
            val distance = seg.getValue("distance").jsonPrimitive.double
            assertEquals(
                cumulativeAt(end) - cumulativeAt(begin),
                distance,
                1e-6,
                "segment $index distance = cumulative(end) - cumulative(start)",
            )
            previousDistanceSum += distance
            val avgSpeed = seg.getValue("avgSpeed").jsonPrimitive.double
            // Official time-weighted harmonic mean: numerator from totalTime of the
            // end point minus the boundary point at/before segStart, denominator from
            // dt/speed over (segStart, segEnd] with the type=6 drift marker skipped.
            val boundary = chrono.lastOrNull { it.gainMs <= begin }
            var previous = boundary
            var denominator = 0.0
            for (p in chrono) {
                if (p.gainMs <= begin) continue
                if (p.gainMs > end) break
                val dt = if (previous != null) (p.gainMs - previous.gainMs) / 1000.0 else 0.0
                previous = p
                if (p.type == 6 || p.speed <= 0.0) continue
                denominator += dt / p.speed
            }
            val endPoint = chrono.lastOrNull { it.gainMs <= end }
            if (denominator > 0.0 && boundary != null && endPoint != null) {
                assertEquals(
                    (endPoint.totalTime - boundary.totalTime) / denominator,
                    avgSpeed,
                    1e-9,
                    "segment $index avgSpeed",
                )
            }
            assertEquals(
                seg.getValue("avgStep").jsonPrimitive.int,
                seg.getValue("originAvgStep").jsonPrimitive.int,
            )
            previousEnd = end
        }
        assertEquals(startMs + 900_000L, previousEnd, "last segment ends at run end")
        val firstBaseline = cumulativeAt(startMs - 6000L)
        assertEquals(
            chrono.last().totalDis - firstBaseline,
            previousDistanceSum,
            1e-6,
            "segment distances telescope to the last totalDis minus the first-segment baseline",
        )
    }

    @Test
    fun `lapsJson splits at whole kilometres and telescopes to the run totals`() {
        // laps_json is an OBS artifact only (the settlement body carries segmentJson).
        val laps = buildObsArtifacts(policy, track, startMs).lapsJson
        assertTrue(laps.size >= 2, "a 2 km track yields at least one full lap plus a partial lap")
        val expectedKeys = listOf(
            "avgCadence", "avgPace", "avgStride", "cumulativeDuration", "distance",
            "duration", "elevationGain", "endAltAbs", "endAltRel", "flag", "id",
            "isFullLap", "lapIndex", "step",
        )
        val chrono = wirePoints().sortedBy { it.gainMs }
        val totalDistance = chrono.last().totalDis
        val initialAlt = chrono.first().bdA
        var sumDistance = 0.0
        var sumDuration = 0L
        var sumSteps = 0L
        var cumulativeDuration = 0L
        laps.forEachIndexed { index, element ->
            val lap = element.jsonObject
            assertEquals(expectedKeys, lap.keys.toList(), "official alphabetical lap layout")
            assertEquals(index + 1, lap.getValue("id").jsonPrimitive.int)
            assertEquals(index + 1, lap.getValue("lapIndex").jsonPrimitive.int)
            assertEquals(flagMs, lap.getValue("flag").jsonPrimitive.long)
            val distance = lap.getValue("distance").jsonPrimitive.double
            val duration = lap.getValue("duration").jsonPrimitive.long
            val steps = lap.getValue("step").jsonPrimitive.long
            cumulativeDuration += duration
            assertEquals(cumulativeDuration, lap.getValue("cumulativeDuration").jsonPrimitive.long)
            val isLast = index == laps.size - 1
            if (!isLast) {
                assertEquals(1000.0, distance, 0.0, "non-final laps are whole kilometres")
                assertEquals("true", lap.getValue("isFullLap").jsonPrimitive.content)
            } else {
                assertEquals("false", lap.getValue("isFullLap").jsonPrimitive.content)
            }
            assertEquals(
                duration * 1000.0 / (60.0 * distance),
                lap.getValue("avgPace").jsonPrimitive.double,
                1e-9,
            )
            assertEquals(
                steps * 60.0 / duration,
                lap.getValue("avgCadence").jsonPrimitive.double,
                1e-9,
            )
            assertEquals(
                distance / steps * 100.0,
                lap.getValue("avgStride").jsonPrimitive.double,
                1e-9,
            )
            val absAlt = lap.getValue("endAltAbs").jsonPrimitive.double
            val relAlt = lap.getValue("endAltRel").jsonPrimitive.double
            assertEquals(Math.round((absAlt - initialAlt) * 100.0) / 100.0, relAlt, 1e-9)
            sumDistance += distance
            sumDuration += duration
            sumSteps += steps
        }
        assertEquals(totalDistance, sumDistance, 1e-6, "lap distances telescope to run_data totalDis")
        assertEquals(900L, sumDuration, "lap durations telescope to durationSec")
        assertEquals(
            body.getValue("totalSteps").jsonPrimitive.long,
            sumSteps,
            "lap steps telescope to totalSteps",
        )
    }

    // --- fixture sanity ---

    @Test
    fun `the fixture track is the seeded synthesis`() {
        assertTrue(track.size in 800..901, "expected an almost-full 1 Hz track, got ${track.size}")
        assertEquals(0, track.first().elapsedSec)
        assertEquals(900, track.last().elapsedSec)
    }

    // --- settlement display metrics: derived from the run, not upstream's constants ---

    @Test
    fun `calorie, avgPower and totalAscent derive from the run itself`() {
        val totals = deriveTotals(track)
        val calorie = body.getValue("calorie").jsonPrimitive.int
        val avgPower = body.getValue("avgPower").jsonPrimitive.int
        val totalAscent = body.getValue("totalAscent").jsonPrimitive.int

        val kmPerHour = totals.totalDis * 3.6 / totals.durationSec
        // Real rrid=1393052063 pins the coefficients: 2026.7 m -> 127 kcal (0.0627/m) and
        // 11.52 km/h -> 235 W (20.4 W per km/h), each with the +-6 % run-keyed jitter.
        assertTrue(
            abs(calorie - totals.totalDis * 0.0627) <= totals.totalDis * 0.0627 * 0.06 + 1,
            "calorie $calorie must track ${totals.totalDis} m x 0.0627 +/-6%",
        )
        assertTrue(
            abs(avgPower - kmPerHour * 20.4) <= kmPerHour * 20.4 * 0.06 + 1,
            "avgPower $avgPower must track %.2f km/h x 20.4 +/-6%%".format(kmPerHour),
        )
        assertNotEquals(150, avgPower, "upstream's fixed 150 W contradicts the emitted pace")

        // totalAscent is the exponentially smoothed (alpha 0.12) ascent of the emitted bdA
        // series: strictly positive (the series moves), well under the raw positive sum
        // (GPS noise is not monotone) and never above it.
        val ascents = wirePoints().sortedBy { it.gainMs }.map { it.bdA }
        val rawGain = ascents.zip(ascents.drop(1)).sumOf { (a, b) -> maxOf(0.0, b - a) }
        assertTrue(totalAscent > 0, "a moving bdA series cannot report totalAscent = 0")
        assertTrue(
            totalAscent <= rawGain && totalAscent < rawGain * 0.6,
            "totalAscent $totalAscent must be the smoothed ascent of raw $rawGain",
        )
    }

    @Test
    fun `display metrics differ between runs of the same shape`() {
        // Three start instants a day apart for the same seeded track: identical display
        // metrics on every record would themselves be a fingerprint.
        val metrics = listOf(
            1_750_123_456_000L,
            1_750_209_856_000L,
            1_750_296_256_000L,
        ).map { start ->
            val artifacts = buildObsArtifacts(policy, track, start)
            artifacts.calorie to artifacts.avgPower
        }
        assertTrue(metrics.map { it.first }.distinct().size > 1, "calorie repeats: $metrics")
        assertTrue(metrics.map { it.second }.distinct().size > 1, "avgPower repeats: $metrics")
    }

    @Test
    fun `accuracy degrades in short contiguous episodes instead of one constant value`() {
        val chrono = wirePoints().sortedBy { it.gainMs }
        assertTrue(
            chrono.all { it.radius == 3.7900925 || it.radius == 9.935046 },
            "official device publishes the two quantised accuracies, got " +
                chrono.map { it.radius }.distinct(),
        )
        val degraded = chrono.withIndex().filter { it.value.radius == 9.935046 }.map { it.index }
        assertTrue(degraded.isNotEmpty(), "real rrid=1393052063 degrades on 5/129 points")
        assertTrue(
            degraded.size <= 8,
            "degraded share ${degraded.size}/${chrono.size} exceeds the real ~4%",
        )
        assertTrue(
            degraded.none { it < 2 || it == chrono.size - 1 },
            "start markers and the type=6 drift marker keep the nominal accuracy: $degraded",
        )
        val episodes = degraded.fold(0) { count, index ->
            if (index - 1 in degraded) count else count + 1
        }
        assertTrue(episodes in 1..2, "expected 1-2 contiguous episodes, got $episodes at $degraded")
    }

    @Test
    fun `checkpoint envelope carries geoFencesJson even when a fence polygon exists`() {
        val envelope = Json.parseToJsonElement(body.getValue("fivePointJson").jsonPrimitive.content).jsonObject
        assertEquals(
            listOf("fivePointJson", "freedomShowFence", "geoFencesJson", "runAreaId", "useZip"),
            envelope.keys.toList(),
            "official envelope key order of rrid=1393052063, geoFencesJson never dropped",
        )
        assertEquals("[]", envelope.getValue("geoFencesJson").jsonPrimitive.content)
        assertEquals(-1, envelope.getValue("runAreaId").jsonPrimitive.content.toInt())
        assertEquals(false, envelope.getValue("useZip").jsonPrimitive.content.toBoolean())
        assertEquals(false, envelope.getValue("freedomShowFence").jsonPrimitive.content.toBoolean())
    }

    // --- helpers ---

    /** One parsed official `allLocJson` point. */
    private data class WirePoint(
        val raw: JsonObject,
        val id: Int,
        val type: Int,
        val flag: Long,
        val gLat: Double,
        val gLng: Double,
        val lat: Double,
        val lng: Double,
        val gainTime: String,
        val gainMs: Long,
        val totalTime: Int,
        val queueNum: Int,
        val totalDis: Double,
        val validDis: Double,
        val validTime: Int,
        val avgSpeed: Double,
        val speed: Double,
        val bdS: Double,
        val bdD: Double,
        val bdA: Double,
        val count: Int,
        val radius: Double,
        val state: Int,
        val locType: Int,
        val coorType: String,
        val bdG: Int,
        val dtr: Double,
        val stepDistance: Double,
        val locationId: String,
    )

    private fun wirePoints(): List<WirePoint> {
        val array = Json.parseToJsonElement(body.getValue("allLocJson").jsonPrimitive.content).jsonArray
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        }
        return array.map {
            val p = it.jsonObject
            WirePoint(
                raw = p,
                id = p.getValue("id").jsonPrimitive.int,
                type = p.getValue("type").jsonPrimitive.int,
                flag = p.getValue("flag").jsonPrimitive.long,
                gLat = p.getValue("gLat").jsonPrimitive.double,
                gLng = p.getValue("gLng").jsonPrimitive.double,
                lat = p.getValue("lat").jsonPrimitive.double,
                lng = p.getValue("lng").jsonPrimitive.double,
                gainTime = p.getValue("gainTime").jsonPrimitive.content,
                gainMs = format.parse(p.getValue("gainTime").jsonPrimitive.content)!!.time,
                totalTime = p.getValue("totalTime").jsonPrimitive.int,
                queueNum = p.getValue("queueNum").jsonPrimitive.int,
                totalDis = p.getValue("totalDis").jsonPrimitive.double,
                validDis = p.getValue("validDis").jsonPrimitive.double,
                validTime = p.getValue("validTime").jsonPrimitive.int,
                avgSpeed = p.getValue("avgSpeed").jsonPrimitive.double,
                speed = p.getValue("speed").jsonPrimitive.double,
                bdS = p.getValue("bdS").jsonPrimitive.double,
                bdD = p.getValue("bdD").jsonPrimitive.double,
                bdA = p.getValue("bdA").jsonPrimitive.double,
                count = p.getValue("count").jsonPrimitive.int,
                radius = p.getValue("radius").jsonPrimitive.double,
                state = p.getValue("state").jsonPrimitive.int,
                locType = p.getValue("locType").jsonPrimitive.int,
                coorType = p.getValue("coorType").jsonPrimitive.content,
                bdG = p.getValue("bdG").jsonPrimitive.int,
                dtr = p.getValue("dtr").jsonPrimitive.double,
                stepDistance = p.getValue("stepDistance").jsonPrimitive.double,
                locationId = p.getValue("locationId").jsonPrimitive.content,
            )
        }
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
