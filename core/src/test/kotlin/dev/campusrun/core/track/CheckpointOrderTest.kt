package dev.campusrun.core.track

import dev.campusrun.core.policy.IssuedPoint
import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import dev.campusrun.core.upload.Settlement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Retro-anomaly diagnosis §1 row 17 (未验证高危项, "离线可测"): the `position` numbers we
 * DECLARE in `fivePointJson` must match the order the synthesized track actually passes
 * the checkpoints in — the server's type-9 rule is 「按顺序通过所有点位」
 * (`reference/out/rows/details.json`), and upstream's own builder walks its waypoints in
 * DECLARED order (`running/builder.py:104-106`: `waypoints = [(point.lat, point.lon)
 * for point in five_points]` → `sample_route(waypoints, …)`).
 *
 * Our loop modelpins each checkpoint to a slot of the ellipse, and first visits follow
 * SLOT-INDEX order, so the pin assignmenthas to be monotone in the declared rank — a
 * nearest-free-slot sweep passes the checkpoints in ANGLE order instead (rotated by the
 * seeded`theta0`), which a server-side recheck of OBS `run_data` + `fixed_point_json`
 * can flip to a type-9 failure. This test asserts the invariant end to end: read the
 * ENVELOPE we submit, order its entries by `position`,and require the track's first
 * passage times to be strictly increasing along that order, over several seeds (the loop
 * start angle is seeded, so one lucky seed must not carry the verdict).
 *
 * Passage measurement: a checkpoint is an EXACT route vertex, so the closest sample must
 * land on it (≤ [EXACT_PASSAGE_M] m —the checkpoint dwell clusters the 1 Hz samples
 * there), and the FIRST sample within [PASSAGE_RADIUS_M] m of it marks the visit. The
 * radius staystight because the route (including its per-lap repeats) passes closeto
 * the clustered checkpoints often enough that a wide radius would read a later lap— or
 * a neighbouring checkpoint — as the first passage.
 */
class CheckpointOrderTest {

    @Test
    fun `first passage follows the declared fivePointJson position order for every seed`() {
        val policy = issuedPolicy()

        for (seed in SEEDS) {
            val track = TrackSynthesizer.synthesize(policy, TARGET_DISTANCE_M, DURATION_SEC, seed)

            val declared = declaredPoints(policy)
            val passageSec = declared.map { point ->
                val closestM = track.minOf {
                    Geo.distanceM(LatLng(it.lat, it.lng), LatLng(point.first, point.second))
                }
                assertTrue(
                    closestM <= EXACT_PASSAGE_M,
                    "seed $seed: checkpoint ${point.first},${point.second} was only approached " +
                        "to ${"%.2f".format(closestM)} m (expected an exact<= " +
                        "$EXACT_PASSAGE_M m passage)",
                )
                firstPassageSec(track, point.first, point.second).also { passage ->
                    assertTrue(
                        passage >= 0,
                        "seed $seed: checkpoint ${point.first},${point.second} was never " +
                            "approached within $PASSAGE_RADIUS_M m of the track",
                    )
                }
            }

            assertTrue(
                passageSec == passageSec.sorted(),
                "seed $seed: the track passes the checkpoints out of declared position " +
                    "order — positions ${declared.map { it.third }} vs passage seconds" +
                    "$passageSec (diagnosis row 17: type 9 「按顺序通过所有点位」)",
            )
        }
    }

    @Test
    fun `the envelope itself lists positions in ascending order`() {
        // Guard for the other half of the invariant: `position` is the server's own value
        // (diagnosis fix direction 2: keep pointName/position verbatim), so the array the
        // envelope publishes must already be sorted by it for the assertion above tobe
        // the meaningful comparison.
        val declared = declaredPoints(issuedPolicy())
        assertTrue(
            declared.map { it.third } == declared.map { it.third }.sorted(),
            "fixture must carry ascending positions, got ${declared.map { it.third }}",
        )
    }

