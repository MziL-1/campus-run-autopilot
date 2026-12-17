package dev.campusrun.core.upload

import dev.campusrun.core.api.ApiClient
import dev.campusrun.core.config.ProtocolParams
import dev.campusrun.core.crypto.NetSecKit
import dev.campusrun.core.crypto.Signer
import dev.campusrun.core.policy.PolicyClient
import dev.campusrun.core.session.TimeSync
import dev.campusrun.core.session.Token
import dev.campusrun.core.track.TrackPoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Checkpoint-evidence chain end to end (retro-anomaly diagnosis, root cause 1):
 * the five-point issuance, the OBS object key + payload and the save/record body must
 * share ONE run uuid, and the OBS `fixed_point_json` must carry the REAL five-point
 * envelope instead of the empty `gzip("[]")` this port used to publish (so the server
 * could rebuild record details from an empty checkpoint container — `jsonFromObs: 1`).
 *
 * The run is driven offline through one MockWebServer that serves the production
 * sequence `PolicyClient.fetch` → `RunUploader.uploadTrack` → `Settlement.buildRequest`,
 * exactly like upstream `running/client.py:131 → 141 → 156 → 168 → 187 → 204`, where one
 * `run_uuid` is minted and reused at every stage.
 *
 * Fixtures: `policy/run_mode_policy.json`, `policy/geo_fence.json` and the PII-dummied
 * `policy/five_point.json` (real `pointsResModels` shape).
 */
class CheckpointEvidenceTest {

    private lateinit var server: MockWebServer
    private lateinit var params: ProtocolParams
    private val paths = mutableListOf<String>()
    private val requestBodies = mutableMapOf<String, String>()
    /** The signed OBS PUT body, captured by [dispatcher]. */
    private var obsPutBody: String? = null

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        paths.clear()
        requestBodies.clear()
        params = ProtocolParams(
            aesKey = "0123456789abcdef".toByteArray(),
            kdfSalt = "user12345:".repeat(4).toByteArray(),
            rsaPublicKey = REQUEST_RSA_PUBLIC_KEY,
            endpointBase = server.url("/").toString().trimEnd('/'),
            signSalt = "2slhe02lsfiwowlcixisla_sls-_slaor",
            versionTag = 1,
        )
        server.dispatcher = dispatcher()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `one run uuid threads issuance, OBS and settlement while fixed_point_json carries the real envelope`() {
        val api = ApiClient(params = params)

        // 1. Policy read — mints the run uuid and issues the five points with it.
        val policy = PolicyClient(api).fetch(TOKEN, mode = 1)
        assertTrue(policy.runUuid.isNotBlank(), "fetch must mint the run-scoped uuid")

        // The five-point request carries THAT uuid (policy/client.py:117), not a random.
        val issuance = decryptPostBody(requestBodies.getValue(FIVE_POINT_PATH))
        assertEquals(policy.runUuid, issuance.getValue("uuid").jsonPrimitive.content)
        assertEquals(5, policy.issuedPoints.size,"raw entries must be preserved for the envelope")

        // 2. OBS push — same uuid in the object key and the payload, real fixed_point_json.
        val track = List(61) { i -> TrackPoint(34.7546, 113.6208 + i * 0.00002, i, 0.5, 160.0) }
        val handle = RunUploader(api, NetSecKit, Signer, TimeSync(api)).uploadTrack(TOKEN, track, policy)

        assertEquals(policy.runUuid, handle.uuid, "the upload must reuse the issuance uuid")
        val credential = decryptPostBody(requestBodies.getValue(OBS_CREDENTIAL_PATH))
        val objectKey = credential.getValue("objectKey").jsonPrimitive.content
        assertTrue(objectKey.contains(policy.runUuid), "objectKey must embed the run uuid: $objectKey")

        // The whole run in upstream order (client.py: policy -> fence -> five-point ->
        // clock -> OBS credential -> PUT), then the PUT body itself.
        assertEquals(
listOf(
                "/api/v70103/runModePolicy",
                "/api/v1/getGeoFenceForRun",
                FIVE_POINT_PATH,
                "/api/v3/getserver/gmttime",
                OBS_CREDENTIAL_PATH,
                "/obs/store",
            ),
            paths,
        )
        val payload = Json.parseToJsonElement(
            requireNotNull(obsPutBody) { "the OBS PUT never arrived:$paths" },
        ).jsonObject
        assertEquals(policy.runUuid, gunzip(payload, "uuid"), "OBS payload uuid == issuance uuid")

        val fixedPointJson = gunzip(payload, "fixed_point_json")
assertTrue(
            fixedPointJson.length > 2,
            "fixed_point_json must not be an empty container: $fixedPointJson",
        )
        assertEquals(
            Settlement.fivePointJson(policy, runFlagMs(handle.startTimeMs)),
            fixedPointJson,
            "one envelope, two consumers",
        )

        // The envelope itself: server identity preserved, geoFencesJson appended,
        // official flag / 1-based id / 0-based position.
        val envelope = Json.parseToJsonElement(fixedPointJson).jsonObject
        assertEquals("[]", envelope.getValue("geoFencesJson").jsonPrimitive.content)
        val inner = Json.parseToJsonElement(envelope.getValue("fivePointJson").jsonPrimitive.content).jsonArray
        assertEquals(
            listOf("点位一", "点位二", "点位三","点位四", "点位五"),
            inner.map { it.jsonObject.getValue("pointName").jsonPrimitive.content },
        )
        assertEquals(
            listOf(0, 1, 2, 3, 4),
            inner.map { it.jsonObject.getValue("position").jsonPrimitive.content.toInt() },
        )
        assertEquals(
            listOf(1, 2, 3, 4, 5),
            inner.map { it.jsonObject.getValue("id").jsonPrimitive.content.toInt() },
        )
        val flag = runFlagMs(handle.startTimeMs)
        assertTrue(
            inner.all { it.jsonObject.getValue("flag").jsonPrimitive.content.toLong() == flag },
            "every fixed point carries the run flag",
        )
        assertEquals(
            listOf(1, 1, 1, 0, 0),
            inner.map { it.jsonObject.getValue("isFixed").jsonPrimitive.content.toInt() },
        )

        // 3. Settlement — the SAME uuid and the SAME envelope the OBS payload carries.
        val body = Json.parseToJsonElement(
            String(Settlement.buildRequest(policy, track, handle, params), Charsets.UTF_8),
        ).jsonObject
        assertEquals(policy.runUuid, body.getValue("uuid").jsonPrimitive.content, "settlement uuid == issuance uuid")
        assertEquals(
            fixedPointJson,
            body.getValue("fivePointJson").jsonPrimitive.content,
            "save/record fivePointJson and OBS fixed_point_json must be byte-identical",
        )
    }

