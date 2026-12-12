package dev.campusrun.core.upload

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.crypto.Signer
import dev.campusrun.core.policy.IssuedPoint
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.track.Geo
import dev.campusrun.core.track.TrackPoint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 31-field settlement request assembly, ported from upstream
 * `协议/7.3.92/running/builder.py` `build_submission_payload` (the `save/record` body).
 *
 * ### What is produced
 *
 * [buildRequest] returns the compact UTF-8 JSON of upstream's `save_record` dict: the 31
 * sign fields (`sign_map`, builder.py:165-197) plus the body-only entries
 * (`allLocJson`, `fivePointJson`, `originalSign`, `signature`, the 10 s bucket arrays,
 * ...), in upstream's key order. `signature` is [Signer.settlementDigest] (upstream
 * `compute_sport_signature`) over the pre-rendered `k=v` field list; `originalSign` is
 * upstream `compute_original_sign` (plain key sort, same field list). None of the 31
 * fields is null upstream, so no key is omitted — except `goalId`, which upstream signs
 * as the literal string `"null"` (builder.py:177) while the body carries JSON `null`
 * (builder.py:237); the rendering helper reproduces exactly that.
 *
 * ### Field derivations (upstream formulas, unchanged — except `speed`, see below)
 *
 * ```text
 * durationSec = last.elapsedSec - first.elapsedSec      (1 Hz TrackPoint samples)
 * totalDis    = round(path length)                      (consistency.check_track meters)
 * totalSteps  = round(sum(stepRateHz * dt) / 60)        (stepRateHz is steps/MINUTE)
 * avgStepFreq = round(totalSteps * 60.0 / durationSec)  (builder.py:161)
 * speed       = round(durationSec * 1e6 / (60 * totalDis))   PACE — DELIBERATE DEVIATION
 * complete    = totalDis >= selDistance && durationSec >= selRunTime (builder.py:159)
 * unCompleteReason = 0 if complete else 10              (builder.py:160)
 * ```
 *
 * ### Why `speed` deviates from upstream `builder.py:162`
 *
 * Upstream computes `speed = round(totalDis / durationSec * 1000)` — average SPEED in
 * m/s ×1000 (2671 for the canonical 2030 m / 760 s run). The platform, however, consumes
 * `speed` as **平均配速**: it renders `speed / 1000` in **min/km** (2671 → 2.671 → "2'40"")
 * and validates that number against `speedTop 3.0 … speedBottom 10.0` 分/km
 * (= `RunPolicy.paceMinSecPerKm … paceMaxSecPerKm` / 60). 2.671 < 3.0 ⇒ the 配速 rule
 * fails ⇒ 成绩无效 on every real record, while the true pace 6'14"/km ∈ [3'00", 10'00"]
 * passes. Full evidence chain: `.superpowers/sdd/pace-diagnosis.md` (root cause §3).
 * Hence this build emits **pace in min/km ×1000** instead — a deliberate, documented
 * divergence from `builder.py:162`, not a porting slip; every other field stays
 * byte-identical to upstream.
 *
 * `stopTime - startTime == durationSec * 1000` is enforced like upstream
 * `consistency.validate_totals` (the same check [UploadHandle] already guarantees).
 *
 * ### Constants RunPolicy cannot express (Task 9 live calibration)
 *
 * Upstream takes these from the school rule body, which [RunPolicy] (Task 6) does not
 * carry, so the upstream builder *defaults* are used: `selDistance = 2000`,
 * `selRunTime = 0`, `policy = 1`, `sportType = 1` (计分跑), `calorie = 135`,
 * `avgPower = 150`. The settlement salt comes from `params.signSalt`, whose value is
 * byte-identical to upstream `running/config.py` `SPORT_STATIC_SALT`
 * (`2slhe02lsfiwowlcixisla_sls-_slaor`).
 *
 * [fivePointJson] builds the sportType=1 envelope of builder.py:210-219: the server's
 * own issued entries when [RunPolicy.issuedPoints] is present (the five-point API path,
 * upstream `FivePoint.to_dict`), the `requiredPoints`/`optionalPoints` coordinate
 * reconstruction otherwise, `runAreaId=-1` (upstream builder default; the live area id
 * is not in the model) and `geoFencesJson:"[]"` for a school without fences
 * (builder.py:217-218). The SAME string feeds the `fivePointJson` body field here and
 * the OBS `fixed_point_json` (builder.py:284) — see [fivePointJson].
 */
