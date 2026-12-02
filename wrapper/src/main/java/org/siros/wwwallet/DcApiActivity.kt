package org.siros.wwwallet

import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import timber.log.Timber

class DcApiActivity : ComponentActivity() {
    private var requestId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val coordinator = DcApiCoordinator.instance
        if (savedInstanceState != null) {
            val id = savedInstanceState.getString(STATE_REQUEST_ID)
            if (id == null || !attach(id)) {
                finishWithError(getString(R.string.error_dc_api_interrupted))
            }
            return
        }

        val id = coordinator.begin(intent)
        if (id == null) {
            finishWithError(getString(R.string.error_dc_api_busy))
            return
        }
        requestId = id
        attach(id)

        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(ACTION_HANDLE_REQUEST)
                    .putExtra(EXTRA_REQUEST_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: RuntimeException) {
            Timber.e(e, "Could not open the wallet for the credential request.")
            coordinator.abandon(id)
            requestId = null
            finishWithError(getString(R.string.error_dc_api_open_wallet))
        }
    }

    private fun attach(id: String): Boolean {
        requestId = id
        return DcApiCoordinator.instance.attach(id) { result ->
            requestId = null
            setResult(RESULT_OK, result)
            // Return to the caller's task after the wallet task handled the request.
            try {
                getSystemService(ActivityManager::class.java).moveTaskToFront(taskId, 0)
            } catch (e: SecurityException) {
                Timber.e(e, "Could not return to the requesting task.")
            }
            finish()
        }
    }

    private fun finishWithError(message: String) {
        Timber.e("DC-API request failed: %s", message)
        requestId = null
        setResult(RESULT_OK, DcApiCoordinator.errorResult(message))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        requestId?.let { outState.putString(STATE_REQUEST_ID, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        requestId?.let {
            if (isChangingConfigurations) {
                DcApiCoordinator.instance.detach(it)
            } else {
                DcApiCoordinator.instance.abandon(it)
            }
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_HANDLE_REQUEST = "org.siros.wwwallet.action.HANDLE_DC_API_REQUEST"
        const val EXTRA_REQUEST_ID = "org.siros.wwwallet.extra.DC_API_REQUEST_ID"
        private const val STATE_REQUEST_ID = "dc_api_request_id"
    }
}
