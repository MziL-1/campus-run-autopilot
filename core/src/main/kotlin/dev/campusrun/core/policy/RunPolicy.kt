package dev.campusrun.core.policy

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A WGS-84-ish point as delivered by the run API (`lat` + `lng`/`lon`). */
data class LatLng(val lat: Double, val lng: Double)

/**
 * The server's **GCJ02 duplicate** (`glat`/`glon`, tolerating the `gLat`/`gLng`/`glng`
 * spellings) of a checkpoint or fence point, or `null` when absent/invalid.
 *
 * The live platform publishes TWO parallel coordinate sets on every point: the
 * `lat`/`lon` pair (system B) and the `glat`/`glon` pair (system A), offset by a
 * venue-specific ~1 km in the live school. They are NOT inter-convertible with the
 * standard GCJ02 formula (verified against real samples in
 * `reference/out/track-investigation/`); the official App renders tracks from system A
 * (`run_data.gLat/gLng`), so geometry that must line up with the official App —
 * track synthesis, point-passage checks, OBS `fixed_point_json.glat/glon` — uses
 * [gcjPair] when present, falling back to `lat`/`lon` only when no duplicate exists.
 */
internal fun JsonObject.gcjPair(): LatLng? {
    val lat = doubleValue("glat") ?: doubleValue("gLat") ?: return null
    val lng = doubleValue("glon") ?: doubleValue("gLng") ?: doubleValue("glng") ?: return null
    if (lat == -1.0 || lng == -1.0) return null
    if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
    return LatLng(lat, lng)
}

private fun JsonObject.doubleValue(key: String): Double? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.content.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/**
 * One `pointsResModels` entry from the five-point issuance, kept **verbatim** so the
 * settlement/OBS envelope can re-emit the server's own checkpoint identity instead of
 * re-inventing it:
 *
 * - [raw] is the whole API entry as delivered (upstream `GeoPoint.raw`,
 *   `policy/models.py:92-93`) — `id`, `pointName`/`name`, `isFixed`, `position`, plus the
 *   `flag`/`state`/`glat`/`glon`/`glng` keys upstream's `FivePoint.raw` subset copies
 *   (`running/builder.py:94`).
 * - [lat] / [lng] are the validated coordinates (`lng` or `lon` spellings both accepted,
 *   exactly like the parser); the pair normalises them the way upstream's
 *   `GeoPoint.as_checkpoint` does before the builder reads `cp["lng"]`.
 *
 * Kept in **server order** — upstream never re-sorts the answer
 * (`policy/client.py:179-181`), and the server's `position` field travels inside [raw].
 */
data class IssuedPoint(
    val lat: Double,
    val lng: Double,
    val raw: JsonObject,
) {
    /**
     * System-A (GCJ02 duplicate) coordinates of this checkpoint: `glat`/`glon` from
     * [raw] when the server issued them, else the `lat`/`lng` pair. [lat]/[lng] stay
     * the system-B values the envelope re-emits as `lat`/`lon`; the track synthesizer
     * and validator work in system A so they line up with the official App's map.
     */
    val gcj: LatLng get() = raw.gcjPair() ?: LatLng(lat, lng)
}

/**
 * Server-advertised rules for one run, flattened from the 7.4.x `runModePolicy` and
 * `getGeoFenceForRun` business payloads (see [PolicyClient]).
 *
 * The 7.4.x rule body only carries what it carries; fields it cannot express are left at
 * their "not advertised" zero/empty value rather than invented:
 *
 * - [requiredPoints] / [optionalPoints] come from a fence's `passPoints` split by
 *   `isFixed` (`isFixed == 0` is an optional/free point, anything else required). The
 *   live 7.4.x fence entity models only the polygon, so a school whose fence has no
 *   `passPoints` yields empty lists (the five-point API is the live checkpoint source,
 *   but it needs the configured host and its own body signature, outside this interface).
 * - [fence] is the polygon (`points`) of the first fence that has points; the model holds
 *   a single polygon, so multiple configured fences are not representable.
 * - [paceMinSecPerKm] / [paceMaxSecPerKm] are `speedTop` / `speedBottom` (minutes per km
 *   upstream) converted to seconds.
 * - [validFromHour] / [validToHour] are the first `validTime` entry only; a school with
 *   split windows (e.g. a lunch break) cannot be represented by this model.
 * - [maxDistancePerRunM] is `dayGoal`, the only distance ceiling the 7.4.x rule exposes
 *   (upstream labels it 单日上限). `minDistance` is the per-run floor and has no field
 *   here.
 * - [dailyRunLimit] is 0: 7.4.x advertises only `weekCountGoal` (weekly), which is not a
 *   daily cap. 0 means "not advertised", not "zero runs allowed".
 * - [faceWindow] is an epoch-millisecond window during which submissions must be avoided
 *   (spec R6). The 7.4.x `runFaceCheckConfigDTO` has no window/start/end fields (only
 *   `enable`, `checkPointMin/Max`, `checkRunValidTime`, `checkLength`, `checkValidTime`,
 *   `type`), and it was `null` in the live capture, so the parser only sets it when an
 *   explicit window is present; otherwise it stays `null` and the gate must not invent
 *   one.
 * - An empty policy (no `runRuleModel`, 7.4.x outside 10:00-22:00) is represented by
 *   zero/empty fields — [parseRunPolicy] treats it as valid, not as an error.
 */
