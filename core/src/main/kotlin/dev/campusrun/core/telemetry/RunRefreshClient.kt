package dev.campusrun.core.telemetry

import dev.campusrun.core.api.ApiClient
import dev.campusrun.core.session.Token
import kotlinx.serialization.json.buildJsonObject

/**
 * Stage5 of the lifecycle (upstream `协议/7.3.92/README.md:53-54` 「跑后数据回刷」): after
 * the settlement the real client re-fetches the home dashboard, the run-detailconfig
 * and the credit-score popup, closing the behavioural loop instead of going silent the
 * moment the record lands (`running/client.py:220-223`:
 * `get_rundetail_config(...)` → `telemetry.send_page_exposure(...)`, and upstream
 * `profile/client.py get_home_page` for the dashboard).
 *
 * All three legs travel through the shared [ApiClient] (NetSec envelope + `tokenSign`,
 * the same wire layeras every other gateway call) and are **fail-silent**: a business
 * error, an HTTP failureor a shape change is logged through [log] and skipped, because
 * a post-run refresh must never fail a run that already settled (UpdateChecker's
 * fail-silent pattern). The exposure PV itself is
 * [TelemetryClient.sendPageExposure]'s job — the shells call it rightafter [refresh].
 */
class RunRefreshClient(
    private val api: ApiClient,
    private val log: (String) -> Unit ={ message -> System.err.println(message) },
) {

    /**
     * README:53-54 in one best-effort leg: `home/page` (dashboard) → `rundetail/config`
     * → credit popup, in upstream's post-settlement order.
     */
    fun refresh(token: Token) {
        // The token is the request identity (same contract as PolicyClient/HistoryClient).
        api.setCredentials(token.uid, token.value)
homePage()
        safe("rundetail/config") { api.get(RUN_DETAIL_CONFIG_PATH) }
        safe("credit popup") { api.get(CREDIT_POPUP_PATH) }
    }

    /**
     * README:37 —the home dashboard load, shared by stage 2 (pre-flight: an official
     * session opens the dashboard before it reads the rules) and stage 5.
     */
    fun homePage() {
        safe("home/page") { api.post(HOME_PAGE_PATH, buildJsonObject {}) }
    }

/** Never throws: a refresh leg failing must not propagate into the run pipeline. */
    private fun safe(leg: String, call: () -> Unit) {
        try {
            call()
        } catch (e: Exception) {
            log("refresh: $leg failed: $e — ignored (post-run refresh is best effort)")
        }
    }

    private companion object {
        /** Upstream `profile/client.py:73` — `POST …/api/v77/home/page` with `{}`. */
        const val HOME_PAGE_PATH = "/api/v77/home/page"

        /** Upstream `running/config.py URL_RUN_DETAIL_CONFIG` (GET, `?sportType=1`). */
        const val RUN_DETAIL_CONFIG_PATH = "/api/v70340/activity/rundetail/config?sportType=1"

        /**
         * Upstream `telemetry/config.py URL_CREDIT_POPUP` — same `run.gxapp.iydsj.com`
         * host as [dev.campusrun.core.api.ApiClient]'s `endpointBase`, so the path form
         * resolves to exactly the captured URL.
         */
        const val CREDIT_POPUP_PATH = "/api/creditscore/v70390/popup?taskType=2"
    }
}