object Settlement {

    /** Upstream builder.py defaults (see KDoc; RunPolicy carries no rule-body values). */
    private const val SEL_DISTANCE_M = 2000
    private const val SEL_RUN_TIME_S = 0
    private const val POLICY_FLAG = 1
    private const val SPORT_TYPE = 1
    private const val CALORIE = 135
    private const val AVG_POWER = 150

    private const val MAX_RUN_TIME = 7200
    private const val MIN_STEPS = 2000

    fun buildRequest(
        policy: RunPolicy,
        track: List<TrackPoint>,
        handle: UploadHandle,
        params: ProtocolParams,
    ): ByteArray {
        val totals = deriveTotals(track)
        require(handle.stopTimeMs - handle.startTimeMs == totals.durationSec * 1000L) {
            "timestamps do not match totalTime: " +
                "${handle.stopTimeMs} - ${handle.startTimeMs} != ${totals.durationSec * 1000L}"
        }
        val startTimeMs = handle.startTimeMs
        val uid = handle.uid.toLongOrNull()
            ?: throw IllegalArgumentException("settlement uid must be numeric, got ${handle.uid}")
        val unid = handle.unid.toLongOrNull() ?: 0 // upstream int(self.unid or 0)
        val complete = totals.totalDis >= SEL_DISTANCE_M && totals.durationSec >= SEL_RUN_TIME_S

        // The 31 upstream sign fields, in upstream sign_map order (builder.py:165-197).
        val signValues = linkedMapOf<String, JsonElement>(
            "address" to JsonPrimitive(""),
            "avgPower" to JsonPrimitive(AVG_POWER),
            "avgStepFreq" to JsonPrimitive(avgStepFreq(totals)),
            "calorie" to JsonPrimitive(CALORIE),
            "complete" to JsonPrimitive(complete),
            "errorCode" to JsonPrimitive(0),
            "faceCheck" to JsonPrimitive(0),
            "geeToken" to JsonPrimitive(""),
            "getPrize" to JsonPrimitive(false),
            "goalId" to JsonNull,
            "policy" to JsonPrimitive(POLICY_FLAG),
            "selDistance" to JsonPrimitive(SEL_DISTANCE_M),
            "selRunTime" to JsonPrimitive(SEL_RUN_TIME_S),
            "selectedUnid" to JsonPrimitive(unid),
            "speed" to JsonPrimitive(averagePaceMilli(totals)), // platform reads it as 配速 (min/km x1000)
            "sportType" to JsonPrimitive(SPORT_TYPE),
            "startTime" to JsonPrimitive(startTimeMs),
            "status" to JsonPrimitive(1),
            "stopTime" to JsonPrimitive(handle.stopTimeMs),
            "themeId" to JsonPrimitive(0),
            "totalAscent" to JsonPrimitive(0),
            "totalDis" to JsonPrimitive(totals.totalDis),
            "totalSteps" to JsonPrimitive(totals.totalSteps),
            "totalTime" to JsonPrimitive(totals.durationSec),
            "uid" to JsonPrimitive(uid),
            "unCompleteReason" to JsonPrimitive(if (complete) 0 else 10),
            "unauthorized" to JsonPrimitive(0),
            "useMobilityTools" to JsonPrimitive(0),
            "uuid" to JsonPrimitive(handle.uuid),
            "validDis" to JsonPrimitive(totals.totalDis),
            "validTime" to JsonPrimitive(totals.durationSec),
        )
        require(signValues.size == SIGN_FIELD_COUNT) {
            "settlement sign map must have $SIGN_FIELD_COUNT fields, got ${signValues.size}"
        }

        val signFields = signValues.map { (key, value) -> "$key=${pythonStr(value)}" }
        val signature = Signer.settlementDigest(signFields, params.signSalt)
        val originalSign = signFields
            .sortedBy { it.substringBefore('=') } // upstream compute_original_sign key sort
            .joinToString("&")

        val extras = mapOf<String, JsonElement>(
            "allLocJson" to JsonPrimitive(allLocJson(track, startTimeMs)),
            "fivePointJson" to JsonPrimitive(fivePointJson(policy)),
            "isUpload" to JsonPrimitive(false),
            "latitude" to JsonPrimitive(track.first().lat),
            "longitude" to JsonPrimitive(track.first().lng),
            "maxRunTime" to JsonPrimitive(MAX_RUN_TIME),
            "minSteps" to JsonPrimitive(MIN_STEPS),
            "originalSign" to JsonPrimitive(originalSign),
            "recordUrl" to JsonPrimitive(""),
            "roomId" to JsonPrimitive(0),
            "segmentJson" to JsonPrimitive("[]"),
            "signature" to JsonPrimitive(signature),
            "speedPerTenSec" to speedBuckets(track, startTimeMs),
            "stepsPerTenSec" to stepBuckets(track, startTimeMs),
        )

        // Upstream save_record key order (builder.py:225-271): sign fields and extras
        // interleaved, originalSign after minSteps, signature after selectedUnid.
        val body = LinkedHashMap<String, JsonElement>(SAVE_RECORD_ORDER.size)
        SAVE_RECORD_ORDER.forEach { key -> body[key] = extras[key] ?: signValues.getValue(key) }
        return JsonObject(body).toString().toByteArray(Charsets.UTF_8)
    }