    // --- offline protocol plumbing (one MockWebServer for the whole sequence) ---

    private fun dispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            paths += request.path ?: ""
            if (request.path!!.startsWith("/obs/store")) {
                obsPutBody = request.body.readByteArray().decodeToString()
            }
            if (request.bodySize > 0){
                requestBodies[request.path!!] = request.body.readByteArray().decodeToString()
            }
            val body = when {
                request.path!!.startsWith("/api/v3/getserver/gmttime") ->
                    """{"error":10000,"data":$SERVER_MS}"""
                request.path!!.startsWith("/api/v70103/runModePolicy") ->
"""{"error":10000,"message":"成功","data":${fixture("run_mode_policy.json")}}"""
                request.path!!.startsWith("/api/v1/getGeoFenceForRun") -> fixture("geo_fence.json")
                request.path!!.startsWith(FIVE_POINT_PATH) -> fixture("five_point.json")
                request.path!!.startsWith(OBS_CREDENTIAL_PATH) ->
                    """{"error":10000,"data":{"signedUrl":"${server.url("/obs/store")}",""" +
                        """"actualSignedRequestHeaders":{"Content-Type":"text/plain",""" +
                        """"X-OBS-Signature":"sig-abc"}}}"""
                request.path!!.startsWith("/obs/store") ->
                    return MockResponse().setResponseCode(200)
                else ->
                    return MockResponse().setResponseCode(404).setBody("""{"error":-1,"message":"no route"}""")
            }
                        return MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body)
        }
    }

    private fun gunzip(payload: JsonObject, key: String): String =
        GZIPInputStream(
            ByteArrayInputStream(Base64.getDecoder().decode(payload.getValue(key).jsonPrimitive.content)),
        ).use { it.readBytes().decodeToString() }

    /** Reassemble `k || d` (Task 3 envelope) and return the decrypted POST bodyobject. */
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

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream("policy/$name")) {
            "missing policy/$name fixture"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private companion object {
        /** Dummy session — no credential material (fixtures rule). */
        val TOKEN = Token("session-value", "90001", "55001", null)

        const val FIVE_POINT_PATH = "/api/v560/get/1/distance/2000"
        const val OBS_CREDENTIAL_PATH = "/api/obs/temporary/url"
        const val SERVER_MS = 1_750_123_456_789L

        // Upstream core/crypto.py REQ_RSA_PKCS1_B64 (public request key, 1024-bit).
        const val REQUEST_RSA_PUBLIC_KEY =
"MIGJAoGBALmmqVPOwY1mTVHGEfg7jHck1MNXsVtUfrqY99bm/W2cjLi3LvG/wMYw" +
                "bhmf9O+y3CUlZ5g4AMd2Ly4XbWUloG/O8+1USGJ8ddmrzbl8j2EZi0OhpVCYI381" +
                "+zZ0qa3z1cOuG2XdJnE7pO6Y4JNC37miqMXYmjejVi2QDIbONomfAgMBAAE="
    }
}
