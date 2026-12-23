package org.siros.wwwallet.bridging

import androidx.credentials.registry.provider.SelectedCredential
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.siros.wwwallet.json.DcApiRequest
import org.siros.wwwallet.json.selectedDcApiRequest
import uniffi.engine_adapter_sdk.PickerSlot

class PendingDcApiRequestTest {
    private val pending = PendingDcApiRequest<String>()
    private val origin = "https://verifier.example"
    private val protocol = "openid4vp-v1-unsigned"
    private val data = """{ "nonce":"a", "nonce": "b", "verifiedOrigin":"https://ignored.example", "transaction_data":["eyAgfQ"] }"""
    private val input = DcApiRequest(data, protocol)
    private val legacy = listOf(SelectedCredential("42", null))

    @Test
    fun returnsExactSingleRequestWithSeparatePlatformOrigin() {
        val raw = """{"requests":[{"data":$data,"protocol":"$protocol"}]}"""
        val request = requireNotNull(selectedDcApiRequest(raw, legacy))
        assertEquals(input, request)
        val id = pending.begin("request", origin, request)
        assertNull(pending.read("unknown"))
        val result = Json.parseToJsonElement(requireNotNull(pending.read(id))).jsonObject
        assertEquals(data, result.getValue("data").jsonPrimitive.content)
        assertEquals(protocol, result.getValue("protocol").jsonPrimitive.content)
        assertEquals(origin, result.getValue("verifiedOrigin").jsonPrimitive.content)
        assertNull(result["selection"])
    }

    @Test
    fun preservesExactPickerSlotsInSelectionOrder() {
        val slots = listOf(PickerSlot(2u, "101"), PickerSlot(0u, "102"))
        val id = pending.begin("request", origin, input.copy(selection = slots))
        val result = Json.parseToJsonElement(requireNotNull(pending.read(id))).jsonObject
        assertEquals(
            Json.parseToJsonElement("""[{"queryIndex":2,"credentialId":"101"},{"queryIndex":0,"credentialId":"102"}]"""),
            result["selection"],
        )
    }

    @Test
    fun multipleRequestsRequireOneConsistentPickerIndex() {
        val raw = """{"requests":[{"protocol":"another","data":{}},{"data":$data,"protocol":"$protocol"}]}"""
        val second = SelectedCredential("42", """{"claims":[["given_name"]],"dc_request_index":1,"dcql_cred_id":"pid"}""")
        val other = SelectedCredential("43", """{"dc_request_index":0}""")
        assertEquals(input, selectedDcApiRequest(raw, listOf(second)))
        assertNull(selectedDcApiRequest(raw, legacy))
        assertNull(selectedDcApiRequest(raw, legacy + second))
        assertNull(selectedDcApiRequest(raw, listOf(second, other)))
        assertNull(selectedDcApiRequest(raw, listOf(SelectedCredential("42", """{"dc_request_index":2}"""))))
        assertThrows(IllegalArgumentException::class.java) {
            selectedDcApiRequest(raw, listOf(SelectedCredential("42", """{"dc_request_index":"1"}""")))
        }
    }

    @Test
    fun rejectsAmbiguousEnvelopes() {
        assertNull(selectedDcApiRequest("""{"requests":[]}""", legacy))
        for (raw in listOf(
            """{"requests":[],"requests":[]}""",
            """{"requests":[{"data":{},"protocol":"a","protocol":"b"}]}""",
            """{"requests":[{"data":{},"protocol":"a","data":{}}]}""",
            """{"requests":[{"data":null,"protocol":"a"}]}""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { selectedDcApiRequest(raw, legacy) }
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
