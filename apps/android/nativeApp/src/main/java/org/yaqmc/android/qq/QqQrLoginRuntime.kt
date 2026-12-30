package org.yaqmc.android.qq

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.yaqmc.android.core.CoreManager

/**
 * Coordinates an active QQ QR login attempt overlaid on top of Rust Core's native OAuth flow
 * (`provider_auth_oauth_prepare("qq")` -> Folia-hardened QQ QR -> `provider_auth_oauth_complete`).
 */
internal object QqQrLoginRuntime {
    private const val TAG = "YAQMC.QqQr"
    private const val POLL_INTERVAL_MS = 1_600L
    private const val HEARTBEAT_INTERVAL_MS = 2_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = QqQrLoginClient()

    private data class OverlayState(
        val providerId: String,
        val profileId: String,
        val attemptId: String,
        val state: String,
        val qrImageDataUri: String = "",
        val expiresAtMs: Long? = null,
        val revision: Long,
    ) {
        val pending: Boolean
            get() = state in setOf("starting-login", "waiting-for-scan", "waiting-for-confirmation")

        fun toJson(): JSONObject = JSONObject()
            .put("providerId", providerId)
            .put("profileId", profileId)
            .put("state", state)
            .put("attemptId", attemptId)
            .put("qrImageDataUri", qrImageDataUri)
            .put("expiresAtMs", expiresAtMs ?: JSONObject.NULL)
            .put("revision", revision)
            .put("upstreamCode", JSONObject.NULL)
            .put("capabilities", JSONObject())
    }

    @Volatile private var overlay: OverlayState? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var heartbeatJob: Job? = null
    @Volatile private var revisionSeq: Long = 10_000L

    fun isPending(providerId: String = "qqmusic", profileId: String = "default"): Boolean {
        val current = overlay ?: return false
        return current.pending && current.providerId == providerId && current.profileId == profileId
    }

    fun hasOverlay(providerId: String, profileId: String): Boolean {
        val current = overlay ?: return false
        return current.providerId == providerId && current.profileId == profileId
    }

    fun overlaySnapshot(providerId: String, profileId: String): JSONObject? {
        val current = overlay ?: return null
        if (current.providerId != providerId || current.profileId != profileId) return null
        return current.toJson()
    }

