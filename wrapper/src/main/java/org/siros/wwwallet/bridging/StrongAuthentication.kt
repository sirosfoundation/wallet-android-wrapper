package org.siros.wwwallet.bridging

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.webkit.WebView
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.siros.wwwallet.BuildConfig
import org.siros.wwwallet.MainActivity
import org.siros.wwwallet.R
import kotlin.coroutines.resume

internal class StrongAuthentication(
    private val activity: MainActivity,
) {
    private var active: Pair<String, Job>? = null

    fun cancel() {
        active?.second?.cancel()
    }

    private fun available(): Boolean =
        try {
            val manager = activity.getSystemService(BiometricManager::class.java)
            manager?.canAuthenticate(DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS &&
                manager.canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        } catch (_: RuntimeException) {
            false
        }

    // JavascriptInterface cannot identify the calling frame. Only the configured wallet origin may ask.
    fun attach(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) || !available()) return
        val origin = "https://${BuildConfig.BASE_DOMAIN1.substringBefore('/')}"
        WebViewCompat.addWebMessageListener(view, "sirosStrongAuthentication", setOf(origin)) { _, message, _, mainFrame, reply ->
            if (!mainFrame || message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
            val body = runCatching { JSONObject(message.data ?: "") }.getOrNull() ?: return@addWebMessageListener
            val id = body.opt("id") as? String ?: return@addWebMessageListener
            if (id.length !in 1..128) return@addWebMessageListener

            fun send(status: String) {
                val response = JSONObject().put("id", id).put("status", status)
                if (status == "verified") response.put("completed_at", System.currentTimeMillis() / 1000)
                if (!activity.isDestroyed) reply.postMessage(response.toString())
            }

            val current = active?.takeUnless { it.second.isCompleted }
            if (body.optBoolean("cancel")) {
                if (current?.first == id) cancel()
            } else if (current != null) {
                if (current.first == id) cancel()
                send("busy")
            } else if (!view.hasWindowFocus() || !available()) {
                send("unavailable")
            } else {
                val request = activity.dcApi.activeId()
                val disclosure = body.optJSONObject("disclosure")
                if (disclosure != null && request == null) return@addWebMessageListener send("unavailable")
                val job =
                    activity.lifecycleScope.launch {
                        var status = "cancelled"
                        try {
                            status =
                                withTimeoutOrNull(120_000) {
                                    if (disclosure != null) return@withTimeoutOrNull prompt(BIOMETRIC_STRONG, disclosure)
                                    val first = prompt(DEVICE_CREDENTIAL)
                                    when {
                                        first != "verified" -> first
                                        request != activity.dcApi.activeId() || activity.isFinishing -> "cancelled"
                                        else -> prompt(BIOMETRIC_STRONG)
                                    }
                                } ?: "cancelled"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: RuntimeException) {
                            status = "failed"
                        } finally {
                            send(if (request == activity.dcApi.activeId() && !activity.isFinishing) status else "cancelled")
                        }
                    }
                active = id to job
            }
        }
    }

    private suspend fun prompt(
        authenticator: Int,
        disclosure: JSONObject? = null,
    ): String =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val lock = authenticator == DEVICE_CREDENTIAL
            val builder =
                BiometricPrompt
                    .Builder(activity)
                    .setAllowedAuthenticators(authenticator)
                    .setTitle(activity.getString(if (lock) R.string.confirm_screen_lock else R.string.confirm_biometrics))

            if (disclosure != null) {
                val host = disclosure.getString("host")
                val summary = disclosure.getString("summary")
                require(host.length in 1..48 && summary.length in 1..80)
                builder
                    .setTitle(activity.getString(R.string.share_with, host))
                    .setSubtitle(summary)
                    .setConfirmationRequired(true)
                if (disclosure.getBoolean("unregistered")) builder.setDescription(activity.getString(R.string.unregistered_requester))
            }

            fun finish(status: String) {
                if (continuation.isActive) continuation.resume(status)
            }

            if (!lock) {
                builder.setNegativeButton(activity.getString(android.R.string.cancel), activity.mainExecutor) { _, _ -> finish("cancelled") }
            }
            builder.build().authenticate(
                signal,
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        val expected =
                            if (lock) BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL else BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC
                        finish(if (result.authenticationType == expected) "verified" else "failed")
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        finish(
                            when (errorCode) {
                                BiometricPrompt.BIOMETRIC_ERROR_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> "cancelled"
                                else -> "failed"
                            },
                        )
                    }
                },
            )
        }
}