    private fun avgStepFreq(totals: TrackTotals): Int =
        pyRound(totals.totalSteps * 60.0 / totals.durationSec).toInt()

    /**
     * The `speed` sign/body field as the platform reads it: **average pace in min/km ×1000**
     * (`pyRound(durationSec * 1_000_000 / (60 * totalDis))`, half-even like every other
     * derivation here). 2030 m / 760 s → 6240 → 6.240 分/km → "6'14"", inside the
     * `speedTop 3.0 … speedBottom 10.0` 分/km window.
     *
     * Deliberate deviation from upstream `builder.py:162` (average speed, m/s ×1000) —
     * see the class KDoc and `.superpowers/sdd/pace-diagnosis.md`: the platform consumes
     * `speed` as 配速, so upstream's formula makes every submission fail the 配速 rule.
     */
    private fun averagePaceMilli(totals: TrackTotals): Int =
        pyRound(totals.durationSec * 1_000_000.0 / (60.0 * totals.totalDis)).toInt()

    /**
     * Upstream `fivePointJson` sportType=1 envelope (builder.py:210-219): the SAME string
     * the save/record body carries AND the string [RunUploader] gzips into the OBS
     * `fixed_point_json` (builder.py:284 — upstream builds ONE `five_pt_json` value and
     * consumes it twice, so the two can never diverge).
     *
     * - [RunPolicy.issuedPoints] non-empty (the five-point API path): re-emit the
     *   server's own entries exactly the way upstream's `FivePoint.to_dict` does
     *   (running/models.py:38-48) — the `raw` subset (`id,flag,state,glat,glon,glng`,
     *   the key tuple of builder.py:94) first, then `lat, lon, isFixed, isPass:true,
     *   pointName, position` — preserving the server's names, positions and ORDER
     *   instead of the self-invented `P_n` numbering this port used to send.
     * - Otherwise (fence `passPoints` path): the coordinate-only reconstruction, because
     *   [RunPolicy] keeps no raw entries there (documented approximation; the live school
     *   has no `passPoints` at all).
     * - `geoFencesJson` follows builder.py:217-218 with client.py:180's call: production
     *   always passes the fence list, so a school with no `geoFences` (the live school)
     *   carries the literal `"[]"`. When the school DOES advertise a polygon we cannot
     *   rebuild upstream's raw fence objects from [RunPolicy.fence], so the key is
     *   omitted — builder's own `geo_fences_json=None` path, which appends nothing.
     */
    fun fivePointJson(policy: RunPolicy): String {
        val inner = if (policy.issuedPoints.isNotEmpty()) {
            buildJsonArray {
                policy.issuedPoints.forEachIndexed { index, issued ->
                    add(issuedPointJson(issued, index))
                }
            }.toString()
        } else {
            val points = policy.requiredPoints.map { it to 1 } + policy.optionalPoints.map { it to 0 }
            buildJsonArray {
                points.forEachIndexed { index, (point, fixed) ->
                    add(
                        buildJsonObject {
                            put("lat", point.lat)
                            put("lon", point.lng)
                            put("isFixed", fixed)
                            put("isPass", true) // upstream marks every checkpoint passed
                            put("pointName", "P_${index + 1}")
                            put("position", index + 1)
                        },
                    )
                }
            }.toString()
        }
        return buildJsonObject {
            put("useZip", false)
            put("fivePointJson", inner)
            put("runAreaId", -1)
            put("freedomShowFence", false)
            // Append rule (builder.py:217-218): only when the fence list is known — and
            // the live school's list is empty, i.e. the upstream literal "[]".
            if (policy.fence.isEmpty()) put("geoFencesJson", "[]")
        }.toString()
    }
}