    /** Start (or restart) a QQ QR login session backed by a Rust Core OAuth attempt. */
    suspend fun start(
        providerId: String = "qqmusic",
        profileId: String = "default",
        invokeCore: suspend (method: String, params: JSONObject, host: Boolean) -> JSONObject,
    ): JSONObject {
        cancelAttempt(invokeCore, emitEvent = false)
        val prepared = invokeCore(
            "provider_auth_oauth_prepare",
            JSONObject()
                .put("providerId", providerId)
                .put("profileId", profileId)
                .put("methodId", "qq"),
            true,
        )
        val attemptId = prepared.optString("attemptId")
        val urlPrefix = prepared.optJSONObject("callbackMatcher")?.optString("urlPrefix").orEmpty()
        val expectedState = QqQrLoginClient.extractExpectedState(urlPrefix)
        // OAuthPrepareResult marks `snapshot` as #[serde(skip)], so read ownerLeaseId directly from Rust Core.
        val coreSnap = runCatching {
            invokeCore(
                "provider_account_snapshot",
                JSONObject().put("providerId", providerId).put("profileId", profileId),
                false,
            )
        }.getOrNull()
        val ownerLeaseId = coreSnap?.optString("ownerLeaseId").orEmpty()
            .ifBlank { prepared.optJSONObject("snapshot")?.optString("ownerLeaseId").orEmpty() }
        Log.i(TAG, "stage=prepare hasAttempt=${attemptId.isNotBlank()} hasLease=${ownerLeaseId.isNotBlank()} hasState=${!expectedState.isNullOrBlank()}")
        if (attemptId.isBlank() || expectedState.isNullOrBlank()) {
            Log.w(TAG, "stage=prepare invalid attempt=${attemptId.isNotBlank()} hasState=${!expectedState.isNullOrBlank()}")
            if (attemptId.isNotBlank()) {
                runCatching {
                    invokeCore(
                        "provider_auth_oauth_cancel",
                        JSONObject().put("providerId", providerId).put("profileId", profileId).put("attemptId", attemptId),
                        true,
                    )
                }
            }
            return publish(providerId, profileId, "", "protocol-error", "", null)
        }

        // Keep Rust Core's 7s owner lease alive while the user scans and during check_sig/authorize hops.
        if (ownerLeaseId.isNotBlank()) {
            heartbeatJob?.cancel()
            heartbeatJob = scope.launch {
                try {
                    while (isActive) {
                        delay(HEARTBEAT_INTERVAL_MS)
                        val active = overlay
                        if (active != null && active.attemptId != attemptId) break
                        try {
                            invokeCore(
                                "provider_auth_heartbeat",
                                JSONObject()
                                    .put("providerId", providerId)
                                    .put("profileId", profileId)
                                    .put("attemptId", attemptId)
                                    .put("ownerLeaseId", ownerLeaseId),
                                true,
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Log.w(TAG, "stage=heartbeat failed msg=${error.javaClass.simpleName}: ${error.message}")
                            break
                        }
                    }
                } catch (_: CancellationException) {
                    // Attempt completed or cancelled.
                }
            }
        }

        val challenge = try {
            client.createChallenge()
        } catch (error: Exception) {
            Log.w(TAG, "stage=create failed msg=${error.javaClass.simpleName}: ${error.message}")
            stopHeartbeat()
            runCatching {
                invokeCore(
                    "provider_auth_oauth_cancel",
                    JSONObject().put("providerId", providerId).put("profileId", profileId).put("attemptId", attemptId),
                    true,
                )
            }
            return publish(providerId, profileId, "", "network-error", "", null)
        }

        val snap = publish(
            providerId = providerId,
            profileId = profileId,
            attemptId = attemptId,
            state = "waiting-for-scan",
            qrImageDataUri = challenge.imageDataUri,
            expiresAtMs = challenge.expiresAtMs,
        )

        pollJob = scope.launch {
            var retryableExchangeFailures = 0
            try {
                while (isActive) {
                    val active = overlay
                    if (active == null || active.attemptId != attemptId || !active.pending) break
                    if (System.currentTimeMillis() >= challenge.expiresAtMs) {
                        Log.i(TAG, "stage=poll local_expired")
                        cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                        publish(providerId, profileId, "", "expired", "", null)
                        break
                    }
                    when (val outcome = client.poll(challenge, expectedState)) {
                        QqQrPollOutcome.WaitingForScan -> Unit
                        QqQrPollOutcome.WaitingForConfirmation -> {
                            if (overlay?.attemptId == attemptId && overlay?.state != "waiting-for-confirmation") {
                                publish(
                                    providerId = providerId,
                                    profileId = profileId,
                                    attemptId = attemptId,
                                    state = "waiting-for-confirmation",
                                    qrImageDataUri = challenge.imageDataUri,
                                    expiresAtMs = challenge.expiresAtMs,
                                )
                            }
                        }
                        QqQrPollOutcome.Expired -> {
                            cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                            publish(providerId, profileId, "", "expired", "", null)
                            break
                        }
                        QqQrPollOutcome.Rejected -> {
                            cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                            publish(providerId, profileId, "", "rejected", "", null)
                            break
                        }
                        is QqQrPollOutcome.Confirmed -> {
                            val callbackUrl = QqQrLoginClient.buildCallbackUrl(expectedState, outcome.code)
                            try {
                                invokeCore(
                                    "provider_auth_oauth_complete",
                                    JSONObject()
                                        .put("providerId", providerId)
                                        .put("profileId", profileId)
                                        .put("attemptId", attemptId)
                                        .put("callbackUrl", callbackUrl),
                                    true,
                                )
                                Log.i(TAG, "stage=complete ok")
                                clear(emitEvent = true)
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                Log.w(TAG, "stage=complete failed msg=${error.javaClass.simpleName}: ${error.message}")
                                cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                                publish(providerId, profileId, "", "protocol-error", "", null)
                            }
                            break
                        }
                        is QqQrPollOutcome.ProtocolError -> {
                            retryableExchangeFailures++
                            Log.w(
                                TAG,
                                "stage=${outcome.stage} protocol_error retry=$retryableExchangeFailures detail=${outcome.detail}",
                            )
                            if (outcome.stage == "poll" || retryableExchangeFailures >= 3) {
                                cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                                publish(providerId, profileId, "", "protocol-error", "", null)
                                break
                            }
                        }
                        is QqQrPollOutcome.NetworkError -> {
                            retryableExchangeFailures++
                            if (retryableExchangeFailures >= 5) {
                                cancelRustAttempt(invokeCore, providerId, profileId, attemptId)
                                publish(providerId, profileId, "", "network-error", "", null)
                                break
                            }
                        }
                    }
                    delay(POLL_INTERVAL_MS)
                }
            } catch (_: CancellationException) {
                // Superseded by cancel/refresh.
            } finally {
                if (overlay?.attemptId != attemptId || overlay?.pending != true) {
                    stopHeartbeat()
                }
            }
        }
        return snap
    }

    suspend fun cancelAttempt(
        invokeCore: suspend (method: String, params: JSONObject, host: Boolean) -> JSONObject,
        emitEvent: Boolean = true,
    ) {
        stopHeartbeat()
        pollJob?.cancel()
        pollJob = null
        val previous = overlay
        overlay = null
        if (previous != null && previous.pending && previous.attemptId.isNotBlank()) {
            cancelRustAttempt(invokeCore, previous.providerId, previous.profileId, previous.attemptId)
        }
        if (emitEvent && previous != null) {
            CoreManager.emitExternalEvent("account://changed", "{}")
        }
    }

    fun clear(emitEvent: Boolean = false) {
        stopHeartbeat()
        pollJob?.cancel()
        pollJob = null
        val had = overlay != null
        overlay = null
        if (emitEvent && had) {
            CoreManager.emitExternalEvent("account://changed", "{}")
        }
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private suspend fun cancelRustAttempt(
        invokeCore: suspend (method: String, params: JSONObject, host: Boolean) -> JSONObject,
        providerId: String,
        profileId: String,
        attemptId: String,
    ) {
        runCatching {
            invokeCore(
                "provider_auth_oauth_cancel",
                JSONObject()
                    .put("providerId", providerId)
                    .put("profileId", profileId)
                    .put("attemptId", attemptId),
                true,
            )
        }
    }

    private fun publish(
        providerId: String,
        profileId: String,
        attemptId: String,
        state: String,
        qrImageDataUri: String,
        expiresAtMs: Long?,
    ): JSONObject {
        val next = OverlayState(
            providerId = providerId,
            profileId = profileId,
            attemptId = attemptId,
            state = state,
            qrImageDataUri = qrImageDataUri,
            expiresAtMs = expiresAtMs,
            revision = ++revisionSeq,
        )
        overlay = next
        val json = next.toJson()
        CoreManager.emitExternalEvent("account://changed", json.toString())
        return json
    }
}
