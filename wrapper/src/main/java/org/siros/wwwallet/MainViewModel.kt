package org.siros.wwwallet

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.siros.wwwallet.json.DcApiRequestData
import org.siros.wwwallet.storage.Settings
import timber.log.Timber
import java.net.URISyntaxException
import kotlin.uuid.Uuid

@SuppressLint("StaticFieldLeak")
class MainViewModel : ViewModel() {
    private var dcApiRequestId: String? = null
    private var dcApiRequestHandler: DcApiRequestHandler? = null

    fun handleDcApiRequest(id: String) {
        val intent = DcApiCoordinator.instance.claim(id) ?: return
        dcApiRequestId = id
        val context = activity?.applicationContext
        if (context == null) {
            Timber.e("Cannot handle DC-API request without a wallet activity.")
            DcApiCoordinator.instance.walletDestroyed(id, "The wallet is not available.")
            dcApiRequestId = null
            return
        }
        val handler =
            DcApiRequestHandler(context, this, viewModelScope) { result ->
                dcApiRequestId = null
                dcApiRequestHandler = null
                DcApiCoordinator.instance.complete(id, result)
            }
        dcApiRequestHandler = handler
        handler.handle(intent)
    }

    fun completeDcApiRequest(
        response: String?,
        error: String?,
    ) {
        val handler = dcApiRequestHandler
        if (handler == null) {
            Timber.w("Ignoring DC-API response without an active request.")
            return
        }
        handler.complete(response, error)
    }

    override fun onCleared() {
        dcApiRequestId?.let {
            val message = activity?.getString(R.string.error_dc_api_wallet_closed) ?: "The wallet was closed."
            DcApiCoordinator.instance.walletDestroyed(it, message)
        }
        dcApiRequestId = null
        dcApiRequestHandler = null
        super.onCleared()
    }

    var activity: MainActivity? = null
        set(value) {
            if (value != null) {

                viewModelScope.launch {
                    val baseurl = Settings.getBaseUrl()

                    // Only update, if this is not set, yet, as otherwise a race condition might
                    // occur, and this call would override an already acquired URL with which
                    // the app was called. (That is non-obvious from the code flow, but the
                    // race condition *will* appear otherwise!)
                    if (_url.value.isBlank()) {
                        _url.update {
                            baseurl
                        }
                    }
                }
            }

            field = value
        }

    private val _url: MutableStateFlow<String> = MutableStateFlow("")
    var url: StateFlow<String> = _url.asStateFlow()

    sealed class UpdateReason {
        object UserRequest : UpdateReason()

        object DeeplinkRequest : UpdateReason()

        data class WebpageError(
            val errorMessage: String,
        ) : UpdateReason()
    }

    private val _updateBaseUrl: MutableStateFlow<UpdateReason?> = MutableStateFlow(null)
    var updateBaseUrl: StateFlow<UpdateReason?> = _updateBaseUrl.asStateFlow()

    private val currentUrl: MutableStateFlow<Uri?> = MutableStateFlow(null)

    suspend fun browseToUrl(url: String) {
        _url.update { "" }

        _url.update {
            try {
                val uri = url.toUri()
                when (uri.scheme) {
                    "http" -> sanitize(uri).toString()

                    "https" -> sanitize(uri).toString()

                    "wwwallet" -> {
                        when (uri.host) {
                            "change-provider" -> changeProviderRequested(uri) ?: it
                            else -> url
                        }
                    }

                    "openid4vp", "haip" ->
                        Uri
                            .Builder()
                            .scheme("https")
                            .authority(getBaseUrl().toUri().authority)
                            .path("/cb")
                            .encodedQuery(uri.encodedQuery)
                            .encodedFragment(uri.encodedFragment)
                            .build()
                            .toString()

                    else -> url
                }
            } catch (uriException: URISyntaxException) {
                Timber.e(uriException, "URL ERROR, routing back to base url.")
                getBaseUrl()
            }
        }
    }

    fun onBackPressed() {
        _url.update { "webview://back" }
    }

    fun updateCurrentUrl(url: Uri) {
        currentUrl.update { url }
    }

    suspend fun enqueueDcApiRequest(
        selectedIds: List<String>,
        origin: String,
        protocol: String,
        requestData: DcApiRequestData,
    ) {
        Timber.i("Enqueued requested for IDs: $selectedIds, origin: $origin, protocol: $protocol, data: $requestData")

        val allCredentials = Settings.getDcApiCredentials()
        var callbackUrl: String? = null

        for ((url, credentials) in allCredentials) {
            val idsOfTenant = credentials.map { it.id }

            // All selected credential IDs need to stem from the same tenant.
            if (idsOfTenant.containsAll(selectedIds)) {
                callbackUrl = url
                break
            }
        }

        if (callbackUrl == null) {
            throw CredentialsFromDifferentTenantsException(
                activity?.getString(R.string.error_credentials_from_different_tenants)
                    ?: "Requested credentials cannot be from different tenants.",
            )
        }

        val url =
            if (callbackUrl != DCAPI_CREDENTIALS_FALLBACK_URL) {
                callbackUrl.toUri()
            } else {
                currentUrl.filterNotNull().first()
            }

        val uri =
            url
                .buildUpon()
                .clearQuery()
                .appendQueryParameter("request_id", Uuid.random().toHexDashString())
                .appendQueryParameter("request_origin", origin)
                .appendQueryParameter("request_protocol", protocol)

        selectedIds.forEach { uri.appendQueryParameter("selected_credential_id", it) }

        requestData.addAsQuery(uri)

        browseToUrl(uri.build().toString())
    }