/** Derived run totals shared with the OBS payload ([RunUploader]). */
internal data class TrackTotals(val durationSec: Int, val totalDis: Int, val totalSteps: Int)

/**
 * Upstream `validate_totals` + `check_track` totals derivation over a 1 Hz [TrackPoint]
 * track: duration from the endpoints, distance as the rounded path length, steps from
 * the per-minute cadence carried in `stepRateHz` (`sum(rate * dt) / 60`).
 */
internal fun deriveTotals(track: List<TrackPoint>): TrackTotals {
    require(track.size >= 2) { "track needs at least 2 points, got ${track.size}" }
    require(track.first().elapsedSec == 0) {
        "track must start at elapsedSec 0 (upstream check_track: points[0].time == startTime)"
    }
    val durationSec = track.last().elapsedSec - track.first().elapsedSec
    require(durationSec > 0) { "track duration must be positive, got $durationSec" }
    for (i in 1 until track.size) {
        require(track[i].elapsedSec > track[i - 1].elapsedSec) {
            "track timestamps must strictly increase at index $i"
        }
    }
    val totalDis = pyRound(Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })).toInt()
    require(totalDis > 0) { "track path length must be a positive number of metres" }
    var cadenceSeconds = 0.0
    for (i in 0 until track.size - 1) {
        cadenceSeconds += track[i].stepRateHz * (track[i + 1].elapsedSec - track[i].elapsedSec)
    }
    val totalSteps = pyRound(cadenceSeconds / 60.0).toInt()
    require(totalSteps >= 0) { "total steps must be non-negative" }
    return TrackTotals(durationSec, totalDis, totalSteps)
}

/**
 * Upstream `allLocJson`: one `GpsPoint.to_dict()` per sample, absolute epoch ms.
 *
 * Realism divergence from upstream's constant defaults (retro-anomaly diagnosis §1
 * rows 1-2, brief items 1-2): `accuracy` carries the synthesizer's per-sample
 * [TrackPoint.accuracyM] (seeded 4-18 m autocorrelated drift) and `time` adds
 * [TrackPoint.timeJitterMs] (sub-second jitter; the first/last anchors stay exact so
 * `startTime`/`stopTime` and upstream `check_track`'s endpoint rules still hold) —
 * the fingerprints a semester-level statistical sweep can read straight off
 * `run_data`. Hand-built tracks keep upstream's `3.0` / strict-grid behaviour via
 * the [TrackPoint] defaults.
 *
 * `isValid` deliberately stays `true` on EVERY point (documented choice, diagnosis
 * row 3 / brief item 7): a server-side invalid-point drop could skip a pinned
 * checkpoint and flip the type 9 「按顺序通过所有点位」 recheck — the exact rule we
 * must not endanger — so point-level realism is carried by the accuracy drift
 * instead of validity flags.
 */
