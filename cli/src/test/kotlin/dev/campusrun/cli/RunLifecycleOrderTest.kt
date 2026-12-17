package dev.campusrun.cli

import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.crypto.NetSecKit
import dev.campusrun.core.session.FakeSessionClock
import dev.campusrun.core.session.SessionStage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * The 5-stage lifecycle end to end overloopback MockWebServer + a fake clock
 * (upstream `协议/7.3.92/README.md:27-54`; retro-anomaly diagnosis §1 row 13: every
 *requestused to compress into ~4 s at `stopTime`, which upstream `README:44`
 * 「静默期不发请求、不可瞬间结算」 forbids).
 *
 * Twoindependent logs are asserted:
 *
 * 1. **the server's own request log** (dispatcher, stamped with the SAME fake clock) —
 *    ground truth that no request is in flight duringthe silence window, that the
 *    session starts with `gmttime` and that the wall-clock span covers the run;
 * 2. **the pipeline's [dev.campusrun.core.session.SessionTimeline]** — stage ordering,
 *    bracketing, the exact `stop - start== durationSec * 1000` identity the settlement
 *    signature requires, and the decrypted `save/record` body'sown startTime/stopTime.
 *
 * Freeze:100 % loopback — no login, no live telemetry, no submission.
 */
class RunLifecycleOrderTest {

    private lateinit var server: MockWebServer
    private lateinit var telemetry: MockWebServer
    private lateinit var clock: FakeSessionClock
    private lateinit var params: ProtocolParams

    /** Every request both servers saw, in arrival order, stamped with the fake clock. */
    private val requests = mutableListOf<Pair<String, Long>>()

    @BeforeEach
    fun setUp() {
        clock = FakeSessionClock()
        requests.clear()
        server = MockWebServer().also { it.dispatcher = gatewayDispatcher() }
        telemetry = MockWebServer().also { it.dispatcher = telemetryDispatcher() }
        server.start()
        telemetry.start()
        params = ProtocolParams(
            aesKey = "0123456789abcdef".toByteArray(),
            kdfSalt = "user12345:".repeat(4).toByteArray(),
            rsaPublicKey = REQUEST_RSA_PUBLIC_KEY,
            endpointBase = server.url("/").toString().trimEnd('/'),
            signSalt = "2slhe02lsfiwowlcixisla_sls-_slaor",
            versionTag = 1,
        )
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
        telemetry.shutdown()
    }

