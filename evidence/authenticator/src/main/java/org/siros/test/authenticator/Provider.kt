package org.siros.test.authenticator

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.os.Build
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.os.SystemClock
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.provider.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject

internal fun phase(label: String) {
    android.util.Log.i("LoopbackPasskey", label)
}

internal const val RP = "localhost"
internal const val WEB_ORIGIN = "https://localhost:17443"
internal const val CREATE = "org.siros.test.authenticator.CREATE"
internal const val GET = "org.siros.test.authenticator.GET"
private const val WALLET = "org.siros.wwwallet.debug"
private const val MAX_AGE = 3_600_000L

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
internal fun ByteArray.b64() = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun String.bytes() = Base64.getUrlDecoder().decode(this)
internal val Context.fixture get() = getSharedPreferences("ci-localhost", Context.MODE_PRIVATE)

private fun Context.installedPin(): String {
    check(BuildConfig.DEBUG && BuildConfig.WALLET_CERT.length == 64)
    check(Build.VERSION.SDK_INT == 37 && Build.HARDWARE == "ranchu")
    check(Build.PRODUCT.startsWith("sdk_gphone") && Build.SUPPORTED_ABIS.first() == "x86_64")
    check(SystemClock.elapsedRealtime() < MAX_AGE)
    check(System.currentTimeMillis() - BuildConfig.BUILT_AT in -60000L..MAX_AGE)
    check(getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true)
    check(getSystemService(BiometricManager::class.java)?.canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS)
    val wallet = packageManager.getPackageInfo(WALLET, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
    check(wallet.applicationInfo!!.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    val digest = wallet.signingInfo!!.apkContentsSigners.single().toByteArray().sha256()
    check(digest.toHexString() == BuildConfig.WALLET_CERT)
    return digest.b64()
}

// Only trust the per-run issuer-pinned debug app. Never accept browser or external caller credentials.
internal fun Context.verifyCaller(caller: CallingAppInfo, clientDataHash: ByteArray?): String {
    val pin = installedPin()
    check(caller.packageName == WALLET)
    check(caller.signingInfo.apkContentsSigners.single().toByteArray().sha256().b64() == pin)
    val fingerprint = BuildConfig.WALLET_CERT.chunked(2).joinToString(":").uppercase()
    val privileged = """{"apps":[{"type":"android","info":{"package_name":"$WALLET","signatures":[{"build":"release","cert_fingerprint_sha256":"$fingerprint"}]}}]}"""
    val origin = caller.getOrigin(privileged)
    if (origin != null) {
        if (origin != WEB_ORIGIN) phase("declined_origin")
        check(origin == WEB_ORIGIN)
        check(clientDataHash == null || clientDataHash.size == 32)
        phase(if (clientDataHash == null) "loopback_origin" else "loopback_origin_hashed")
        return origin
    }
    if (clientDataHash != null) phase("declined_unbound_client_hash")
    check(clientDataHash == null)
    phase("pinned_debug_app")
    return "android:apk-key-hash:$pin"
}

class Provider : CredentialProviderService() {
    private fun entry(action: String) = PendingIntent.getActivity(
        this, SecureRandom().nextInt(), Intent(this, Confirm::class.java).setAction(action),
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // Android may withhold the package at query time. No account data or key access at this stage.
    private fun query(caller: CallingAppInfo?, hash: ByteArray?) {
        if (caller != null) verifyCaller(caller, hash) else installedPin()
    }

    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>,
    ) {
        val result = BeginCreateCredentialResponse.Builder()
        runCatching {
            val option = request as BeginCreatePublicKeyCredentialRequest
            phase("create_query")
            if (JSONObject(option.requestJson).getJSONObject("rp").getString("id") != RP) return@runCatching
            query(request.callingAppInfo, option.clientDataHash)
            if (!cancellationSignal.isCanceled && (request.callingAppInfo == null || !fixture.contains("id"))) {
                phase("create_offer")
                result.addCreateEntry(CreateEntry.Builder("SIROS loopback test", entry(CREATE)).build())
            }
        }.onFailure { phase("query_declined") }
        callback.onResult(result.build())
    }

    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>,
    ) {
        val result = BeginGetCredentialResponse.Builder()
        runCatching {
            val option = request.beginGetCredentialOptions.filterIsInstance<BeginGetPublicKeyCredentialOption>().single()
            phase("get_query")
            if (JSONObject(option.requestJson).getString("rpId") != RP) return@runCatching
            query(request.callingAppInfo, option.clientDataHash)
            if (!cancellationSignal.isCanceled && (request.callingAppInfo == null || fixture.contains("id"))) {
                phase("get_offer")
                result.addCredentialEntry(PublicKeyCredentialEntry(this, "SIROS loopback test", entry(GET), option))
            }
        }.onFailure { phase("query_declined") }
        callback.onResult(result.build())
    }

    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>,
    ) = callback.onResult(null)
}
