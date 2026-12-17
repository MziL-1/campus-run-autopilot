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
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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
 * ### Official OBS payload structures (captured from rrid=1393052063)
 *
 * The live official App reads every run artefact from OBS and expects the official
 * container shapes (see `reference/out/track-investigation/`):
 *
 * - `run_data` is `{"allLocJson":"<array of 27-field points>","useZip":false}`; points are
 *   ordered by `id`, carry system-A coordinates in `gLat`/`gLng` (`lat`/`lng` = -1.0),
 *   `type=5` start marker at `startTime-13s`, first `type=0` at `startTime-6s`, regular
 *   5 s samples at `startTime+3+5k`, checkpoint hits `type=2`, final `type=6`.
 * - `fixed_point_json` / settlement `fivePointJson`:
 *   `{"fivePointJson":"[...]","freedomShowFence":false,"geoFencesJson":"[]","runAreaId":-1,"useZip":false}`
 *   with 11 alphabetical point fields, `flag = startTimeMs - 2710`, `id=1..n`,
 *   `position=0..n-1`.
 * - `speed_json` / `step_freq_json` are `floor(duration/10)` contiguous 10 s windows
 *   beginning at `flag+2069` (= `startTime-641ms`), independent ±15 ms boundary jitter
 *   shared between the two arrays; `id=1..n`, `queueNum=0..n-1`.
 * - `segment_json` starts at `startTime-6s`, first segment ends `startTime+13s`, then
 *   10 s steps with the last clamped to `startTime+duration`.
 * - `laps_json` splits at whole kilometres with a final partial lap.
 *
 * ### Field derivations (upstream formulas, unchanged — except `speed` and the three
 * display metrics, see below)
 *
 * ```text
 * durationSec = last.elapsedSec - first.elapsedSec      (1 Hz TrackPoint samples)
 * totalDis    = round(path length)                      (consistency.check_track meters)
 * totalSteps  = round(sum(stepRateHz * dt) / 60)        (stepRateHz is steps/MINUTE)
 * avgStepFreq = round(totalSteps * 60.0 / durationSec)  (builder.py:161)
 * speed       = round(durationSec * 1e6 / (60 * totalDis))   PACE — DELIBERATE DEVIATION
 * complete    = totalDis >= selDistance && durationSec >= selRunTime (builder.py:159)
 * unCompleteReason = 0 if complete else 10              (builder.py:160)
 * calorie     = round(totalDis * 0.0627 * jitter)            — DELIBERATE DEVIATION
 * avgPower    = round(km/h * 20.4 * jitter)                  — DELIBERATE DEVIATION
 * totalAscent = round(EMA(0.12) ascent of the emitted bdA)   — DELIBERATE DEVIATION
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
 * divergence from `builder.py:162`, not a porting slip.
 *
 * ### Why `calorie` / `avgPower` / `totalAscent` deviate from the upstream constants
 *
 * Upstream ships fixed values (`calorie = 135`, `avgPower = 150`, `totalAscent = 0`).
 * Those are statics from `builder.py`, not measurements: a record that emits an
 * 88–102 m `bdA` altitude series and per-lap `elevationGain` while reporting
 * `totalAscent = 0`, or a fixed 150 W regardless of the pace it just reported, contradicts
 * its own payload — and identical values on every record are their own fingerprint. The real App record
 * (`rrid=1393052063`: 2026.7 m / 633 s / 11.52 km/h) reports `calorie = 127`,
 * `avgPower = 235`, `totalAscent = 10`, which reproduce as
 * `totalDis × 0.0627`, `km/h × 20.4`, and the exponential-smoothed (α = 0.12) ascent of
 * that record's own `bdA` series. This build emits those three derivations, with a small
 * deterministic ±6 % jitter keyed off `startTime` so consecutive runs do not repeat
 * byte-identical display metrics.
 *
 * `stopTime - startTime == durationSec * 1000` is enforced like upstream
 * `consistency.validate_totals` (the same check [UploadHandle] already guarantees).
 *
 * ### Constants RunPolicy cannot express (Task 9 live calibration)
 *
 * Upstream takes these from the school rule body, which [RunPolicy] (Task 6) does not
 * carry, so the upstream builder *defaults* are used: `selDistance = 2000`,
 * `selRunTime = 0`, `policy = 1`, `sportType = 1` (计分跑). The settlement salt comes from
 * `params.signSalt`, whose value is byte-identical to upstream `running/config.py`
 * `SPORT_STATIC_SALT` (`2slhe02lsfiwowlcixisla_sls-_slaor`).
 */
object Settlement {

    /** Upstream builder.py defaults (see KDoc; RunPolicy carries no rule-body values). */
    private const val SEL_DISTANCE_M = 2000
    private const val SEL_RUN_TIME_S = 0
    private const val POLICY_FLAG = 1
    private const val SPORT_TYPE = 1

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

        val artifacts = buildObsArtifacts(policy, track, startTimeMs, totals)

        // The 31 upstream sign fields, in upstream sign_map order (builder.py:165-197).
        val signValues = linkedMapOf<String, JsonElement>(
            "address" to JsonPrimitive(""),
            "avgPower" to JsonPrimitive(artifacts.avgPower),
            "avgStepFreq" to JsonPrimitive(avgStepFreq(totals)),
            "calorie" to JsonPrimitive(artifacts.calorie),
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
            "totalAscent" to JsonPrimitive(artifacts.totalAscent),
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
            "allLocJson" to JsonPrimitive(artifacts.allLocJsonArray),
            "fivePointJson" to JsonPrimitive(artifacts.fixedPointJson),
            "isUpload" to JsonPrimitive(false),
            "latitude" to JsonPrimitive(track.first().lat),
            "longitude" to JsonPrimitive(track.first().lng),
            "maxRunTime" to JsonPrimitive(MAX_RUN_TIME),
            "minSteps" to JsonPrimitive(MIN_STEPS),
            "originalSign" to JsonPrimitive(originalSign),
            "recordUrl" to JsonPrimitive(""),
            "roomId" to JsonPrimitive(0),
            "segmentJson" to JsonPrimitive(artifacts.segmentJson.toString()),
            "signature" to JsonPrimitive(signature),
            "speedPerTenSec" to artifacts.speedBuckets,
            "stepsPerTenSec" to artifacts.stepBuckets,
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
     * Official `fivePointJson` envelope shared by the settlement body and OBS
     * `fixed_point_json` (ONE string, two consumers). Outer key order and the 11
     * alphabetical point fields mirror real rrid=1393052063:
     *
     * `{"fivePointJson":"[...]","freedomShowFence":false,"geoFencesJson":"[]",
     *   "runAreaId":-1,"useZip":false}`
     *
     * Point fields: `flag` = [flagMs], `glat`/`glon` = system A (official App geometry),
     * `lat`/`lon` = system B (server's parallel coordinate set), `id` = 1..n server order,
     * `position` = 0-based order, `state=0`, `isPass=true`.
     */
    fun fivePointJson(policy: RunPolicy, flagMs: Long): String {
        val inner = if (policy.issuedPoints.isNotEmpty()) {
            buildJsonArray {
                policy.issuedPoints.forEachIndexed { index, issued ->
                    add(issuedPointJson(issued, index, flagMs))
                }
            }.toString()
        } else {
            val points = policy.requiredPoints.map { it to 1 } + policy.optionalPoints.map { it to 0 }
            buildJsonArray {
                points.forEachIndexed { index, (point, fixed) ->
                    add(
                        buildJsonObject {
                            put("flag", flagMs)
                            put("glat", point.lat)
                            put("glon", point.lng)
                            put("id", index + 1)
                            put("isFixed", fixed)
                            put("isPass", true)
                            put("lat", point.lat)
                            put("lon", point.lng)
                            put("pointName", "P_${index + 1}")
                            put("position", index)
                            put("state", 0)
                        },
                    )
                }
            }.toString()
        }
        return buildJsonObject {
            put("fivePointJson", inner)
            put("freedomShowFence", false)
            // The official envelope always carries the key (rrid=1393052063 shows `"[]"` for a
            // school with an empty fence list; upstream running/client.py:180 serializes the
            // raw fence entities unconditionally), so it is never dropped.
            put("geoFencesJson", policy.geoFencesJson)
            put("runAreaId", -1)
            put("useZip", false)
        }.toString()
    }
}

/** Derived run totals shared with the OBS payload ([RunUploader]). */
internal data class TrackTotals(val durationSec: Int, val totalDis: Int, val totalSteps: Int)

/** The run-level flag shared by every official OBS artefact: `startTimeMs - 2710`. */
internal const val RUN_FLAG_OFFSET_MS = 2710L

internal fun runFlagMs(startTimeMs: Long): Long = startTimeMs - RUN_FLAG_OFFSET_MS

/** Everything the OBS payload and settlement body publish about one run. */
internal data class ObsArtifacts(
    val flagMs: Long,
    val allLocJsonArray: String,
    val runDataObject: String,
    val fixedPointJson: String,
    val speedBuckets: JsonArray,
    val stepBuckets: JsonArray,
    val segmentJson: JsonArray,
    val lapsJson: JsonArray,
    /** Settlement-only display metrics, derived from THIS run (see [Settlement] KDoc). */
    val calorie: Int,
    val avgPower: Int,
    val totalAscent: Int,
)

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
 * One chronological run_data point. Internal mutable holder; [buildObsArtifacts]
 * serializes it to the official 27-field structure.
 */
private class RawRunPoint(
    var id: Int,
    var type: Int,
    val gainSec: Long,
    val lat: Double,
    val lng: Double,
) {
    var radius: Double = RADIUS_DEFAULT

    /**
     * The official per-point `speed` is the **instantaneous pace in min/km**, not a speed:
     * every point of real rrid=1393052063 satisfies `speed = round2(1000 / (60 * avgSpeed))`
     * (median 5.26 min/km for a run whose point-wise `avgSpeed` median is 3.17 m/s, and the
     * odd-looking 34.01 / 14.72 / 14.67 readings are just the short first/last hops).
     * [dev.campusrun.core.track.TrackPoint.speedMps] therefore does NOT feed this field; it
     * is set from the emitted geometry in [buildRunDataPoints].
     */
    var speed: Double = 0.0
    var totalDis: Double = 0.0
    var avgSpeed: Double = 0.0
    var bdS: Double = 0.0
    var bdD: Double = 0.0
    var bdA: Double = 0.0
    var count: Int = 0
}

internal fun buildObsArtifacts(
    policy: RunPolicy,
    track: List<TrackPoint>,
    startTimeMs: Long,
    totals: TrackTotals = deriveTotals(track),
): ObsArtifacts {
    val flagMs = runFlagMs(startTimeMs)
    val chrono = buildRunDataPoints(policy, track, startTimeMs, totals, flagMs)

    // id order: type0 (id=1) first, type5 (id=2) second, then chronological id=3..N.
    val byId = ArrayList<RawRunPoint>(chrono.size)
    byId += chrono[1]
    byId += chrono[0]
    for (i in 2 until chrono.size) byId += chrono[i]
    byId.forEachIndexed { index, point -> point.id = index + 1 }

    val allLocArray = buildJsonArray {
        byId.forEach { add(runDataPointJson(it, flagMs, startTimeMs)) }
    }.toString()
    val runDataObject = buildJsonObject {
        put("allLocJson", allLocArray)
        put("useZip", false)
    }.toString()

    val windows = bucketWindows(startTimeMs, flagMs, totals.durationSec)
    val speedBuckets = buildSpeedBuckets(chrono, windows, flagMs)
    val stepBuckets = buildStepBuckets(track, windows, totals, startTimeMs, flagMs)
    val segmentJson = buildSegmentJson(track, chrono, startTimeMs, totals, flagMs)
    val lapsJson = buildLapsJson(chrono, startTimeMs, totals, flagMs)

    return ObsArtifacts(
        flagMs = flagMs,
        allLocJsonArray = allLocArray,
        runDataObject = runDataObject,
        fixedPointJson = Settlement.fivePointJson(policy, flagMs),
        speedBuckets = speedBuckets,
        stepBuckets = stepBuckets,
        segmentJson = segmentJson,
        lapsJson = lapsJson,
        calorie = calorieKcal(totals, startTimeMs),
        avgPower = avgPowerWatts(totals, startTimeMs),
        totalAscent = totalAscentMeters(chrono),
    )
}

private fun buildRunDataPoints(
    policy: RunPolicy,
    track: List<TrackPoint>,
    startTimeMs: Long,
    totals: TrackTotals,
    flagMs: Long,
): List<RawRunPoint> {
    val startSec = startTimeMs / 1000L // epoch times in this app are positive
    val durationSec = totals.durationSec
    val first = track.first()
    val second = track[1]

    // type5 starts ~3.4 m behind the first run sample (real sample: 3.4267 m at -13 s).
    val mPerLat = Geo.distanceM(LatLng(first.lat, first.lng), LatLng(first.lat + 1.0, first.lng))
    val mPerLng = Geo.distanceM(LatLng(first.lat, first.lng), LatLng(first.lat, first.lng + 1.0))
    val dx = (second.lng - first.lng) * mPerLng
    val dy = (second.lat - first.lat) * mPerLat
    val norm = sqrt(dx * dx + dy * dy)
    val backDist = 3.4266796112060547
    val backX = if (norm > 1e-9) -dx / norm * backDist else -backDist
    val backY = if (norm > 1e-9) -dy / norm * backDist else 0.0
    val type5Lat = first.lat + backY / mPerLat
    val type5Lng = first.lng + backX / mPerLng

    val chrono = ArrayList<RawRunPoint>()
    chrono += RawRunPoint(
        id = 0,
        type = 5,
        gainSec = startSec - 13L,
        lat = type5Lat,
        lng = type5Lng,
    )
    chrono += RawRunPoint(
        id = 0,
        type = 0,
        gainSec = startSec - 6L,
        lat = first.lat,
        lng = first.lng,
    )

    var lastCoord = LatLng(first.lat, first.lng)
    var previousCoord = lastCoord
    var e = 3
    while (e < durationSec) {
        val sample = sampleTrackAt(track, e.toDouble())
        previousCoord = lastCoord
        chrono += RawRunPoint(
            id = 0,
            type = 0,
            gainSec = startSec + e,
            lat = sample.lat,
            lng = sample.lng,
        )
        lastCoord = LatLng(sample.lat, sample.lng)
        e += 5
    }

    // Final type=6 is the GPS-drift end marker: a ~5.6 m position jump at run end. Its
    // `avgSpeed`/`speed` then follow from that drift (real sample: 5.6 m over 5 s →
    // avgSpeed 1.14 m/s, speed 14.67 min/km). It does NOT add to totalDis — id129 keeps
    // id128's totalDis in the real sample.
    val stepX = (lastCoord.lng - previousCoord.lng) * mPerLng
    val stepY = (lastCoord.lat - previousCoord.lat) * mPerLat
    val stepNorm = sqrt(stepX * stepX + stepY * stepY)
    val driftDist = 5.6
    val driftX = if (stepNorm > 1e-9) -stepY / stepNorm * driftDist else driftDist
    val driftY = if (stepNorm > 1e-9) stepX / stepNorm * driftDist else 0.0
    chrono += RawRunPoint(
        id = 0,
        type = 6,
        gainSec = startSec + durationSec,
        lat = lastCoord.lat + driftY / mPerLat,
        lng = lastCoord.lng + driftX / mPerLng,
    )

    // Mark checkpoint hits (type=2) among the regular 5 s samples, in fixed-point order.
    val targets = if (policy.issuedPoints.isNotEmpty()) {
        policy.issuedPoints.map { it.gcj }
    } else {
        policy.requiredPoints + policy.optionalPoints
    }
    if (targets.isNotEmpty()) {
        val used = BooleanArray(chrono.size)
        val regularRange = 2 until (chrono.size - 1) // excludes type5/id1 and final type6
        for (target in targets) {
            var bestIndex = -1
            var bestDistance = Double.MAX_VALUE
            for (i in regularRange) {
                if (used[i]) continue
                val d = Geo.distanceM(LatLng(chrono[i].lat, chrono[i].lng), target)
                if (d < bestDistance) {
                    bestDistance = d
                    bestIndex = i
                }
            }
            if (bestIndex >= 0) {
                used[bestIndex] = true
                chrono[bestIndex].type = 2
            }
        }
    }

    // Accuracy episodes: the handset reports one of a few quantised accuracies and the
    // worse readings arrive in short contiguous runs (see [applyRadiusEpisodes]).
    applyRadiusEpisodes(chrono, flagMs)

    // Derived chronological fields: cumulative haversine, avgSpeed, the pace carried in
    // `speed`, smoothed speed, heading, altitude and satellite count.
    var ema = 0.0
    var sats = satelliteSeed(flagMs)
    for (i in chrono.indices) {
        val p = chrono[i]
        p.bdA = altitudeAt(p.gainSec - startSec)
        sats = satelliteCount(sats, flagMs, p.gainSec)
        p.count = sats
        if (i == 0) {
            p.totalDis = 0.0
            p.avgSpeed = 0.0
            p.speed = 0.0
            p.bdS = 0.0
            p.bdD = 0.0
        } else {
            val prev = chrono[i - 1]
            val dist = Geo.distanceM(LatLng(prev.lat, prev.lng), LatLng(p.lat, p.lng))
            p.totalDis = if (p.type == 6) prev.totalDis else prev.totalDis + dist
            val dt = (p.gainSec - prev.gainSec).toDouble()
            val mps = if (dt > 0.0) dist / dt else 0.0
            p.avgSpeed = round2(mps)
            p.speed = if (mps > 0.0) round2(PACE_MIN_PER_KM_PER_MPS / mps) else 0.0
            p.bdD = if (dist > 1e-6) bearingDeg(LatLng(prev.lat, prev.lng), LatLng(p.lat, p.lng)) else prev.bdD
            ema = if (i == 1) p.avgSpeed else 0.7 * ema + 0.3 * p.avgSpeed
            p.bdS = round2(max(0.0, ema))
        }
    }
    return chrono
}

/** `1000 m/km / 60 s/min`: pace in min/km = [PACE_MIN_PER_KM_PER_MPS] / (m/s). */
private const val PACE_MIN_PER_KM_PER_MPS = 1000.0 / 60.0

private data class TrackSample(val lat: Double, val lng: Double, val speedMps: Double)

private fun sampleTrackAt(track: List<TrackPoint>, elapsed: Double): TrackSample {
    if (elapsed <= track.first().elapsedSec) {
        val p = track.first()
        return TrackSample(p.lat, p.lng, p.speedMps)
    }
    if (elapsed >= track.last().elapsedSec) {
        val p = track.last()
        return TrackSample(p.lat, p.lng, p.speedMps)
    }
    var lo = 0
    var hi = track.size - 1
    while (lo + 1 < hi) {
        val mid = (lo + hi) / 2
        if (track[mid].elapsedSec <= elapsed) lo = mid else hi = mid
    }
    val a = track[lo]
    val b = track[hi]
    val span = (b.elapsedSec - a.elapsedSec).toDouble()
    val f = if (span <= 0.0) 1.0 else ((elapsed - a.elapsedSec) / span).coerceIn(0.0, 1.0)
    return TrackSample(
        lat = a.lat + (b.lat - a.lat) * f,
        lng = a.lng + (b.lng - a.lng) * f,
        speedMps = a.speedMps + (b.speedMps - a.speedMps) * f,
    )
}

private fun runDataPointJson(p: RawRunPoint, flagMs: Long, startTimeMs: Long): JsonObject {
    val startSec = startTimeMs / 1000L
    val totalTime = max(0, (p.gainSec - startSec).toInt())
    val queueNum = if (totalTime < 5) 0 else (totalTime - 5) / 10
    return buildJsonObject {
        put("avgSpeed", p.avgSpeed)
        put("bdA", p.bdA)
        put("bdD", p.bdD)
        put("bdG", 1)
        put("bdS", p.bdS)
        put("coorType", "gcj02")
        put("count", p.count)
        put("dtr", 0.0)
        put("flag", flagMs)
        put("gLat", p.lat)
        put("gLng", p.lng)
        put("gainTime", formatGainTime(p.gainSec))
        put("id", p.id)
        put("lat", -1.0)
        put("lng", -1.0)
        put("locType", 1)
        put("locationId", "")
        put("queueNum", queueNum)
        put("radius", p.radius)
        put("speed", p.speed)
        put("state", 1)
        put("stepDistance", 0.0)
        put("totalDis", p.totalDis)
        put("totalTime", totalTime)
        put("type", p.type)
        put("validDis", p.totalDis)
        put("validTime", totalTime)
    }
}

/** `gainTime` is the platform's China wall clock (Asia/Shanghai), independent of device TZ. */
private fun formatGainTime(gainSec: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
    }.format(Date(gainSec * 1000L))

private fun altitudeAt(t: Long): Double {
    val x = t.toDouble()
    val value = 94.5 +
        3.5 * sin(2 * PI * x / 190.0 + 0.6) +
        1.5 * sin(2 * PI * x / 67.0 + 1.1) +
        0.6 * sin(2 * PI * x / 23.0)
    return round2(value)
}

private fun satelliteSeed(flagMs: Long): Int {
    val x = flagMs * -7046029254386353131L // 0x9E3779B97F4A7C15 (golden-ratio multiplier)
    val h = (x xor (x ushr 33)) * -49064778989728563L
    val v = (h xor (h ushr 33)) and 0x7fffffffL
    return 62 + (v % 17L).toInt()
}

/**
 * Satellite count is a bounded random walk, not per-point noise: real
 * rrid=1393052063 gives mean 70.9, sd 6.4, lag-1 autocorrelation 0.72 over 46..82, i.e.
 * the sky quality drifts across the run. Independent draws would sit near autocorrelation
 * 0 (our previous hash did: 0.05).
 */
private fun satelliteCount(previous: Int, flagMs: Long, gainSec: Long): Int {
    val x = flagMs * 31L + gainSec * 131L + previous * 7919L
    val h = (x xor (x ushr 33)) * -49064778989728563L
    val v = (h xor (h ushr 33)) and 0x7fffffffL
    val step = (v % (2L * SATELLITE_STEP + 1L)).toInt() - SATELLITE_STEP
    val pull = (SATELLITE_MEAN - previous) / SATELLITE_REVERSION
    return (previous + step + pull).coerceIn(SATELLITE_MIN, SATELLITE_MAX)
}

private fun bearingDeg(a: LatLng, b: LatLng): Double {
    val lat1 = Math.toRadians(a.lat)
    val lat2 = Math.toRadians(b.lat)
    val dLng = Math.toRadians(b.lng - a.lng)
    val y = sin(dLng) * cos(lat2)
    val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
    val deg = Math.toDegrees(atan2(y, x))
    return round2(((deg % 360.0) + 360.0) % 360.0)
}

private fun round2(value: Double): Double {
    val rounded = kotlin.math.round(value * 100.0) / 100.0
    return if (rounded == 0.0) 0.0 else rounded
}

private data class BucketWindow(val index: Int, val begin: Long, val end: Long)

/**
 * `floor(durationSec/10)` contiguous 10 s windows beginning at `startTimeMs - 641`,
 * with deterministic ±15 ms jitter shared by speed and step buckets.
 */
private fun bucketWindows(startTimeMs: Long, flagMs: Long, durationSec: Int): List<BucketWindow> {
    val count = max(1, durationSec / 10)
    val firstBegin = flagMs + 2069L // = startTimeMs - 641
    val rng = Random(flagMs xor (durationSec.toLong() shl 32))
    val boundaries = LongArray(count + 1)
    boundaries[0] = firstBegin
    for (i in 1..count) {
        boundaries[i] = firstBegin + i * 10_000L + (rng.nextInt(31) - 15)
    }
    return List(count) { i -> BucketWindow(i, boundaries[i], boundaries[i + 1]) }
}

/** Last chronological run_data point at or before [timeMs], or null if none yet. */
private fun lastPointAtOrBefore(chrono: List<RawRunPoint>, timeMs: Long): RawRunPoint? {
    var result: RawRunPoint? = null
    for (p in chrono) {
        if (p.gainSec * 1000L <= timeMs) result = p else break
    }
    return result
}

internal fun allLocJson(track: List<TrackPoint>, startTimeMs: Long): String =
    buildObsArtifacts(RunPolicy(emptyList(), emptyList(), emptyList(), 0, 0, 0, 0, 0, 0, null), track, startTimeMs)
        .allLocJsonArray

internal fun speedBuckets(track: List<TrackPoint>, startTimeMs: Long): JsonArray =
    buildObsArtifacts(RunPolicy(emptyList(), emptyList(), emptyList(), 0, 0, 0, 0, 0, 0, null), track, startTimeMs)
        .speedBuckets

internal fun stepBuckets(track: List<TrackPoint>, startTimeMs: Long): JsonArray =
    buildObsArtifacts(RunPolicy(emptyList(), emptyList(), emptyList(), 0, 0, 0, 0, 0, 0, null), track, startTimeMs)
        .stepBuckets

private fun buildSpeedBuckets(
    chrono: List<RawRunPoint>,
    windows: List<BucketWindow>,
    flagMs: Long,
): JsonArray = buildJsonArray {
    var previousCumulative = 0.0
    for (window in windows) {
        val point = lastPointAtOrBefore(chrono, window.end)
        val cumulative = point?.totalDis ?: 0.0
        val distance = cumulative - previousCumulative
        previousCumulative = cumulative
        add(
            buildJsonObject {
                put("beginTime", window.begin)
                put("distance", distance)
                put("endTime", window.end)
                put("flag", flagMs)
                put("id", window.index + 1)
                put("queueNum", window.index)
                put("state", 0)
            },
        )
    }
}

private fun buildStepBuckets(
    track: List<TrackPoint>,
    windows: List<BucketWindow>,
    totals: TrackTotals,
    startTimeMs: Long,
    flagMs: Long,
): JsonArray {
    val weights = DoubleArray(windows.size) { i ->
        stepsOverWindow(track, startTimeMs, windows[i].begin, windows[i].end)
    }
    val prefix = DoubleArray(windows.size + 1)
    for (i in windows.indices) prefix[i + 1] = prefix[i] + weights[i]
    val totalWeight = prefix[windows.size]
    val target = totals.totalSteps.toLong()
    val cumulative = LongArray(windows.size + 1)
    for (i in 1..windows.size) {
        val fraction = if (totalWeight > 0.0) prefix[i] / totalWeight else i.toDouble() / windows.size
        cumulative[i] = floor(target * fraction + BUCKET_EPSILON).toLong()
    }
    cumulative[windows.size] = target
    for (i in 1..windows.size) if (cumulative[i] < cumulative[i - 1]) cumulative[i] = cumulative[i - 1]
    cumulative[windows.size] = target

    return buildJsonArray {
        for (window in windows) {
            val steps = cumulative[window.index + 1] - cumulative[window.index]
            add(
                buildJsonObject {
                    put("avgDiff", 0.0)
                    put("beginTime", window.begin)
                    put("endTime", window.end)
                    put("flag", flagMs)
                    put("id", window.index + 1)
                    put("maxDiff", 0.0)
                    put("minDiff", 1000.0)
                    put("queueNum", window.index)
                    put("state", 0)
                    put("stepsNum", steps)
                },
            )
        }
    }
}

private fun stepsOverWindow(track: List<TrackPoint>, startTimeMs: Long, fromMs: Long, toMs: Long): Double {
    var steps = 0.0
    for (i in 0 until track.size - 1) {
        val ta = startTimeMs + track[i].elapsedSec * 1000L + track[i].timeJitterMs
        val tb = startTimeMs + track[i + 1].elapsedSec * 1000L + track[i + 1].timeJitterMs
        val lo = max(ta, fromMs)
        val hi = minOf(tb, toMs)
        if (hi > lo) steps += track[i].stepRateHz * (hi - lo) / 60_000.0
    }
    return steps
}

private fun buildSegmentJson(
    track: List<TrackPoint>,
    chrono: List<RawRunPoint>,
    startTimeMs: Long,
    totals: TrackTotals,
    flagMs: Long,
): JsonArray {
    val startBase = startTimeMs - 6000L
    val runEnd = startTimeMs + totals.durationSec * 1000L
    val ends = ArrayList<Long>()
    var end = startTimeMs + 13_000L
    while (end < runEnd) {
        ends += end
        end += 10_000L
    }
    ends += runEnd

    return buildJsonArray {
        var segStart = startBase
        ends.forEachIndexed { index, segEnd ->
            val startCum = lastPointAtOrBefore(chrono, segStart)?.totalDis ?: 0.0
            val endCum = lastPointAtOrBefore(chrono, segEnd)?.totalDis ?: 0.0
            val distance = (endCum - startCum).coerceAtLeast(0.0)
            val durationSec = (segEnd - segStart) / 1000.0
            val steps = stepsOverWindow(track, startTimeMs, segStart, segEnd)
            val avgStep = if (durationSec > 0.0) pyRound(steps * 60.0 / durationSec).toInt() else 0
            // Real segment avgSpeed is a time-weighted harmonic mean of the instantaneous
            // `speed` readings, not a plain average (rrid=1393052063: all 63 segments
            // reproduce within 0.12%, the residual being 2-decimal speed rounding):
            //   numerator   = totalTime(endPoint) - totalTime(point at/before segStart)
            //   denominator = sum over (segStart, segEnd] of dt(p) / speed(p)
            // The first segment's numerator is 13 s even though its timestamps span 19 s,
            // because totalTime is clamped at 0 for the pre-start marker. type=6 (the
            // GPS-drift end marker) contributes to the numerator but not the denominator.
            val boundary = lastPointAtOrBefore(chrono, segStart)
            var previous = boundary
            var denominator = 0.0
            for (p in chrono) {
                val t = p.gainSec * 1000L
                if (t <= segStart) continue
                if (t > segEnd) break
                val dt = if (previous != null) (p.gainSec - previous.gainSec).toDouble() else 0.0
                previous = p
                if (p.type == 6 || p.speed <= 0.0) continue
                denominator += dt / p.speed
            }
            val endPoint = lastPointAtOrBefore(chrono, segEnd)
            val avgSpeed = if (denominator > 0.0 && boundary != null && endPoint != null) {
                val startSec = startTimeMs / 1000L
                val startTotal = max(0L, boundary.gainSec - startSec)
                val endTotal = max(0L, endPoint.gainSec - startSec)
                (endTotal - startTotal).toDouble() / denominator
            } else {
                0.0
            }
            add(
                buildJsonObject {
                    put("avgSpeed", avgSpeed)
                    put("avgStep", avgStep)
                    put("distance", distance)
                    put("endTime", segEnd)
                    put("flag", flagMs)
                    put("id", index + 1)
                    put("intervalStepModel", 0)
                    put("originAvgStep", avgStep)
                    put("speedStandard", 900)
                    put("startTime", segStart)
                    put("state", 0)
                },
            )
            segStart = segEnd
        }
    }
}

private fun buildLapsJson(
    chrono: List<RawRunPoint>,
    startTimeMs: Long,
    totals: TrackTotals,
    flagMs: Long,
): JsonArray {
    val startSec = startTimeMs / 1000L
    val totalDistance = chrono.last().totalDis
    val fullLaps = floor(totalDistance / 1000.0 + 1e-9).toInt()
    val remainder = totalDistance - fullLaps * 1000.0
    val targets = ArrayList<Pair<Double, Boolean>>()
    for (k in 1..fullLaps) targets += (k * 1000.0) to true
    if (remainder > 1e-6 || fullLaps == 0) targets += totalDistance to false
    val lapCount = targets.size

    fun timeAtDistance(targetDistance: Double): Double {
        if (targetDistance <= 0.0) return 0.0
        var prev = chrono.first()
        for (p in chrono) {
            if (p.totalDis >= targetDistance) {
                if (p === prev) return max(0.0, (p.gainSec - startSec).toDouble())
                val dSpan = p.totalDis - prev.totalDis
                val frac = if (dSpan > 1e-9) {
                    ((targetDistance - prev.totalDis) / dSpan).coerceIn(0.0, 1.0)
                } else {
                    1.0
                }
                val prevTime = max(0.0, (prev.gainSec - startSec).toDouble())
                val curTime = max(0.0, (p.gainSec - startSec).toDouble())
                return prevTime + (curTime - prevTime) * frac
            }
            prev = p
        }
        return totals.durationSec.toDouble()
    }

    val rawBoundaries = DoubleArray(lapCount)
    for (i in 0 until lapCount - 1) rawBoundaries[i] = timeAtDistance(targets[i].first)
    rawBoundaries[lapCount - 1] = totals.durationSec.toDouble()

    val boundary = IntArray(lapCount)
    var previous = 0
    for (i in 0 until lapCount) {
        val candidate = if (i == lapCount - 1) totals.durationSec else pyRound(rawBoundaries[i]).toInt()
        boundary[i] = candidate.coerceIn(previous, totals.durationSec)
        previous = boundary[i]
    }
    boundary[lapCount - 1] = totals.durationSec

    val durations = IntArray(lapCount) { i -> boundary[i] - (if (i == 0) 0 else boundary[i - 1]) }
    val totalDuration = totals.durationSec
    val totalSteps = totals.totalSteps.toLong()
    val cumSteps = LongArray(lapCount + 1)
    for (i in 1..lapCount) {
        val fraction = if (totalDuration > 0) boundary[i - 1].toDouble() / totalDuration else i.toDouble() / lapCount
        cumSteps[i] = floor(totalSteps * fraction + BUCKET_EPSILON).toLong()
    }
    cumSteps[lapCount] = totalSteps
    for (i in 1..lapCount) if (cumSteps[i] < cumSteps[i - 1]) cumSteps[i] = cumSteps[i - 1]
    cumSteps[lapCount] = totalSteps

    val initialAlt = chrono.first().bdA
    val elevationGain = DoubleArray(lapCount)
    val endAltAbs = DoubleArray(lapCount) { initialAlt }
    for (i in 1 until chrono.size) {
        val p = chrono[i]
        val time = max(0, (p.gainSec - startSec).toInt())
        var lap = lapCount - 1
        for (j in 0 until lapCount) {
            if (time <= boundary[j]) {
                lap = j
                break
            }
        }
        val delta = p.bdA - chrono[i - 1].bdA
        if (delta > 0.0) elevationGain[lap] += delta
        endAltAbs[lap] = p.bdA
    }
    // Carry end altitude forward for laps with no point samples.
    for (j in 1 until lapCount) if (endAltAbs[j] == initialAlt) endAltAbs[j] = endAltAbs[j - 1]

    return buildJsonArray {
        for (i in 0 until lapCount) {
            val distance = targets[i].first - (if (i == 0) 0.0 else targets[i - 1].first)
            val duration = durations[i]
            val steps = cumSteps[i + 1] - cumSteps[i]
            val avgPace = if (distance > 0.0 && duration >= 0) duration * 1000.0 / (60.0 * distance) else 0.0
            val avgCadence = if (duration > 0) steps * 60.0 / duration else 0.0
            val avgStride = if (steps > 0) distance / steps * 100.0 else 0.0
            add(
                buildJsonObject {
                    put("avgCadence", avgCadence)
                    put("avgPace", avgPace)
                    put("avgStride", avgStride)
                    put("cumulativeDuration", boundary[i])
                    put("distance", distance)
                    put("duration", duration)
                    put("elevationGain", round2(elevationGain[i]))
                    put("endAltAbs", round2(endAltAbs[i]))
                    put("endAltRel", round2(endAltAbs[i] - initialAlt))
                    put("flag", flagMs)
                    put("id", i + 1)
                    put("isFullLap", targets[i].second)
                    put("lapIndex", i + 1)
                    put("step", steps)
                },
            )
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
 * One fixed-point entry in the official 11-field alphabetical layout:
 * `flag,glat,glon,id,isFixed,isPass,lat,lon,pointName,position,state`.
 * `glat/glon` carry system A; `lat/lon` keep the server's system-B coordinates.
 */
private fun issuedPointJson(issued: IssuedPoint, index: Int, flagMs: Long): JsonObject {
    val raw = issued.raw
    val gcj = issued.gcj
    return buildJsonObject {
        put("flag", flagMs)
        put("glat", gcj.lat)
        put("glon", gcj.lng)
        put("id", index + 1)
        put("isFixed", raw.intContent("isFixed") ?: 1)
        put("isPass", true)
        put("lat", issued.lat)
        put("lon", issued.lng)
        // Upstream builder reads `name or pointName` (builder.py:92), and GeoPoint has
        // already normalised `name` from `pointName` (policy/models.py:93) — so the
        // server's pointName wins, then `name`, then the P_{n} default.
        put("pointName", raw.stringContent("pointName") ?: raw.stringContent("name") ?: "P_${index + 1}")
        put("position", index)
        put("state", 0)
    }
}

/** Present-but-blank/non-scalar is treated as absent; null returns null. */
private fun JsonObject.stringContent(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/** Integer content tolerant of `1.0`-style JSON numbers; absent/non-numeric returns null. */
private fun JsonObject.intContent(key: String): Int? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    return primitive.content.toIntOrNull()
        ?: primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }?.roundToInt()
}

private const val RADIUS_DEFAULT = 3.7900925
private const val SIGN_FIELD_COUNT = 31

/** Satellite-count random walk: real rrid=1393052063 spans 46..82, mean 70.9, sd 6.4. */
private const val SATELLITE_MIN = 46
private const val SATELLITE_MAX = 82
private const val SATELLITE_MEAN = 70
private const val SATELLITE_STEP = 7
private const val SATELLITE_REVERSION = 3

/**
 * The second accuracy the real handset reports. `rrid=1393052063` publishes exactly two
 * values across 129 points — `3.7900925` (124x) and `9.935046` (5x) — and the degraded
 * readings land in **short contiguous episodes** (ids 57-60 plus a lone id 44): the shape
 * of passing an obstruction, not per-point noise. One constant accuracy on every point of
 * every run is itself a fingerprint, so the port emits 1-2 episodes of 1-4 points
 * (~1%-6 % of the run), keyed deterministically off the run flag so the golden vectors can
 * pin them. The `type=5` / `id=1` start markers and the trailing `type=6` drift marker
 * stay at the nominal accuracy, as they do in the real record.
 */
private const val RADIUS_DEGRADED = 9.935046
private const val RADIUS_EPISODE_SALT = 0x5EED_F00DL

private fun applyRadiusEpisodes(chrono: ArrayList<RawRunPoint>, flagMs: Long) {
    val first = 2 // skips the type=5 marker (chrono[0]) and the id=1 point (chrono[1])
    val span = (chrono.size - 1) - first // skips the trailing type=6 marker
    if (span < 4) return
    val rng = Random(flagMs xor RADIUS_EPISODE_SALT)
    val episodes = 1 + rng.nextInt(2)
    repeat(episodes) {
        val length = 1 + rng.nextInt(4)
        if (length >= span) return@repeat
        val begin = first + rng.nextInt(span - length)
        for (i in begin until begin + length) chrono[i].radius = RADIUS_DEGRADED
    }
}

/**
 * Display metrics derived from the run instead of upstream's fixed `calorie = 135` /
 * `avgPower = 150` / `totalAscent = 0`. The coefficients reproduce the real App record
 * `rrid=1393052063` (2026.7 m / 633 s → `calorie = 127`, `avgPower = 235`,
 * `totalAscent = 10`); see the `Settlement` KDoc for the full evidence.
 */
private const val CALORIE_PER_METER = 0.0627
private const val POWER_WATTS_PER_KMH = 20.4
private const val ASCENT_SMOOTHING = 0.12
private const val METRIC_JITTER_SPREAD = 0.06

/**
 * Deterministic ±[METRIC_JITTER_SPREAD] multiplier keyed off the run's start second, so
 * two runs of the same shape do not publish byte-identical display metrics while a single
 * run stays reproducible for the golden vectors. `slot` is 0..96 → factor 0.94..1.06.
 */
private fun metricJitter(startTimeMs: Long, salt: Long): Double {
    val slot = Math.floorMod(startTimeMs / 1000L + salt * 7919L, 97L)
    return 1.0 + ((slot - 48L).toDouble() / 48.0) * METRIC_JITTER_SPREAD
}

private fun calorieKcal(totals: TrackTotals, startTimeMs: Long): Int =
    pyRound(totals.totalDis * CALORIE_PER_METER * metricJitter(startTimeMs, 1L)).toInt()
        .coerceAtLeast(1)

private fun avgPowerWatts(totals: TrackTotals, startTimeMs: Long): Int {
    val kmPerHour = totals.totalDis * 3.6 / totals.durationSec
    return pyRound(kmPerHour * POWER_WATTS_PER_KMH * metricJitter(startTimeMs, 2L)).toInt()
        .coerceAtLeast(1)
}

/**
 * The App's `totalAscent`: the emitted `bdA` series smoothed exponentially (α = [ASCENT_SMOOTHING])
 * with only the upward movement summed. Raw positive deltas of the same series over-report
 * (53.66 on the real record) because GPS altitude noise is not monotone; the smoothing is what
 * turns that into the reported 10 m.
 */
private fun totalAscentMeters(chrono: List<RawRunPoint>): Int {
    if (chrono.size < 2) return 0
    var smooth = chrono.first().bdA
    var previous = smooth
    var gain = 0.0
    for (i in 1 until chrono.size) {
        smooth += ASCENT_SMOOTHING * (chrono[i].bdA - smooth)
        if (smooth > previous) gain += smooth - previous
        previous = smooth
    }
    return pyRound(gain).toInt().coerceAtLeast(0)
}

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
