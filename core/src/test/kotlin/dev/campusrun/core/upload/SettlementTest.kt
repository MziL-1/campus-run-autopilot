package dev.campusrun.core.upload

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.policy.IssuedPoint
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.track.TrackPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Offline golden tests for [Settlement.buildRequest] (Task 8 brief Step 1).
 *
 * Golden provenance: `tools/gen-vectors.py` `settlement_build_case` calls the *unmodified*
 * upstream `running/builder.py` (`compute_sport_signature` / `compute_original_sign`) and
 * upstream `consistency.time_buckets` over a fixed synthetic track, so every expected
 * value in `vectors/sign.json` -> `settlement["track-derived-760s"]` is upstream-produced.
 * The test reconstructs the same track/handle/policy from the golden `inputs` block and
 * asserts the produced save/record body against it — field set, per-field rendering,
 * MD5 digest, `originalSign`, the `fivePointJson` envelope and the 10 s buckets.
 */
class SettlementTest {

    private val golden: JsonObject = settlementGolden()

    /**
     * Longitude step (degrees) of the canonical 2030 m / 760 s straight track used by the
     * pace regression test: 760 haversine segments at lat 34.705 sum to exactly 2030 m
     * (`2 * 6371000 * atan2(sqrt(h), sqrt(1-h))` per segment, h = cos²lat · sin²(Δλ/2)).
     */
    private val canonicalLngStep = 2.9219703506642138e-05

    @Test
    fun `buildRequest pins the 31 settlement fields against the generator golden`() {
        val body = parseBody(Settlement.buildRequest(policy(), track(), handle(), params()))

        val fields = golden.getValue("fields").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(31, fields.size, "golden must carry the upstream 31-field set")
        assertEquals(31, golden.getValue("fieldCount").jsonPrimitive.int)

        // 31 fields complete: every sign key is present in the body ...
        fields.forEach { field ->
            val key = field.substringBefore('=')
            assertTrue(key in body, "save/record body is missing settlement key $key")
            // ... and renders to exactly the golden k=v value (Python str() rendering).
            assertEquals(field.substringAfter('='), pythonStr(body.getValue(key)), "field $key")
        }

        // Digest and originalSign byte-pinned by the upstream builder.
        assertEquals(
            golden.getValue("signature").jsonPrimitive.content,
            body.getValue("signature").jsonPrimitive.content,
            "settlement signature must match compute_sport_signature",
        )
        assertEquals(
            golden.getValue("originalSign").jsonPrimitive.content,
            body.getValue("originalSign").jsonPrimitive.content,
            "originalSign must match compute_original_sign",
        )

        // Derived totals must equal what the generator derived from the same track.
        val derived = golden.getValue("inputs").jsonObject.getValue("derived").jsonObject
        listOf("totalDis", "totalSteps", "avgStepFreq", "speed", "calorie", "avgPower",
               "totalAscent", "unCompleteReason").forEach {
            assertEquals(
                derived.getValue(it).jsonPrimitive.int,
                body.getValue(it).jsonPrimitive.int,
                "derived field $it",
            )
        }
        assertEquals(
            derived.getValue("complete").jsonPrimitive.content,
            body.getValue("complete").jsonPrimitive.content,
            "derived field complete",
        )

        // fivePointJson is the official envelope shape (not upstream's old one): outer
        // keys in official order, points carry the run flag and 0-based position.
        val flag = runFlagMs(handle().startTimeMs)
        val envelope = Json.parseToJsonElement(body.getValue("fivePointJson").jsonPrimitive.content).jsonObject
        assertEquals(
            listOf("fivePointJson", "freedomShowFence", "geoFencesJson", "runAreaId", "useZip"),
            envelope.keys.toList(),
        )
        val points = Json.parseToJsonElement(envelope.getValue("fivePointJson").jsonPrimitive.content).jsonArray
        assertEquals(2, points.size)
        assertEquals(listOf(0, 1), points.map { it.jsonObject.getValue("position").jsonPrimitive.content.toInt() })
        assertEquals(listOf(1, 2), points.map { it.jsonObject.getValue("id").jsonPrimitive.content.toInt() })
        assertEquals(listOf(flag, flag), points.map { it.jsonObject.getValue("flag").jsonPrimitive.content.toLong() })

        // 10 s buckets use the official shared jittered windows.
        val speed = body.getValue("speedPerTenSec").jsonArray
        val steps = body.getValue("stepsPerTenSec").jsonArray
        assertEquals(golden.getValue("bucketCount").jsonPrimitive.int, speed.size)
        assertEquals(golden.getValue("bucketCount").jsonPrimitive.int, steps.size)
        assertEquals(flag, speed.first().jsonObject.getValue("flag").jsonPrimitive.content.toLong())
        assertEquals(0, speed.first().jsonObject.getValue("queueNum").jsonPrimitive.content.toInt())
        assertEquals(1, speed.first().jsonObject.getValue("id").jsonPrimitive.content.toInt())
        assertEquals(0.0, steps.first().jsonObject.getValue("maxDiff").jsonPrimitive.content.toDouble())
        assertEquals(1000.0, steps.first().jsonObject.getValue("minDiff").jsonPrimitive.content.toDouble())
        assertEquals(0.0, steps.first().jsonObject.getValue("avgDiff").jsonPrimitive.content.toDouble())
    }

