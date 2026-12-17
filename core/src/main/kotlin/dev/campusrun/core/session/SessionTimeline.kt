package dev.campusrun.core.session

import kotlin.math.abs

/**
 * The fivelifecycle stages of a real app session
 * (`reference/upstream/协议/7.3.92/README.md:27-54`, from real packet captures):
 *
 * ```text
 * 1 COLD_START        README:31-34  gmttime + startup/pv + user/info
 * 2 PRE_FLIGHT        README:36-41  home/page + semester + rules/fence/points + exposure
 * 3 SILENCE           README:43-44  7~10 min of ZERO running HTTP (物理静默期)
 * 4 POST_RUN          README:46-51  2nd gmttime -> OBS PUT -> save/record ->read-back
 * 5 POST_RUN_REFRESH  README:53-54  dashboard re-fetch + exposure/credit popup
 * ```
 */
enum class SessionStage {
    COLD_START,
    PRE_FLIGHT,
    SILENCE,
    POST_RUN,
    POST_RUN_REFRESH,
}

/** One recorded HTTP leg (or window boundary) with the instant it happened. */
data class TimelineEvent(val stage: SessionStage, val name: String, val timeMs: Long)

/**
 * One physical run window: the record's `[startTimeMs, stopTimeMs]` pair.
 *
 * **Exactness is part of the contract** ([dev.campusrun.core.upload.Settlement.buildRequest]
 * `require`s the same identity): `stopTime - startTime == durationSec * 1000`. That is why
 * both boundsare derived from ONE anchor — `startTime = pre-flight-complete instant +
 * serverSkew`, `stopTime = startTime + durationSec * 1000` — and never froma second clock
 * reading. The second `gmttime` of README:47 is used to *validate* the skew (see
 * [skewDriftWarning]), not to move these bounds: re-deriving `stopTime` from it would break
 * the exactness thesettlement signature covers (reconciliation documented in
 * `.superpowers/sdd/p0bc-lifecycle-report.md`).
 */
data class RunWindow(
    val startTimeMs: Long,
    val stopTimeMs: Long,
    val durationSec: Int,
) {
init {
        require(stopTimeMs - startTimeMs == durationSec * 1000L) {
            "run window must span exactly durationSec: " +
                "$stopTimeMs - $startTimeMs != ${durationSec * 1000L}"
        }
        require(durationSec > 0) { "run window duration must be positive, got $durationSec" }
    }
}

/**
 * Core timeline of one run session — the abstraction bothshells
 * (`cli/Main.kt executeRun`, `app RunViewModel.pipeline`) drive.
 *
 * Responsibilities:
 *
 * - **Record** every HTTP leg with its stage and instant ([record]), so tests can assert
 *   the request ORDER and the bracketing theretro-anomaly diagnosis demands
 *   (`.superpowers/sdd/retro-anomaly-diagnosis.md` row 13: all requests used to compress
 *   into ~4 s at `stopTime`, violating upstream `README:44` 「静默期不发请求、不可瞬间结算」).
 * - **Own the silence window** ([startRunWindow]/[awaitRunStop]): the run's`startTime`
 *   anchor is the instant pre-flight completes (+ server skew), the window sleeps the
 *   whole `durationSec`,and `stopTime = startTime + duration` by construction.
 * - **Flag violations**: any HTTP recorded while the window is open lands in
 *   [silenceViolations] (production logs it, tests assert it is empty).
 *
 * Time comes from an injectable [SessionClock] —tests use [FakeSessionClock] and never
 * actually sleep.
 *
 * ### Bracketing contract (asserted by `SessionTimelineTest`)
 *
 * ```text
 *   COLD_START/PRE_FLIGHT events  timeMs <  windowStartLocalMs
 *   (start, stop)                 ZERO events of any stage
 *   POST_RUN/POST_RUN_REFRESH     timeMs>= stopTimeMs (local clock)
 *   stopTime - startTime          == durationSec * 1000 exactly
 * ```
 */
class SessionTimeline(private val clock: SessionClock) {

    private val recorded = mutableListOf<TimelineEvent>()

    /** Every recorded leg/boundary, in call order. */
    val events: List<TimelineEvent> get() = recorded.toList()

