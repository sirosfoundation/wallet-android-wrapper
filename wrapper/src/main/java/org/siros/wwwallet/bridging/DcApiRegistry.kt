package org.siros.wwwallet.bridging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.registry.provider.ClearCredentialRegistryRequest
import androidx.credentials.registry.provider.RegistryManager
import androidx.credentials.registry.provider.SelectedCredentialSet
import androidx.credentials.registry.provider.digitalcredentials.DigitalCredentialRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.siros.wwwallet.MainViewModel.Companion.DCAPI_CREDENTIALS_FALLBACK_URL
import org.siros.wwwallet.R
import org.siros.wwwallet.json.DcApiCredential
import org.siros.wwwallet.json.DcApiRequest
import org.siros.wwwallet.json.dcApiLocale
import org.siros.wwwallet.json.selectedDcApiRequest
import org.siros.wwwallet.storage.Settings
import timber.log.Timber
import uniffi.engine_adapter_sdk.PickerSelection
import uniffi.engine_adapter_sdk.PresentationRequest
import uniffi.engine_adapter_sdk.ResolvedEntry
import uniffi.engine_adapter_sdk.encodePicker
import uniffi.engine_adapter_sdk.newPickerReference
import uniffi.engine_adapter_sdk.pickerRequest
import java.io.ByteArrayOutputStream

class DcApiLocaleReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_LOCALE_CHANGED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(8_000) { updateDcApiRegistry(context.applicationContext) }
            } finally {
                pending.finish()
            }
        }
    }
}

// Registration replaces every tenant's entries. Serialize it with storage updates and locale refreshes.
private val registryLock = Mutex()

internal suspend fun updateDcApiRegistry(
    context: Context,
    callbackUrl: String? = null,
    credentials: List<DcApiCredential>? = null,
) {
    try {
        registryLock.withLock {
            val stored = Settings.getDcApiCredentials()
            val tenants = stored.toMutableMap()
            if (credentials != null) {
                val incoming = credentials.distinctBy { it.id }
                // Older frontends share a fallback list. Migrate matching IDs as tenants start sending a URL.
                val fallback = tenants.remove(DCAPI_CREDENTIALS_FALLBACK_URL).orEmpty().toMutableList()
                fallback.removeAll { old -> credentials.any { it.id == old.id } }
                if (callbackUrl.isNullOrBlank()) {
                    fallback.addAll(incoming)
                } else {
                    tenants[callbackUrl] = incoming
                }
                if (fallback.isNotEmpty()) tenants[DCAPI_CREDENTIALS_FALLBACK_URL] = fallback
            } else if (tenants.values.all { it.isEmpty() }) {
                return
            }

            // References are local to one tenant and never supplied by the WebView.
            val registered =
                tenants.mapValues { (tenant, cards) ->
                    val previous = stored[tenant].orEmpty().associateBy { it.copy(reference = null) }
                    cards.map { card ->
                        card.copy(reference = previous[card.copy(reference = null)]?.reference ?: newPickerReference())
                    }
                }
            Settings.setDcApiCredentials(registered)
            registerDcApiCredentials(context, registered.values.flatten())
            Timber.i("DC API registration succeeded")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "DC API registration failed")
    }
}

// Share only public catalogue labels, branding and opaque references. Matching and consent
// happen in the unlocked wallet with the original request.
@OptIn(ExperimentalDigitalCredentialApi::class)
private suspend fun registerDcApiCredentials(
    context: Context,
    credentials: List<DcApiCredential>,
) {
    val icon =
        ByteArrayOutputStream().use { out ->
            context.packageManager
                .getApplicationIcon(context.packageName)
                .toBitmap(64, 64)
                .compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    val language = dcApiLocale.language.takeIf { it in context.assets.list("siros").orEmpty() } ?: "en"
    val wording =
        context.assets
            .open("siros/$language/zkp.mf2")
            .bufferedReader()
            .use { it.readText() }
    val localized = context.createConfigurationContext(Configuration().apply { setLocale(dcApiLocale) })
    val snapshot = encodePicker(credentials.mapNotNull { it.group(icon) }, wording, localized.getString(R.string.review_wallet))
    val manager = RegistryManager.create(context)
    if (snapshot.isEmpty()) {
        val config = ClearCredentialRegistryRequest.PerTypeConfig(false, DigitalCredential.TYPE_DIGITAL_CREDENTIAL, listOf(context.packageName))
        manager.clearCredentialRegistry(ClearCredentialRegistryRequest(config))
    } else {
        val matcher = context.assets.open("siros-picker/matcher.wasm").use { it.readBytes() }
        manager.registerCredentials(object : DigitalCredentialRegistry(context.packageName, snapshot, matcher) {})
    }
}

internal data class DcApiSelection(
    val callbackUrl: String,
    val ids: List<String>,
    val request: DcApiRequest,
)

internal suspend fun resolveDcApiSelection(
    json: String,
    origin: String,
    selected: SelectedCredentialSet,
): DcApiSelection {
    // All entries must still exist in exactly one tenant. Only pre-upgrade
    // registrations can use raw wallet IDs and AndroidX request indices.
    val (url, cards) =
        Settings.getDcApiCredentials().entries.single { (_, cards) ->
            selected.credentials.all { entry -> cards.any { (it.reference ?: it.id) == entry.credentialId } }
        }
    val chosen = selected.credentials.map { entry -> cards.single { (it.reference ?: it.id) == entry.credentialId } }
    val ids = chosen.map { it.id }
    if (chosen.all { it.reference == null }) {
        return DcApiSelection(url, ids, requireNotNull(selectedDcApiRequest(json, selected.credentials)))
    }
    require(chosen.all { it.reference != null })
    val entries =
        selected.credentials.mapIndexed { i, entry ->
            ResolvedEntry(chosen[i].credentialId ?: entry.credentialId, requireNotNull(entry.metadata))
        }
    val request = pickerRequest(json, origin, selected.credentialSetId, entries) as PresentationRequest.DcApi
    val hints = if (request.selection is PickerSelection.Wallet) emptyList() else ids
    // Never preselect part of a plan. Old and multi-copy batches have no exact instance.
    val slots = (request.selection as? PickerSelection.Entries)?.slots?.takeIf { chosen.all { !it.credentialId.isNullOrBlank() } }
    // Keep the matcher rows tied to this pending OS request. A skipped or legacy
    // display always goes to full review. The SDK checks each row after rematching.
    val shown =
        slots?.let {
            val rows =
                selected.credentials.mapNotNull { entry ->
                    val envelope = Json.parseToJsonElement(requireNotNull(entry.metadata)) as? JsonObject
                    if (envelope?.get("display_skipped") != JsonPrimitive(false)) return@mapNotNull null
                    (envelope["data"] as? JsonObject)?.get("shown") as? JsonArray
                }
            if (rows.size == slots.size) JsonArray(rows) else null
        }
    return DcApiSelection(url, hints, DcApiRequest(request.data, request.protocol, slots, shown))
}