    /**
     * Regression for the 不达标 defect (.superpowers/sdd/pace-diagnosis.md): the platform
     * reads the wire `speed` as 平均配速 — it renders `speed / 1000` in 分/km and checks it
     * against `speedTop 3.0 … speedBottom 10.0` (= [RunPolicy.paceMinSecPerKm] …
     * [RunPolicy.paceMaxSecPerKm] / 60). Upstream `builder.py:162` computes `speed` as
     * average SPEED (m/s ×1000) → 2671 → 2.671 分/km < 3.0 → 配速 rule fails → 成绩无效
     * for every real record, while the true pace 6'14" would pass.
     */
    @Test
    fun `speed field is pace in min per km so the platform pace window accepts it`() {
        // Canonical live run shape: the default 2030 m / 760 s track the three不达标
        // records used (RunScreen default; diagnosis §2). Straight east line whose
        // 760 haversine segments of canonicalLngStep degrees sum to exactly 2030 m.
        val track = List(761) { i ->
            TrackPoint(34.705, 113.7 + i * canonicalLngStep, i, 2.73, 156.0)
        }
        val startMs = 1_750_123_456_000L
        val canonicalHandle = UploadHandle(
            uid = "90001",
            unid = "55001",
            uuid = "0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
            startTimeMs = startMs,
            stopTimeMs = startMs + 760_000L,
        )
        val policy = paceWindowPolicy()

        val totals = deriveTotals(track)
        assertEquals(2030, totals.totalDis, "canonical track must measure exactly 2030 m")
        assertEquals(760, totals.durationSec, "canonical track must span 760 s")

        val body = parseBody(Settlement.buildRequest(policy, track, canonicalHandle, params()))
        val speed = body.getValue("speed").jsonPrimitive.int

        // Platform window in the same units the wire value is read in: 分/km.
        val paceWindowMinPerKm = policy.paceMinSecPerKm / 60.0..policy.paceMaxSecPerKm / 60.0
        assertTrue(
            speed / 1000.0 in paceWindowMinPerKm,
            "speed=$speed renders as 平均配速 ${speed / 1000.0} 分/km, outside the platform " +
                "window $paceWindowMinPerKm 分/km — the 配速 rule would fail (不达标)",
        )
        // 760 s / 2030 m = 6.240 分/km = 6'14" → 6240 (old speed formula emitted 2671 here).
        assertEquals(6240, speed, "pace must be min/km x1000 for the canonical 2030 m / 760 s run")
    }

    @Test
    fun `startTime and stopTime differ by exactly durationSec`() {
        val body = parseBody(Settlement.buildRequest(policy(), track(), handle(), params()))
        val durationSec = golden.getValue("inputs").jsonObject.getValue("track").jsonObject
            .getValue("durationSec").jsonPrimitive.int

        val startTime = body.getValue("startTime").jsonPrimitive.long
        val stopTime = body.getValue("stopTime").jsonPrimitive.long

        assertEquals(durationSec * 1000L, stopTime - startTime, "stop-start must span durationSec")
        assertEquals(durationSec, body.getValue("totalTime").jsonPrimitive.int)
        assertEquals(handle().startTimeMs, startTime)
        assertEquals(handle().stopTimeMs, stopTime)
    }

