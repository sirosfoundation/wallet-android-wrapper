package org.siros.wwwallet

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class DcApiActivityTest {
    @Test
    fun credentialActivityReturnsErrorToItsCallerWithoutFinishingWallet() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { wallet ->
            var original: MainActivity? = null
            wallet.onActivity { original = it }

            val intent =
                Intent(context, DcApiActivity::class.java)
                    .setAction("androidx.credentials.registry.provider.action.GET_CREDENTIAL")
            ActivityScenario.launchActivityForResult<DcApiActivity>(intent).use { credentialActivity ->
                val result = credentialActivity.result
                assertEquals(Activity.RESULT_OK, result.resultCode)
                assertNotNull(result.resultData)
            }

            wallet.onActivity { assertSame(original, it) }
        }
    }

    @Test
    fun credentialLaunchReusesExistingWallet() {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val resultActivityFinished = CountDownLatch(1)
        val additionalWallets = AtomicInteger()
        val callbacks =
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: Activity,
                    savedInstanceState: Bundle?,
                ) {
                    if (activity is MainActivity) additionalWallets.incrementAndGet()
                }

                override fun onActivityDestroyed(activity: Activity) {
                    if (activity is DcApiActivity) resultActivityFinished.countDown()
                }

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityResumed(activity: Activity) = Unit

                override fun onActivityPaused(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(
                    activity: Activity,
                    outState: Bundle,
                ) = Unit
            }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var original: MainActivity? = null
            scenario.onActivity { activity ->
                original = activity
                application.registerActivityLifecycleCallbacks(callbacks)
                activity.startActivity(
                    Intent("androidx.credentials.registry.provider.action.GET_CREDENTIAL")
                        .setClass(activity, DcApiActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            try {
                assertTrue("Credential activity did not return", resultActivityFinished.await(30, TimeUnit.SECONDS))
                scenario.onActivity { assertSame(original, it) }
                assertEquals(0, additionalWallets.get())
            } finally {
                application.unregisterActivityLifecycleCallbacks(callbacks)
            }
        }
    }
}