internal fun allLocJson(track: List<TrackPoint>, startTimeMs: Long): String =
    buildJsonArray {
        track.forEach { point ->
            add(
                buildJsonObject {
                    put("lat", point.lat)
                    put("lon", point.lng)
put("time", startTimeMs + point.elapsedSec * 1000L + point.timeJitterMs)
                    put("speed", point.speedMps)
                    put("accuracy", point.accuracyM)
                    put("isValid", true)
                },
            )
        }
    }.toString()

/**
 * 10 s distance buckets with upstream `consistency.time_buckets` window/queue semantics
 * *derived from the same samples `allLocJson` publishes* (retro-anomaly §1 row 7,
 * brief item 5): the cumulative haversine distance is interpolated at each bucket
 * boundary over the wire timeline, scaled so the buckets telescope to
 * [TrackTotals.totalDis] exactly, then floor-differenced in cents — the same integer
 * arithmetic upstream applies, so a uniform track still reproduces upstream's bytes
 * (SettlementTest golden) while a synthesized track's buckets finally move with its
 * varying speeds instead of the constant 26.71 m that contradicted run_data's ±12 %
 * speed wander by cross-check.
 */
internal fun speedBuckets(track: List<TrackPoint>, startTimeMs: Long): JsonArray {
    val totals = deriveTotals(track)
    val boundaryCents = distanceCentsAtBoundaries(track, startTimeMs, totals)
    return bucketWindows(totals) { begin, end, index ->
        val cents = boundaryCents[index] - boundaryCents[index - 1]
        buildJsonObject {
            put("distance", cents / 100.0)
            put("beginTime", startTimeMs + begin)
            put("endTime", startTimeMs + end)
            put("flag", 0)
            put("state", 0)
            put("queueNum", index)
        }
    }
}

/**
 * Cumulative bucket-boundary distances in cents (1/100 m): boundary `k`sits at
 * `min(k × 10 s, duration)` on the WIRE timeline (point times incl. jitter), scaled
 * by`totalDis × 100 / pathLength` so the final boundary lands on `totalDis` exactly —
 * the floor-differenced buckets then telescope to [TrackTotals.totalDis] to the cent
 * (T8's sum invariant) while every single bucket matches the distance the wire
 * samples actually cover.
 */
private fun distanceCentsAtBoundaries(
    track: List<TrackPoint>,
    startTimeMs: Long,
    totals: TrackTotals,
): LongArray {
    val durationMs = totals.durationSec * 1000L
    val bucketCount = ((durationMs + BUCKET_MS - 1) / BUCKET_MS).toInt()
    val times = LongArray(track.size) { startTimeMs + track[it].elapsedSec * 1000L + track[it].timeJitterMs }
    val cumulative = DoubleArray(track.size)
    for (i in 1 until track.size) {
        cumulative[i] = cumulative[i - 1] + Geo.distanceM(
            LatLng(track[i - 1].lat, track[i - 1].lng),
            LatLng(track[i].lat, track[i].lng),
        )
    }
    val totalM = cumulative.last()
    val targetCents = totals.totalDis * 100L
    val scale = if (totalM > 0.0) targetCents / totalM else 100.0
    val boundaryCents = LongArray(bucketCount + 1)
    var pointer = 0
    for (bucket in 1..bucketCount) {
        val boundaryMs = startTimeMs + minOf(bucket *BUCKET_MS, durationMs)
        while (pointer < track.size - 2 && times[pointer + 1] < boundaryMs) pointer++
        val metres = when {
            boundaryMs<= times.first() -> 0.0
            boundaryMs >= times.last() -> totalM
            else -> {
                val span = times[pointer + 1] - times[pointer]
                val fraction = if (span <= 0L) 1.0 else (boundaryMs - times[pointer]).toDouble() / span
                cumulative[pointer] + (cumulative[pointer + 1] - cumulative[pointer]) * fraction.coerceIn(0.0, 1.0)
            }
        }
        boundaryCents[bucket] = floor(metres * scale + BUCKET_EPSILON).toLong()
    }
    return boundaryCents
}

