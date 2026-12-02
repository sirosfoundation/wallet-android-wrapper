package org.siros.wwwallet

import android.content.Context
import android.content.Intent
import android.util.Base64
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderGetCredentialRequest
import androidx.credentials.registry.provider.selectedCredentialSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.siros.wwwallet.json.DcApiRequests
import timber.log.Timber
import java.security.MessageDigest

internal class DcApiRequestHandler(
    private val context: Context,
    private val vm: MainViewModel,
    private val scope: CoroutineScope,
    private val deliverResult: (Intent) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private var lastCredentialRequest: ProviderGetCredentialRequest? = null

    @OptIn(ExperimentalDigitalCredentialApi::class)
    fun handle(intent: Intent) {
        val request = PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
        val selectedIds = request?.selectedCredentialSet?.credentials?.map { it.credentialId }

        if (selectedIds.isNullOrEmpty()) {
            Timber.e("Could not handle DC-API GET_CREDENTIAL: No credential ID given!")
            finishWithException(context.getString(R.string.error_no_credential_id_given))
            return
        }

        val option = request.credentialOptions.filterIsInstance<GetDigitalCredentialOption>().firstOrNull()
        if (option == null) {
            Timber.e("Could not handle DC-API GET_CREDENTIAL: No credential options given!")
            finishWithException(context.getString(R.string.error_no_credential_options_given))
            return
        }

        val requests: DcApiRequests
        try {
            requests = json.decodeFromString(option.requestJson)
        } catch (e: IllegalArgumentException) {
            Timber.e(e, "Could not handle DC-API GET_CREDENTIAL.")
            finishWithException(e.localizedMessage)
            return
        }

        val firstRequest = requests.requests.firstOrNull()
        if (firstRequest == null) {
            Timber.e("Could not handle DC-API GET_CREDENTIAL: No credential request given!")
            finishWithException(context.getString(R.string.error_no_credential_request_given))
            return
        }

        lastCredentialRequest = request
        scope.launch {
            try {
                vm.enqueueDcApiRequest(
                    selectedIds,
                    getOrigin(request),
                    firstRequest.protocol,
                    firstRequest.data,
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Timber.e(e, "Could not handle DC-API GET_CREDENTIAL.")
                finishWithException(e.localizedMessage)
            }
        }
    }

    @OptIn(ExperimentalDigitalCredentialApi::class)
    fun complete(
        responseJson: String?,
        error: String?,
    ) {
        val request = lastCredentialRequest
        lastCredentialRequest = null

        if (responseJson == null || request == null) {
            finishWithException(error ?: context.getString(R.string.error_unknown))
            return
        }

        val response = GetCredentialResponse(DigitalCredential(responseJson))
        val resultData = Intent()
        PendingIntentHandler.setGetCredentialResponse(resultData, response, request)
        deliverResult(resultData)
    }

    private fun getOrigin(request: ProviderGetCredentialRequest): String {
        val origin =
            request.callingAppInfo.getOrigin(
                context
                    .assets
                    .open("privileged-apps.json")
                    .bufferedReader()
                    .use { it.readText() },
            )

        if (!origin.isNullOrBlank()) return origin

        val appSigningInfo =
            request
                .callingAppInfo
                .signingInfoCompat
                .signingCertificateHistory
                .firstOrNull()
                ?.toByteArray() ?: return ""
        val md = MessageDigest.getInstance("SHA-256")
        val certHash = Base64.encodeToString(md.digest(appSigningInfo), Base64.NO_WRAP or Base64.NO_PADDING)
        return "android:apk-key-hash:$certHash"
    }

    private fun finishWithException(message: String? = null) {
        val intent = Intent()
        PendingIntentHandler.setGetCredentialException(intent, GetCredentialUnknownException(message))
        deliverResult(intent)
    }
}
