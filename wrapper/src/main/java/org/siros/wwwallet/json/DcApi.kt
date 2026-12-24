package org.siros.wwwallet.json

import android.content.res.Resources
import kotlinx.serialization.Serializable
import uniffi.engine_adapter_sdk.PickerField
import uniffi.engine_adapter_sdk.PickerFormat
import uniffi.engine_adapter_sdk.PickerGroup
import uniffi.engine_adapter_sdk.PickerShape
import java.util.Locale

// Credential Manager uses the system language even when the wallet has an app-specific locale.
internal val dcApiLocale: Locale
    get() = Resources.getSystem().configuration.locales[0] ?: Locale.ENGLISH

@Serializable
data class DcApiCredential(
    val id: String,
    val format: String,
    val display: DcApiDisplay,
    val docType: String? = null,
    val verifiableCredentialType: String? = null,
    val ancestors: List<String> = emptyList(),
    // Assigned by the wrapper. Older stored entries have only the local wallet ID.
    val reference: String? = null,
    // A wallet-local instance only for single-copy batches. Never sent to the registry.
    val credentialId: String? = null,
    val shape: DcApiShape? = null,
) {
    internal fun group(icon: ByteArray): PickerGroup? {
        val (kind, type) =
            when (format) {
                "sd-jwt" -> PickerFormat.SD_JWT to verifiableCredentialType
                "mdoc" -> PickerFormat.MDOC to docType
                else -> return null
            }
        if (type.isNullOrBlank()) return null
        val fields =
            display.claimLabels.map { (path, labels) ->
                PickerField(path, labels.localized("").takeIf(String::isNotBlank))
            }
        val types = if (kind == PickerFormat.SD_JWT) listOf(type) + ancestors else listOf(type)
        return PickerGroup(
            kind,
            types,
            display.titles.localized(display.title),
            display.subtitles.localized("").ifBlank { display.subtitle },
            icon,
            listOf(requireNotNull(reference)),
            fields,
            shape?.let { PickerShape(it.ordinary, it.systems) },
        )
    }
}

@Serializable
data class DcApiShape(
    val ordinary: Boolean,
    val systems: List<String>,
)

@Serializable
data class DcApiDisplay(
    val title: String,
    val subtitle: String?,
    val subtitles: Map<String, String> = emptyMap(),
    val titles: Map<String, String>? = null,
    val claimLabels: Map<String, Map<String, String>> = emptyMap(),
)

private fun Map<String, String>?.localized(fallback: String): String {
    val locale = dcApiLocale
    val labels = orEmpty().mapKeys { it.key.lowercase() }

    fun label(language: String) = labels[language] ?: labels.entries.firstOrNull { it.key.substringBefore('-') == language }?.value

    return labels[locale.toLanguageTag().lowercase()]
        ?: label(locale.language)
        ?: labels[""]
        ?: label("en")
        ?: fallback
}
