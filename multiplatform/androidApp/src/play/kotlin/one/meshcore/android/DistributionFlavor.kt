package one.meshcore.android

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import one.meshcore.android.billing.PlayBillingClient
import one.meshcore.billing.BillingClient

internal object DistributionFlavor {
    const val BILLING_ENABLED: Boolean = true
    const val ALLOW_DIRECT_BATTERY_OPTIMIZATION_PROMPT: Boolean = false

    fun createBillingClient(
        appContext: Context,
        ioDispatcher: CoroutineDispatcher,
        activityProvider: () -> Activity?,
    ): BillingClient = PlayBillingClient(appContext, ioDispatcher, activityProvider)
}
