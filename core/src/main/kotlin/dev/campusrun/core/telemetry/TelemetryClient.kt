package dev.campusrun.core.telemetry

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Behaviour-telemetry client for the datapoint host (retro-anomaly diagnosis §1 row 14 /
 * §4 fix 4): the official client reports cold-start and page-exposure PVsthat our runs
 * never used to send, so an account whose request log is only ever
 * rules → submissionreads as a bot (C4 「行为画像缺失」).
 *
 * ### Whatis ported (and from where)
 *
 * | leg | upstream | DEX7.4.0 evidence |
 * |---|---|---|
 * | [sendStartupPv] | `telemetry/client.py send_startup_pv` → `telemetry/config.py URL_STARTUP_PV` | `datapoint.gxapp.iydsj.com/api/v76/startup/pv` |
 * | [sendPageExposure] | `telemetry/client.py send_page_exposure` → `URL_DATA_COLLECTION_PV` | `…/api/v76/datacollection/pv` |
 *
 * ### Wire shape
 *
 * Upstream posts **plain JSON** with `Accept/Content-Type/User-Agent: okhttp/4.12.0` —
 * no NetSec envelope, no `tokenSign` — so this client is deliberately NOT routed through
 * [dev.campusrun.core.api.ApiClient] (whose whole job is the envelope). `baseUrl` is
 * injectable so tests point at loopback `MockWebServer` (hard freeze: no live telemetry
 * ever leaves a test).
 *
 * ### Identity consistency
 *
 * `appVersion` and `deviceId` are the SAME values every other request claims:
 * `appVersion ="7.3.92"` (the `appVersion` header `cli/Main.kt deviceHeaders` /
 * `MainActivity.deviceHeaders` send) and `deviceId`= the [dev.campusrun.core.identity.DeviceIdentity]
 * stable id behind the `DeviceId` header — a telemetry PV claiming a different versionor
 * device would contradict the signed requests around it.
 *
 * ### Failure contract
 *
 * **Fail-silent,always** (UpdateChecker's mirror-failure pattern): a transport error, a
 * non-2xx answeror an unwritable body logs through [log] and returns `false`; nothing
 * here ever throws,because a telemetry leg must not be able to fail a run.
 */
class TelemetryClient(
    private val baseUrl: String = HOST_DATAPOINT,
    private val deviceId: String,
    private val appVersion: String = DEFAULT_APP_VERSION,
    private val client: OkHttpClient = OkHttpClient(),
    private val nowMs: () -> Long= System::currentTimeMillis,
    private val log: (String) -> Unit = { message -> System.err.println(message) },
) {

    /**
     * README:33 `POST /api/v76/startup/pv` — the cold-start feature report
     * (`caid: 2023`, `appVersion`, `deviceId`). Returns `true` on a 2xx answer.
     */
    fun sendStartupPv(uid: String?, unid: String?): Boolean = post(
        STARTUP_PV_PATH,
        startupPvBody(
            uid = uid?.toLongOrNull() ?: 0L,
            unid = unid?.toLongOrNull() ?: 0L,
            appVersion = appVersion,
            deviceId = deviceId,
        ),
        leg = "startup/pv",
    )

    /**
     * README:41 / upstream `send_page_exposure` — page-exposure PVs
     * (`My_page_exposure` + the sports-page banner upstream sends by default).
     * `createTime` is sampled per send, exactly like upstream's `int(time.time()*1000)`.
     */
    fun sendPageExposure(unid: String?, items: List<String> = DEFAULT_EXPOSURE_ITEMS): Boolean = post(
        DATA_COLLECTION_PV_PATH,
        pageExposureBody(
            unid = unid?.toLongOrNull() ?: 0L,
            items = items,
            nowMs = nowMs(),
        ),
        leg = "datacollection/pv",
    )

    /** One plain-JSON POST; never throws (see the failurecontract in the KDoc). */
    private fun post(path: String, body: JsonObject, leg: String): Boolean = try {
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", OKHTTP_USER_AGENT)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                true
            } else {
                log("telemetry: $leg answered HTTP ${response.code} — ignored (never fails arun)")
                false
            }
        }
    } catch (e: Exception) {
        // DNS/connect/timeout/malformed base URL — same fail-silent rule as UpdateChecker.
        log("telemetry: $leg unreachable: $e — ignored (never fails a run)")
        false
    }

    companion object {
        /** Upstream `core/config.py HOST_DATAPOINT` — the DEX-observed PV host. */
        const val HOST_DATAPOINT = "https://datapoint.gxapp.iydsj.com"

        /** The version every other request of ours claims (deviceHeaders `appVersion`). */
        const val DEFAULT_APP_VERSION = "7.3.92"

        const val STARTUP_PV_PATH ="/api/v76/startup/pv"
        const val DATA_COLLECTION_PV_PATH = "/api/v76/datacollection/pv"

        /** Upstream `telemetry/client.py` `_post_json` User-Agent. */
        const val OKHTTP_USER_AGENT = "okhttp/4.12.0"

        /** Upstream `send_startup_pv` default item list (`telemetry/client.py`). */
        val DEFAULT_EXPOSURE_ITEMS = listOf(
            "My_page_exposure",
            "Exposure_of_sports_page_banner/2064",
        )

        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        /**
         * Upstream `send_startup_pv` body, verbatim field set: `uid`, `unid`,
         * `appVersion`, `gender`, `caid: 2023`, `osType: 0`, `deviceId`.
         */
        fun startupPvBody(
            uid: Long,
            unid: Long,
            appVersion: String,
            deviceId: String,
            gender: Int = 0,
        ): JsonObject = buildJsonObject {
            put("uid", uid)
            put("unid", unid)
            put("appVersion", appVersion)
            put("gender", gender)
            put("caid", CAID)
            put("osType", OS_TYPE_ANDROID)
            put("deviceId", deviceId)
        }

        /**
         * Upstream`send_page_exposure` body: `androidId`/`androidMac`/`sn` empty strings
         * (upstream sends them blank), one `{createTime, itemId, module}` entry per item
         * with upstream's `module = 10018`.
         */
        fun pageExposureBody(unid: Long, items: List<String>, nowMs: Long): JsonObject = buildJsonObject {
            put("androidId","")
            put("androidMac", "")
            put("data", exposureEvents(items, nowMs))
            put("sn", "")
            put("unid", unid)
        }

        /** Upstream event entries: `[{createTime, itemId, module: 10018}, …]`. */
        fun exposureEvents(items: List<String>, nowMs: Long): JsonArray = buildJsonArray {
            items.forEach { item ->
                add(
                    buildJsonObject {
                        put("createTime", nowMs)
                        put("itemId", item)
                        put("module", EXPOSURE_MODULE)
                    },
                )
            }
        }

        /** Upstream `caid: 2023` / `osType: 0` / `module: 10018` constants. */
        const val CAID =2023
        const val OS_TYPE_ANDROID = 0
        const val EXPOSURE_MODULE = 10018
    }
}
