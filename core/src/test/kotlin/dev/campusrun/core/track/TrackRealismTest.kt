package dev.campusrun.core.track

import dev.campusrun.core.policy.LatLng
import dev.campusrun.core.policy.RunPolicy
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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

    /** Diagnosis row 5: start-walk ramp + near-zero checkpoint dwell must exist. */
    @Test
    fun `walk-in ramp and checkpoint dwell break the constant speed envelope`() {
        val speeds = pinnedTrack.map { it.speedMps }
        val median = speeds.sorted()[speeds.size / 2]

        assertTrue(
            speeds.min() < 0.5,
            "a checkpoint dwell must bring speed near zero, min=${speeds.min()} m/s",
        )
        assertTrue(
            pinnedTrack.first().speedMps < 0.6 * median,
            "start-walk ramp missing: first=${pinnedTrack.first().speedMps} vs median=$median m/s",
        )
        assertTrue(speeds.max() > 1.8, "the running section must still run, max=${speeds.max()} m/s")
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
