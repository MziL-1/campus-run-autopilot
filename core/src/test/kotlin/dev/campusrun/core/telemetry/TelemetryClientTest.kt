package dev.campusrun.core.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Telemetry payload shapes against loopback MockWebServer (retro-anomaly diagnosis§1
 * row 14 / §4 fix 4): the cold-start PV and the page-exposure PV must match upstream
 * `telemetry/client.py` byte-for-field, claimthe SAME version/device identity as our
 * signed requests, and NEVER throw — a telemetry failure must not fail a run
 * (UpdateChecker's fail-silent pattern).
 *
 * Freeze: everything here is loopback; no live telemetry host is ever contacted.
 */
class TelemetryClientTest {

    private lateinit var server: MockWebServer
    private val logs = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `startup pv posts the upstream body with our claimed version and device`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"error":10000}"""))
        val ok = client().sendStartupPv(uid = "12345678", unid = "90001")

        assertTrue(ok, "a 2xx answer is success; log: $logs")
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v76/startup/pv", request.path)
        assertEquals("okhttp/4.12.0", request.getHeader("User-Agent"))
        assertTrue(
            request.getHeader("Content-Type")!!.startsWith("application/json"),
            "plain JSON body, no NetSec envelope: ${request.getHeader("Content-Type")}",
        )

        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("12345678", body.getValue("uid").jsonPrimitive.content, "uid is numeric")
        assertEquals("90001", body.getValue("unid").jsonPrimitive.content)
        // Identity consistency: the SAME values every other request claims
        // (cliMain deviceHeaders / MainActivity deviceHeaders).
        assertEquals("7.3.92", body.getValue("appVersion").jsonPrimitive.content)
        assertEquals(DEVICE_ID, body.getValue("deviceId").jsonPrimitive.content)
        // Upstream field set, verbatim.
        assertEquals(2023, body.getValue("caid").jsonPrimitive.content.toInt())
        assertEquals(0, body.getValue("osType").jsonPrimitive.content.toInt())
        assertEquals(0, body.getValue("gender").jsonPrimitive.content.toInt())
        assertEquals(
            setOf("uid", "unid", "appVersion", "gender", "caid","osType", "deviceId"),
            body.keys,
            "upstream send_startup_pv carries exactly these fields",
        )
    }

    @Test
    fun `page exposure posts one module 10018 event per item`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"error":10000}"""))
        val ok = client().sendPageExposure(unid = "90001")

        assertTrue(ok, "a 2xx answer is success; log: $logs")
        val request =server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v76/datacollection/pv", request.path)

        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        assertEquals("90001", body.getValue("unid").jsonPrimitive.content)
        // Upstream sends these three identityfields blank (telemetry/client.py).
        assertEquals("", body.getValue("androidId").jsonPrimitive.content)
        assertEquals("", body.getValue("androidMac").jsonPrimitive.content)
        assertEquals("", body.getValue("sn").jsonPrimitive.content)
        assertEquals(setOf("androidId", "androidMac", "data", "sn", "unid"), body.keys)

        val events = body.getValue("data").jsonArray
        val items = events.map { it.jsonObject.getValue("itemId").jsonPrimitive.content }
        assertEquals(TelemetryClient.DEFAULT_EXPOSURE_ITEMS, items, "upstream default items")
        events.forEach { event->
            val entry = event.jsonObject
            assertEquals(
                TelemetryClient.EXPOSURE_MODULE,
                entry.getValue("module").jsonPrimitive.content.toInt(),
            )
            assertEquals(
                NOW_MS,
                entry.getValue("createTime").jsonPrimitive.content.toLong(),
                "createTime is sampled per send, like upstream int(time.time()*1000)",
            )
            assertEquals(setOf("createTime", "itemId", "module"), entry.keys)
        }
    }

    @Test
    fun `a business error answer still counts as delivered`() {
        // Upstream neverparses the PV answer — only the HTTP status matters.
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"error":-10000}"""))

        assertTrue(client().sendStartupPv(uid = "1", unid ="2"), "no business parsing upstream")
    }

    @Test
    fun `an http failure is logged and swallowed, never thrown`() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))

        assertFalse(client().sendStartupPv(uid = "1", unid = "2"), "5xx is not success")
        assertTrue(logs.any { it.contains("HTTP 500") }, "logged, not thrown: $logs")
        assertTrue(logs.any { it.contains("never fails") }, "the contract must be stated: $logs")
    }

    @Test
    fun `an unreachable host is logged and swallowed, never thrown`() {
        server.shutdown() // nothing listening onthe loopback port any more

        assertFalse(client().sendPageExposure(unid = "1"), "a dead host is not success")
        assertTrue(logs.any { it.contains("unreachable") }, "logged, not thrown: $logs")
    }

    private fun client() = TelemetryClient(
        baseUrl = server.url("/").toString().trimEnd('/'),
        deviceId = DEVICE_ID,
        client = OkHttpClient(),
        nowMs = { NOW_MS },
        log = { message-> logs += message },
    )

    private companion object {
        /** The same stable id our`DeviceId` header carries (identity consistency). */
        const val DEVICE_ID = "0123456789abcdef0123456789abcdef"

        const val NOW_MS = 1_760_000_000_123L
    }
}
