package org.siros.wwwallet.bridging

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.siros.wwwallet.json.DcApiRequest
import org.siros.wwwallet.json.firstDcApiRequest

class PendingDcApiRequestTest {
    private val pending = PendingDcApiRequest<String>()
    private val origin = "https://verifier.example"
    private val protocol = "openid4vp-v1-unsigned"
    private val data = """{ "nonce":"a", "nonce": "b", "verifiedOrigin":"https://ignored.example", "transaction_data":["eyAgfQ"] }"""
    private val input = DcApiRequest(data, protocol)

    @Test
    fun returnsExactFirstRequestWithSeparatePlatformOrigin() {
        val raw = """{"requests":[{"data":$data,"protocol":"$protocol"},{"protocol":"another","data":{}}]}"""
        val request = requireNotNull(firstDcApiRequest(raw))
        assertEquals(input, request)
        val id = pending.begin("request", origin, request)
        assertNull(pending.read("unknown"))
        val result = Json.parseToJsonElement(requireNotNull(pending.read(id))).jsonObject
        assertEquals(data, result.getValue("data").jsonPrimitive.content)
        assertEquals(protocol, result.getValue("protocol").jsonPrimitive.content)
        assertEquals(origin, result.getValue("verifiedOrigin").jsonPrimitive.content)
    }

    @Test
    fun rejectsAmbiguousEnvelopes() {
        assertNull(firstDcApiRequest("""{"requests":[]}"""))
        for (raw in listOf(
            """{"requests":[],"requests":[]}""",
            """{"requests":[{"data":{},"protocol":"a","protocol":"b"}]}""",
            """{"requests":[{"data":{},"protocol":"a","data":{}}]}""",
            """{"requests":[{"data":null,"protocol":"a"}]}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { firstDcApiRequest(raw) }
        }
    }

    @Test
    fun onlyAClaimedIdCanCompleteItsOwnRequestOnce() {
        val first = pending.begin("first", origin, input)
        pending.read(first)
        val id = pending.begin("second", origin, input)
        assertNotEquals(first, id)
        assertNull(pending.read(first))
        assertNull(pending.take(id))
        pending.legacyPage(id)
        assertEquals(pending.read(id), pending.read(id))
        assertNull(pending.take(first))
        assertNull(pending.take(null))
        assertEquals("second", pending.take(id))
        assertNull(pending.take(id))
        assertNull(pending.read(id))
    }

    @Test
    fun legacyReplyRequiresActiveNativeCallbackPage() {
        pending.legacyPage("deep-link")
        assertNull(pending.take(null))
        val id = pending.begin("legacy", origin, input)
        pending.legacyPage("deep-link")
        assertNull(pending.take(null))
        pending.legacyPage(id)
        assertEquals("legacy", pending.take(null))
        assertNull(pending.take(null))
    }

    @Test
    fun externalNavigationInvalidatesPendingRequest() {
        val id = pending.begin("request", origin, input)
        pending.read(id)
        pending.clear()
        assertNull(pending.read(id))
        assertNull(pending.take(id))
    }
}