    /**
     * Entries of `fivePointJson` ordered by the declared `position` (lat, lon, position).
     * Geometry is read from the system-A `glat`/`glon` pair — the coordinate system the
     * synthesizer and the official App use.
     */
    private fun declaredPoints(policy: RunPolicy): List<Triple<Double, Double, Int>> {
        val envelope = Json.parseToJsonElement(Settlement.fivePointJson(policy, flagMs = 0L)).jsonObject
        val inner = Json.parseToJsonElement(
            envelope.getValue("fivePointJson").jsonPrimitive.content,
        ).jsonArray
        return inner.map { element ->
            val point = element as JsonObject
            Triple(
                point.getValue("glat").jsonPrimitive.content.toDouble(),
                point.getValue("glon").jsonPrimitive.content.toDouble(),
                point.getValue("position").jsonPrimitive.content.toInt(),
            )
        }.sortedBy { it.third }
    }

    /** Elapsed second of the first sample within [PASSAGE_RADIUS_M] of (lat, lng); -1 if none. */
    private fun firstPassageSec(track: List<TrackPoint>, lat: Double, lng: Double): Int =
        track.firstOrNull { Geo.distanceM(LatLng(it.lat, it.lng), LatLng(lat, lng)) <= PASSAGE_RADIUS_M }
            ?.elapsedSec
            ?: -1

    /**
     * The live five-point answer (`policy/five_point.json`): three required points up the
     * west side, two optional ones on the east — deliberately NOT an angular sweep of the
     * bounding-box centre, so an angular pinning order cannot satisfy the test by luck.
     */
    private fun issuedPolicy(): RunPolicy {
        val issued = FIXTURE_POINTS.mapIndexed { index, (lat, lng, fixed) ->
            IssuedPoint(
                lat = lat,
                lng = lng,
                raw = Json.parseToJsonElement(
                    """{"id":${70201 + index},"pointName":"点位${index + 1}","isFixed":$fixed,""" +
                        """"position":${index + 1},"flag":0,"state":0,"glat":$lat,"glon":$lng}""",
                ).jsonObject,
            )
        }
        return RunPolicy(
            requiredPoints = issued.filter { fixedOf(it) == 1 }.map { LatLng(it.lat, it.lng) },
            optionalPoints = issued.filter { fixedOf(it) == 0 }.map { LatLng(it.lat, it.lng) },
            fence = FENCE,
            paceMinSecPerKm = 180,
            paceMaxSecPerKm = 600,
            validFromHour = 0,
            validToHour = 0,
            maxDistancePerRunM = 0,
            dailyRunLimit = 0,
            faceWindow = null,
            minDistancePerRunM = 2000,
            issuedPoints = issued,
        )
    }

    private fun fixedOf(point: IssuedPoint): Int =
        point.raw.getValue("isFixed").jsonPrimitive.content.toInt()

        private companion object {
        /** Several seeds: the loop start angle is seeded, so one seed never decides. */
        val SEEDS = listOf(1L, 42L, 20261213L, -7L, 999_999L)

        /** Fixture `policy/five_point.json` points: lat, lng, isFixed. */
        val FIXTURE_POINTS = listOf(
            Triple(34.7546, 113.6208, 1),
            Triple(34.75495, 113.6208, 1),
            Triple(34.7553, 113.6208, 1),
            Triple(34.7546, 113.6212, 0),
            Triple(34.75495, 113.6212, 0),
        )

        /** Bounding-box polygon (+padding) around the fixture points — the live-school shape. */
        val FENCE = listOf(
            LatLng(34.7544, 113.6206),
            LatLng(34.7555, 113.6206),
            LatLng(34.7555, 113.6214),
            LatLng(34.7544, 113.6214),
        )

        /** First-passage radius: tight enough that only THE visit (nota lap repeat) counts. */
        const val PASSAGE_RADIUS_M = 2.5

        /** A checkpoint is an exact route vertex — the closest sample must land on it.*/
        const val EXACT_PASSAGE_M = 1.0

        const val TARGET_DISTANCE_M = 2030
        const val DURATION_SEC = 760
    }
}
