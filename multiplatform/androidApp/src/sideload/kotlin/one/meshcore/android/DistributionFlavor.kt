package one.meshcore.android

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.billing.BillingClient
import one.meshcore.billing.OwnedPurchase
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.PurchaseErrorKind
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult

internal object DistributionFlavor {
    const val BILLING_ENABLED: Boolean = false
    const val ALLOW_DIRECT_BATTERY_OPTIMIZATION_PROMPT: Boolean = true

    @Suppress("UnusedParameter")
    fun createBillingClient(
        appContext: Context,
        ioDispatcher: CoroutineDispatcher,
        activityProvider: () -> Activity?,
    ): BillingClient = SideloadUnavailableBillingClient
}

private object SideloadUnavailableBillingClient : BillingClient {
    private const val MESSAGE_UNAVAILABLE = "Billing not available in sideload distribution"

    override suspend fun queryProductDetails(productIds: List<String>): List<ProductDetails> = emptyList()

    override suspend fun launchPurchase(productId: String): PurchaseResult =
        PurchaseResult.Error(productId, MESSAGE_UNAVAILABLE, PurchaseErrorKind.UNSUPPORTED)

    override suspend fun queryOwnedPurchases(): PurchaseQueryResult = PurchaseQueryResult.Available(emptyList())

    override val purchaseUpdates: Flow<List<OwnedPurchase>> = emptyFlow()

    override suspend fun acknowledge(purchaseToken: String): Boolean = false

    override suspend fun consume(purchaseToken: String): Boolean = false
}
