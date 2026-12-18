package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One GPS sample of a synthesized run (spec C2 contract; Task 8's uploader consumes it).
 *
 * [accuracyM] and [timeJitterMs] are the per-sample realism fields the retro-anomaly
 * fix threads to the wire `accuracy` and `time` fields of `allLocJson` (diagnosis §1
 * rows 1-2): synthesized tracks carry a seeded 4-18 m autocorrelated accuracy drift and
 * sub-second sampling jitter with exact start/stop anchors. The defaults (3.0 / 0)
 * keep upstream `GpsPoint` behaviour for hand-built tracks.
 */
data class TrackPoint(
    val lat: Double,
    val lng: Double,
    val elapsedSec: Int,
    val speedMps: Double,
    val stepRateHz: Double,
    /** GPS accuracy radius in metres (wire `accuracy`); synthesized: 4-18 m drift. */
    val accuracyM: Double = 3.0,
    /** Sub-second jitter of the wire `time` field in ms; run endpoints always 0. */
    val timeJitterMs: Int = 0,
)

/**
 * Synthesizes a plausible, risk-controlled run track from a [RunPolicy] (spec C2, §5.5):
 *
 * - **Route** — a seeded wavy ellipse loop inscribed in the fence polygon. EVERY issued
 *   point pins a loop slot, and slots are assigned in the DECLARED order of
 *`fivePointJson` (diagnosis §1 row 17: first visits follow slot-index order, so a
 *   nearest-free-slot sweep passed checkpoints in ANGLE order while the envelope
 *   declares the server's `position` — the type 9 「按顺序通过所有点位」 recheck reads
 *   both). The pin set is `requiredPoints` ∪ `optionalPoints` ∪ raw
 *   [RunPolicy.issuedPoints] coordinates (batch-1 gate: upstream `check_track` and the
 *   server's type 9 rule demand passage of all issued points, `isFixed=0` included), so
 *   the path passes exactly through each of them. The loop scale is bisected until the
 *   *emitted* path length hits [targetDistanceM] (3 % bound) while every vertex and edge
 *   sample stays inside the fence ([Geo.insidePolygon], boundary inclusive) — checked on
 *   the FULL multi-lap route. When one loop is shorter than the target the lap is
 *   repeated, and every lap after the first is shrunk by a seeded 1.5–3.5 % radial
 *   factor (pinned slots stay exact), so laps never retrace identical geometry
 *   (diagnosis §1 row 6).
 * - **Pacing** — a seeded multi-frequency speed profile (peak deviation 6–12 % around
 *   the mean) shaped by the realism dynamics: a start-walk ramp over the first ~14–20 s,
 *   a near-zero dwell when crossing each pinned checkpoint, and a slowdown at sharp
 *   corners — then normalized to traverse the whole route in [durationSec]. Mean pace is
 *   `1000 * durationSec / targetDistanceM`, so the policy window still holds while
 *   individual samples may dip (diagnosis §1 row 5; the gate checks the mean).
 * - **Cadence** — speed-coupled wobble around ~166 steps/min, clamped inside spec C2's
 *   70–240 步频 band at every sample, dwell included.
 * - **Sampling realism** — every sample carries a seeded 4–18 m autocorrelated
 *   [TrackPoint.accuracyM] and a ±300 ms [TrackPoint.timeJitterMs] (first/last anchors
 *   exact), and ~2 % of the inner seconds are dropped as missed samples: the wire times
 *   jitter around 1 Hz instead of landing on an integer grid (diagnosis §1 rows 1, 2, 4).
 *   Duplicate timestamps are impossible on the wire (upstream `check_track` and
 *   [dev.campusrun.core.upload.deriveTotals] both require strictly increasing times), so
 *   misses + jitter carry that property.
 * - **Determinism** — one [Random] stream per seed consumed in a fixed order: the same
 *   seed yields a byte-identical track, different seeds differ in route shape *and*
 *   speed profile (§5.5-2 anti-association between same-school users). No wall-clock,
 *   no uuid, no default-Random anywhere in this object.
 *
 * The fence must be star-shaped around its bounding-box centre (every convex fence, e.g.
 * a rectangular campus area, qualifies) and must contain each pinned point; geometry
 * that makes the contract impossible is rejected with [IllegalArgumentException].
 */
object TrackSynthesizer {

    /** Loop slots: one every 5° of the ellipse; issued points pin their nearest slot. */
    private const val SLOT_COUNT = 72

    private const val VALIDITY_BISECTIONS = 30
    private const val LENGTH_BISECTIONS = 32
    private const val MAX_LAPS = 8

    /** Interior edge samples every ~8 m so concave notches cannot hide a chord exit. */
    private const val EDGE_SAMPLE_M = 8.0

    /** Ceiling for the loop scale search; the fence boundary stops it well below this. */
    private const val SCALE_CEILING = 1.5

    /** Nonzero floor for the collapsed loop so a zero-length route cannot be emitted. */
    private const val SCALE_FLOOR = 1e-6

    // ── GPS/motion realism (retro-anomaly diagnosis §1 rows 1-6) ──

    /** Probability of dropping one inner second per sample (≈18 misses in a 900 s run). */
    private const val SAMPLE_MISS_RATE = 0.02

    /** Sub-second wire-time jitter bound: deltas land in [400, 1600] ms, never 1000. */
    private const val JITTER_LIMIT_MS =300

    /** AR(1) coefficient of the accuracy drift — lag-1 correlation ≈ 0.92. */
    private const val ACCURACY_PHI = 0.92
    private const val ACCURACY_MEAN_M = 11.0
    /**
     * Innovation sd of the accuracy AR(1). The 4-18 m band is mean ± 7 m, so sd=7 would
     * clip at ±1σ (~32 % of samples land on an exact boundary — a bimodal histogram
     * spike the type-0 sweep can key on). sd=2.6 puts the band at ±2.69σ: clipped
     * samples are ~1 % even with lag-1 correlation (~0.92) stretching excursions,
     * lag-1 stays pinned at φ, and the seeded AR(1) draw order is unchanged.
     */
    private const val ACCURACY_SD_M = 2.6

    /** Per-lap radial shrink of UNPINNED slots (lap1 onward): geometry never repeats. */
    private const val LAP_SHRINK_MIN = 0.015
    private const val LAP_SHRINK_MAX = 0.035

    /**
     * Start-walk ramp: factor at t=0 rising to 1.0 over 6–10 s. The official record shows the
     * runner already at pace in the first 5 s sample (real id3/id4 avgSpeed 1.13/3.63 m/s over
     * the 9 s/5 s windows), so a long walk would leak slow paces into the run_data chords.
     */
    private const val RAMP_MIN_SEC = 6
    private const val RAMP_EXTRA_SEC = 4
    private const val RAMP_START_FACTOR = 0.78

    /** Checkpoint dwell: speed multiplier at the pin, over a ±0.6–1.0 m arc window. */
    // Official rrid=1393052063 crosses all five checkpoints WITHOUT stalling: its slowest
    // non-start 5 s chord is 1.94 m/s against a 3.17 m/s median (0.61x), so a checkpoint is a
    // real slowdown but never a near-stop. The previous 0.14-0.22 depth leaked 22-114 min/km
    // values into the run_data speed field - a shape no real record has.
    private const val DWELL_DEPTH_MIN = 0.50
    private const val DWELL_DEPTH_MAX = 0.62
    private const val DWELL_WIDTH_MIN_M = 0.6
    private const val DWELL_WIDTH_MAX_M = 1.0

    /**
     * Floor on the stacked dynamics factor (ramp x dwell x corner): the multipliers compound,
     * and the official record's slowest non-start 5 s chord is still 0.61x its median, so a
     * sample is never slowed below 0.55x its base pace.
     */
    private const val DYNAMICS_FACTOR_FLOOR = 0.55

    /** Corner slowdownat turns ≥ 10°, over a ±3 m arc window. */
    private const val TURN_ANGLE_DEG = 10.0
    private const val TURN_WIDTH_M= 3.0
    private const val TURN_DEPTH_MIN = 0.55
    private const val TURN_DEPTH_MAX = 0.80

    /** Fixed-point iterations that placedwells/corners on the final scale. */
    private const val DYNAMICS_ITERATIONS = 3

    fun synthesize(
        policy: RunPolicy,
        targetDistanceM: Int,
        durationSec: Int,
        seed: Long,
        routeSource: WalkRouteSource? = null,
    ): List<TrackPoint> {
        require(targetDistanceM >0) { "targetDistanceM must be positive, got $targetDistanceM" }
        require(durationSec > 0) {"durationSec must be positive, got $durationSec" }
        val fence = policy.fence
        require(fence.size >= 3) {"fence must be a polygon of at least 3 points, got ${fence.size}" }

        // Pin EVERY issued point: required ∪ optional ∪ raw five-point coordinates.
        // Batch-1's shells already pass required+optional as `requiredPoints` in the
        // all-points attempt; taking the union here makes the synthesizer itself robust
        // for any caller (the required-only fallback now pins optional points too, so
        // the gate's isFixed=0 leg can never be starved of geometry).
        //
        // ORDER matters (retro-anomaly diagnosis §1 row 17): `Settlement.fivePointJson`
        // publishes the server's own `position` sequence, so the pin list starts with the
        // DECLARED order — raw five-point entries when the school issued them (exactly
        // the list the envelope publishes), otherwise required-then-optional — and the
        // union only appends points the envelope does not carry.
        val declaredOrder = if (policy.issuedPoints.isNotEmpty()) {
            policy.issuedPoints.map { it.gcj }
        } else {
            policy.requiredPoints + policy.optionalPoints
        }
        val pinTargets =(
            declaredOrder + policy.requiredPoints + policy.optionalPoints +
                policy.issuedPoints.map { it.gcj }
            ).distinct()
        require(pinTargets.size <= SLOT_COUNT) {
            "issued points (${pinTargets.size}) exceed loop capacity ($SLOT_COUNT)"
        }
        pinTargets.forEach { p ->
            require(Geo.insidePolygon(p, fence)) {"issued point $p lies outside the fence" }
        }
        if (policy.maxDistancePerRunM >0) {
            require(targetDistanceM <= policy.maxDistancePerRunM) {
                "target $targetDistanceM m exceeds the policy cap ${policy.maxDistancePerRunM} m"
            }
        }
        if (policy.paceMinSecPerKm > 0 && policy.paceMaxSecPerKm > 0) {
            val meanPace = 1000.0 * durationSec / targetDistanceM
            require(meanPace in policy.paceMinSecPerKm.toDouble()..policy.paceMaxSecPerKm.toDouble()) {
                "target/duration mean pace $meanPace s/km is outside policy window " +
                    "[${policy.paceMinSecPerKm}, ${policy.paceMaxSecPerKm}] s/km"
            }
        }

        val rng = Random(seed)

        // Vary the total distance run to run (12-18 review): never stop at exactly the
        // requested target every time. Slack 0..29 m under it (for 2030: 2001..2030), above
        // the 2000 m floor and under the dayGoal + 30 m ceiling. Drawn from its own RNG so
        // the existing seeded geometry streams (ellipse shape, speed, accuracy) are
        // unchanged for a given seed.
        val slackRng = Random(seed xor 0x5A17_C0DEL)
        val maxSlack = minOf(30, (targetDistanceM * 0.025).toInt()).coerceAtLeast(1)
        val target = targetDistanceM - slackRng.nextInt(0, maxSlack)

        // Local metric frame around the fence's bounding-box centre.
        val latMin = fence.minOf { it.lat }
        val latMax = fence.maxOf { it.lat }
        val lngMin = fence.minOf { it.lng }
        val lngMax = fence.maxOf { it.lng }
        val originLat = (latMin+ latMax) / 2
        val originLng = (lngMin + lngMax) / 2
        val mPerLat = Geo.distanceM(LatLng(originLat, originLng), LatLng(originLat + 1.0, originLng))
        val mPerLng = Geo.distanceM(LatLng(originLat, originLng), LatLng(originLat, originLng + 1.0))
        val frame = Frame(originLat, originLng, mPerLat, mPerLng)
        val halfWidthM = (lngMax - lngMin) / 2 * mPerLng
        val halfHeightM= (latMax - latMin) / 2 * mPerLat

        // Seeded wavy ellipse loop (radial lobes 1/3/5/7 give each seed its own shape).
        val theta0 = rng.nextDouble() * 2 * PI
        val lobe1 = rng.nextDouble() * 0.05
        val lobe3 = 0.03 + rng.nextDouble() * 0.045
        val lobe5 = 0.03 + rng.nextDouble() * 0.045
        val lobe7 = 0.02 + rng.nextDouble() * 0.04
        val phase1 = rng.nextDouble() * 2 * PI
        val phase3 = rng.nextDouble() * 2 * PI
        val phase5 =rng.nextDouble() * 2 * PI
        val phase7 = rng.nextDouble() * 2 * PI
        val slotAngles = DoubleArray(SLOT_COUNT) { theta0 + 2 * PI * it / SLOT_COUNT }
        val baseSlots = Array(SLOT_COUNT) { i ->
            val th = slotAngles[i]
            val r = 1.0 +
                lobe1 * sin(th + phase1) +
                lobe3 * sin(3 * th + phase3) +
                lobe5 * sin(5 * th + phase5) +
                lobe7 * sin(7 * th + phase7)
            Vec2(halfWidthM * 0.99 * cos(th) * r, halfHeightM * 0.99 * sin(th) * r)
        }


        // Pin each issued point to a slot the loop passes through, IN DECLARED ORDER
        // (retro-anomaly diagnosis row 17): first visits around the loop follow
        // slot-index order, so rank r's pin must sit at a HIGHER slot index than rank
        // r-1's - otherwise the track passes the checkpoints in ANGLE order while
        // `fivePointJson` declares the server's `position`, the exact mismatch a
        // server-side type-9 recheck (type9 "pass all points in order") flips. Among
        // the monotone assignments, assignDeclaredOrderSlots picks the one whose pins
        // sit CLOSEST to their own loop angles, so the chords the declared order forces
        // stay as short as the geometry allows (the vertex is the pin's exact
        // coordinate either way; only the edges to the unpinned ring pay for an
        // off-angle pin).
        val pinnedSlots = arrayOfNulls<Vec2>(SLOT_COUNT)
        val pinIndexBySlot = IntArray(SLOT_COUNT) { -1 }
        assignDeclaredOrderSlots(
            wantedAngles = DoubleArray(pinTargets.size) { index ->
                val local = frame.toLocal(pinTargets[index])
                atan2(local.y, local.x)
            },
            slotAngles = slotAngles,
        ).forEachIndexed { pinIndex, slot ->
            pinnedSlots[slot] = frame.toLocal(pinTargets[pinIndex])
            pinIndexBySlot[slot] = pinIndex
        }

        // Per-lap seeded inward shrink of unpinned slots (drawn for every lap/slot up
        // front so the Random stream has a fixed length; lap 0 stays canonical so each
        // later lap provably differs from the first).
        val lapShrink = Array(MAX_LAPS) { lap ->
            DoubleArray(SLOT_COUNT) {
                if (lap == 0) 0.0 else LAP_SHRINK_MIN + rng.nextDouble() * (LAP_SHRINK_MAX - LAP_SHRINK_MIN)
            }
        }

        // Seeded speed profile: surge/settle around the mean, peak deviation 6–12 %.
        val speedFactors = DoubleArray(durationSec)
        val cadenceWobble = DoubleArray(durationSec)
        run {
            val cyclesSlow = 1.0 + rng.nextDouble() * 1.5
            val cyclesMid = 4.0 + rng.nextDouble() * 3.0
            val cyclesFast = 9.0 + rng.nextDouble() * 5.0
            val ampSlow = 0.03 + rng.nextDouble() * 0.03
            val ampMid = 0.02 + rng.nextDouble() * 0.03
            val ampFast = 0.01 + rng.nextDouble() * 0.02
            val phSlow = rng.nextDouble() * 2 * PI
            val phMid = rng.nextDouble() * 2 * PI
            val phFast = rng.nextDouble() * 2 * PI
            val peakDeviation = 0.06 + rng.nextDouble() * 0.06
            var maxDev = 0.0
            for (t in 0 until durationSec) {
                val x = (t +0.5) / durationSec
                val dev = ampSlow * sin(2 * PI * cyclesSlow * x + phSlow) +
                    ampMid * sin(2 * PI * cyclesMid * x + phMid) +
                    ampFast * sin(2 * PI* cyclesFast * x + phFast)
                speedFactors[t] = dev
                maxDev = max(maxDev, abs(dev))
            }
            val devScale = peakDeviation / max(maxDev, 1e-12)
            for (t in 0 until durationSec) speedFactors[t] = 1.0 + speedFactors[t] * devScale
            val phCad1 = rng.nextDouble() * 2 * PI
            val phCad2 = rng.nextDouble() * 2 * PI
            for (t in 0 until durationSec) {
                val x = (t + 0.5) / durationSec
                cadenceWobble[t] = 6.0 * sin(2 * PI * 2.3 * x + phCad1) +
                    4.0 * sin(2 * PI * 6.1 * x + phCad2)
            }
        }

        // ── Realism draws (fixed order, all before any search →determinism) ──
        val skip = BooleanArray(durationSec + 1) { t ->
            t in 1 until durationSec &&rng.nextDouble() < SAMPLE_MISS_RATE
        }
        val accuracy = DoubleArray(durationSec + 1)
        run {
            var ar = rng.nextGaussian()
            val innovation = sqrt(1.0 - ACCURACY_PHI * ACCURACY_PHI)
            for (t in 0..durationSec) {
                ar = ACCURACY_PHI * ar + innovation * rng.nextGaussian()
                accuracy[t] = (ACCURACY_MEAN_M + ACCURACY_SD_M * ar).coerceIn(4.0, 18.0)
            }
        }
        val jitter = IntArray(durationSec + 1) { t ->
            if (t == 0 || t == durationSec) 0 else rng.nextInt(2 * JITTER_LIMIT_MS + 1) - JITTER_LIMIT_MS
        }
        val rampSec = RAMP_MIN_SEC + rng.nextInt(RAMP_EXTRA_SEC + 1)

        // ── Road-network route (12-17 map review) ──
        // When a real walkable road network is available and can host the run, follow
        // it instead of the synthetic ellipse (no chords through buildings, no hairpins).
        // A null route (no data / unreachable / lap too long) falls through to the ellipse.
        if (routeSource != null) {
            val plan = routeSource.routeLoop(pinTargets, target, seed)
            if (plan != null) {
                return synthesizeOnRoute(
                    frame = frame,
                    plan = plan,
                    targetDistanceM = target,
                    durationSec = durationSec,
                    seed = seed,
                    rng = rng,
                    speedFactors = speedFactors,
                    cadenceWobble = cadenceWobble,
                    skip = skip,
                    accuracy = accuracy,
                    jitter = jitter,
                    rampSec = rampSec,
                )
            }
        }

        val dwellDepth = DoubleArray(SLOT_COUNT)
        val dwellWidth = DoubleArray(SLOT_COUNT)
        for (slot in 0 until SLOT_COUNT) {
            if (pinIndexBySlot[slot] >= 0) {
                dwellDepth[slot] = DWELL_DEPTH_MIN + rng.nextDouble() * (DWELL_DEPTH_MAX - DWELL_DEPTH_MIN)
                dwellWidth[slot] = DWELL_WIDTH_MIN_M + rng.nextDouble() * (DWELL_WIDTH_MAX_M - DWELL_WIDTH_MIN_M)
            }
        }
        val turnDepth = Array(MAX_LAPS) {
            DoubleArray(SLOT_COUNT) {TURN_DEPTH_MIN + rng.nextDouble() * (TURN_DEPTH_MAX - TURN_DEPTH_MIN) }
        }

        fun routeAt(scale: Double, laps: Int): List<Vec2> =
            buildRoute(pinnedSlots, baseSlots, scale, laps, lapShrink)

        fun validAt(scale: Double, laps: Int): Boolean =
validRoute(routeAt(scale, laps), frame, fence)

        /** Largest scale whose FULL [laps]-lap route stays inside the fence. */
fun findMaxScale(laps: Int): Double {
            var lo = 0.0
            var hi = SCALE_CEILING
            if (validAt(hi, laps)) return hi
            require(validAt(lo, laps)) {"fence centre or issued-point spokes fall outside the fence" }
            repeat(VALIDITY_BISECTIONS) {
                val mid = (lo + hi) / 2
                if (validAt(mid, laps)) lo = mid else hi = mid
            }
            return lo
        }

        // Lap count and scaleco-depend (per-lap variation can shrink the largest valid
        // loop): converge by raisingthe lap count until one lap × laps clears the 1.05×
        // target head-room the length bisection needs.
        var laps = 1
        var maxScale = findMaxScale(laps)
        var loopLenM = polylineLength(routeAt(maxScale, laps)) / laps
        while (loopLenM * laps < target * 1.05 && laps < MAX_LAPS) {
            val needed = ceil(target * 1.05 / loopLenM).toInt()
            laps = if (needed > laps) minOf(needed, MAX_LAPS) else minOf(laps + 1, MAX_LAPS)
            maxScale = findMaxScale(laps)
            loopLenM = polylineLength(routeAt(maxScale, laps)) / laps
        }
        require(loopLenM *laps >= target * 1.05) {
            "fence cannot contain $target m: largest in-fence loop is "+
                "${loopLenM * laps} m over $laps laps"
        }

                // Measured on the EXACT shape the final track is emitted with: the realism
        // dynamics lengthen the sampled path slightly (clustered samples stop cutting
        // corners), so bisecting on the unshaped walk could land ABOVE the target and
        // trip the validator's +30 m ceiling on an accepted 2030 m run.
        // Dwell events per lap x pinned slot (ellipse path): arc, depth, half-width sec.
        fun ellipseDwells(candidate: List<Vec2>): List<DwellEvent> {
            val cumulative = cumulativeArcs(candidate)
            val routeLaps = if (candidate.size > 1) (candidate.size - 1) / SLOT_COUNT else 0
            val out = ArrayList<DwellEvent>()
            for (lap in 0 until routeLaps) {
                for (slot in 0 until SLOT_COUNT) {
                    val index = lap * SLOT_COUNT + slot
                    if (index >= candidate.size) break
                    if (dwellDepth[slot] > 0.0) {
                        out += DwellEvent(
                            cumulative[index],
                            dwellDepth[slot],
                            ceil(dwellWidth[slot] / 0.4).toInt(),
                        )
                    }
                }
            }
            return out
        }
        val ellipseTurnDepth: (Int) -> Double = { index ->
            val lap = minOf(index / SLOT_COUNT, turnDepth.size - 1)
            val slot = index % SLOT_COUNT
            turnDepth[lap][slot]
        }

        fun emittedLengthAt(scale: Double): Double {
            val candidate = routeAt(scale, laps)
            val shaped = refineDynamics(
                route = candidate,
                base = speedFactors,
                rampSec = rampSec,
                dwells = ellipseDwells(candidate),
                turnDepthAt = ellipseTurnDepth,
                durationSec = durationSec,
            )
            return Geo.pathLengthM(
                emit(frame, candidate, shaped, skip, accuracy, jitter, cadenceWobble, durationSec)
                    .map { LatLng(it.lat, it.lng) },
            )
        }

        // Bracket the length root: collapsed route shorter than target, max loop longer.
        require(emittedLengthAt(SCALE_FLOOR) < target) {
            "target $target m is below the minimum detour length " +
                "(${emittedLengthAt(SCALE_FLOOR)} m with $laps laps)"
        }
        require(emittedLengthAt(maxScale) >= target) {
            "largest in-fence loop emits only ${emittedLengthAt(maxScale)} m for a $target m target"
        }

        // Bisect the loop scale; invariant: valid(lenLo) && len(lenLo) < target <= len(lenHi).
        var lenLo = SCALE_FLOOR
        var lenHi = maxScale
        repeat(LENGTH_BISECTIONS) {
            val mid = (lenLo + lenHi) / 2
            if (validAt(mid, laps) && emittedLengthAt(mid) < target) {
                lenLo = mid
            } else {
                lenHi = mid
            }
        }

        val route = routeAt(lenLo, laps)
        // Realism dynamics depend on the FINAL scale (dwells must land on the pins):
        // applied after the bisection; emit() renormalizes so the path length is
        // unaffected (sampled corner-cutting shifts stay far inside the 3 % bound).
        val shape = refineDynamics(
            route = route,
            base = speedFactors,
            rampSec = rampSec,
            dwells = ellipseDwells(route),
            turnDepthAt = ellipseTurnDepth,
            durationSec = durationSec,
        )
        val track = emit(frame, route, shape, skip, accuracy, jitter, cadenceWobble, durationSec)
        val finalLengthM = Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })
        require(abs(finalLengthM - target) / target <= 0.03) {
            "synthesized path length $finalLengthM m is not within 3% of $target m"
        }
        return track
    }

    /**
     * Route-plan branch of [synthesize] (12-17 road network / 12-18 campus overlay):
     * walks the real route from [RoutePlan] instead of the synthetic ellipse. The route
     * length is bisected so the *emitted* 1 Hz path lands on [targetDistanceM] (sampling
     * cuts corners, so the polyline is slightly longer than the emitted path), then the
     * same realism dynamics (start ramp, checkpoint dwell, corner slowdown, speed profile,
     * cadence, accuracy, jitter, missed fixes) are applied.
     */
    private fun synthesizeOnRoute(
        frame: Frame,
        plan: RoutePlan,
        targetDistanceM: Int,
        durationSec: Int,
        seed: Long,
        rng: Random,
        speedFactors: DoubleArray,
        cadenceWobble: DoubleArray,
        skip: BooleanArray,
        accuracy: DoubleArray,
        jitter: IntArray,
        rampSec: Int,
    ): List<TrackPoint> {
        // One dwell event per checkpoint pass (loop plans repeat their pins per lap).
        val dwells = ArrayList<DwellEvent>()
        for (i in plan.pinArcsM.indices) {
            val depth = DWELL_DEPTH_MIN + rng.nextDouble() * (DWELL_DEPTH_MAX - DWELL_DEPTH_MIN)
            val width = DWELL_WIDTH_MIN_M + rng.nextDouble() * (DWELL_WIDTH_MAX_M - DWELL_WIDTH_MIN_M)
            val halfSec = ceil(width / 0.4).toInt()
            for (arc in plan.passesOf(i, targetDistanceM * 1.2)) {
                dwells += DwellEvent(arc, depth, halfSec)
            }
        }
        val turnDepthAt: (Int) -> Double = { index -> roadTurnDepth(seed, index) }

        fun emitAt(routeLengthM: Double): Pair<List<Vec2>, List<TrackPoint>> {
            val route = plan.polyline(routeLengthM).map { frame.toLocal(it) }
            val shape = refineDynamics(
                route = route,
                base = speedFactors,
                rampSec = rampSec,
                dwells = dwells,
                turnDepthAt = turnDepthAt,
                durationSec = durationSec,
            )
            return route to emit(frame, route, shape, skip, accuracy, jitter, cadenceWobble, durationSec)
        }

        fun emittedLength(routeLengthM: Double): Double {
            val (_, track) = emitAt(routeLengthM)
            return Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })
        }

        // Bisect the polyline length so the emitted path lands just BELOW the target, the
        // same side the ellipse bisection picks (`lenLo`): the platform caps a run at
        // dayGoal + 30 m slack (2000 + 30 = 2030 today), so an emitted length of
        // 2030.0x is refused with 距离超限 while 2029.x passes both the ceiling and the
        // 2000 m floor.
        var lo = targetDistanceM.toDouble()
        var hi = targetDistanceM * 1.15
        require(emittedLength(hi) >= targetDistanceM) {
            "road route emits only ${emittedLength(hi)} m for a $targetDistanceM m target"
        }
        repeat(16) {
            val mid = (lo + hi) / 2
            if (emittedLength(mid) < targetDistanceM) lo = mid else hi = mid
        }
        val (_, track) = emitAt(lo)
        val finalLengthM = Geo.pathLengthM(track.map { LatLng(it.lat, it.lng) })
        require(abs(finalLengthM - targetDistanceM) / targetDistanceM <= 0.03) {
            "synthesized road path length $finalLengthM m is not within 3% of $targetDistanceM m"
        }
        return track
    }

    /** Deterministic turn slowdown depth for route vertex [index] (road branch). */
    private fun roadTurnDepth(seed: Long, index: Int): Double {
        var x = seed * 6364136223846793005L + index * 1442695040888963407L
        x = x xor (x ushr 33)
        x *= -49064778989728563L
        x = x xor (x ushr 33)
        val u = (x and 0xFFFFFFL).toDouble() / 0xFFFFFF.toDouble()
        return TURN_DEPTH_MIN + u * (TURN_DEPTH_MAX - TURN_DEPTH_MIN)
    }

    /**
     * Closes the loop: [laps] cycles of the slots, then the first slot again. Unpinned
     * slots of lap ≥ 1 shrink radially by [shrink]'s seeded factor — every lap after the
     * first takes different geometry (diagnosis §1 row 6) — while pinned slots stay
     * exact on every lap (≤20 m passage property, all issued points).
     */
    private fun buildRoute(
        pinned: Array<Vec2?>,
        base: Array<Vec2>,
        scale: Double,
        laps: Int,
        shrink: Array<DoubleArray>,
    ): List<Vec2>{
        fun vertex(lap: Int, i: Int): Vec2 {
            val pin = pinned[i]
            if (pin != null) return pin
            val factor = scale* (1.0 - shrink[lap][i])
            return Vec2(base[i].x * factor, base[i].y * factor)
        }
        val route = ArrayList<Vec2>(base.size * laps + 1)
        for (lap in 0 until laps) {
            for (i in base.indices) route += vertex(lap, i)
        }
        route += vertex(0, 0)
        return route
    }
    /**
     * Slot assignment that makes the loop's FIRST-VISIT order match the DECLARED
     * checkpoint order (retro-anomaly diagnosis §1 row 17): the loop sweeps slots in
     * index order, so rank r must land on a strictly higher slot than rank r-1 —
     * otherwise the track passes the checkpoints in ANGLE order while
     * `Settlement.fivePointJson` declares the server's `position`, and a server-side
     * type-9 recheck of OBS `run_data` + `fixed_point_json` can flip 「按顺序通过所有
     * 点位」. Among all monotone assignments this dynamic program returns the one that
     * minimises the TOTAL angular deviation of the pins from their own loop angles
     * (O(n * SLOT_COUNT^2); n ≤ SLOT_COUNT, so it always has a feasible solution—
     * pin i is confined to `[i, SLOT_COUNT - 1 - (n - 1 - i)]`).
     *
* @param wantedAngles pins' angles (atan2 of their local-frame coordinates), in
     *   DECLARED order.
     * @param slotAngles the loop's slot angles (theta0 + 2π·i/SLOT_COUNT).
     * @return one distinct slot index per pin, strictly increasing.
     */
    internal fun assignDeclaredOrderSlots(
        wantedAngles: DoubleArray,
        slotAngles: DoubleArray,
    ): IntArray {
        val count = wantedAngles.size
        val slots = slotAngles.size
        require(count <= slots) { "issued points ($count) exceed loop capacity ($slots)" }
        if (count == 0) return IntArray(0)

        // cost[i][j]: best total deviation of pins 0..i with pin i ON slot j.
        val cost = Array(count) { DoubleArray(slots) { Double.POSITIVE_INFINITY } }
        val from = Array(count) { IntArray(slots) { -1 } }
        for (i in 0 until count) {
            val first = i // one distinct slot per earlier pin
            val last = slots - 1 - (count - 1 - i) // leave room for the pins after i
            for (j in first..last) {
                val deviation = abs(angularDistance(slotAngles[j], wantedAngles[i]))
                if (i == 0) {
                    cost[i][j] = deviation
                    continue
                }
                var bestPrevious = Double.POSITIVE_INFINITY
                var bestSlot = -1
                for (k in first - 1 until j) {
                    if (cost[i - 1][k] < bestPrevious) {
                        bestPrevious = cost[i - 1][k]
                        bestSlot = k
                    }
                }
                if (bestSlot >= 0) {
                    cost[i][j] = bestPrevious + deviation
                    from[i][j] = bestSlot
                }
            }
        }

        var slot = -1
        var best = Double.POSITIVE_INFINITY
        for(j in count - 1 until slots) {
            if (cost[count - 1][j] < best) {
                best = cost[count - 1][j]
                slot = j
            }
        }
        val assignment = IntArray(count)
        for (i in count - 1 downTo 0) {
            assignment[i] = slot
            slot = from[i][slot]
        }
        return assignment
    }


    /** True when every vertex and every ~8 m edge sample of [route] is inside [fence]. */
    private fun validRoute(route: List<Vec2>, frame: Frame, fence: List<LatLng>): Boolean {
        for (v in route) {
            if (!Geo.insidePolygon(frame.toGlobal(v), fence)) return false
        }
        for (i in 1 until route.size) {
            val a = route[i - 1]
            val b = route[i]
            val length = a.distanceTo(b)
            val steps = max(2, ceil(length / EDGE_SAMPLE_M).toInt())
            for (s in 1 until steps) {
                val t = s.toDouble() / steps
                val sample = Vec2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
                if (!Geo.insidePolygon(frame.toGlobal(sample), fence)) return false
            }
        }
        return true
    }

    private fun polylineLength(route: List<Vec2>): Double {
        var total = 0.0
        for (i in 1 until route.size) total += route[i - 1].distanceTo(route[i])
        return total
    }

    /**
     * Shapes [base] with the realism dynamics of diagnosis §1 row 5: the start-walk ramp
     * (time-local), a near-zero dwell at every lap's pinned checkpoint vertices and a
     * milder slowdown at sharp corners (both arc-local). Arc positions depend on the
     * shapeitself, so the arc events are re-placed for [DYNAMICS_ITERATIONS] fixed
     * point iterations — deterministic, no randomnessinvolved.
     */
    private data class DwellEvent(val arc: Double, val depth: Double, val halfSec: Int)

    private fun cumulativeArcs(route: List<Vec2>): DoubleArray {
        val cumulative = DoubleArray(route.size)
        for (i in 1 until route.size) cumulative[i] = cumulative[i - 1] + route[i - 1].distanceTo(route[i])
        return cumulative
    }

    /**
     * Shapes [base] with the realism dynamics of diagnosis §1 row 5: the start-walk ramp
     * (time-local), a dwell at every checkpoint arrival and a milder slowdown at sharp
     * corners (both arc-local). Arc positions depend on the shape itself, so the arc
     * events are re-placed for [DYNAMICS_ITERATIONS] fixed point iterations —
     * deterministic, no randomness involved.
     *
     * [dwells] carries the checkpoint arrivals (arc from route start, depth, half-width
     * seconds); [turnDepthAt] returns the slowdown depth for the route vertex [index]
     * (only consulted when the turn angle passes [TURN_ANGLE_DEG]).
     */
    private fun refineDynamics(
        route: List<Vec2>,
        base: DoubleArray,
        rampSec: Int,
        dwells: List<DwellEvent>,
        turnDepthAt: (Int) -> Double,
        durationSec: Int,
    ): DoubleArray {
        val cumulative = cumulativeArcs(route)
        val routeLength = cumulative.last()
        require(routeLength > 0.0) { "route has zero length" }
        val activeDwells = dwells.filter { it.arc <= routeLength }
        // Corner events stay arc-local (opportunistic; the pin dwells carry the
        // checkpoint behaviour): (arc, half-width m, depth).
        val turns = ArrayList<Triple<Double, Double, Double>>()
        for (index in 1 until route.size - 1) {
            if (turnAngleDeg(route[index - 1], route[index], route[index + 1]) >= TURN_ANGLE_DEG) {
                turns += Triple(cumulative[index], TURN_WIDTH_M, turnDepthAt(index))
            }
        }

        var shape = base.copyOf()
        repeat(DYNAMICS_ITERATIONS) {
            var sum = 0.0
            for (f in shape) sum += f
            val speedScale = routeLength / sum
            val arcs = DoubleArray(durationSec + 1)
            for (t in 1..durationSec) arcs[t] = arcs[t - 1] + speedScale * shape[t - 1]
            // Arrival second of each pin under the CURRENT shape: the sample whose arc
            // sits nearest the pin — re-placed every iteration so the dwell follows the
            // runner throughthe slowdowns it itself introduces (fixed point).
            val arrivals = IntArray(activeDwells.size) { i ->
                val target = activeDwells[i].arc
                var best = 0
                var bestDelta = Double.MAX_VALUE
                for (t in 0..durationSec) {
                    val delta = abs(arcs[t] - target)
                    if (delta < bestDelta) {
                        bestDelta = delta
                        best = t
                    }
                }
                best
            }
            val next = DoubleArray(durationSec)
            for (t in 0 until durationSec) {
                var factor = if (t < rampSec) RAMP_START_FACTOR + (1.0 - RAMP_START_FACTOR) * t / rampSec else 1.0
                for (i in activeDwells.indices) {
                    val dt = abs(t - arrivals[i])
                    val halfSec = activeDwells[i].halfSec
                    if (dt <= halfSec) {
                        factor *= 1.0 - (1.0 - activeDwells[i].depth) * (1.0 - dt.toDouble() / (halfSec + 1))
                    }
                }
                val arc = arcs[t]
                for ((eventArc, halfWidth, depth) in turns) {
                    val offset = abs(arc - eventArc)
                    if (offset < halfWidth) {
                        factor *= 1.0 - (1.0 - depth) * (1.0 - offset / halfWidth)
                    }
                }
                // Dwell and corner slowdowns stack multiplicatively; the official record's
                // slowest non-start 5 s chord is still 0.61x its median, so cap the stack.
                next[t] = base[t] * maxOf(DYNAMICS_FACTOR_FLOOR, factor)
            }
            shape = next
        }
        return shape
    }

    /** Turn angle at [v] in degrees (0 = straight, 180 = full reversal). */
    private fun turnAngleDeg(prev: Vec2, v: Vec2, next: Vec2): Double {
        val ax = v.x - prev.x
        val ay = v.y - prev.y
        val bx = next.x - v.x
        val by = next.y - v.y
        val lenA = sqrt(ax * ax + ay * ay)
        val lenB = sqrt(bx * bx + by * by)
        if (lenA < 1e-9 || lenB < 1e-9) return 0.0
        val cosine = ((ax * bx + ay * by) / (lenA * lenB)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosine))
    }

    /**
     * Walks [route] at nominal 1 Hz over [durationSec]: positions from arc-length
     * lookup, speed from the normalized shape (whole route covered exactly once),
     * cadence from speed plus a seeded wobble, clamped to spec C2's 70–240 band.
     * Seconds marked in [skip] still advance time and arc but emit no sample — the
     * occasional missed fix inside the 1 Hz envelope (diagnosis §1 row 4).
     */
    private fun emit(
        frame: Frame,
        route: List<Vec2>,
        shape: DoubleArray,
        skip: BooleanArray,
        accuracy: DoubleArray,
        jitter: IntArray,
        cadenceWobble: DoubleArray,
        durationSec: Int,
    ): List<TrackPoint> {
        val cumulative = DoubleArray(route.size)
        for (i in 1 until route.size) {
            cumulative[i] = cumulative[i -1] + route[i - 1].distanceTo(route[i])
        }
        val routeLength = cumulative.last()
        require(routeLength > 0.0) { "route has zero length" }

        var sumShape = 0.0
        for (f in shape) sumShape += f
        val speedScale = routeLength/ sumShape
        val meanSpeedMps = routeLength / durationSec

        fun sample(elapsed: Int, arc: Double, speedMps: Double): TrackPoint {
            val global = frame.toGlobal(pointAt(route, cumulative, arc))
val cadence = (
                166.0 + 45.0 * (speedMps / meanSpeedMps - 1.0) +
                    cadenceWobble[minOf(elapsed, cadenceWobble.size - 1)]
                ).coerceIn(110.0, 200.0)
            return TrackPoint(
                lat = global.lat,
                lng = global.lng,
                elapsedSec = elapsed,
                speedMps = speedMps,
                stepRateHz = cadence,
                accuracyM = accuracy[elapsed],
                timeJitterMs = jitter[elapsed],
            )
        }

        val points = ArrayList<TrackPoint>(durationSec + 1)
        var arc = 0.0
if (!skip[0]) points += sample(0, 0.0, speedScale * shape[0])
        for (t in 1..durationSec) {
            arc += speedScale * shape[t - 1]
            if (skip[t]) continue
            val speed = speedScale * shape[minOf(t, durationSec - 1)]
            points += sample(t, arc, speed)
        }
        return points
    }

    /** The point at [arc] metres along the polyline (clamped to its ends). */
    private fun pointAt(route: List<Vec2>, cumulative: DoubleArray, arc: Double): Vec2 {
        val s = arc.coerceIn(0.0, cumulative.last())
        var lo = 0
        var hi = cumulative.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (cumulative[mid] < s) lo = mid + 1 else hi = mid
        }
        if (lo == 0) return route[0]
        val span = cumulative[lo] - cumulative[lo - 1]
        if (span <= 0.0) return route[lo]
        val t = (s - cumulative[lo - 1]) / span
        val a = route[lo - 1]
        val b = route[lo]
        return Vec2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    }

    /** Wrapped angular difference in (−π, π]. */
    private fun angularDistance(a: Double, b: Double): Double {
        var delta = (a - b) % (2 * PI)
        if (delta> PI) delta -= 2 * PI
        if (delta < -PI) delta += 2 * PI
        return delta
    }
}

/** A point in the local metre frame (x = east, y = north). */
private data class Vec2(val x: Double, val y: Double) {
    fun distanceTo(other: Vec2): Double {
        val dx = x - other.x
        val dy = y - other.y
        return sqrt(dx * dx + dy * dy)
    }
}

/** Equirectangular metres frame around the fence's bounding-box centre. */
private class Frame(
    private val originLat: Double,
    private val originLng: Double,
    private val mPerLat: Double,
    private val mPerLng: Double,
) {
    fun toLocal(p: LatLng): Vec2 = Vec2((p.lng - originLng) * mPerLng, (p.lat - originLat) * mPerLat)

    fun toGlobal(v: Vec2): LatLng = LatLng(originLat + v.y / mPerLat, originLng + v.x / mPerLng)
}
