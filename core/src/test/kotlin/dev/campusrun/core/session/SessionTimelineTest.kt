package dev.campusrun.core.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The bracketing contract of the 5-stage lifecycle (upstream
 * `协议/7.3.92/README.md:27-54`, retro-anomaly diagnosis §1 row 13): every pre-flight
 * HTTPleg strictly before the silence window, ZERO requests inside it, every post-run
 * leg at/after `stopTime`, and `stop - start == durationSec * 1000` exactly.
 *
 * All of it runs on [FakeSessionClock] — a 760 s window coststhe suite zero wall time,
 * which is also the proof that the sleeper is injectable.
 */
class SessionTimelineTest {

    private val clock = FakeSessionClock(startMs = START_MS)
    private val timeline = SessionTimeline(clock)

    @Test
fun `pre-flight legs land strictly before the window and post-run legs after it`() {
        timeline.record(SessionStage.COLD_START, "gmttime")
        timeline.record(SessionStage.COLD_START, "startup/pv")
        timeline.record(SessionStage.PRE_FLIGHT, "rules/fence/points")

        val window = timeline.startRunWindow(DURATION_SEC, SKEW_MS)
        timeline.record(SessionStage.SILENCE, "synth") // local-only work, no HTTP
        timeline.awaitRunStop()

        timeline.record(SessionStage.POST_RUN, "gmttime#2")
        timeline.record(SessionStage.POST_RUN, "save/record")
        timeline.record(SessionStage.POST_RUN_REFRESH, "home/page")

        val startLocal = requireNotNull(timeline.windowStartLocalMs)
        val stopLocal = requireNotNull(timeline.windowStopLocalMs)
        val preFlight = timeline.events.filter {
            it.stage == SessionStage.COLD_START || it.stage == SessionStage.PRE_FLIGHT
        }
        val postRun = timeline.events.filter {
            it.stage == SessionStage.POST_RUN || it.stage == SessionStage.POST_RUN_REFRESH
        }

        assertTrue(preFlight.isNotEmpty(), "the pre-flight legs must be recorded")
        assertTrue(
            preFlight.all{ it.timeMs < startLocal },
            "every pre-flight request must land STRICTLY before the window opens: " +
                "start=$startLocal events=${preFlight.map { it.timeMs }}",
        )
        assertTrue(
            postRun.isNotEmpty() && postRun.all { it.timeMs >= stopLocal },
            "every post-run request must land at/after stop: stop=$stopLocal " +
                "events=${postRun.map { it.timeMs }}",
        )
        assertTrue(
            timeline.events.none {
                it.stage != SessionStage.SILENCE && it.timeMs in (startLocal + 1) until stopLocal
            },
            "no HTTP request may fall inside the silence window: ${timeline.events}",
        )
        assertTrue(timeline.silenceViolations.isEmpty(), "violations: ${timeline.silenceViolations}")
    }

    @Test
    fun `the window spans exactly durationSec and the sleeper was asked for that`() {
        val window = timeline.startRunWindow(DURATION_SEC, SKEW_MS)
        timeline.awaitRunStop()

        assertEquals(
            DURATION_SEC * 1000L,
            window.stopTimeMs - window.startTimeMs,
            "stop - start must be exact: Settlement requires it",
        )
        // The anchor (pre-flight + skew) is rounded UP to a whole second: the official App
        // stores startTime on a whole second and the server rounds sub-second anchors,
        // which shifted every totalTime/flag/segment anchor of the 12-17 record.
        assertEquals(
            ALIGNED_ANCHOR_MS,
            window.startTimeMs,
            "startTime is the pre-flight anchor rounded up to a whole second",
        )
        assertEquals(0L, window.startTimeMs % 1000L, "startTime must be on a whole second")
        // The sub-second wait to the aligned start, then the whole silence window.
        assertEquals(listOf(ALIGNED_ANCHOR_MS - (START_MS + SKEW_MS), DURATION_SEC * 1000L), clock.sleeps,
            "alignment wait, then one silence wait of exact duration")
        assertEquals(
            ALIGNED_ANCHOR_MS + DURATION_SEC * 1000L,
            window.stopTimeMs,
            "stopTime = startTime + duration, never a second clock reading",
        )
    }