data class RunPolicy(
    val requiredPoints: List<LatLng>,
    val optionalPoints: List<LatLng>,
    val fence: List<LatLng>,
    val paceMinSecPerKm: Int,
    val paceMaxSecPerKm: Int,
    val validFromHour: Int,
    val validToHour: Int,
    val maxDistancePerRunM: Int,
    val dailyRunLimit: Int,
    val faceWindow: ClosedRange<Long>?,
    /**
     * `runRuleModel.minDistance` — the per-run distance floor (Task 9 gate input; plan
     * amendment recorded in the Task 9 dispatch). 0 means "not advertised" (empty rule),
     * which [dev.campusrun.core.policy.RunPolicyValidator] treats as the settlement
     * completeness floor instead (upstream builder `selDistance = 2000`).
     */
    val minDistancePerRunM: Int = 0,
    /**
     * `runRuleModel.weekCountGoal` — the school's **weekly** run-count goal (7.4.x
     * advertises this instead of any daily cap). 0 means "not advertised". Kept
     * separate from [dailyRunLimit] (which stays 0: weekly ≠ daily) so the Home can
     * surface the count the school actually requires.
     */
    val weekCountGoal: Int = 0,
    /**
     * The ONE run-scoped uuid of this run, minted when the policy is read and threaded
     * through every later stage — upstream's `running/client.py:131` creates `run_uuid`
     * **before** the five-point query and hands the same value to
     * `policy/client.py:117` (the `uuid` request field, reached at `client.py:141`) and
     * to the builder (`client.py:156` → `builder.py:64`), which stamps it on the
     * save/record body (`builder.py:194`/`:268`), the OBS payload (`:279`) and the
     * object key (`:292`).
     *
     * `""` means "no run fetched yet": parser-only constructions ([parseRunPolicy]) carry
     * no run identity, and the uploader refuses an empty one rather than minting a second
     * uuid — that mismatch was exactly the checkpoint-evidence gap this field closes
     * (`.superpowers/sdd/fix1-checkpoint-chain-report.md`).
     */
    val runUuid: String = "",
    /**
     * Raw five-point entries in **server order**, non-empty only when the checkpoints
     * came from `/api/v560/get/1/distance/{d}` (the live no-fence school). The
     * settlement envelope ([dev.campusrun.core.upload.Settlement.fivePointJson]) and the
     * OBS `fixed_point_json` re-emit them verbatim (upstream `FivePoint.to_dict`),
     * preserving the server's `pointName`/`position`/`isFixed` instead of the old
     * self-invented `P_n` numbering. Schools whose points come from fence `passPoints`
     * keep the coordinate-only reconstruction — there are no raw entries to preserve.
     */
    val issuedPoints: List<IssuedPoint> = emptyList(),
    /**
     * The fence response's `geoFences` array, compact JSON, re-emitted verbatim as the
     * checkpoint envelope's `geoFencesJson` (official rrid=1393052063 carries `"[]"` for a
     * school whose fence list is empty; upstream `running/client.py:180` always sends the
     * serialized list, so the key is never omitted). `"[]"` when no fence data was read.
     */
    val geoFencesJson: String = "[]",
    /**
     * The five-point response's server-issued 开跑时间 (`data.sportStartTime`, epoch ms;
     * upstream `policy/client.py:180` `self.last_checkpoint_start_time =
     * data.get("sportStartTime")` — captured and carried, neverre-derived). `null` when
     * the school does not send it. The run timeline reconciles it withthe pre-flight
     * anchor as a forward-only, sanity-capped push
     * (`SessionTimeline.startRunWindow`): it can never backdate a record pastthe
     * issuance that produced it, and `stopTime - startTime` stays
     * `durationSec * 1000` either way (diagnosis§1 row 12, batch-1 deferral).
     */
    val sportStartTimeMs: Long? = null,
)
