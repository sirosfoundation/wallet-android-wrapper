package org.siros.wwwallet.bridging

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.registry.digitalcredentials.openid4vp.OpenId4VpRegistry
import androidx.credentials.registry.provider.RegistryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.siros.wwwallet.MainViewModel.Companion.DCAPI_CREDENTIALS_FALLBACK_URL
import org.siros.wwwallet.json.DcApiCredential
import org.siros.wwwallet.storage.Settings
import timber.log.Timber

class DcApiLocaleReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Intent.ACTION_LOCALE_CHANGED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(8_000) { updateDcApiRegistry(context.applicationContext) }
            } finally {
                pending.finish()
            }
        }
    }
}

// Registration replaces every tenant's entries. Serialize it with storage updates and locale refreshes.
private val registryLock = Mutex()

internal suspend fun updateDcApiRegistry(
    context: Context,
    callbackUrl: String? = null,
    credentials: List<DcApiCredential>? = null,
) {
    try {
        registryLock.withLock {
            val tenants = Settings.getDcApiCredentials().toMutableMap()
            if (credentials != null) {
                // Older frontends share a fallback list. Migrate matching IDs as tenants start sending a URL.
                val fallback = tenants.remove(DCAPI_CREDENTIALS_FALLBACK_URL).orEmpty().toMutableList()
                fallback.removeAll { old -> credentials.any { it.id == old.id } }
                if (callbackUrl.isNullOrBlank()) {
                    fallback.addAll(credentials)
                } else {
                    tenants[callbackUrl] = credentials
                }
                if (fallback.isNotEmpty()) tenants[DCAPI_CREDENTIALS_FALLBACK_URL] = fallback
                Settings.setDcApiCredentials(tenants)
            } else if (tenants.values.all { it.isEmpty() }) {
                return
            }

            val icon = context.packageManager.getApplicationIcon(context.packageName).toBitmap(32, 32)
            val all = tenants.values.flatten().map { it.copy(bitmap = icon) }
            val entries = all.mapNotNull { it.sdJwt } + all.mapNotNull { it.mDoc }
            RegistryManager.create(context).registerCredentials(OpenId4VpRegistry(entries, context.packageName))
            Timber.i("DC API registration succeeded")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.e(e, "DC API registration failed")
    }
}
