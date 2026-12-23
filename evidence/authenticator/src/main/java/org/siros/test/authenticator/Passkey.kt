package org.siros.test.authenticator

import android.hardware.biometrics.BiometricPrompt.CryptoObject
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.upokecenter.cbor.CBORObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import org.json.JSONArray
import org.json.JSONObject

// One disposable, device-bound credential. The only persisted app state is its random ID and user handle.
internal class Passkey(private val id: String, private val user: String) {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val signing = "ci.sign.$id"
    private val prf = "ci.prf.$id"

    private fun spec(alias: String) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
        .setDigests(KeyProperties.DIGEST_SHA256)
        .setUserAuthenticationRequired(true)
        .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        .setInvalidatedByBiometricEnrollment(true)

    fun remove() {
        store.deleteEntry(signing)
        store.deleteEntry(prf)
    }

    private fun generate(): ECPublicKey {
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
            init(spec(prf).setKeySize(256).build())
            generateKey()
        }
        return KeyPairGenerator.getInstance("EC", "AndroidKeyStore").run {
            initialize(spec(signing).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).build())
            generateKeyPair().public as ECPublicKey
        }
    }

    suspend fun respond(
        options: JSONObject,
        create: Boolean,
        origin: String,
        clientHash: ByteArray?,
        verify: suspend (CryptoObject) -> Unit,
    ): String {
        val challenge = options.getString("challenge")
        require(challenge.bytes().size in 16..1024)
        val client = JSONObject()
            .put("type", if (create) "webauthn.create" else "webauthn.get")
            .put("challenge", challenge)
            .put("origin", origin)
            .put("crossOrigin", false)
        if (origin.startsWith("android:")) client.put("androidPackageName", "org.siros.wwwallet.debug")
        val clientData = client.toString().encodeToByteArray()
        val key = if (create) generate() else null
        val extensions = JSONObject()
        val input = options.optJSONObject("extensions")?.optJSONObject("prf")
        val eval = input?.optJSONObject("evalByCredential")?.optJSONObject(id) ?: input?.optJSONObject("eval")
        phase(when {
            input == null -> "prf_absent"
            eval == null -> "prf_probe"
            else -> "prf_requested"
        })

        suspend fun evaluate(salt: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256").apply { init(store.getKey(prf, null)) }
            verify(CryptoObject(mac))
            return mac.doFinal(salt)
        }

        if (create && eval == null) {
            // Gate a new resident credential even when the caller only probes PRF support.
            evaluate(challenge.bytes().sha256()).fill(0)
        }
        if (input != null) {
            val output = JSONObject()
            if (create) output.put("enabled", true)
            if (eval != null) {
                val results = JSONObject()
                for (field in listOf("first", "second")) {
                    if (field == "second" && !eval.has(field)) continue
                    // WebAuthn §10.1.4 and CTAP hmac-secret, with a UV-only Android Keystore key.
                    val salt = ("WebAuthn PRF\u0000".encodeToByteArray() + eval.getString(field).bytes()).sha256()
                    results.put(field, evaluate(salt).b64())
                }
                output.put("results", results)
                phase("prf_complete")
            }
            extensions.put("prf", output)
        }

        val response = JSONObject()
        if (clientHash == null) response.put("clientDataJSON", clientData.b64())
        val rpHash = RP.encodeToByteArray().sha256()
        if (key != null) {
            // None attestation. Include UP, UV and attested credential data after fresh verification.
            val cose = CBORObject.NewMap()
                .Add(1, 2).Add(3, -7).Add(-1, 1)
                .Add(-2, (ByteArray(32) + key.w.affineX.toByteArray()).takeLast(32).toByteArray())
                .Add(-3, (ByteArray(32) + key.w.affineY.toByteArray()).takeLast(32).toByteArray())
            val auth = rpHash + byteArrayOf(0x45) + ByteArray(4 + 16) + byteArrayOf(0, 32) + id.bytes() + cose.EncodeToBytes()
            val attestation = CBORObject.NewMap().Add("fmt", "none").Add("attStmt", CBORObject.NewMap()).Add("authData", auth)
            response.put("attestationObject", attestation.EncodeToBytes().b64())
            response.put("transports", JSONArray().put("internal"))
            response.put("authenticatorData", auth.b64()).put("publicKey", key.encoded.b64()).put("publicKeyAlgorithm", -7)
        } else {
            val auth = rpHash + byteArrayOf(0x05) + ByteArray(4)
            val signature = Signature.getInstance("SHA256withECDSA").apply {
                initSign(store.getKey(signing, null) as PrivateKey)
            }
            verify(CryptoObject(signature))
            signature.update(auth + (clientHash ?: clientData.sha256()))
            response.put("authenticatorData", auth.b64()).put("signature", signature.sign().b64()).put("userHandle", user)
        }
        return JSONObject().put("id", id).put("rawId", id).put("type", "public-key")
            .put("authenticatorAttachment", "platform")
            .put("response", response).put("clientExtensionResults", extensions).toString()
    }
}
