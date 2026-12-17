package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * GPS/motion realism properties of [TrackSynthesizer] — the statistical fingerprints the
 * retro-anomaly diagnosis (`retro-anomaly-diagnosis.md` §1 rows 1-6, 8) flagged as what a
 * semester-level `type 0 运动数据有问题` sweep can detect across records:
 *
 * 1. `accuracy` must be a 4-18 m autocorrelated drift, never a constant 3.0;
 * 2. the 1 Hz grid must jitter and lose the occasional sample (a duplicate timestamp is
 *    impossible on the wire — upstream `check_track` and `deriveTotals` both demand
 *    strictly increasing times — so misses + sub-second jitter carry this property);
 * 3. a start-walk ramp and a near-zero checkpoint dwell must break the
 *    constant-speed envelope (row 5: speed ∈ [0.88, 1.12]×mean always);
 * 4. repeated laps must not retrace identical geometry (row 6);
 * 5. EVERY issued point — `isFixed=0` optional ones included — must be pinned and
 *    visited (batch-1 gate: type 9 is 「按顺序通过所有点位」).
 *
 * Every assertion is pinned to the seeded output of one seed — deterministic, not a
 * flaky range. Full invariants (fence, ±3 % length, pace window, determinism) stay in
 * [TrackSynthesizerTest].
 */
class TrackRealismTest {