    @Test
    fun `the run follows the five stages with a silent window and an exact record span`() {
        val outcome = executeRun(
            token = TOKEN,
            distanceM = 2030,
            durationSec = DURATION_SEC,
            seed = 42L,
            runsToday = 0,
            log = {},
            clock = clock,
            params = params,
            telemetryBaseUrl = telemetry.url("/").toString().trimEnd('/'),
            deviceHeaders = DEVICE_HEADERS,
            roadNetworkLoader = { null },
        )

        assertTrue(outcome.uploaded, "the lifecycle must still submit: ${outcome.violations}")
        assertNotNull(outcome.record, "the read-back must return the record")
        assertEquals(emptyList<String>(), outcome.violations)

        val timeline = outcome.timeline
                val window = timeline.window ?: error("the pipeline must open a silence window")
        val startLocal = requireNotNull(timeline.windowStartLocalMs)
        val stopLocal = requireNotNull(timeline.windowStopLocalMs)

        // ── Exactness: the settlement identity, and the wait the clockwas asked for ──
        assertEquals(
            DURATION_SEC * 1000L,
            window.stopTimeMs - window.startTimeMs,
"stop - start must equal durationSec * 1000 (Settlement.require)",
        )
        assertTrue(
clock.sleeps.contains(DURATION_SEC * 1000L),
            "the silence window must be slept for its full duration: ${clock.sleeps}",
        )
        assertTrue(clock.sleeps.contains(1_500L), "the post-settle wait stays: ${clock.sleeps}")

        // ── Ground truth: the SERVER's request log, stamped withthe same clock ──
        val inside = requests.filter { (_, at) -> at in (startLocal + 1) until stopLocal }
        assertTrue(inside.isEmpty(), "zero requests inside the silence window: $inside")

        val firstRequestAt = requests.minOf { it.second }
        val lastRequestAt = requests.maxOf { it.second }
        assertTrue(
            firstRequestAt < startLocal,
            "the session must START before the window: first=$firstRequestAt start=$startLocal",
        )
        assertTrue(
            lastRequestAt >= stopLocal,
            "the session must finish after the window: last=$lastRequestAt stop=$stopLocal",
        )
        assertTrue(
            lastRequestAt - firstRequestAt >= DURATION_SEC * 1000L,
"wall-clock span must cover the record span (row 13): " +
                "${lastRequestAt - firstRequestAt} ms< ${DURATION_SEC * 1000L} ms",
        )

        // Exactly two clock calibrations: stage 1 and stage 4 (README:32 + :47).
        val gmttimes = requests.filter { it.first.startsWith(GMT_TIME) }
        assertEquals(2, gmttimes.size, "one gmttime per calibration: $gmttimes")
        assertTrue(
            gmttimes[0].second < startLocal && gmttimes[1].second>= stopLocal,
            "calibration #1 before the window, #2 after it: $gmttimes",
        )

        // ── Stage order on the server's log: the declared sequence,in order ──
        assertEquals(EXPECTED_SEQUENCE, requests.map { it.first }, "lifecycle request order")

        // ── The pipeline's own timeline brackets every leg ──
        assertTrue(timeline.silenceViolations.isEmpty(), "violations: ${timeline.silenceViolations}")
        val preFlight = timeline.events.filter {
            it.stage == SessionStage.COLD_START || it.stage == SessionStage.PRE_FLIGHT
        }
        val postRun = timeline.events.filter {
            it.stage == SessionStage.POST_RUN || it.stage == SessionStage.POST_RUN_REFRESH
        }
        assertTrue(preFlight.all { it.timeMs < startLocal }, "pre-flight legs: $preFlight")
        assertTrue(postRun.all { it.timeMs >= stopLocal }, "post-run legs: $postRun")
        assertEquals(
            listOf(
                SessionStage.COLD_START,
                SessionStage.PRE_FLIGHT,
                SessionStage.SILENCE,
                SessionStage.POST_RUN,
                SessionStage.POST_RUN_REFRESH,
            ),
            timeline.stageSequence().distinct(),
            "the five stages appear in lifecycle order",
        )
    }

    @Test
    fun `the settlement body carries the silence window's bounds`() {
        val outcome = executeRun(
            token = TOKEN,
            distanceM = 2030,
            durationSec = DURATION_SEC,
            seed = 7L,
            runsToday = 0,
            clock = clock,
            params = params,
            telemetryBaseUrl = telemetry.url("/").toString().trimEnd('/'),
deviceHeaders = DEVICE_HEADERS,
roadNetworkLoader = { null },
        )

        val window = outcome.timeline.window ?: error("the pipelinemust open a silence window")
        val body = decryptPostBody(settlementBody!!)
        assertEquals(
            window.startTimeMs.toString(),
            body.getValue("startTime").jsonPrimitive.content,
"the record opens where the silence window opened (no more submit-duration backfill)",
        )
        assertEquals(
            window.stopTimeMs.toString(),
            body.getValue("stopTime").jsonPrimitive.content,
        )
        assertEquals(
            DURATION_SEC,
            body.getValue("totalTime").jsonPrimitive.content.toInt(),
            "totalTime is the slept duration",
        )
        assertEquals(
            DURATION_SEC * 1000L,
            body.getValue("stopTime").jsonPrimitive.content.toLong() -
                body.getValue("startTime").jsonPrimitive.content.toLong(),
            "the exact identity the signature covers",
        )
    }

    // ── offline plumbing──────────────────────────────────────────────────────────

