package org.siros.wwwallet

import android.content.Intent
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.provider.PendingIntentHandler
import java.util.UUID

internal class DcApiCoordinator {
    private data class Request(
        val id: String,
        val intent: Intent,
        var claimed: Boolean = false,
        var abandoned: Boolean = false,
        var result: Intent? = null,
        var receiver: ((Intent) -> Unit)? = null,
    )

    private var request: Request? = null

    fun begin(intent: Intent): String? {
        if (request != null) return null
        val id = UUID.randomUUID().toString()
        request = Request(id, intent)
        return id
    }

    fun attach(
        id: String,
        receiver: (Intent) -> Unit,
    ): Boolean {
        val current = request?.takeIf { it.id == id && !it.abandoned } ?: return false
        val result = current.result
        if (result != null) {
            request = null
            receiver(result)
        } else {
            current.receiver = receiver
        }
        return true
    }

    fun detach(id: String) {
        request?.takeIf { it.id == id }?.receiver = null
    }

    fun claim(id: String): Intent? {
        val current = request?.takeIf { it.id == id && !it.claimed && !it.abandoned } ?: return null
        current.claimed = true
        return current.intent
    }

    fun complete(
        id: String,
        result: Intent,
    ) {
        val current = request?.takeIf { it.id == id } ?: return
        val receiver = current.receiver
        when {
            current.abandoned -> request = null
            receiver != null -> {
                request = null
                receiver(result)
            }
            else -> current.result = result
        }
    }

    fun abandon(id: String) {
        val current = request?.takeIf { it.id == id } ?: return
        if (!current.claimed || current.result != null) {
            request = null
        } else {
            // The frontend response has no request ID; do not route a late response to a new caller.
            current.abandoned = true
            current.receiver = null
        }
    }

    fun walletDestroyed(
        id: String,
        message: String,
    ) {
        val current = request?.takeIf { it.id == id } ?: return
        if (current.abandoned) {
            request = null
        } else {
            complete(id, errorResult(message))
        }
    }

    companion object {
        val instance = DcApiCoordinator()

        fun errorResult(message: String): Intent =
            Intent().also {
                PendingIntentHandler.setGetCredentialException(it, GetCredentialUnknownException(message))
            }
    }
}
