package org.siros.wwwallet.credentials

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Creates a key in the Android Keystore for each algorithm, signs an assertion with it and
 * checks the signature with the hash that belongs to the algorithm. On a device with
 * StrongBox, the P-384 and P-521 keys must come from the TEE.
 */
@RunWith(AndroidJUnit4::class)
class LocalContainerTest {
    private val container = LocalContainer(InstrumentationRegistry.getInstrumentation().targetContext)
    private val rpId = "es384.test.siros.org"

    private fun ByteArray.b64() = Base64.encodeToString(this, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)

    private fun String.unb64() = Base64.decode(this, Base64.URL_SAFE)

    private fun createOptions(alg: Int) =
        JSONObject()
            .put(
                "publicKey",
                JSONObject()
                    .put("rp", JSONObject().put("id", rpId))
                    .put("user", JSONObject().put("id", "dXNlcg").put("name", "user").put("displayName", "User"))
                    .put("challenge", ByteArray(32) { 1 }.b64())
                    .put("pubKeyCredParams", JSONArray().put(JSONObject().put("type", "public-key").put("alg", alg))),
            )

    private fun getOptions(credentialId: String) =
        JSONObject()
            .put(
                "publicKey",
                JSONObject()
                    .put("rpId", rpId)
                    .put("challenge", ByteArray(32) { 2 }.b64())
                    .put("allowCredentials", JSONArray().put(JSONObject().put("type", "public-key").put("id", credentialId))),
            )

    private fun createAndAssert(
        alg: Int,
        jcaAlgorithm: String,
    ) {
        var created: JSONObject? = null
        container.create(createOptions(alg), { created = it }, { throw AssertionError("create($alg) failed", it) })
        val credential = created!!
        val credentialId = credential.getString("rawId")

        try {
            val createResponse = credential.getJSONObject("response")
            assertEquals(alg, createResponse.getInt("publicKeyAlgorithm"))
            val publicKey =
                KeyFactory
                    .getInstance("EC")
                    .generatePublic(X509EncodedKeySpec(createResponse.getString("publicKey").unb64()))

            var assertion: JSONObject? = null
            container.get(getOptions(credentialId), null, { assertion = it }, { throw AssertionError("get($alg) failed", it) })
            val response = assertion!!.getJSONObject("response")

            val authenticatorData = response.getString("authenticatorData").unb64()
            val clientDataHash = MessageDigest.getInstance("SHA-256").digest(response.getString("clientDataJSON").unb64())
            val signature = response.getString("signature").unb64()

            val valid =
                Signature.getInstance(jcaAlgorithm).run {
                    initVerify(publicKey)
                    update(authenticatorData + clientDataHash)
                    verify(signature)
                }
            assertTrue("signature for COSE alg $alg must verify with $jcaAlgorithm", valid)
        } finally {
            container.delete(credentialId, {}, {})
        }
    }

    @Test
    fun es256() = createAndAssert(-7, "SHA256withECDSA")

    @Test
    fun es384() = createAndAssert(-35, "SHA384withECDSA")

    @Test
    fun es512() = createAndAssert(-36, "SHA512withECDSA")
}