    @Test
    fun `buckets advance over durationSec and sum to the totals`() {
        val body = parseBody(Settlement.buildRequest(policy(), track(), handle(), params()))
        val startTime = body.getValue("startTime").jsonPrimitive.long
        val flag = body.getValue("startTime").jsonPrimitive.long - 2710L

        val speed = body.getValue("speedPerTenSec").jsonArray
        val steps = body.getValue("stepsPerTenSec").jsonArray
        assertEquals(flag + 2069L, speed.first().jsonObject.beginTime(), "official window anchor = flag+2069")
        assertEquals(speed.size, steps.size)
        for (i in speed.indices) {
            val speedBucket = speed[i].jsonObject
            val stepBucket = steps[i].jsonObject
            assertEquals(speedBucket.beginTime(), stepBucket.beginTime(), "shared window series")
            assertEquals(speedBucket.endTime(), stepBucket.endTime(), "shared window series")
            assertEquals(i + 1, speedBucket.getValue("id").jsonPrimitive.content.toInt())
            assertEquals(i, speedBucket.getValue("queueNum").jsonPrimitive.content.toInt())
            assertEquals(flag, speedBucket.getValue("flag").jsonPrimitive.content.toLong())
            assertEquals(i + 1, stepBucket.getValue("id").jsonPrimitive.content.toInt())
            assertEquals(i, stepBucket.getValue("queueNum").jsonPrimitive.content.toInt())
            if (i > 0) {
                assertEquals(
                    speed[i - 1].jsonObject.endTime(),
                    speedBucket.beginTime(),
                    "speed/step buckets must be contiguous",
                )
            }
        }

        // Telescoping official arithmetic: step and speed bucket sums match the run.
        val totalSteps = body.getValue("totalSteps").jsonPrimitive.int
        assertEquals(
            totalSteps.toLong(),
            steps.fold(0L) { acc, e -> acc + e.jsonObject.getValue("stepsNum").jsonPrimitive.long },
            "bucket step counts must sum to totalSteps",
        )
        // allLocJson is the official 27-field 5 s point list, ordered by id.
        val loc = Json.parseToJsonElement(body.getValue("allLocJson").jsonPrimitive.content).jsonArray
        val lastRunDataDis = loc.maxBy { it.jsonObject.getValue("totalTime").jsonPrimitive.content.toInt() }
            .jsonObject.getValue("totalDis").jsonPrimitive.content.toDouble()
        val bucketDistance = speed.fold(0.0) { acc, e ->
            acc + e.jsonObject.getValue("distance").jsonPrimitive.content.toDouble()
        }
        assertEquals(lastRunDataDis, bucketDistance, 1e-6, "bucket distances must sum to run_data totalDis")
        assertEquals(loc.size, loc.map { it.jsonObject.getValue("id").jsonPrimitive.content.toInt() }.maxOrNull())
        assertEquals(listOf(1, 2), loc.take(2).map { it.jsonObject.getValue("id").jsonPrimitive.content.toInt() })
        assertEquals(listOf(0, 5), loc.take(2).map { it.jsonObject.getValue("type").jsonPrimitive.content.toInt() })
        assertEquals(27, loc.first().jsonObject.size)
        assertEquals(
            listOf(
                "avgSpeed", "bdA", "bdD", "bdG", "bdS", "coorType", "count", "dtr", "flag",
                "gLat", "gLng", "gainTime", "id", "lat", "lng", "locType", "locationId",
                "queueNum", "radius", "speed", "state", "stepDistance", "totalDis",
                "totalTime", "type", "validDis", "validTime",
            ),
            loc.first().jsonObject.keys.toList(),
        )
        assertEquals(1, loc.first().jsonObject.getValue("state").jsonPrimitive.content.toInt())
        assertEquals(-1.0, loc.first().jsonObject.getValue("lat").jsonPrimitive.content.toDouble())
        assertEquals("gcj02", loc.first().jsonObject.getValue("coorType").jsonPrimitive.content)
        assertEquals(6, loc.last().jsonObject.getValue("type").jsonPrimitive.content.toInt())
    }

    @Test
    fun `short run below selDistance is marked incomplete`() {
        // 100 x 0.00001 deg east ≈ 91 m, far below the selDistance floor of 2000 m.
        val shortTrack = List(101) { TrackPoint(34.705, 113.7 + it * 0.00001, it, 0.1, 150.0) }
        val startTime = 1_750_123_456_000L
        val shortHandle = UploadHandle(
            uid = "90001",
            unid = "55001",
            uuid = "0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
            startTimeMs = startTime,
            stopTimeMs = startTime + 100_000L,
        )

        val body = parseBody(Settlement.buildRequest(policy(), shortTrack, shortHandle, params()))

        val totalDis = body.getValue("totalDis").jsonPrimitive.int
        assertTrue(totalDis in 1 until 2000, "short track distance $totalDis must be below selDistance")
        assertEquals(2000, body.getValue("selDistance").jsonPrimitive.int)
        assertEquals(0, body.getValue("selRunTime").jsonPrimitive.int)
        assertFalse(body.getValue("complete").jsonPrimitive.content.toBooleanStrict(), "must be incomplete")
        assertEquals(10, body.getValue("unCompleteReason").jsonPrimitive.int, "upstream builder.py:160")
        assertEquals(100, body.getValue("totalTime").jsonPrimitive.int)
    }

