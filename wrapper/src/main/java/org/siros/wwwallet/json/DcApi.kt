package org.siros.wwwallet.json

import android.content.res.Resources
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import androidx.credentials.registry.digitalcredentials.mdoc.MdocEntry
import androidx.credentials.registry.digitalcredentials.mdoc.MdocField
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtClaim
import androidx.credentials.registry.digitalcredentials.sdjwt.SdJwtEntry
import androidx.credentials.registry.provider.digitalcredentials.VerificationEntryDisplayProperties
import androidx.credentials.registry.provider.digitalcredentials.VerificationFieldDisplayProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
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
    val fields: List<DcApiField>? = null,
    val verifiableCredentialType: String? = null,
    val claims: List<DcApiClaim>? = null,
    @Transient
    var bitmap: Bitmap = createBitmap(1, 1),
) {
    val sdJwt: SdJwtEntry?
        get() {
            if (format != "sd-jwt") return null

            val verifiableCredentialType = verifiableCredentialType ?: return null
            val claims =
                claims?.map {
                    SdJwtClaim(it.path.split("."), it.value.toNativeValue(), setOf(it.displayProperties))
                } ?: return null

            return SdJwtEntry(verifiableCredentialType, claims, setOf(displayProperties), id)
        }

    val mDoc: MdocEntry?
        get() {
            if (format != "mdoc") return null

            val docType = docType ?: return null

            val fields =
                fields?.map {
                    MdocField(
                        it.namespace,
                        it.identifier,
                        it.value?.toNativeValue(),
                        setOf(it.displayProperties),
                    )
                }

            // Deprecated: Remove once all clients send `fields`.
            val claims =
                claims?.map {
                    MdocField(
                        it.path.substringBeforeLast("."),
                        it.path.substringAfterLast("."),
                        it.value.toNativeValue(),
                        setOf(it.displayProperties),
                    )
                }

            val merged = (fields ?: emptyList()) + (claims ?: emptyList())

            if (merged.isEmpty()) {
                return null
            }

            return MdocEntry(docType, merged, setOf(displayProperties), id)
        }

    val displayProperties: VerificationEntryDisplayProperties
        get() = VerificationEntryDisplayProperties(display.titles.localized(display.title), display.subtitle, bitmap)
}

@Serializable
data class DcApiDisplay(
    val title: String,
    val subtitle: String?,
    val titles: Map<String, String>? = null,
)

private fun Map<String, String>?.localized(fallback: String): String {
    val locale = dcApiLocale
    val labels = orEmpty().mapKeys { it.key.lowercase() }

    fun label(language: String) = labels[language] ?: labels.entries.firstOrNull { it.key.substringBefore('-') == language }?.value

    return labels[locale.toLanguageTag().lowercase()]
        ?: label(locale.language)
        ?: label("en")
        ?: labels.values.firstOrNull()
        ?: fallback
}

@Serializable
data class DcApiField(
    val namespace: String,
    val identifier: String,
    val value: JsonElement?,
    val display: Map<String, String>?,
) {
    val displayProperties
        get() = createDisplayProperties(display, value, identifier)

    companion object {
        fun createDisplayProperties(
            display: Map<String, String>?,
            value: JsonElement?,
            fallback: String,
        ): VerificationFieldDisplayProperties {
            val valueString = if (value is JsonPrimitive) value.contentOrNull else value?.toString()

            return VerificationFieldDisplayProperties(display.localized(fallback), valueString)
        }
    }
}

@Serializable
data class DcApiClaim(
    val path: String,
    val value: JsonElement,
    val display: Map<String, String>,
) {
    val displayProperties
        get() = DcApiField.createDisplayProperties(display, value, path.substringAfterLast("."))
}

fun JsonElement.toNativeValue(): Any? =
    when (this) {
        is JsonNull -> null
        is JsonPrimitive -> {
            if (isString) {
                content
            } else {
                booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
            }
        }
        is JsonArray -> map { it.toNativeValue() }
        is JsonObject -> mapValues { it.value.toNativeValue() }
    }