    @Test
    fun `an HTTP leg recorded while the windowis open is filed as a violation`() {
        timeline.record(SessionStage.PRE_FLIGHT, "history")
        timeline.startRunWindow(DURATION_SEC, SKEW_MS)

        timeline.record(SessionStage.PRE_FLIGHT, "late-leg") // the defect this flags

        assertEquals(1, timeline.silenceViolations.size, "stage 3 carries no HTTP (README:44)")
        assertEquals("late-leg", timeline.silenceViolations.first().name)

        timeline.awaitRunStop()
        timeline.record(SessionStage.POST_RUN, "obs/credential+PUT")
        assertEquals(1, timeline.silenceViolations.size, "post-stoplegs are not violations")
    }

    @Test
    fun `one timeline refuses a second silence window`() {
        timeline.startRunWindow(DURATION_SEC, SKEW_MS)
        assertThrows(IllegalArgumentException::class.java) {
            timeline.startRunWindow(DURATION_SEC, SKEW_MS)
        }
        timeline.awaitRunStop()
        assertThrows(IllegalArgumentException::class.java) { timeline.awaitRunStop() }
    }

    @Test
    fun `second gmttime drift warns only beyond the threshold`() {
        assertNull(SessionTimeline.skewDriftWarning(firstSkewMs = 1_200, secondSkewMs = 1_400))
        assertNull(SessionTimeline.skewDriftWarning(firstSkewMs = -2_800, secondSkewMs = -2_750))

        val warning = SessionTimeline.skewDriftWarning(firstSkewMs = 1_200, secondSkewMs = 9_000)
        assertTrue(warning != null && warning.contains("7800 ms"), "warn on a real jump: $warning")
        assertTrue(warning!!.contains("gmttime"), "the warning must name the source: $warning")
    }

    @Test
    fun `a fresh server sportStartTime moves the anchor forward andis waited out`() {
        // Issued 5 s after the anchor: the window opens ON it (五点签发<= startTime holds),
        // the difference is slept here (still zero HTTP), and stop stays start + duration.
        val issuedStart = START_MS + 5_000 // whole second, ~8 s after the pre-flight anchor
        val window = timeline.startRunWindow(DURATION_SEC, SKEW_MS, sportStartTimeMs = issuedStart)

        assertEquals(issuedStart, window.startTimeMs, "a plausible server start wins the anchor")
        assertEquals(
            issuedStart + DURATION_SEC * 1000L,
            window.stopTimeMs,
            "the arithmetic never changes: stop = start + duration",
        )
        assertEquals(issuedStart - SKEW_MS - START_MS, clock.sleeps.first(), "the wait to the server start is slept here")
        assertNull(timeline.sportStartNote, "an honored value needs no note")

        timeline.awaitRunStop()
        assertEquals(
            listOf(issuedStart - SKEW_MS - START_MS, DURATION_SEC * 1000L),
            clock.sleeps,
            "pre-start wait, then the silence window",
        )
        assertTrue(
            timeline.events.none { it.timeMs in (timeline.windowStartLocalMs!! + 1) until timeline.windowStopLocalMs!! },
            "still zero requests while waiting for the server start",
        )
    }

    @Test
    fun `an implausible sportStartTime is ignored with a log-only note`() {
        val stale = START_MS + SKEW_MS - 30 * 24 * 3_600_000L // a month before the anchor
        val window = timeline.startRunWindow(DURATION_SEC, SKEW_MS, sportStartTimeMs = stale)

        assertEquals(
            ALIGNED_ANCHOR_MS,
            window.startTimeMs,
"a record never backdates past the pre-flight that issued its points",
        )
        assertTrue(
            timeline.sportStartNote.orEmpty().contains("before the run anchor"),
            "the stale value must be explained, got: ${timeline.sportStartNote}",
        )
        assertTrue(timeline.sportStartNote.orEmpty().contains("never backdates"))

        val futureTimeline = SessionTimeline(FakeSessionClock(startMs = START_MS))
        futureTimeline.startRunWindow(DURATION_SEC, 0, sportStartTimeMs = START_MS + 10 * 60_000L)
        val implausible = futureTimeline.sportStartNote
        assertTrue(
            implausible.orEmpty().contains("after the run anchor"),
            "a10-min-future start is implausible, got: $implausible",
        )
        assertFalse(implausible.orEmpty().contains("before"), "wrong direction: $implausible")
    }

    private companion object {
        const val START_MS = 1_760_000_000_000L
        const val DURATION_SEC = 760
        const val SKEW_MS = -2_800L

        /** [START_MS] + [SKEW_MS] rounded up to the next whole second. */
        const val ALIGNED_ANCHOR_MS = 1_759_999_998_000L
    }
}
