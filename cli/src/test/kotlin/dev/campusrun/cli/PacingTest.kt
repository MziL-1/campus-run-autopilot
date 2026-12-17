package dev.campusrun.cli

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.track.TrackPoint
import dev.campusrun.core.upload.Settlement
import dev.campusrun.core.upload.UploadHandle
import kotlinx.serialization.json.Json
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
 * Submission timeline tests: the settlement body must carry the run as a timed sequence
 * of official OBS-shaped artefacts (captured from rrid=1393052063), never an instantaneous
 * dump:
 *
 * - `speedPerTenSec` / `stepsPerTenSec`: shared contiguous 10 s windows anchored at
 *   `flag+2069` with ±15 ms jitter, official `id`/`queueNum`/`flag` fields, positive
 *   progress in every window, and totals telescoping to the run.
 * - `allLocJson`: the official 27-field 5 s point list ordered by `id`, spanning
 *   `startTime-13s` (type 5) through `startTime+duration` (type 6).
 */
class PacingTest {

    private val startMs = 1_760_000_000_000L
    private val durationSec = 600
    private val speedMps = 3.5
    private val stepRatePerMin = 156.0
    private val flagMs = startMs - 2710L

    /** Straight eastbound line at lat 30: 3.5 m per 1 Hz sample (~2100 m total). */
    private val track: List<TrackPoint> = (0..durationSec).map { t ->
        TrackPoint(
            lat = 30.0,
            lng = 120.0 + t * speedMps / METRES_PER_DEGREE_LNG_AT_LAT30,
            elapsedSec = t,
            speedMps = speedMps,
            stepRateHz = stepRatePerMin,
        )
    }

    private val handle = UploadHandle(
        uid = "100001",
        unid = "90001",
        uuid = "0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
        startTimeMs = startMs,
        stopTimeMs = startMs + durationSec * 1000L,
    )

    @Test
    fun `settlement pacing respects durationSec`() {
        val body = Json.parseToJsonElement(
            String(Settlement.buildRequest(policy(), track, handle, params()), Charsets.UTF_8),
        ).jsonObject

        val totalDis = body.getValue("totalDis").jsonPrimitive.int
        val totalSteps = body.getValue("totalSteps").jsonPrimitive.int
        assertEquals(durationSec, body.getValue("totalTime").jsonPrimitive.int)

        // --- speed buckets: one unofficial 10 s window per durationSec/10 ---
        val speedBuckets = body.getValue("speedPerTenSec").jsonArray
        assertEquals(durationSec / 10, speedBuckets.size, "bucket count must follow durationSec")

        var cumulativeDistance = 0.0
        speedBuckets.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            val begin = bucket.getValue("beginTime").jsonPrimitive.long
            val end = bucket.getValue("endTime").jsonPrimitive.long
            val expectedBegin = flagMs + 2069L + index * 10_000L
            val expectedEnd = flagMs + 2069L + (index + 1) * 10_000L
            assertTrue(abs(begin - expectedBegin) <= 15L, "bucket $index begin jitter: $begin")
            assertTrue(abs(end - expectedEnd) <= 15L, "bucket $index end jitter: $end")
            if (index > 0) {
                assertEquals(speedBuckets[index - 1].jsonObject.getValue("endTime").jsonPrimitive.long, begin)
            }
            assertEquals(index + 1, bucket.getValue("id").jsonPrimitive.int)
            assertEquals(index, bucket.getValue("queueNum").jsonPrimitive.int)
            assertEquals(flagMs, bucket.getValue("flag").jsonPrimitive.long)
            val distance = bucket.getValue("distance").jsonPrimitive.double
            assertTrue(distance > 0.0, "bucket $index carries no progress — submission is not paced")
            cumulativeDistance += distance
        }
        assertTrue(
            cumulativeDistance > 0.95 * totalDis && cumulativeDistance <= totalDis + 1.0,
            "bucketed distance $cumulativeDistance must telescope to totalDis $totalDis",
        )
        val firstBucketDistance = speedBuckets.first().jsonObject.getValue("distance").jsonPrimitive.double
        assertTrue(firstBucketDistance < totalDis / 10.0, "front bucket holds the entire distance")

        // --- step buckets: same windows, progress in every window ---
        val stepBuckets = body.getValue("stepsPerTenSec").jsonArray
        assertEquals(speedBuckets.size, stepBuckets.size)
        var cumulativeSteps = 0L
        stepBuckets.forEachIndexed { index, element ->
            val bucket = element.jsonObject
            assertEquals(
                speedBuckets[index].jsonObject.getValue("beginTime").jsonPrimitive.long,
                bucket.getValue("beginTime").jsonPrimitive.long,
            )
            assertEquals(
                speedBuckets[index].jsonObject.getValue("endTime").jsonPrimitive.long,
                bucket.getValue("endTime").jsonPrimitive.long,
            )
            assertEquals(index + 1, bucket.getValue("id").jsonPrimitive.int)
            assertEquals(index, bucket.getValue("queueNum").jsonPrimitive.int)
            assertEquals(flagMs, bucket.getValue("flag").jsonPrimitive.long)
            val steps = bucket.getValue("stepsNum").jsonPrimitive.long
            assertTrue(steps > 0, "step bucket $index carries no cadence")
            cumulativeSteps += steps
        }
        assertEquals(totalSteps.toLong(), cumulativeSteps, "step buckets must telescope to totalSteps")

        // --- allLocJson: the official 27-field 5 s timeline ---
        val samples = Json.parseToJsonElement(body.getValue("allLocJson").jsonPrimitive.content).jsonArray
        val expectedRegular = ((durationSec - 3) / 5) + 1
        assertEquals(expectedRegular + 3, samples.size, "type5 + type0 + 5 s regular points + type6")
        assertEquals((1..samples.size).toList(), samples.map { it.jsonObject.getValue("id").jsonPrimitive.int })
        assertEquals(listOf(0, 5), samples.take(2).map { it.jsonObject.getValue("type").jsonPrimitive.int })
        assertEquals(6, samples.last().jsonObject.getValue("type").jsonPrimitive.int)
        assertEquals(0, samples[0].jsonObject.getValue("totalTime").jsonPrimitive.int)
        assertEquals(0, samples[1].jsonObject.getValue("totalTime").jsonPrimitive.int)
        assertEquals(3, samples[2].jsonObject.getValue("totalTime").jsonPrimitive.int)
        assertEquals(durationSec, samples.last().jsonObject.getValue("totalTime").jsonPrimitive.int)
        assertTrue(samples.all { it.jsonObject.size == 27 })
    }

    private fun policy(): RunPolicy = RunPolicy(
        requiredPoints = emptyList(),
        optionalPoints = emptyList(),
        fence = emptyList(),
        paceMinSecPerKm = 0,
        paceMaxSecPerKm = 0,
        validFromHour = 0,
        validToHour = 0,
        maxDistancePerRunM = 0,
        dailyRunLimit = 0,
        faceWindow = null,
    )

    private fun params(): ProtocolParams = ProtocolParams(
        aesKey = ByteArray(16) { 1 },
        kdfSalt = ByteArray(40) { 2 },
        rsaPublicKey = "",
        endpointBase = "https://offline.invalid",
        signSalt = "2slhe02lsfiwowlcixisla_sls-_slaor",
        versionTag = 1,
    )

    private companion object {
        /** 6371000 · cos(30°) · π/180 — metres per degree of longitude at lat 30. */
        const val METRES_PER_DEGREE_LNG_AT_LAT30 = 96_411.0
    }
}
