package org.siros.wwwallet

import android.accessibilityservice.AccessibilityService
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.core.graphics.drawable.toBitmap
import androidx.credentials.CredentialManager
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.exceptions.GetCredentialException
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.siros.wwwallet.json.DcApiCredential
import org.siros.wwwallet.storage.Settings
import java.io.File
import java.util.UUID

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

        val data =
            JSONObject(
                instrumentation.context.assets
                    .open("picker.json")
                    .bufferedReader()
                    .use { it.readText() },
            )
        val icon = context.packageManager.getApplicationIcon(context.packageName).toBitmap(32, 32)
        val entries = Json.decodeFromString<List<DcApiCredential>>(data.getJSONArray("entries").toString()).map { it.copy(bitmap = icon) }
        val requests = data.getJSONObject("requests")
        val dir = File(checkNotNull(args.getString("additionalTestOutputDir")))
        dir.mkdirs()
        val ui = instrumentation.uiAutomation
        val owners = setOf("com.android.credentialmanager", "com.google.android.gms", "com.google.android.credentialmanager", "com.android.systemui")
        // Use the empty debug activity and never open the hosted wallet.
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            scenario.onActivity { activity = it }
            runBlocking {
                check(Settings.getDcApiCredentials().isEmpty())
                val registry = OpenId4VpRegistry(entries.mapNotNull { it.sdJwt } + entries.mapNotNull { it.mDoc }, context.packageName)
                withTimeout(60_000) { RegistryManager.create(context).registerCredentials(registry) }
                val cases = requests.keys().asSequence().toList()
                // Play Services can cancel a second sheet while the previous dismissal animates.
                // Retry a missing capture once, after the other requests have finished.
                for (name in cases + cases) {
                    if (File(dir, "$name.png").exists()) continue
                    val payload =
                        requests
                            .getJSONObject(name)
                            .put("response_type", "vp_token")
                            .put("response_mode", "dc_api")
                            .put("nonce", UUID.randomUUID().toString())
                    val json = """{"requests":[{"protocol":"openid4vp-v1-unsigned","data":$payload}]}"""
                    val request = GetCredentialRequest(listOf(GetDigitalCredentialOption(json)))
                    val pending =
                        launch(Dispatchers.Main) {
                            try {
                                CredentialManager.create(activity).getCredential(activity, request)
                                error("No credential should have been selected")
                            } catch (e: GetCredentialException) {
                                // A format unsupported by the OS matcher may return without a picker.
                                if (!File(dir, "$name.png").exists()) File(dir, "$name.txt").writeText(e.type)
                            }
                        }
                    try {
                        delay(2_000)
                        withTimeout(20_000) {
                            while (!pending.isCompleted) {
                                val root = ui.rootInActiveWindow
                                if (root != null && root.packageName.toString() in owners) {
                                    delay(1_000)
                                    if (!pending.isCompleted && ui.rootInActiveWindow?.windowId == root.windowId) {
                                        val frame = checkNotNull(ui.takeScreenshot())
                                        File(dir, "$name.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                        ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                        withTimeoutOrNull(3_000) { pending.join() }
                                        break
                                    }
                                }
                                delay(500)
                            }
                        }
                    } finally {
                        pending.cancelAndJoin()
                    }
                    withTimeout(10_000) {
                        while (ui.rootInActiveWindow?.packageName != context.packageName) delay(250)
                    }
                    delay(800)
                }
                check(File(dir, "single.png").exists()) { "No system credential picker" }
            }
        }
    }
}
