package org.siros.wwwallet.bridging

import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.siros.wwwallet.json.DcApiRequest
import kotlin.uuid.Uuid

// Activity events and the JavascriptInterface reader run on different threads.
internal class PendingDcApiRequest<T : Any> {
    private var request: T? = null
    private var requestId: String? = null
    private var envelope: String? = null
    private var readById = false
    private var legacyId: String? = null

    @Synchronized
    fun begin(
        request: T,
        origin: String,
        input: DcApiRequest,
    ): String {
        clear()
        require(origin.isNotBlank())
        this.request = request
        envelope =
            buildJsonObject {
                put("verifiedOrigin", origin)
                put("protocol", input.protocol)
                put("data", input.data)
                input.shown?.let { put("shown", it) }
                input.selection?.let { slots ->
                    putJsonArray("selection") {
                        for (slot in slots) {
                            addJsonObject {
                                put("queryIndex", slot.queryIndex.toLong())
                                put("credentialId", slot.credentialId)
                            }
                        }
                    }
                }
            }.toString()
        return Uuid.random().toHexDashString().also { requestId = it }
    }

    @Synchronized
    fun activeId(): String? = requestId

    @Synchronized
    fun read(id: String): String? {
        if (id != requestId) return null
        readById = true
        return envelope
    }

    @Synchronized
    fun legacyPage(id: String?) {
        legacyId = id
    }

    @Synchronized
    fun take(id: String?): T? {
        val active = requestId ?: return null
        if (readById) {
            if (id != active) return null
        } else if (id != null || legacyId != active) {
            return null
        }
        return request.also { clear() }
    }

    @Synchronized
    fun clear() {
        request = null
        requestId = null
        envelope = null
        readById = false
        legacyId = null
    }
}