/**
 * 10 s step buckets derived from the SAME per-point cadence (`stepRateHz`) — upstream
 * `time_buckets` windows, fed by realistic points (retro-anomaly §1 row 8, brief item
 * 6). `stepsNum` is the floor-difference of the scaled per-second accumulation (exact
 * telescoping to [TrackTotals.totalSteps]); `maxDiff`/`minDiff`/`avgDiff` carry the
 * within-bucket per-second cadence DELTAS a real pedometer reports as non-zero — a
 * documented divergence from upstream's linear split, which pins all three at 0.0
 * (a constant-cadence track still yields 0.0 here, byte-identical to the golden).
 */
internal fun stepBuckets(track: List<TrackPoint>, startTimeMs: Long): JsonArray {
    val totals = deriveTotals(track)
    val seconds = totals.durationSec
    val cellSteps = perSecondSteps(track, seconds)
    val prefix = DoubleArray(seconds + 1)
    for (i in 0 until seconds) prefix[i + 1] = prefix[i] + cellSteps[i]
    val wireTotal= prefix[seconds]
    val scale = if (wireTotal > 0.0) totals.totalSteps / wireTotal else 1.0
    val bucketCount = (seconds + BUCKET_SECONDS - 1) / BUCKET_SECONDS
    val boundarySteps = LongArray(bucketCount + 1)
    for (queue in 0..bucketCount) {
        val cell = minOf(queue * BUCKET_SECONDS, seconds)
        boundarySteps[queue] = floor(prefix[cell] * scale + BUCKET_EPSILON).toLong()
    }
    return bucketWindows(totals) { begin, end, index ->
        val steps = boundarySteps[index] - boundarySteps[index -1]
        val from = (index - 1) * BUCKET_SECONDS
        val to = minOf(index * BUCKET_SECONDS, seconds)
        var maxDiff = 0.0
        var minDiff = 0.0
        var sumDiff = 0.0
        var count = 0
        for (i in from + 1 until to) {
            val diff = cellSteps[i] - cellSteps[i - 1]
            if (diff > maxDiff) maxDiff = diff
            if (diff < minDiff) minDiff = diff
            sumDiff += diff
            count++
        }
        buildJsonObject {
            put("stepsNum", steps)
            put("beginTime", startTimeMs + begin)
            put("endTime", startTimeMs + end)
            put("flag", 0)
            put("maxDiff", maxDiff)
            put("minDiff", minDiff)
            put("avgDiff", if (count > 0) sumDiff / count else 0.0)
            put("state", 0)
            put("queueNum", index)
        }
    }
}

/**
 * Steps attributed to each nominal 1-second cell of the wire timeline: every track
 * interval contributes `stepRateHz × overlap / 60000` to the cells its jittered wire
 * span covers — the same accumulation [deriveTotals] sums into [TrackTotals.totalSteps].
 */
private fun perSecondSteps(track:List<TrackPoint>, seconds: Int): DoubleArray {
    val cellSteps = DoubleArray(seconds)
    for (i in 0 until track.size- 1) {
        val from = track[i].elapsedSec * 1000L + track[i].timeJitterMs
        val to = track[i + 1].elapsedSec * 1000L + track[i + 1].timeJitterMs
        val rate = track[i].stepRateHz
        var cursor = maxOf(from, 0L)
        while (cursor < to) {
            val cellEnd = cursor - cursor % 1000L + 1000L
            val stop = minOf(cellEnd, to)
            val overlap = stop - cursor
            if (overlap > 0L) {
                val cell = (cursor / 1000L).toInt()
                if (cell in 0 until seconds) cellSteps[cell] += rate * overlap / 60_000.0
            }
            cursor = stop
        }
    }
    return cellSteps
}

/** `for begin in range(0, duration_ms, 10000): end = min(begin + 10000, duration_ms)`. */
private fun bucketWindows(
    totals: TrackTotals,
    make: (beginMs: Long, endMs: Long, queueNum: Int) -> JsonElement,
): JsonArray {
    val durationMs = totals.durationSec * 1000L
    return buildJsonArray {
        var begin = 0L
        var queueNum = 1
        while (begin < durationMs) {
            val end = minOf(begin + BUCKET_MS, durationMs)
            add(make(begin, end, queueNum))
            queueNum++
            begin = end
        }
    }
}

