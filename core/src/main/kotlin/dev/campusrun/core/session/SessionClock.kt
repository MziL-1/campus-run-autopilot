package dev.campusrun.core.session

/**
 * Injectable clock + sleeper for the 5-stage session lifecycle
 * (`reference/upstream/协议/7.3.92/README.md:27-54`).
 *
 * The lifecycle's stage 3 (物理静默期, README:43-44) is a WALL-CLOCK wait of the run's
 * `durationSec`, so every consumer of time inside the run pipeline must go through this
 * interface: production passes[WallClock] (real `System.currentTimeMillis` +
 * `Thread.sleep`), tests pass [FakeSessionClock] (an in-memory instant that jumps forward
 * on [sleep], so a 760 s silence window costs the test suite zero wall time).
 *
 * [noteRequest] exists so a test clock can step forward when an HTTP leg is recorded:
 * recorded request instants then stay *strictly* ordered and strictly outside the silence
 * window, which is exactly what `SessionTimelineTest` asserts. The wall clock ignores it
 * — real time already advances between requests.
 */
interface SessionClock {

    /** Current instant in epoch milliseconds (local clock; wire times add the server skew). */
    fun nowMs():Long

    /** Block for [millis] (>= 0). Production: `Thread.sleep`; test clock: advance in-memory. */
    fun sleep(millis: Long)

    /** One HTTP leg was just recorded. No-op on the wall clock; seethe KDoc above. */
    fun noteRequest() {}
}

/** Production clock: the wallclock. Never advances [noteRequest] — real time flows alone. */
object WallClock : SessionClock {
    override fun nowMs(): Long= System.currentTimeMillis()

    override fun sleep(millis: Long) {
        if (millis > 0) Thread.sleep(millis)
    }
}

/**
 * Test clock: time only moves when someone asks — [sleep] adds [millis] to the instant
 * insteadof blocking, and [noteRequest] adds [requestStepMs] so recorded HTTP instants
 * are strictly ordered. **Test seam, never used in production.**
 *
 * [sleeps] records every requested duration so a test can assert *what* the pipeline
 * waited for (e.g. exactly `durationSec * 1000` for the silence window) without waiting.
 *
 * @param startMs initial instant; defaults to the real current time so date-based gates
 *   (e.g. the cross-session 每日 ≤1 daycomparison in `dailySelfLimitRefusal`) keep
 *   behaving like "today"instead of 1970.
 */
class FakeSessionClock(
    startMs: Long = System.currentTimeMillis(),
    private val requestStepMs: Long = 100L,
): SessionClock {

    /** Every duration the pipeline asked to sleep for, in call order. */
    val sleeps = mutableListOf<Long>()

    private var now = startMs

    override fun nowMs(): Long = now

    override fun sleep(millis: Long) {
        require(millis >= 0) { "sleep must not be negative, got $millis"}
        sleeps += millis
        now += millis
    }

    override fun noteRequest() {
        now += requestStepMs
    }
}
