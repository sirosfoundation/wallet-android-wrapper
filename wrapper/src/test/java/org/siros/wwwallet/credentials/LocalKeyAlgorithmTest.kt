package org.siros.wwwallet.credentials

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class LocalKeyAlgorithmTest {
    private fun ecKeyPair(curve: String): KeyPair =
        KeyPairGenerator
            .getInstance("EC")
            .apply { initialize(ECGenParameterSpec(curve)) }
            .generateKeyPair()

    private fun verifies(
        jcaAlgorithm: String,
        keyPair: KeyPair,
        data: ByteArray,
        signature: ByteArray,
    ): Boolean =
        Signature.getInstance(jcaAlgorithm).run {
            initVerify(keyPair.public)
            update(data)
            verify(signature)
        }

    @Test
    fun signsEachAlgorithmWithItsOwnHash() {
        val data = "authenticatorData || clientDataHash".toByteArray()
        val cases =
            listOf(
                Triple(-7, "secp256r1", "SHA256withECDSA"),
                Triple(-35, "secp384r1", "SHA384withECDSA"),
                Triple(-36, "secp521r1", "SHA512withECDSA"),
            )

        for ((coseId, curve, expectedJca) in cases) {
            val keyPair = ecKeyPair(curve)
            val algorithm = LocalKeyAlgorithm.forPublicKey(keyPair.public)
            assertEquals(coseId, algorithm.coseId)

            val signature = algorithm.sign(keyPair.private, data)
            assertTrue("$coseId must verify with $expectedJca", verifies(expectedJca, keyPair, data, signature))
        }
    }

    @Test
    fun es384SignatureIsNotSha256() {
        val data = "payload".toByteArray()
        val keyPair = ecKeyPair("secp384r1")
        val signature = LocalKeyAlgorithm.forPublicKey(keyPair.public).sign(keyPair.private, data)
        assertFalse(verifies("SHA256withECDSA", keyPair, data, signature))
    }

    @Test
    fun selectsFirstSupportedAlgorithmInRequestedOrder() {
        assertEquals(LocalKeyAlgorithm.ES384, LocalKeyAlgorithm.select(listOf(-35, -7)))
        assertEquals(LocalKeyAlgorithm.ES256, LocalKeyAlgorithm.select(listOf(-7, -35)))
    }

    @Test
    fun doesNotOfferRs256() {
        assertEquals(LocalKeyAlgorithm.ES256, LocalKeyAlgorithm.select(listOf(-257, -7)))
        assertThrows(IllegalArgumentException::class.java) { LocalKeyAlgorithm.select(listOf(-257)) }
        assertThrows(IllegalArgumentException::class.java) { LocalKeyAlgorithm.select(emptyList()) }
    }

    @Test
    fun onlyP256KeysUseStrongBox() {
        assertTrue(LocalKeyAlgorithm.ES256.useStrongBox(deviceHasStrongBox = true))
        assertFalse(LocalKeyAlgorithm.ES384.useStrongBox(deviceHasStrongBox = true))
        assertFalse(LocalKeyAlgorithm.ES512.useStrongBox(deviceHasStrongBox = true))
        assertFalse(LocalKeyAlgorithm.ES256.useStrongBox(deviceHasStrongBox = false))
    }

    @Test
    fun keyAuthorisedOnlyForItsOwnDigest() {
        assertEquals("SHA-256", LocalKeyAlgorithm.ES256.digest)
        assertEquals("SHA-384", LocalKeyAlgorithm.ES384.digest)
        assertEquals("SHA-512", LocalKeyAlgorithm.ES512.digest)
    }
}
