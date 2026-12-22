package org.siros.wwwallet.proximity

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siros.sdk.credentials.CredentialFamily
import org.siros.sdk.credentials.StoredCredential
import org.siros.sdk.keystore.mdoc.ActiveEngagement
import org.siros.sdk.keystore.mdoc.BleCentralClient
import org.siros.sdk.keystore.mdoc.BlePeripheralServer
import org.siros.sdk.keystore.mdoc.DeviceEngagement
import org.siros.sdk.keystore.mdoc.NfcHandoverSelect
import org.siros.sdk.keystore.mdoc.ProximityConsentResult
import org.siros.sdk.keystore.mdoc.ReaderTrustResult
import org.siros.sdk.keystore.mdoc.RequestProximityConsent
import org.siros.wwwallet.bridging.JsCallHost
import timber.log.Timber
import java.util.Base64

/**
 * ISO 18013-5 proximity presentation, hosted natively.
 *
 * The wrapper used to expose GATT as eight bridge methods and let the page
 * run the protocol over them. This replaces that with a session: the page
 * starts one and gets an engagement URI back for its QR code, the SDK runs
 * device engagement, both BLE roles, session establishment, reader
 * authentication and device-response assembly, and it calls back into the
 * page for the three things the page still owns.
 *
 * Everything protocol-shaped here comes from the SDK. This class is wiring:
 * it turns seven injected lambdas into bridge calls and back.
 */