/** Python `str(v)` for the sign field list (bools lower-case, JSON null -> "null"). */
private fun pythonStr(value: JsonElement): String = when (value) {
    is JsonNull -> "null" // upstream sign_map carries goalId as the string "null"
    is JsonPrimitive -> value.content
    else -> throw IllegalArgumentException("settlement sign value must be scalar, got $value")
}

/**
 * Python 3 `round()` (round-half-even) for the integer derivations upstream applies with
 * `round()` — [Geo] and upstream `consistency.distance` may differ in the last ulp, and
 * the half-even rule keeps both languages on the same integer.
 */
internal fun pyRound(value: Double): Long {
    val base = floor(value)
    val fraction = value - base
    val whole = base.toLong()
    return when {
        fraction > 0.5 -> whole + 1
        fraction < 0.5 -> whole
        whole % 2 == 0L -> whole
        else -> whole + 1
    }
}

/**
 * Upstream `FivePoint.to_dict()` (running/models.py:38-48) over one raw five-point
 * issuance entry: the `raw` subset first (the key tuple of builder.py:94), then the six
 * explicit fields — `lat`, `lon`, `isFixed`, `isPass`, `pointName`, `position`. The
 * server's own name/position/isFixed survive untouched; only absent keys fall back to
 * the upstream defaults (`P_{n}` name, `idx + 1` position, `isFixed` = 1).
 */
private fun issuedPointJson(issued: IssuedPoint, index: Int): JsonObject {
    val raw = issued.raw
    return buildJsonObject {
        UPSTREAM_RAW_POINT_KEYS.forEach { key ->
            if (raw.containsKey(key)) put(key, raw.getValue(key))
        }
        put("lat", issued.lat)
        put("lon", issued.lng)
        put("isFixed", raw.intContent("isFixed") ?: 1)
        put("isPass", true) // upstream marks every checkpoint passed
        // Upstream builder reads `name or pointName` (builder.py:92), and GeoPoint has
        // already normalised `name` from `pointName` (policy/models.py:93) — so the
        // server's pointName wins, then `name`, then the P_{n} default.
        put("pointName", raw.stringContent("pointName") ?: raw.stringContent("name") ?: "P_${index + 1}")
        put("position", raw.intContent("position") ?: index + 1)
    }
}

/** Upstream `FivePoint.raw` key subset — `running/builder.py:94`. */
private val UPSTREAM_RAW_POINT_KEYS = listOf("id", "flag", "state", "glat", "glon", "glng")

/** Present-but-blank/non-scalar is treated as absent; null returns null. */
private fun JsonObject.stringContent(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/** Integer content tolerant of `1.0`-style JSON numbers; absent/non-numeric returns null. */
private fun JsonObject.intContent(key: String): Int? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.content.toIntOrNull()
        ?: primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }?.roundToInt()
}

private const val SIGN_FIELD_COUNT = 31
private const val BUCKET_MS = 10_000L
private const val BUCKET_SECONDS = 10

/**
 * Float guard on the floor() boundary derivation: cumulativemetres/step sums carry
 * ~1e-10 rounding noise, and a boundary that should land exactly onan integer cent
 * (the final `totalDis × 100`, a uniform track's everyboundary) must not floor one
 * below it. 1e-6 is orders above the noise and orders below one cent.
 */
private const val BUCKET_EPSILON = 1e-6

/** Upstream `save_record` key order (builder.py:225-271). */
private val SAVE_RECORD_ORDER = listOf(
    "address", "allLocJson", "avgPower", "avgStepFreq", "calorie", "complete", "errorCode",
    "faceCheck", "fivePointJson", "geeToken", "getPrize", "goalId", "isUpload", "latitude",
    "longitude", "maxRunTime", "minSteps", "originalSign", "policy", "recordUrl", "roomId",
    "segmentJson", "selDistance", "selRunTime", "selectedUnid", "signature", "speed",
    "speedPerTenSec", "sportType", "startTime", "status", "stepsPerTenSec", "stopTime",
    "themeId", "totalAscent", "totalDis", "totalSteps", "totalTime", "uid", "unCompleteReason",
    "unauthorized", "useMobilityTools", "uuid", "validDis", "validTime",
)