    /**
     * Called when [org.siros.wwwallet.facetec.PhotoIdMatchActivity] returns. If facetec-api
     * accepted the scan, [credentialOfferURI] carries its query parameters back to
     * [currentUrl] — the WebView's URL at the moment the scan was launched (see
     * WalletJsBridge#startScanPhysicalId).
     *
     * We deliberately return to [currentUrl] rather than computing a "/cb" callback URL
     * ourselves: wallet-frontend may be deployed multi-tenant, with every route prefixed
     * by e.g. "/id/<tenant>/". The app has no business knowing that routing structure or
     * which tenant is active — [currentUrl] already carries whichever tenant prefix applies,
     * since it's wherever the user was already browsing. wallet-frontend's own
     * UriHandlerProvider (hocs/UriHandlerProvider.tsx) watches for a "credential_offer" (or
     * "_uri") query param on any already-tenant-resolved page and internally redirects to
     * its "cb" callback route via its own tenant-aware buildPath() — so appending the query
     * to [currentUrl] is sufficient; wallet-frontend does the rest.
     *
     * Falls back to the configured base URL (bare, no tenant awareness) only if [currentUrl]
     * is unexpectedly missing — this should not normally happen, since starting a scan
     * always originates from a WebView page.
     */
    fun photoIdMatchCompleted(credentialOfferURI: String?) {
        if (credentialOfferURI.isNullOrBlank()) {
            Timber.i("photoIdMatchCompleted: no credentialOfferURI, not navigating.")
            return
        }

        viewModelScope.launch {
            val returnTo = currentUrl.value ?: getBaseUrl().toUri()

            val target =
                returnTo
                    .buildUpon()
                    .clearQuery()
                    .encodedQuery(credentialOfferURI.toUri().encodedQuery)
                    .build()
                    .toString()

            Timber.i("photoIdMatchCompleted: navigating WebView to $target")

            browseToUrl(target)
        }
    }

    fun parseIntent(intent: Intent) {
        viewModelScope.launch(Dispatchers.IO) {
            val uri = intent.data ?: return@launch

            browseToUrl(uri.toString())
        }
    }

    fun copyToClipboard(text: String) {
        val activity = activity

        if (activity == null) {
            Timber.e("NULL activity, closing.")
            return
        }

        val manager =
            activity.applicationContext.getSystemService(ClipboardManager::class.java)

        try {
            val clip = ClipData.newPlainText("wwWallet log", text)
            manager.setPrimaryClip(clip)
        } catch (t: Throwable) {
            // Samsung devices can crash here, when the text is too big as Google Play reports.
            Timber.e(t, "Error while trying to copy text to the clipboard.")
        }
    }

    suspend fun getBaseUrl(): String = Settings.getBaseUrl()

    suspend fun setBaseUrl(value: String): String {
        updateBaseUrlCanceled()

        val sanitized =
            when {
                value.startsWith("https://") -> sanitize(value).toString()
                value.startsWith("http://") -> sanitize(value).toString()
                value.isNotEmpty() && value.first().isLetter() -> sanitize("https://$value").toString()
                else -> value // for direct ip addresses
            }

        Settings.setBaseUrl(sanitized)

        return sanitized
    }

    fun openedFromShortcut(shortcut: String?) {
        if (shortcut == "shortcut_open_custom") {
            updateBaseUrl()

            return
        }

        val shortcutMap =
            BuildConfig::class.java.declaredFields
                .filter { it.name.startsWith("BASE_DOMAIN") }
                .associate { "shortcut_open_${it.name.lowercase()}" to it.get(null) as String }

        val domain = shortcutMap[shortcut]

        if (!domain.isNullOrEmpty()) {
            viewModelScope.launch {
                browseToUrl(setBaseUrl("https://$domain/"))
            }
        } else {
            Timber.e("'$shortcut' is not a valid shortcut identifier!")
        }
    }

    fun updateBaseUrlCanceled() {
        _updateBaseUrl.update { null }
    }

    fun updateBaseUrl(reason: UpdateReason = UpdateReason.UserRequest) {
        _updateBaseUrl.update { reason }
    }

    fun errorReceived(description: String) {
        updateBaseUrl(
            UpdateReason.WebpageError(description),
        )
    }

    private suspend fun changeProviderRequested(uri: Uri): String? {
        if (uri.query == null) {
            updateBaseUrl(reason = UpdateReason.DeeplinkRequest)
            return null
        }

        val queryParameters =
            uri.query?.split("&")?.associate {
                val (k, v) = it.split("=")
                k to v
            } ?: emptyMap()

        if ("provider" in queryParameters) {
            return setBaseUrl(queryParameters.getOrDefault("provider", getBaseUrl()))
        } else {
            updateBaseUrl(reason = UpdateReason.DeeplinkRequest)
            return null
        }
    }

    private fun sanitize(url: String): Uri = sanitize(url.toUri())

    /**
     * Modify this for easier debugging with non-TLS encrypted dev environments.
     */
    private fun sanitize(uri: Uri): Uri =
        uri
            .buildUpon()
            .scheme("https")
            .build()

    companion object {
        const val DCAPI_CREDENTIALS_FALLBACK_URL = "**fallback**"
    }
}

class CredentialsFromDifferentTenantsException(
    message: String,
) : Exception(message)