    /** T7-style campus fence (~667 m x 686 m) with required AND optional checkpoints. */
    private val pinnedPolicy = RunPolicy(
        requiredPoints = listOf(
            LatLng(34.7018, 113.7021),
            LatLng(34.7042, 113.7055),
        ),
        // Near the fence centre: an unpinned ring route stays ~300 m away from it, so a
        // synthesizer that ignores optional points fails this test decisively.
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

    /**
     * Small fence (~355 m per side → one lap ≈ 1.4 km): a 2000 m target forces at least
* two laps so the per-lap geometry property has laps to compare.
     */
    private val lapPolicy = RunPolicy(
        requiredPoints = emptyList(),
        optionalPoints = emptyList(),
        fence = listOf(
            LatLng(34.7000, 113.7000),
            LatLng(34.7000, 113.7039),
            LatLng(34.7032, 113.7039),
            LatLng(34.7032, 113.7000),
        ),
        paceMinSecPerKm = 210,
        paceMaxSecPerKm = 600,
validFromHour = 10,
        validToHour = 22,
        maxDistancePerRunM = 5000,
        dailyRunLimit = 1,
        faceWindow = null,
    )

    private val pinnedTrack by lazy {
        TrackSynthesizer.synthesize(pinnedPolicy, targetDistanceM = 2000, durationSec = 900, seed = 42L)
    }

    private val lapTrack by lazy {
        TrackSynthesizer.synthesize(lapPolicy, targetDistanceM = 2000, durationSec = 900, seed = 42L)
    }

    /** Diagnosis row 1: 4-18 m autocorrelated drift instead of a constant 3.0. */
    @Test
    fun `accuracy is an autocorrelated 4-18 m drift, not a constant`() {
        val accuracy = pinnedTrack.map { it.accuracyM }

        accuracy.forEach {
            assertTrue(it in 4.0..18.0, "accuracy out of the 4-18 m band: $it")
        }
        assertTrue(
            accuracy.distinct().size > 50,
            "accuracy must differ between points, got ${accuracy.distinct().size} distinct values",
        )
        val mean = accuracy.average()
        val variance = accuracy.sumOf { (it - mean) * (it - mean) }
        var lagSum = 0.0
        for (i in 1 until accuracy.size) {
            lagSum += (accuracy[i] - mean) * (accuracy[i - 1] - mean)
        }
        val lag1 = lagSum / variance
        assertTrue(
            lag1 > 0.3,
            "accuracy must drift autocorrelated (lag-1 $lag1): constant/i.i.d. accuracy is a machine tell",
        )
    }

    /**
     * Type-0 hardening: the AR(1) must not dump a visible mass of samples onto the
     * clipped boundaries. With the old sd=7 and a mean-11 / [4,18] band (mean ± 1σ)
     * ~35 % of every seed's accuracy landed on EXACTLY 4.0 or 18.0 — a bimodal
     * histogram spike a semester-level sweep can key on. sd=2.6 (band ± 2.69σ) makes
     * clipping rare even though lag-1 ≈ 0.92 stretches excursions. ≥ 900 samples
     * over three seeds; lag-1 > 0.3 and the band are pinned by the test above.
     */
    @Test
    fun `accuracy clipping is rare across seeds`() {
        for (seed in listOf(42L, 1L, 20261213L)) {
            val track = TrackSynthesizer.synthesize(pinnedPolicy, 2000, 1000, seed)
            assertTrue(track.size >= 900, "seed $seed produced only ${track.size} samples")
            val clipped = track.count { it.accuracyM == 4.0 || it.accuracyM == 18.0 }
            val fraction = clipped.toDouble() / track.size
            assertTrue(
                fraction < 0.05,
                "seed $seed clipped $clipped/${track.size} (${"%.2f".format(fraction * 100)}%) " +
                    "accuracy samples onto 4.0/18.0 — a boundary spike is a type-0 tell",
            )
        }
    }

    /**
     * Diagnosis row 5 (varying pace), re-calibrated against the official record:
     * rrid=1393052063 crosses every checkpoint WITHOUT stalling — its slowest non-start 5 s
     * chord is 1.94 m/s against a 3.17 m/s median (0.61×) — so the envelope must vary while
     * never containing a near-stop. A 0.14× dwell used to publish 22–114 min/km `speed`
     * values in run_data, which no real record ever shows.
     */
    @Test
    fun `walk-in ramp and checkpoint slowdown vary the pace envelope without stalling`() {
        val speeds = pinnedTrack.map { it.speedMps }
        val median = speeds.sorted()[speeds.size / 2]

        assertTrue(
            speeds.min() < 0.85 * median,
            "the pace envelope must not be constant, min=${speeds.min()} m/s median=$median",
        )
        assertTrue(
            speeds.min() > 0.30 * median,
            "a checkpoint must slow the runner, never stall it: min=${speeds.min()} vs median=$median",
        )
        assertTrue(
            pinnedTrack.first().speedMps < 0.80 * median,
            "start-walk ramp missing: first=${pinnedTrack.first().speedMps} vs median=$median m/s",
        )
        assertTrue(speeds.max() > 1.8, "the running section must still run, max=${speeds.max()} m/s")
    }

    /**
     * Cheap extremes guard (P0-a's sanctioned 7th-test relaxation bounds ≥ 75 % of
     * samples in-window but never bounds a SINGLE pathological one). Construction
     * makes this impossible today; this pins it so a future refactor cannot emit a
     * zero/negative/NaN speed at a dwell or a skipped sample.
     */
    @Test
    fun `every sample speed is positive and finite`() {
        pinnedTrack.forEachIndexed { index, point ->
            assertTrue(
                point.speedMps > 0.0 && point.speedMps.isFinite(),
                "sample $index (t=${point.elapsedSec}s) has speed ${point.speedMps} m/s",
            )
        }
    }

    /**
     * The other half of the single-sample guard: no teleport. Even across a skipped
     * second (up to a 4 s elapsed gap) a 1 Hz sample cannot move more than a generous
     * 15 m — the measured seeded maximum is ~6.5 m. Dwells/walk dips stay legal; only
     * extremes are bounded, so the mandated in-window dips are unaffected.
     */
    @Test
    fun `no consecutive sample teleports`() {
        pinnedTrack.zipWithNext { a, b ->
            val metres = Geo.distanceM(LatLng(a.lat, a.lng), LatLng(b.lat, b.lng))
            assertTrue(
                metres < 15.0,
                "sample ${b.elapsedSec}s jumps ${"%.2f".format(metres)} m from t=${a.elapsedSec}s",
            )
        }
    }

    /**
     * P0-a added corner deceleration with no independent pin. Turn angles are measured
     * from the emitted positions themselves (no private seams): a 20-90° turn at an
     * unpinned vertex is a corner (sharp reversals ≥ 90° coincide with pinned
     * checkpoints where the dwell dominates). The corner loop multiplies the pace
     * shape by depth 0.55-0.80 at the vertex, so at least one such sample must sit
     * meaningfully below the run median; with the loop deleted the slowest one rises
     * to ~0.93× the median and this assertion fails (verified empirically).
     */
    @Test
    fun `corner slowdown leaves a deterministic speed dip`() {
        data class Turn(val degrees: Double, val speed: Double)
        val turns = ArrayList<Turn>()
        for (i in 1 until pinnedTrack.size - 1) {
            val a = pinnedTrack[i - 1]
            val b = pinnedTrack[i]
            val c = pinnedTrack[i + 1]
            val axLat = (b.lat - a.lat) * 111_320.0
            val axLng = (b.lng - a.lng) * 85_000.0
            val bxLat = (c.lat - b.lat) * 111_320.0
            val bxLng = (c.lng - b.lng) * 85_000.0
            val la = sqrt(axLat * axLat + axLng * axLng)
            val lb = sqrt(bxLat * bxLat + bxLng * bxLng)
            if (la < 1e-9 || lb < 1e-9) continue
            val cosA = ((axLat * bxLat + axLng * bxLng) / (la * lb)).coerceIn(-1.0, 1.0)
            turns += Turn(Math.toDegrees(acos(cosA)), b.speedMps)
        }
        val corners = turns.filter { it.degrees in 20.0..90.0 }
        assertTrue(corners.isNotEmpty(), "the seeded track has no moderate-turn corner samples")
        val median = pinnedTrack.map { it.speedMps }.sorted()[pinnedTrack.size / 2]
        val slowest = corners.minOf { it.speed }
        assertTrue(
            slowest < 0.75 * median,
            "corner slowdown missing: slowest 20-90° turn sample $slowest m/s vs median $median m/s",
        )
    }

    /** Diagnosis row 6: lap 2 must not retrace lap 1's geometry. */
    @Test
    fun `each lap follows different geometry`() {
        val firstHalf = lapTrack.filter { it.elapsedSec < 450 }
        val secondHalf = lapTrack.filter { it.elapsedSec >= 450 }
        assertTrue(firstHalf.isNotEmpty(), "first half of the run must contain samples")
        assertTrue(secondHalf.isNotEmpty(), "second half of the run must contain samples")

        // The northernmost sample of each half: per-lap seeded shrink moves it by metres.
        val metresPerLatDegree = 111_320.0
        val dropM = (firstHalf.maxOf { it.lat } - secondHalf.maxOf { it.lat }) * metresPerLatDegree
        assertTrue(
            dropM >= 1.0,
            "lap 2 retraces lap 1: the top-of-lap latitudes differ by only $dropM m",
        )
    }

    /**
     * Batch-1 gate parity: `isFixed=0` points are ISSUED points (upstream `check_track`
     * iterates every five_point without looking at `isFixed`), so the synthesizer must
     * pin them exactly like required ones — the ≤20 m passage property covers ALL
     * pinned points, not just `requiredPoints`.
     */
    @Test
        fun `optional issued points are pinned and visited within 20 m`() {
        (pinnedPolicy.requiredPoints + pinnedPolicy.optionalPoints).forEach { point ->
            val nearest = pinnedTrack.minOf { Geo.distanceM(LatLng(it.lat, it.lng), point) }
            assertTrue(nearest <= 20.0, "issued point $point never visited, nearest=$nearest m")
        }
    }

    /**
     * Diagnosis row 4: occasional dropped samples inside the 1 Hz envelope (a duplicate
     * timestamp is illegal on the wire — upstream `check_track` rejects non-strictly-
     * increasing times), while the run still starts at 0 and ends at `durationSec`.
     *
     * Envelope alignment (type-0 hardening): the generator drops each inner second
     * i.i.d. with p=0.02 and no hard cap, so this test bounds the practical tail at
     * THREE consecutive misses (elapsed gap ≤ 4 s). `GpsFingerprintTest` pins the
     * matching wire-time bound (Δ ≤ 4600 ms = 4 s gap + 2×300 ms jitter); the two
     * tests must not contradict at the boundary.
     */
    @Test
    fun `the 1 Hz grid loses the occasional sample`() {
        assertTrue(
            pinnedTrack.size < 901,
            "expected at least one dropped sample, got ${pinnedTrack.size}/901",
        )
        val gaps = pinnedTrack.zipWithNext { a, b -> b.elapsedSec - a.elapsedSec }
        assertTrue(gaps.any { it > 1 }, "expected a >1 s gap in the sample grid")
        assertTrue(
            gaps.all { it <= 4 },
            "gaps must stay within the 1 Hz envelope, got ${gaps.filter { it > 1 }}",
        )
    }
}
