package org.siros.wwwallet

import android.accessibilityservice.AccessibilityService
import android.content.res.Resources
import android.graphics.Bitmap
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.credentials.CredentialManager
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetDigitalCredentialOption
import androidx.credentials.exceptions.GetCredentialException
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.siros.wwwallet.bridging.updateDcApiRegistry
import org.siros.wwwallet.json.DcApiCredential
import org.siros.wwwallet.storage.Settings
import java.io.ByteArrayOutputStream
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
        val entries = Json.decodeFromString<List<DcApiCredential>>(data.getJSONArray("entries").toString())
        val requests = data.getJSONObject("requests")
        val dir = File(checkNotNull(args.getString("additionalTestOutputDir")))
        dir.mkdirs()
        val ui = instrumentation.uiAutomation
        ui.setAnimationScale(0f)
        val owners = setOf("com.android.credentialmanager", "com.google.android.gms", "com.google.android.credentialmanager")
        // Route only to a reserved test host. Stop once the actual wrapper receives
        // the picker selection, before any wallet unlock or credential release.
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            lateinit var activity: ComponentActivity
            scenario.onActivity { activity = it }
            runBlocking {
                check(Settings.getDcApiCredentials().isEmpty())
                Settings.setBaseUrl("https://wallet.example/")
                withTimeout(60_000) { updateDcApiRegistry(context, "https://wallet.example/cb", entries) }
                check(
                    Settings
                        .getDcApiCredentials()
                        .values
                        .flatten()
                        .size == entries.size,
                )
                val cases = requests.keys().asSequence().toList()
                val delivered = mutableSetOf<String>()
                // Play Services can cancel a second sheet while the previous dismissal animates.
                // Retry a missing capture once, after the other requests have finished.
                for (name in cases + cases) {
                    if (File(dir, "$name.png").exists() && (language != "en" || name in delivered)) continue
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
                        withTimeoutOrNull(20_000) {
                            while (!pending.isCompleted) {
                                val root = ui.rootInActiveWindow
                                if (root != null && root.packageName.toString() in owners) {
                                    delay(1_000)
                                    if (!pending.isCompleted && ui.rootInActiveWindow?.windowId == root.windowId) {
                                        // Skip blank transition frames while Play Services opens the sheet.
                                        val frame = checkNotNull(ui.takeScreenshot())
                                        val bytes = ByteArrayOutputStream()
                                        frame.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                                        frame.recycle()
                                        if (bytes.size() < 40_000) continue
                                        File(dir, "$name.png").writeBytes(bytes.toByteArray())
                                        if (language == "en") {
                                            val button = ui.rootInActiveWindow?.findAccessibilityNodeInfosByText("Agree and continue")?.firstOrNull()
                                            val next = generateSequence(button) { it.parent }.firstOrNull { it.isClickable }
                                            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
                                            val clicked = next?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                                            val wallet = if (clicked) instrumentation.waitForMonitorWithTimeout(monitor, 5_000) as? MainActivity else null
                                            instrumentation.removeMonitor(monitor)
                                            if (wallet != null) {
                                                try {
                                                    val uri = withTimeoutOrNull(5_000) { wallet.vm.url.first { "request_id=" in it } }?.toUri()
                                                    val envelope = uri?.getQueryParameter("request_id")?.let(wallet.dcApi::read)
                                                    if (uri != null && envelope != null) {
                                                        val raw = JSONObject(envelope).getString("data")
                                                        check(JSONObject(raw).getString("nonce") == payload.getString("nonce"))
                                                        val slots = payload.getJSONObject("dcql_query").getJSONArray("credentials").length()
                                                        check(uri.host == "wallet.example" && uri.getQueryParameters("selected_credential_id").size == slots)
                                                        delivered.add(name)
                                                    }
                                                } finally {
                                                    instrumentation.runOnMainSync { wallet.finish() }
                                                }
                                            } else {
                                                ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                            }
                                        } else {
                                            ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                        }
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
                    withTimeout(15_000) {
                        while (ui.rootInActiveWindow?.packageName != context.packageName) {
                            delay(1_000)
                            if (ui.rootInActiveWindow?.packageName?.toString() in owners) {
                                ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            }
                        }
                    }
                    delay(800)
                }
                check(cases.all { File(dir, "$it.png").exists() }) { "Missing system picker captures" }
                if (language == "en") check(delivered.containsAll(cases)) { "Missing native callbacks for ${cases - delivered}" }
            }
        }
    }
}
