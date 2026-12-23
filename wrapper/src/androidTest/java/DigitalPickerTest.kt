package org.siros.wwwallet

import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.CredentialManager
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.registry.digitalcredentials.openid4vp.OpenId4VpRegistry
import androidx.credentials.registry.provider.RegistryManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.siros.wwwallet.json.DcApiClaim
import org.siros.wwwallet.json.DcApiCredential
import org.siros.wwwallet.json.DcApiDisplay
import org.siros.wwwallet.storage.Settings
import java.io.File

private const val REQUEST = """
{"requests":[{"protocol":"openid4vp-v1-unsigned","data":{
  "response_type":"vp_token","response_mode":"dc_api","nonce":"T25seUZvclRlc3RzMTIzNDU2Nzg5MA",
  "dcql_query":{"credentials":[{"id":"identity","format":"dc+sd-jwt",
    "meta":{"vct_values":["urn:eudi:pid:1"]},"claims":[{"path":["given_name"]}]}]}
}}]}
"""

@RunWith(AndroidJUnit4::class)
class DigitalPickerTest {
    @OptIn(ExperimentalDigitalCredentialApi::class)
    @Test
    fun opensDigitalCredentialPicker() {
        val args = InstrumentationRegistry.getArguments()
        val language = args.getString("disposablePlay")
        assumeTrue(language != null)
        val config = Resources.getSystem().configuration
        check(config.locales[0].language == language)
        check(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 37 && Build.HARDWARE == "ranchu")
        check("x86_64" in Build.SUPPORTED_ABIS && Build.PRODUCT.startsWith("sdk_gphone"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        val titles =
            mapOf(
                "en" to "Test identity",
                "sv" to "ID-kort",
                "fi" to "Henkilökortti",
                "el" to "Δελτίο ταυτότητας",
                "pt" to "Documento de identificação",
            )
        val labels = mapOf("en" to "Given name", "sv" to "Förnamn", "fi" to "Etunimi", "el" to "Όνομα", "pt" to "Nome próprio")
        val entry =
            DcApiCredential(
                id = "42",
                format = "sd-jwt",
                display = DcApiDisplay("ID", "Example Issuer", titles),
                verifiableCredentialType = "urn:eudi:pid:1",
                claims = listOf(DcApiClaim("given_name", JsonNull, labels)),
                bitmap = context.packageManager.getApplicationIcon(context.packageName).toBitmap(32, 32),
            )
        // Use the empty debug activity and never open the hosted wallet.
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            scenario.onActivity { activity = it }
            runBlocking {
                withTimeout(60_000) {
                    check(Settings.getDcApiCredentials().isEmpty())
                    val registry = OpenId4VpRegistry(listOf(checkNotNull(entry.sdJwt)), context.packageName)
                    RegistryManager.create(context).registerCredentials(registry)
                    val request = GetCredentialRequest(listOf(GetDigitalCredentialOption(REQUEST.trim())))
                    val pending =
                        launch(Dispatchers.Main) {
                            CredentialManager.create(activity).getCredential(activity, request)
                            error("No credential should have been selected")
                        }
                    try {
                        val ui = instrumentation.uiAutomation
                        // The OS controls the accessibility grouping and wording of the sheet.
                        val owners = setOf("com.android.credentialmanager", "com.google.android.gms", "com.google.android.credentialmanager", "com.android.systemui")
                        delay(2_000)
                        repeat(20) {
                            val root = ui.rootInActiveWindow
                            if (root != null && root.packageName.toString() in owners) {
                                delay(1_000)
                                if (ui.rootInActiveWindow?.windowId == root.windowId) {
                                    val dir = File(checkNotNull(args.getString("additionalTestOutputDir")))
                                    dir.mkdirs()
                                    val frame = checkNotNull(ui.takeScreenshot())
                                    File(dir, "digital-picker.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                    return@withTimeout
                                }
                            }
                            delay(500)
                        }
                        error("No picker window. Active package: ${ui.rootInActiveWindow?.packageName}")
                    } finally {
                        pending.cancelAndJoin()
                    }
                }
            }
        }
    }
}