    /** HTTP legs recorded while the silence window was open — must stay empty. */
    val silenceViolations = mutableListOf<TimelineEvent>()

    /** The open window's bounds (local clock) — the bracketing tests read. */
    val windowStartLocalMs: Long? get() = startLocalMs

    /** End of the silence window on the local clock (== [RunWindow.stopTimeMs] - skew). */
    val windowStopLocalMs: Long? get() = stopLocalMs

    /** The record window handedto the uploader, once [startRunWindow] ran. */
    var window: RunWindow? = null
        private set

    private var startLocalMs: Long? = null
    private var stopLocalMs: Long? = null

    /**
     * Set by [startRunWindow]: `null` when `sportStartTime` was absent or coherent with
     * the anchor, otherwise the log-only explanation of why itwas ignored.
     */
    var sportStartNote: String? = null
        private set

    /**
     * Records one HTTP leg at the current instant and letsan injected clock step forward
     * ([SessionClock.noteRequest]) so the NEXT recorded instant is strictly later.
     * Recordsmade while the silence window is open are also filed as violations — stage 3
     * maynot carry any running HTTP (README:44).
     */
    fun record(stage: SessionStage, name: String): TimelineEvent {
        val event = TimelineEvent(stage, name, clock.nowMs())
        recorded += event
        // Any non-SILENCE leg (i.e. HTTP) recorded while the window is open is a
        // violation — stage 3 may not carry any runningrequest (README:44). A SILENCE
        // entry is local work (synthesis, the gate), which happens inside by design.
        if (window != null && stopLocalMs == null && stage != SessionStage.SILENCE) {
            silenceViolations += event
        }
        clock.noteRequest()
        return event
    }

    /**
     * Stage 3 opening: anchors [RunWindow.startTimeMs] at "pre-flight just completed"
     * (+ [skewMs], the stage-1 `gmttime` offset) and returns the window. No HTTP may be
     * recorded until [awaitRunStop] closed it.
     *
     * The window start is read from the SAME clock every later instant comes from, so
     * `stopTime` and the local bracket cannot drift apart.
     */
    fun startRunWindow(
        durationSec: Int,
        skewMs: Long,
        sportStartTimeMs: Long? = null,
): RunWindow {
        require(window == null) { "a timeline runs one silence window per run" }
        require(durationSec> 0) { "durationSec must be positive, got $durationSec" }
        val nowLocal = clock.nowMs()
        val anchorServer = nowLocal + skewMs
        // Reconcile the server-issued run start time (five-point `sportStartTime`,
        // upstream policy/client.py:180) with the anchor: forward-only and
        // sanity-capped, so the record can open on the server's instant when that is a
        // few seconds ahead (the pipeline waits it out here - still zero HTTP) but can
        // never start BEFORE the pre-flight that issued its points (diagnosis fix 1:
        // issuance<= startTime), and an implausible value is ignored with a log-only
        // note.
        val issuedStart = sportStartTimeMs
            ?.takeIf { it in anchorServer..anchorServer + SPORT_START_MAX_AHEAD_MS }
        sportStartNote = when {
            sportStartTimeMs == null -> null
            issuedStart != null -> null // honored: the window opens on the server instant
            sportStartTimeMs > anchorServer ->
                "sync: five-point sportStartTime is " +
                    "${(sportStartTimeMs- anchorServer) / 1000}s after the run anchor - " +
                    "ignored (implausible), the pre-flight anchor wins"
            else ->
                "sync: five-point sportStartTime is " +
"${(anchorServer - sportStartTimeMs) / 1000}s before the run anchor - " +
                    "the pre-flight anchor wins (a record never backdates)"
        }
        // The official record stores `startTime` on a whole second (real rrid=1393052063:
        // 1797339904000) and every OBS artefact hangs off it (`flag = startTime - 2710`,
        // `segment` first start = startTime - 6000, `totalTime` = floor(gainTime - startTime)).
        // A sub-second anchor gets rounded by the server (12-17: 1797472836584 stored as
        // 1797472837000), which silently shifted all 155 `totalTime` values by one second.
        // Align forward to the next whole second so the stored instant equals ours and the
        // record still never backdates past the pre-flight that issued its points.
        val startServer = alignUpToWholeSecond(issuedStart ?: anchorServer)
        val startLocal = startServer - skewMs
        // A slightly-future server start is waited out HERE: pre-flight stays strictly
        // before the window and the first post-run request still lands at/after stop.
        if (startLocal > nowLocal) clock.sleep(startLocal - nowLocal)
        val runWindow = RunWindow(
            startTimeMs = startServer,
            stopTimeMs = startServer + durationSec * 1000L,
            durationSec = durationSec,
        )
        startLocalMs = startLocal
        window = runWindow
        recorded += TimelineEvent(SessionStage.SILENCE, RUN_START, startLocal)
        return runWindow
    }

