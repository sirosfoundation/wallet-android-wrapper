package org.siros.wwwallet.credentials

import android.security.keystore.KeyProperties.DIGEST_SHA256
import android.security.keystore.KeyProperties.DIGEST_SHA384
import android.security.keystore.KeyProperties.DIGEST_SHA512
import android.security.keystore.KeyProperties.KEY_ALGORITHM_EC
import java.security.AlgorithmParameters
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.AlgorithmParameterSpec
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec

/**
 * COSE algorithms the [LocalContainer] authenticator can create keys for and sign with.
 *
 * This is the one place that maps an algorithm to its key parameters, digest and
 * signature scheme. Each entry carries the digest its signatures use, so a key is
 * never signed with a hash that does not belong to its algorithm.
 */
internal enum class LocalKeyAlgorithm(
    /** COSE algorithm identifier (IANA COSE Algorithms registry). */
    val coseId: Int,
    val keyAlgorithm: String,
    private val curveName: String,
    /** The Android Keystore digest the key must be authorised for. */
    val digest: String,
    /** The JCA signature algorithm for WebAuthn signatures made with this key. */
    val signatureAlgorithm: String,
    /** StrongBox implementations are only required to support P-256. */
    private val strongBoxSupported: Boolean,
) {
    ES256(-7, KEY_ALGORITHM_EC, "secp256r1", DIGEST_SHA256, "SHA256withECDSA", strongBoxSupported = true),
    ES384(-35, KEY_ALGORITHM_EC, "secp384r1", DIGEST_SHA384, "SHA384withECDSA", strongBoxSupported = false),
    ES512(-36, KEY_ALGORITHM_EC, "secp521r1", DIGEST_SHA512, "SHA512withECDSA", strongBoxSupported = false),
    ;

    val keyGenParameterSpec: AlgorithmParameterSpec
        get() = ECGenParameterSpec(curveName)

    /** Whether a new key for this algorithm goes into StrongBox; otherwise it is generated in the TEE. */
    fun useStrongBox(deviceHasStrongBox: Boolean): Boolean = deviceHasStrongBox && strongBoxSupported

    fun sign(
        privateKey: PrivateKey,
        data: ByteArray,
    ): ByteArray =
        Signature.getInstance(signatureAlgorithm).run {
            initSign(privateKey)
            update(data)
            sign()
        }

    private fun matches(params: ECParameterSpec): Boolean {
        val named =
            AlgorithmParameters
                .getInstance("EC")
                .apply { init(ECGenParameterSpec(curveName)) }
                .getParameterSpec(ECParameterSpec::class.java)
        return named.curve == params.curve &&
            named.generator == params.generator &&
            named.order == params.order &&
            named.cofactor == params.cofactor
    }

    companion object {
        fun fromCoseId(coseId: Int): LocalKeyAlgorithm? = entries.firstOrNull { it.coseId == coseId }

        /**
         * Picks the first algorithm in the relying party's preference order that this
         * authenticator supports. Throws when there is none.
         */
        fun select(requested: List<Int>): LocalKeyAlgorithm =
            requested.firstNotNullOfOrNull { fromCoseId(it) }
                ?: throw IllegalArgumentException("No supported algorithm found in pubKeyCredParams: $requested")

        /** The algorithm a stored key was created for, read from the key's curve. */
        fun forPublicKey(publicKey: PublicKey): LocalKeyAlgorithm {
            val params =
                (publicKey as? ECPublicKey)?.params
                    ?: throw IllegalArgumentException("Unsupported key type: ${publicKey.algorithm}")
            return entries.firstOrNull { it.keyAlgorithm == KEY_ALGORITHM_EC && it.matches(params) }
                ?: throw IllegalArgumentException("Unsupported EC curve: ${params.curve}")
        }
    }
}