    /**
     * Root cause 1 (retro-anomaly diagnosis): the envelope must re-emit the SERVER's
     * issued entries — `pointName`/`position`/`isFixed`/`id`/`flag`/`state`/`glat`/
     * `glon` preserved, server order kept — instead of the old self-invented `P_n`
     * numbering, and it must carry the `geoFencesJson` append of builder.py:217-218.
     */
    @Test
    fun `fivePointJson uses the official envelope and alphabetical point fields`() {
        val flag = 1_750_123_453_290L
        val envelope = Json.parseToJsonElement(Settlement.fivePointJson(issuedPolicy(), flag)).jsonObject

        assertEquals(
            listOf("fivePointJson", "freedomShowFence", "geoFencesJson", "runAreaId", "useZip"),
            envelope.keys.toList(),
            "official outer key order",
        )
        assertEquals("false", envelope.getValue("freedomShowFence").jsonPrimitive.content)
        assertEquals("false", envelope.getValue("useZip").jsonPrimitive.content)
        assertEquals(-1, envelope.getValue("runAreaId").jsonPrimitive.content.toInt())
        assertEquals(
            "[]",
            envelope.getValue("geoFencesJson").jsonPrimitive.content,
            "a school with no geoFences appends the upstream empty list (client.py:180)",
        )

        val inner = Json.parseToJsonElement(envelope.getValue("fivePointJson").jsonPrimitive.content).jsonArray
        assertEquals(2, inner.size)
        val required = inner[0].jsonObject
        assertEquals(
            listOf("flag", "glat", "glon", "id", "isFixed", "isPass", "lat", "lon", "pointName", "position", "state"),
            required.keys.toList(),
            "official alphabetical 11-field point layout",
        )
        assertEquals(flag, required.getValue("flag").jsonPrimitive.content.toLong())
        assertEquals("点位一", required.getValue("pointName").jsonPrimitive.content)
        assertEquals(0, required.getValue("position").jsonPrimitive.content.toInt(), "position is 0-based")
        assertEquals(1, required.getValue("id").jsonPrimitive.content.toInt(), "id is 1-based sequence")
        assertEquals(1, required.getValue("isFixed").jsonPrimitive.content.toInt())
        assertEquals(0, required.getValue("state").jsonPrimitive.content.toInt())
        assertEquals(34.7546, required.getValue("lat").jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(113.6208, required.getValue("lon").jsonPrimitive.content.toDouble(), 0.0)
        assertEquals(34.75462, required.getValue("glat").jsonPrimitive.content.toDouble(), 1e-9)
        assertEquals(113.62082, required.getValue("glon").jsonPrimitive.content.toDouble(), 1e-9)
        assertEquals("true", required.getValue("isPass").jsonPrimitive.content)
        assertEquals(
            0,
            inner[1].jsonObject.getValue("isFixed").jsonPrimitive.content.toInt(),
            "an optional issued entry keeps isFixed=0",
        )
        assertEquals(2, inner[1].jsonObject.getValue("id").jsonPrimitive.content.toInt())
        assertEquals(1, inner[1].jsonObject.getValue("position").jsonPrimitive.content.toInt())
    }

    // --- fixtures reconstructed from the golden `inputs` block (single source of truth) ---

    private fun track(): List<TrackPoint> {
        val spec = golden.getValue("inputs").jsonObject.getValue("track").jsonObject
        val duration = spec.getValue("durationSec").jsonPrimitive.int
        val lat = spec.getValue("lat").jsonPrimitive.content.toDouble()
        val lng0 = spec.getValue("lng0").jsonPrimitive.content.toDouble()
        val lngStep = spec.getValue("lngStep").jsonPrimitive.content.toDouble()
        val speed = spec.getValue("speedMps").jsonPrimitive.content.toDouble()
        val cadence = spec.getValue("cadence").jsonPrimitive.content.toDouble()
        return List(duration + 1) { i -> TrackPoint(lat, lng0 + i * lngStep, i, speed, cadence) }
    }

    private fun handle(): UploadHandle {
        val spec = golden.getValue("inputs").jsonObject.getValue("handle").jsonObject
        return UploadHandle(
            uid = spec.getValue("uid").jsonPrimitive.content,
            unid = spec.getValue("unid").jsonPrimitive.content,
            uuid = spec.getValue("uuid").jsonPrimitive.content,
            startTimeMs = spec.getValue("startTimeMs").jsonPrimitive.long,
            stopTimeMs = spec.getValue("stopTimeMs").jsonPrimitive.long,
        )
    }

    /** Two issued entries shaped like `pointsResModels` (fixture policy/five_point.json). */
    private fun issuedPolicy(): RunPolicy = RunPolicy(
        requiredPoints = listOf(LatLng(34.7546, 113.6208)),
        optionalPoints = listOf(LatLng(34.7546, 113.6212)),
        fence = emptyList(),
        paceMinSecPerKm = 0,
        paceMaxSecPerKm = 0,
        validFromHour = 0,
        validToHour = 0,
        maxDistancePerRunM = 0,
        dailyRunLimit = 0,
        faceWindow = null,
        runUuid = "0b9c2f8e-4b6a-4f1e-9d2c-7a5e3f1b8c4d",
        issuedPoints = listOf(
            issuedPoint(70201, "点位一", 34.7546, 113.6208, fixed = 1, position = 1),
            issuedPoint(70204, "点位四", 34.7546, 113.6212, fixed = 0, position = 4),
        ),
    )

    /** One raw `pointsResModels` entry, kept verbatim the way PolicyClient does. */
    private fun issuedPoint(
        id: Int,
        name: String,
        lat: Double,
        lng: Double,
        fixed: Int,
        position: Int,
    ): IssuedPoint {
        val raw = Json.parseToJsonElement(
            """{"id":$id,"pointName":"$name","lat":$lat,"lng":$lng,""" +
                """"isFixed":$fixed,"position":$position,"flag":0,"state":0,""" +
                """"glat":${lat + 0.00002},"glon":${lng + 0.00002}}""",
        ).jsonObject
        return IssuedPoint(lat, lng, raw)
    }

    private fun policy(): RunPolicy {
        val points = golden.getValue("inputs").jsonObject.getValue("requiredPoints").jsonArray
        return RunPolicy(
            requiredPoints = points.jsonArray.map {
                LatLng(
                    it.jsonArray[0].jsonPrimitive.content.toDouble(),
                    it.jsonArray[1].jsonPrimitive.content.toDouble(),
                )
            },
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
    }

    /**
     * The live 配速 window: `speedTop 3.0` / `speedBottom 10.0` 分/km from
     * `run_mode_policy.json` mapped to 180…600 s/km exactly like `PolicyClient`.
     */
    private fun paceWindowPolicy(): RunPolicy =
        policy().copy(paceMinSecPerKm = 180, paceMaxSecPerKm = 600)

    private fun params(): ProtocolParams = ProtocolParams(
        aesKey = "0123456789abcdef".toByteArray(),
        kdfSalt = "user12345:".repeat(4).toByteArray(),
        rsaPublicKey = "unused-for-settlement",
        endpointBase = "https://offline.invalid",
        // The settlement salt the golden was signed with (upstream SPORT_STATIC_SALT,
        // identical to the core sign salt).
        signSalt = golden.getValue("salt").jsonPrimitive.content,
        versionTag = 1,
    )

    /** Python `str(v)` rendering of a body value for the sign field list. */
    private fun pythonStr(value: JsonElement): String = when (value) {
        // Upstream builder.py:177 carries goalId as the literal string "null" in the sign
        // map while the body (line 237) carries JSON null.
        is JsonNull -> "null"
        is JsonPrimitive -> value.content
        else -> throw IllegalArgumentException("sign value must be scalar, got $value")
    }

    private fun parseBody(bytes: ByteArray): JsonObject =
        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject

    private fun JsonObject.beginTime(): Long = getValue("beginTime").jsonPrimitive.long
    private fun JsonObject.endTime(): Long = getValue("endTime").jsonPrimitive.long

    private fun settlementGolden(): JsonObject {
        val text = checkNotNull(javaClass.classLoader.getResourceAsStream("vectors/sign.json")) {
            "missing vectors/sign.json (run python tools/gen-vectors.py)"
        }.use { it.readBytes().toString(Charsets.UTF_8) }
        return Json.parseToJsonElement(text).jsonObject.getValue("settlement").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("name").jsonPrimitive.content == "track-derived-760s" }
    }
}