    private var settlementBody: String? = null

    /** Serves the gateway sequenceand stamps every arrival with the shared fake clock. */
    private fun gatewayDispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path ?: ""
            requests += path.substringBefore('?') to clock.nowMs()
            if (request.method == "POST" &&request.path!!.startsWith(SAVE_RECORD)) {
                settlementBody = request.body.readByteArray().decodeToString()
            }
            val body = when {
                path.startsWith(GMT_TIME) ->
                    """{"error":10000,"data":${clock.nowMs()}}"""
                path.startsWith(USER_INFO) ->
                    """{"error":10000,"data":{"nickname":"tester","campusName":"测试大学"}}"""
                path.startsWith(HOME_PAGE) -> """{"error":10000,"data":{}}"""
                path.startsWith(SEMESTER_INFO) ->"""{"error":10000,"data":{"sid":9497}}"""
                path.startsWith(SEMESTER_SUMMARY) -> """{"error":10000,"data":{"semesterDis":4039}}"""
                path.startsWith(RUN_POLICY) ->
"""{"error":10000,"message":"成功","data":${RULE_BODY}}"""
                path.startsWith(GEO_FENCE) ->
                    """{"error":10000,"message":"成功","data":{"geoFences":null}}"""
                path.startsWith(FIVE_POINT) -> fivePointResponse()
                path.startsWith(RECORDS) -> historyResponse()
                path.startsWith(OBS_CREDENTIAL) ->
                    """{"error":10000,"data":{"signedUrl":"${server.url("/obs/store")}",""" +
                        """"actualSignedRequestHeaders":{"Content-Type":"text/plain"}}}"""
                path.startsWith("/obs/store") ->return MockResponse().setResponseCode(200)
                path.startsWith(SAVE_RECORD) -> """{"error":10000,"data":{"rrid":"1370000001"}}"""
                path.startsWith(RUN_DETAIL_CONFIG) -> """{"error":10000,"data":{}}"""
                path.startsWith(CREDIT_POPUP) -> """{"error":10000,"data":{}}"""
                else -> return MockResponse().setResponseCode(404)
                    .setBody("""{"error":-1,"message":"no route: $path"}""")
            }
            return MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body)
        }
    }

    private fun telemetryDispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            requests += "telemetry:${request.path}" to clock.nowMs()
            return MockResponse().setResponseCode(200).setBody("""{"error":10000}""")
        }
    }

    /** The five-point answer: 5 issued points + a `sportStartTime` 5 s in the past. */
    private fun fivePointResponse(): String {
        val points = (0 until 5).joinToString(",") { index ->
            val lat = 34.7546 + index * 0.00035
            val lng = 113.6208 + (index % 2) * 0.0004
            val fixed = if (index <3) 1 else 0
            """{"id":${70201 + index},"pointName":"点位${index + 1}","lat":$lat,"lng":$lng,""" +
                """"isFixed":$fixed,"position":${index + 1},"flag":0,"state":0,""" +
                """"glat":$lat,"glon":$lng}"""
        }
        // Deliberately in the PAST (issuance precedes the anchor): the timeline must keep
        // the pre-flight anchor and only explain the difference (log-only note).
        return """{"error":10000,"message":"成功","data":{"pointsResModels":[$points],"""+
            """"sportStartTime":${clock.nowMs() - 5_000}}}"""
    }

    /** Yesterday's row, so the cross-session 每日 ≤1 gate lets today's run through. */
    private fun historyResponse(): String =
        """{"error":10000,"data":[{"rrid":1367719089,"totalDis":2009,"totalTime":750,""" +
