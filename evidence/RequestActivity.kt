package org.siros.wwwallet

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.credentials.CredentialManager
import androidx.credentials.DigitalCredential
import androidx.credentials.ExperimentalDigitalCredentialApi
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetDigitalCredentialOption
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

// CI debug source only. The caller opens the OS picker in a task separate from the wallet.
@OptIn(ExperimentalDigitalCredentialApi::class)
class RequestActivity : ComponentActivity() {
    private lateinit var verdict: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val margin = (28 * resources.displayMetrics.density).toInt()
        val heading = TextView(this).apply {
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            setPadding(0, 0, 0, margin)
        }
        val button = Button(this).apply {
            isAllCaps = false
            isEnabled = false
            textSize = 18f
        }
        verdict = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(0, margin, 0, 0)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, 0, margin, 0)
            addView(heading, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(button, LinearLayout.LayoutParams(-1, -2))
            addView(verdict, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        runRequest {
            val data = JSONObject(exchange("request"))
            val request = GetCredentialRequest(listOf(GetDigitalCredentialOption(data.getString("request"))))
            heading.text = data.getString("title")
            button.text = data.getString("button")
            button.isEnabled = true
            button.setOnClickListener {
                button.isEnabled = false
                runRequest {
                    val reply = CredentialManager.create(this).getCredential(this, request)
                    verdict.text = exchange("response", (reply.credential as DigitalCredential).credentialJson)
                }
            }
        }
    }

    private fun runRequest(block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val type = e.javaClass.simpleName
                verdict.text = runCatching { exchange("error", type) }.getOrDefault(type)
            }
        }
    }

    private suspend fun exchange(path: String, body: String? = null): String = withContext(Dispatchers.IO) {
        val connection = URL("https://localhost:17443/test/$path").openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 60_000
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", if (path == "response") "application/json" else "text/plain")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            check(connection.responseCode in 200..299)
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