    /**
     * Stage 3 closing: sleeps the REMAINING wall-clocktime so the local instant lands on
     * `startLocal + durationSec * 1000` exactly (work done inside the window — synthesis,
     * the validator gate — eats into the wait instead of extending it, keeping墙钟跨度 ≈
     * 记录跨度). Recording the stop bound afterwards lets tests bracket everyrequest.
     */
    fun awaitRunStop() {
        val runWindow = requireNotNull(window) { "startRunWindow must run before awaitRunStop" }
        require(stopLocalMs == null) { "awaitRunStop may only run once" }
        val stopLocal = requireNotNull(startLocalMs) + runWindow.durationSec * 1000L
        clock.sleep((stopLocal - clock.nowMs()).coerceAtLeast(0L))
        stopLocalMs = stopLocal
        recorded += TimelineEvent(SessionStage.SILENCE, RUN_STOP, clock.nowMs())
    }

    /** Stage names of the recordedevents — handy for assertions and the report diagram. */
    fun stageSequence(): List<SessionStage> = recorded.map { it.stage }

    companion object {
        const val RUN_START = "run-start"
        const val RUN_STOP = "run-stop"

        /**
         * Drift tolerance between the stage-1 and stage-4 `gmttime` samples
         * (`README:32` + `README:47`). Thetwo samples are `durationSec` apart, so a
         * healthy pair differs only by clock drift; a jumpabove this threshold means the
         * anchor should be re-checked on the next run. Log-only:it never moves
         * [RunWindow]'s arithmetic (see [RunWindow] KDoc).
         */
        const val SKEW_DRIFT_THRESHOLD_MS= 3_000L

        /**
         * How far ahead of the anchor a server-issued `sportStartTime` may sit and still
         * be honored (the pipeline waits the difference out with zero HTTP). Beyond it
         * the value is treated as implausible and ignored — a corruptedfuture instant
         * must never stall the silence window.
         */
        const val SPORT_START_MAX_AHEAD_MS = 60_000L

        /**
         * `null` when the two `gmttime` samples agree inside [SKEW_DRIFT_THRESHOLD_MS],
         * otherwise a log-only warning naming both offsets. Never throws — a calibration
         * oddity must not fail a run that is otherwise ready to submit.
         */
        fun skewDriftWarning(
            firstSkewMs: Long,
            secondSkewMs: Long,
            thresholdMs: Long = SKEW_DRIFT_THRESHOLD_MS,
        ): String? {
            val drift = abs(secondSkewMs - firstSkewMs)
            return if (drift > thresholdMs) {
                "sync: server clock skew moved ${drift} ms between the two gmttime samples " +
"($firstSkewMs -> $secondSkewMs ms) — check the anchor on the next run"
            } else {
                null
            }
        }
    }
}

/**
 * Ceil [ms] to the next whole second. The official App stores startTime on a whole second
 * (real rrid=1393052063: 1797339904000) and hangs every OBS anchor off it; a sub-second
 * anchor is rounded by the server, which shifts lag/	otalTime/segment boundaries
 * away from the stored record (12-17 submission: 1797472836584 stored as 1797472837000).
 * Rounding UP keeps issuance <= startTime (never backdates) and is idempotent for values
 * that are already whole seconds.
 */
private fun alignUpToWholeSecond(ms: Long): Long = ((ms + 999L) / 1000L) * 1000L