""""complete":true,"isValid":true,"status":0,"startTime":${clock.nowMs() - 86_400_000}}]}"""

    /** Reassemble `k || d` and return the decrypted POST body object. */
    private fun decryptPostBody(wireText: String): JsonObject {
        val wire = Json.parseToJsonElement(wireText).jsonObject
        val envelope =
            Base64.getDecoder().decode(wire.getValue("k").jsonPrimitive.content) +
                Base64.getDecoder().decode(wire.getValue("d").jsonPrimitive.content)
        val inner = Json.parseToJsonElement(NetSecKit.decrypt(envelope, params).decodeToString()).jsonObject
        return Json.parseToJsonElement(
            String(Base64.getDecoder().decode(inner.getValue("data").jsonPrimitive.content), Charsets.UTF_8),
        ).jsonObject
    }

    private companion object {
        /** Dummy session — no credential material (fixtures rule). */
        val TOKEN = dev.campusrun.core.session.Token("unit-test-token", "12345678", "90001", null)

        const val DURATION_SEC = 760

        /** Stable identity headers, same claims as production (no home-dir writes). */
        val DEVICE_HEADERS = mapOf(
            "Accept" to "application/json",
            "Content-Type" to "application/json",
            "appVersion" to "7.3.92",
            "DeviceId" to "0123456789abcdef0123456789abcdef",
            "User-Agent" to "okhttp/4.12.0",
        )

        /** Rule body WITHOUT `validTime` (window 0-0): the 时段外 gate cannot flake. */
        const val RULE_BODY =
            """{"policy":1,"runRuleModel":{"speedTop":3.0,"speedBottom":10.0,"dayGoal":2000,""" +
                """"minDistance":2000,"weekCountGoal":0,"validTime":null}}"""

        const val GMT_TIME = "/api/v3/getserver/gmttime"
        const val USER_INFO ="/api/v70390/user/info"
        const val HOME_PAGE = "/api/v77/home/page"
        const val SEMESTER_INFO = "/api/v41/running/getPersonalSemesterInfo"
        const val SEMESTER_SUMMARY = "/api/v55/runnings/recordssummary/semester"
        const val RUN_POLICY = "/api/v70103/runModePolicy"
        const val GEO_FENCE ="/api/v1/getGeoFenceForRun"
        const val FIVE_POINT = "/api/v560/get/1/distance/2000"
        const val RECORDS = "/api/v70230/runnings/records"
        const val OBS_CREDENTIAL = "/api/obs/temporary/url"
        const val SAVE_RECORD = "/api/v70260/runnings/save/record"
        const val RUN_DETAIL_CONFIG ="/api/v70340/activity/rundetail/config"
        const val CREDIT_POPUP = "/api/creditscore/v70390/popup"

        /** The declared lifecycle order (README:31-54) as one exact server-side log. */
        val EXPECTED_SEQUENCE = listOf(
            GMT_TIME, // stage 1: cold start
            "telemetry:/api/v76/startup/pv",
            USER_INFO,
            HOME_PAGE, // stage 2: pre-flight
            SEMESTER_INFO,
            SEMESTER_SUMMARY,
            "telemetry:/api/v76/datacollection/pv",
            RUN_POLICY,
            GEO_FENCE,
            FIVE_POINT,
            RECORDS, // daily gate
            GMT_TIME, // stage 4: second calibration, after the silence window
            OBS_CREDENTIAL,
            "/obs/store",
            SAVE_RECORD,
            RECORDS, // read-back
            HOME_PAGE, // stage 5: post-run refresh
            RUN_DETAIL_CONFIG,
            CREDIT_POPUP,
            "telemetry:/api/v76/datacollection/pv",
        )

        // Upstream core/crypto.py REQ_RSA_PKCS1_B64 (public by construction).
        const val REQUEST_RSA_PUBLIC_KEY =
            "MIGJAoGBALmmqVPOwY1mTVHGEfg7jHck1MNXsVtUfrqY99bm/W2cjLi3LvG/wMYw" +
                "bhmf9O+y3CUlZ5g4AMd2Ly4XbWUloG/O8+1USGJ8ddmrzbl8j2EZi0OhpVCYI381" +
                "+zZ0qa3z1cOuG2XdJnE7pO6Y4JNC37miqMXYmjejVi2QDIbONomfAgMBAAE="
    }
}
