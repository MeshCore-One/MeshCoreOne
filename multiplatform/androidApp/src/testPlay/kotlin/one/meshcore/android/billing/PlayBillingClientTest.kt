package one.meshcore.android.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResult
import com.android.billingclient.api.ProductDetailsResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResult
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.billing.OwnedPurchase
import one.meshcore.billing.ProductQueryResult
import one.meshcore.billing.PurchaseErrorKind
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.PurchaseState
import one.meshcore.billing.StoreCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class PlayBillingClientTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun launchPurchaseFailsClosedWhenActivityMissing() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val backend = FakeGoogleBillingBackend()
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val result = client.launchPurchase("tip_coffee")
            assertTrue(result is PurchaseResult.Error)
            assertEquals(PurchaseErrorKind.UNSUPPORTED, (result as PurchaseResult.Error).kind)
            assertEquals(0, backend.connectCalls)
        } finally {
            client.close()
        }
    }

    @Test
    fun launchPurchaseFailsClosedWhenActivityFinishing() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        activity.finish()
        val backend = FakeGoogleBillingBackend()
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { activity },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val result = client.launchPurchase("theme_bundle")
            assertTrue(result is PurchaseResult.Error)
            assertEquals(PurchaseErrorKind.UNSUPPORTED, (result as PurchaseResult.Error).kind)
        } finally {
            client.close()
        }
    }

    @Test
    fun emptyProductCatalogReturnsEmptyAvailableWithoutConnecting() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val backend = FakeGoogleBillingBackend()
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val result = client.queryProductCatalog(emptyList())
            assertEquals(ProductQueryResult.Available(emptyList()), result)
            assertEquals(0, backend.connectCalls)
        } finally {
            client.close()
        }
    }

    @Test
    fun purchasesUpdatedListenerEmitsPurchasedItemsOnOkResponse() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val backend = FakeGoogleBillingBackend()
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val nextEmission = async(dispatcher) { client.purchaseUpdates.first() }
            val purchase = Purchase(
                """{"productId":"theme_bundle","purchaseToken":"tok-1","purchaseState":0,"acknowledged":true}""",
                "sig",
            )
            backend.deliverUpdate(okBillingResult(), mutableListOf(purchase))

            val emitted = nextEmission.await()
            assertEquals(
                listOf(
                    OwnedPurchase(
                        productIds = listOf("theme_bundle"),
                        purchaseToken = "tok-1",
                        state = PurchaseState.PURCHASED,
                        isAcknowledged = true,
                    ),
                ),
                emitted,
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun queryOwnedPurchasesAcknowledgeAndConsumeUseConnectedBackend() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val purchase = Purchase(
            """{"productId":"theme_bundle","purchaseToken":"tok-ack","purchaseState":0,"acknowledged":false}""",
            "sig",
        )
        val backend = FakeGoogleBillingBackend(
            ownedPurchases = listOf(purchase),
        )
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val queryResult = client.queryOwnedPurchases()
            assertTrue(queryResult is PurchaseQueryResult.Available)
            assertEquals(
                listOf(
                    OwnedPurchase(
                        productIds = listOf("theme_bundle"),
                        purchaseToken = "tok-ack",
                        state = PurchaseState.PURCHASED,
                        isAcknowledged = false,
                    ),
                ),
                (queryResult as PurchaseQueryResult.Available).purchases,
            )
            assertTrue(client.acknowledge("tok-ack"))
            assertEquals(listOf("tok-ack"), backend.acknowledgedTokens)
            assertTrue(client.consume("tok-ack"))
            assertEquals(listOf("tok-ack"), backend.consumedTokens)
            assertEquals(1, backend.connectCalls)
        } finally {
            client.close()
        }
        assertTrue(backend.ended)
    }

    @Test
    fun unavailableBackendFailsClosedForCatalogOwnedAcknowledgeAndConsume() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val backend = FakeGoogleBillingBackend(
            connectResponseCode = BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
        )
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            assertEquals(ProductQueryResult.Unavailable, client.queryProductCatalog(listOf("theme_bundle")))
            assertEquals(PurchaseQueryResult.Unavailable, client.queryOwnedPurchases())
            assertFalse(client.acknowledge("tok"))
            assertFalse(client.consume("tok"))
        } finally {
            client.close()
        }
    }

    @Test
    fun queryProductCatalogIncludesSpruceAndAllStoreCatalogThemes() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val backend = FakeGoogleBillingBackend()
        val client = PlayBillingClient(
            appContext = context,
            ioDispatcher = dispatcher,
            activityProvider = { null },
            mainDispatcher = dispatcher,
            backendFactory = { _, listener -> backend.also { it.listener = listener } },
        )
        try {
            val result = client.queryProductCatalog(StoreCatalog.allProductIds)
            assertEquals(ProductQueryResult.Available(emptyList()), result)
            assertTrue(StoreCatalog.Theme.SPRUCE in StoreCatalog.Theme.all)
            assertEquals(1, backend.connectCalls)
        } finally {
            client.close()
        }
    }

    private class FakeGoogleBillingBackend(
        private val connectResponseCode: Int = BillingClient.BillingResponseCode.OK,
        private val ownedPurchases: List<Purchase> = emptyList(),
    ) : GoogleBillingBackend {
        lateinit var listener: PurchasesUpdatedListener
        override var isReady: Boolean = false
        var connectCalls: Int = 0
        var ended: Boolean = false
        val acknowledgedTokens = mutableListOf<String>()
        val consumedTokens = mutableListOf<String>()

        fun deliverUpdate(result: BillingResult, purchases: MutableList<Purchase>?) {
            listener.onPurchasesUpdated(result, purchases)
        }

        override fun startConnection(listener: BillingClientStateListener) {
            connectCalls += 1
            val ok = connectResponseCode == BillingClient.BillingResponseCode.OK
            isReady = ok
            listener.onBillingSetupFinished(
                BillingResult.newBuilder().setResponseCode(connectResponseCode).build(),
            )
        }

        override suspend fun queryProductDetails(params: QueryProductDetailsParams): ProductDetailsResult =
            ProductDetailsResult(okBillingResult(), emptyList())

        override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult = okBillingResult()

        override suspend fun queryPurchasesAsync(params: QueryPurchasesParams): PurchasesResult =
            PurchasesResult(okBillingResult(), ownedPurchases)

        override suspend fun acknowledgePurchase(params: AcknowledgePurchaseParams): BillingResult {
            acknowledgedTokens += params.purchaseToken
            return okBillingResult()
        }

        override suspend fun consumePurchase(params: ConsumeParams): ConsumeResult {
            consumedTokens += params.purchaseToken
            return ConsumeResult(okBillingResult(), params.purchaseToken)
        }

        override fun endConnection() {
            isReady = false
            ended = true
        }
    }

    private companion object {
        fun okBillingResult(): BillingResult =
            BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
    }
}