class ProximityBridge(
    private val context: Context,
    private val calls: JsCallHost,
    private val scope: CoroutineScope,
) {
    /** Which BLE role the wallet plays. The engagement always offers both; this picks the one to actually start. */
    enum class Mode {
        /** mdoc peripheral server: the wallet is the GATT server and advertises. */
        PERIPHERAL,

        /** mdoc central client: the wallet is the GATT client and scans for the reader. */
        CENTRAL,
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private var peripheral: BlePeripheralServer? = null
    private var central: BleCentralClient? = null

    /**
     * Bumped by every [stop]. A transport torn down by the next [start] can
     * still have work in flight, and its callbacks would otherwise report the
     * old session's outcome to the page and tear down the new transport.
     * Only touched from [scope], which is the main dispatcher.
     */
    private var generation = 0

    /**
     * Starts a session and returns the engagement for the page to render.
     *
     * Returns as soon as the transport is up: the session itself continues in
     * the background and reports through the `step` and `complete`
     * notifications. Callers get `{ mdocUri, mode }`.
     */
    suspend fun start(
        paramsJson: String,
        requestBluetooth: suspend (Mode) -> Boolean,
    ): JsonObject {
        stop()
        val session = generation
        val mode = parseMode(paramsJson)
        check(requestBluetooth(mode)) { "Nearby devices permission was denied" }
        check(session == generation) { "Proximity request cancelled" }
        return try {
            engage(mode, session)
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    private fun engage(
        mode: Mode,
        session: Int,
    ): JsonObject {
        // A stopped reader can still have work queued on an SDK thread.
        val credentials: suspend () -> List<StoredCredential> = { active(session) { getCredentials() } }
        val sign: suspend (Long, List<String>?, ByteArray) -> ByteArray = { id, claims, transcript ->
            active(session) { signPresentation(id, claims, transcript) }
        }
        val consent: RequestProximityConsent = { type, claims, families, trust ->
            active(session) { requestConsent(type, claims, families, trust) }
        }
        val readerTrust: suspend (List<ByteArray>) -> ReaderTrustResult = { chain -> active(session) { evaluateReaderTrust(chain) } }

        // Advertise ONLY the role actually started. Offering both and serving
        // one means a reader that picks the other UUID out of the QR
        // engagement connects to nothing.
        //
        // Over NFC it was worse than that. `NfcHandoverSelect.build` derives
        // its LE Role from what the engagement offers, so an engagement
        // claiming both produced BOTH_CENTRAL_PREFERRED and the *central*
        // UUID - telling the reader to play central while this side was
        // starting the peripheral server. That is precisely the
        // "advertise under the peripheral UUID while we scan for the central
        // one" deadlock the SDK's own doc comment records as confirmed live.
        val engagement =
            DeviceEngagement.create(
                supportsCentralClientMode = mode == Mode.CENTRAL,
                supportsPeripheralServerMode = mode == Mode.PERIPHERAL,
            )

        // The SDK's HostApduService is OS-instantiated, so it reads the active
        // engagement from this singleton rather than taking it by constructor.
        ActiveEngagement.handoverSelectBytes = NfcHandoverSelect.build(engagement)
        ActiveEngagement.onHandoverServed = { onStep("nfc_handover_served", session) }

        when (mode) {
            Mode.PERIPHERAL ->
                peripheral =
                    BlePeripheralServer(
                        context = context,
                        engagement = engagement,
                        getHandoverSelectBytes = { ActiveEngagement.handoverSelectBytes },
                        getCredentials = credentials,
                        signPresentation = sign,
                        requestConsent = consent,
                        filterEligible = ::filterEligible,
                        evaluateReaderTrust = readerTrust,
                        onStep = { step -> onStep(step, session) },
                        onComplete = { success -> onComplete(success, session) },
                    )

            Mode.CENTRAL ->
                central =
                    BleCentralClient(
                        context = context,
                        engagement = engagement,
                        getHandoverSelectBytes = { ActiveEngagement.handoverSelectBytes },
                        getCredentials = credentials,
                        signPresentation = sign,
                        requestConsent = consent,
                        filterEligible = ::filterEligible,
                        evaluateReaderTrust = readerTrust,
                        onStep = { step -> onStep(step, session) },
                        onComplete = { success -> onComplete(success, session) },
                    )
        }
        peripheral?.start()
        central?.start()

        Timber.i("Proximity session started in $mode mode.")
        return buildJsonObject {
            put("mdocUri", JsonPrimitive(engagement.mdocUri))
            put("mode", JsonPrimitive(mode.name.lowercase()))
        }
    }

    /** Tears down whichever transport is running. Safe to call when none is. */
    fun stop() {
        generation++
        calls.invalidateAll("the proximity session ended")
        peripheral?.let {
            runCatching { it.stop() }.onFailure { e -> Timber.w(e, "Stopping the peripheral server failed.") }
        }
        central?.let {
            runCatching { it.stop() }.onFailure { e -> Timber.w(e, "Stopping the central client failed.") }
        }
        peripheral = null
        central = null
        ActiveEngagement.handoverSelectBytes = null
        ActiveEngagement.onHandoverServed = null
    }

    // ── The page's side of the session ──────────────────────────────────────

    private suspend fun <T> active(
        session: Int,
        block: suspend () -> T,
    ): T =
        withContext(Dispatchers.Main.immediate) {
            check(session == generation) { "Proximity request cancelled" }
            val result = block()
            check(session == generation) { "Proximity request cancelled" }
            result
        }

    /**
     * The page returns the credentials it is willing to present. It filters for
     * eligibility itself, which is why [filterEligible] below is the identity:
     * consumption policy and presentation history live in the page's own
     * wallet state, so it is the only side that can apply them.
     */
    private suspend fun getCredentials(): List<StoredCredential> {
        val result = calls.call(CREDENTIALS, JsonNull)
        return result.jsonArray.map { json.decodeFromJsonElement(StoredCredential.serializer(), it) }
    }

    /** See [getCredentials]: the page has already filtered. */
    private suspend fun filterEligible(candidates: List<StoredCredential>): List<StoredCredential> = candidates

    /**
     * The page signs, because the device key never leaves it. This is the
     * callback that makes the bridge bidirectional; everything else here
     * could have been one-way.
     */
    private suspend fun signPresentation(
        credentialId: Long,
        disclosedClaims: List<String>?,
        sessionTranscriptBytes: ByteArray,
    ): ByteArray {
        val payload =
            buildJsonObject {
                put("credentialId", JsonPrimitive(credentialId))
                put(
                    "disclosedClaims",
                    disclosedClaims?.let { claims -> buildJsonArray { claims.forEach { add(JsonPrimitive(it)) } } } ?: JsonNull,
                )
                put("sessionTranscript", JsonPrimitive(b64(sessionTranscriptBytes)))
            }
        val result = calls.call(SIGN, payload)
        val encoded =
            result.jsonObject["deviceResponse"]?.jsonPrimitive?.content
                ?: throw JsCallHost.JsCallException("bad_reply", "$SIGN returned no deviceResponse")
        // Base64 decoding "" succeeds with zero bytes, so emptiness has to be
        // rejected explicitly or the reader gets an empty response rather than
        // an error.
        return unb64(encoded).also {
            if (it.isEmpty()) throw JsCallHost.JsCallException("bad_reply", "$SIGN returned an empty deviceResponse")
        }
    }

    /**
     * The page shows the prompt and returns a choice. Families are identified
     * by their representative's credential id, which the page already knows
     * from the list it supplied, so it can match its own display metadata
     * without this bridge having to carry any.
     */
    private suspend fun requestConsent(
        docType: String,
        requestedClaims: List<String>,
        matchingFamilies: List<CredentialFamily>,
        readerTrust: ReaderTrustResult?,
    ): ProximityConsentResult {
        val payload =
            buildJsonObject {
                put("docType", JsonPrimitive(docType))
                put("requestedClaims", buildJsonArray { requestedClaims.forEach { add(JsonPrimitive(it)) } })
                put(
                    "families",
                    buildJsonArray {
                        matchingFamilies.forEach { family ->
                            add(
                                buildJsonObject {
                                    put("credentialId", JsonPrimitive(family.representative.id))
                                    put("batchId", JsonPrimitive(family.representative.batchId))
                                    put("instances", JsonPrimitive(family.instances.size))
                                },
                            )
                        }
                    },
                )
                put(
                    "readerTrust",
                    readerTrust?.let {
                        buildJsonObject {
                            put("trusted", JsonPrimitive(it.trusted))
                            put("reason", it.reason?.let(::JsonPrimitive) ?: JsonNull)
                            put("entityName", it.entityName?.let(::JsonPrimitive) ?: JsonNull)
                        }
                    } ?: JsonNull,
                )
            }

        val result = calls.call(CONSENT, payload).jsonObject
        val approved = result["approved"]?.jsonPrimitive?.content?.toBoolean() ?: false
        if (!approved) return ProximityConsentResult.Denied

        // No falling back to the first family: the page chose from a list this
        // session handed it, so an absent or unrecognised id means the answer
        // is stale or malformed, and presenting *something* would present a
        // credential the user did not pick.
        val chosenId = result["credentialId"]?.jsonPrimitive?.content?.toLongOrNull()
        val family =
            matchingFamilies.firstOrNull { it.representative.id == chosenId }
                ?: run {
                    Timber.e("Consent was approved without naming a credential this session offered; denying.")
                    return ProximityConsentResult.Denied
                }
        return ProximityConsentResult.Approved(family)
    }

    /**
     * Reader trust, deferred to the page for now.
     *
     * It belongs on this side: both clients ask go-trust for the same
     * decision, but only a native client can still answer when go-trust is
     * unreachable, and a checkpoint is where it usually is.
     *
     * The SDK does have that offline answer - RICAL roots for readers, VICAL
     * for issuers, with the fail-closed-versus-fall-back distinction between
     * a reader the backend refused and a backend that could not be reached.
     * What is not reachable from a flow-free composition is that local path:
     * `evaluateMdocTrustLocally` is private to `SirosWallet`, which a
     * web-view host deliberately does not construct. The remote half is
     * reachable, via `BackendApiClient.evaluateTrust`, but it takes a shaped
     * AuthZEN body and a backend base URL that the page, not this wrapper,
     * owns the conversation with.
     *
     * So this is a composition gap, not a missing capability, and it is one
     * small SDK addition away: expose the local evaluator, and this becomes
     * native with no change to the bridge contract.
     */
    private suspend fun evaluateReaderTrust(x5chain: List<ByteArray>): ReaderTrustResult {
        val payload =
            buildJsonObject {
                put("x5chain", buildJsonArray { x5chain.forEach { add(JsonPrimitive(b64(it))) } })
            }
        return try {
            val result = calls.call(READER_TRUST, payload).jsonObject
            ReaderTrustResult(
                trusted = result["trusted"]?.jsonPrimitive?.content?.toBoolean() ?: false,
                reason = result["reason"]?.jsonPrimitive?.contentOrNullSafe(),
                entityName = result["entityName"]?.jsonPrimitive?.contentOrNullSafe(),
            )
        } catch (e: JsCallHost.JsCallException) {
            // Fail closed: an unanswered trust question is not a trusted reader.
            Timber.w(e, "Reader trust evaluation failed; treating the reader as untrusted.")
            ReaderTrustResult(trusted = false, reason = "trust evaluation unavailable: ${e.code}")
        }
    }

    /**
     * The SDK reports from whichever thread it is on, while [start] and [stop]
     * run on [scope]'s main dispatcher. Land everything there, both to avoid
     * racing over [peripheral]/[central] and to read [generation] consistently.
     */
    private fun onStep(
        step: String,
        session: Int,
    ) {
        scope.launch {
            if (generation != session) {
                Timber.d("Ignoring step '$step' from a replaced session.")
                return@launch
            }
            calls.notify(STEP, stepPayload(step))
        }
    }

    private fun onComplete(
        success: Boolean,
        session: Int,
    ) {
        scope.launch {
            if (generation != session) {
                Timber.d("Ignoring completion from a replaced session.")
                return@launch
            }
            calls.notify(
                COMPLETE,
                buildJsonObject { put("success", JsonPrimitive(success)) },
            )
            stop()
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private fun stepPayload(step: String): JsonObject = buildJsonObject { put("step", JsonPrimitive(step)) }

    private fun parseMode(paramsJson: String): Mode {
        val requested =
            runCatching {
                json
                    .parseToJsonElement(paramsJson)
                    .jsonObject["mode"]
                    ?.jsonPrimitive
                    ?.content
            }.getOrNull()
        return when (requested?.lowercase()) {
            "central" -> Mode.CENTRAL
            "peripheral", null, "" -> Mode.PERIPHERAL
            else -> {
                Timber.w("Unknown proximity mode '$requested'; using peripheral server mode.")
                Mode.PERIPHERAL
            }
        }
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun unb64(value: String): ByteArray = Base64.getDecoder().decode(value)

    private fun JsonPrimitive.contentOrNullSafe(): String? = if (this is JsonNull) null else content

    companion object {
        /**
         * Short handler names the page registers with `onProximityRequest`. The
         * `proximity` namespace is the call channel, not part of the name, so
         * these carry no prefix. Kept together so the contract reads in one place.
         */
        const val CREDENTIALS = "credentials"
        const val SIGN = "sign"
        const val CONSENT = "consent"
        const val READER_TRUST = "readerTrust"
        const val STEP = "step"
        const val COMPLETE = "complete"
    }
}
