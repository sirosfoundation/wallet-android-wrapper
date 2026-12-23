package org.siros.test.authenticator

import android.app.Activity
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.widget.TextView
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.provider.PendingIntentHandler
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class Confirm : Activity() {
    private companion object {
        val busy = AtomicBoolean()
    }
    private val scope = CoroutineScope(Dispatchers.Main.immediate)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setResult(RESULT_CANCELED)
        if (state != null || !busy.compareAndSet(false, true)) {
            finish()
            return
        }
        setContentView(TextView(this).apply {
            text = "Local test passkey\nlocalhost"
            gravity = android.view.Gravity.CENTER
        })
        scope.launch {
            try {
                withTimeout(90_000) {
                    when (intent.action) {
                        CREATE -> createPasskey()
                        GET -> usePasskey()
                    }
                }
            } catch (_: CancellationException) {
                phase("operation_cancelled")
            } catch (_: java.security.GeneralSecurityException) {
                phase("keystore_declined")
            } catch (_: org.json.JSONException) {
                phase("invalid_request")
            } catch (_: Exception) {
                phase("operation_declined")
            } finally {
                busy.set(false)
                finish()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun createPasskey() {
        phase("create_begin")
        val request = checkNotNull(PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent))
        val options = request.callingRequest as CreatePublicKeyCredentialRequest
        val origin = verifyCaller(request.callingAppInfo, options.clientDataHash)
        val data = JSONObject(options.requestJson)
        check(data.getJSONObject("rp").getString("id") == RP)
        check(!fixture.contains("id"))
        check(data.getJSONArray("pubKeyCredParams").anyEntry { it.getString("type") == "public-key" && it.getInt("alg") == -7 })
        val user = data.getJSONObject("user").getString("id")
        check(user.bytes().size in 1..64)
        val id = ByteArray(32).also { SecureRandom().nextBytes(it) }.b64()
        val key = Passkey(id, user)
        var committed = false
        try {
            val response = key.respond(data, true, origin, options.clientDataHash, ::verify)
            check(verifyCaller(request.callingAppInfo, options.clientDataHash) == origin)
            val result = Intent()
            PendingIntentHandler.setCreateCredentialResponse(result, CreatePublicKeyCredentialResponse(response))
            check(fixture.edit().putString("id", id).putString("user", user).commit())
            committed = true
            setResult(RESULT_OK, result)
            phase("create_complete")
        } finally {
            if (!committed) key.remove()
        }
    }

    private suspend fun usePasskey() {
        phase("get_begin")
        val request = checkNotNull(PendingIntentHandler.retrieveProviderGetCredentialRequest(intent))
        val option = request.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().single()
        val origin = verifyCaller(request.callingAppInfo, option.clientDataHash)
        val data = JSONObject(option.requestJson)
        check(data.getString("rpId") == RP)
        val id = checkNotNull(fixture.getString("id", null))
        val user = checkNotNull(fixture.getString("user", null))
        val allowed = data.optJSONArray("allowCredentials")
        check(allowed == null || allowed.length() == 0 || allowed.anyEntry {
            it.getString("type") == "public-key" && it.getString("id").bytes().contentEquals(id.bytes())
        })
        val response = Passkey(id, user).respond(data, false, origin, option.clientDataHash, ::verify)
        check(verifyCaller(request.callingAppInfo, option.clientDataHash) == origin)
        val result = Intent()
        PendingIntentHandler.setGetCredentialResponse(result, GetCredentialResponse(PublicKeyCredential(response)), request)
        setResult(RESULT_OK, result)
        phase("get_complete")
    }

    private fun JSONArray.anyEntry(test: (JSONObject) -> Boolean) = (0 until length()).any { test(getJSONObject(it)) }

    private suspend fun verify(operation: BiometricPrompt.CryptoObject): Unit = suspendCancellableCoroutine { wait ->
        val stop = CancellationSignal()
        wait.invokeOnCancellation { stop.cancel() }
        val prompt = BiometricPrompt.Builder(this)
            .setTitle("Verify localhost test passkey")
            .setAllowedAuthenticators(BIOMETRIC_STRONG)
            .setNegativeButton(getString(android.R.string.cancel), mainExecutor) { _, _ -> wait.cancel() }
            .build()
        phase("biometric_prompt")
        prompt.authenticate(operation, stop, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(code: Int, message: CharSequence) {
                wait.cancel()
            }

            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (!wait.isActive) return
                if (!isFinishing && !isDestroyed &&
                    result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC &&
                    result.cryptoObject === operation
                ) {
                    phase("biometric_complete")
                    wait.resume(Unit)
                } else wait.cancel()
            }
        })
    }
}
