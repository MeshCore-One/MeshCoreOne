package one.meshcore.android.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.ConsumeResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetailsResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResult
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.billing.BillingClient
import one.meshcore.billing.BillingDecision
import one.meshcore.billing.OwnedPurchase
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.ProductQueryResult
import one.meshcore.billing.PurchaseErrorKind
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.PurchaseState
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import com.android.billingclient.api.BillingClient as GoogleBillingClient
import com.android.billingclient.api.ProductDetails as GoogleProductDetails

internal interface GoogleBillingBackend {
    val isReady: Boolean

    fun startConnection(listener: BillingClientStateListener)

    suspend fun queryProductDetails(params: QueryProductDetailsParams): ProductDetailsResult

    fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult

    suspend fun queryPurchasesAsync(params: QueryPurchasesParams): PurchasesResult

    suspend fun acknowledgePurchase(params: AcknowledgePurchaseParams): BillingResult

    suspend fun consumePurchase(params: ConsumeParams): ConsumeResult

    fun endConnection()
}

private class RealGoogleBillingBackend(appContext: Context, listener: PurchasesUpdatedListener) :
    GoogleBillingBackend {
    private val client: GoogleBillingClient = GoogleBillingClient.newBuilder(appContext)
        .setListener(listener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build(),
        )
        .enableAutoServiceReconnection()
        .build()

    override val isReady: Boolean get() = client.isReady

    override fun startConnection(listener: BillingClientStateListener) {
        client.startConnection(listener)
    }

    override suspend fun queryProductDetails(params: QueryProductDetailsParams): ProductDetailsResult =
        client.queryProductDetails(params)

    override fun launchBillingFlow(activity: Activity, params: BillingFlowParams): BillingResult =
        client.launchBillingFlow(activity, params)

    override suspend fun queryPurchasesAsync(params: QueryPurchasesParams): PurchasesResult =
        client.queryPurchasesAsync(params)

    override suspend fun acknowledgePurchase(params: AcknowledgePurchaseParams): BillingResult =
        client.acknowledgePurchase(params)

    override suspend fun consumePurchase(params: ConsumeParams): ConsumeResult = client.consumePurchase(params)

    override fun endConnection() {
        client.endConnection()
    }
}

class PlayBillingClient internal constructor(
    appContext: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val activityProvider: () -> Activity?,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    backendFactory: (Context, PurchasesUpdatedListener) -> GoogleBillingBackend = ::RealGoogleBillingBackend,
) : BillingClient,
    AutoCloseable {
    constructor(
        appContext: Context,
        ioDispatcher: CoroutineDispatcher,
        activityProvider: () -> Activity?,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    ) : this(
        appContext = appContext,
        ioDispatcher = ioDispatcher,
        activityProvider = activityProvider,
        mainDispatcher = mainDispatcher,
        backendFactory = ::RealGoogleBillingBackend,
    )

    private val appContext = appContext.applicationContext
    private val connectMutex = Mutex()
    private val purchaseMutex = Mutex()
    private val pendingLock = Any()
    private val cachedProductDetails = ConcurrentHashMap<String, GoogleProductDetails>()
    private var purchaseContinuation: CompletableDeferred<PurchaseResult>? = null
    private var pendingProductId: String? = null

    private val purchaseUpdatesFlow = MutableSharedFlow<List<OwnedPurchase>>(
        extraBufferCapacity = PURCHASE_UPDATE_BUFFER_CAPACITY,
    )
    override val purchaseUpdates: Flow<List<OwnedPurchase>> = purchaseUpdatesFlow.asSharedFlow()

    private val purchasesUpdatedListener = PurchasesUpdatedListener(::onPurchasesUpdated)

    private val client: GoogleBillingBackend = backendFactory(this.appContext, purchasesUpdatedListener)

    private fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        val responseOk = billingResult.responseCode == GoogleBillingClient.BillingResponseCode.OK
        BillingDecision.deliveryFor(responseOk, purchases.orEmpty().map { it.toOwned() })
            ?.let { purchaseUpdatesFlow.tryEmit(it) }
        val (productId, cont) = synchronized(pendingLock) {
            val activeId = pendingProductId
            val activeCont = purchaseContinuation
            purchaseContinuation = null
            pendingProductId = null
            activeId to activeCont
        }
        if (cont == null || productId == null) return
        when (billingResult.responseCode) {
            GoogleBillingClient.BillingResponseCode.OK -> {
                val matched = purchases.orEmpty().firstOrNull { productId in it.products }
                cont.complete(
                    BillingDecision.launchOutcomeFor(
                        productId,
                        matched?.toOwned()?.state,
                        billingResult.debugMessage.ifBlank { MESSAGE_NO_PURCHASE },
                    ),
                )
            }
            GoogleBillingClient.BillingResponseCode.USER_CANCELED ->
                cont.complete(PurchaseResult.Cancelled(productId))
            else ->
                cont.complete(
                    PurchaseResult.Error(
                        productId,
                        billingResult.debugMessage.ifBlank { "Billing error ${billingResult.responseCode}" },
                        BillingDecision.purchaseErrorKindForPlayCode(billingResult.responseCode),
                    ),
                )
        }
    }

    override suspend fun queryProductDetails(productIds: List<String>): List<ProductDetails> =
        when (val result = queryProductCatalog(productIds)) {
            is ProductQueryResult.Available -> result.products
            ProductQueryResult.Unavailable -> emptyList()
        }

    override suspend fun queryProductCatalog(productIds: List<String>): ProductQueryResult {
        if (productIds.isEmpty()) return ProductQueryResult.Available(emptyList())
        if (!ensureConnected()) return ProductQueryResult.Unavailable
        val products = productIds.map { id ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(GoogleBillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
        val result = withContext(ioDispatcher) { client.queryProductDetails(params) }
        val googleProducts = result.productDetailsList.orEmpty()
        googleProducts.forEach { cachedProductDetails[it.productId] = it }
        return BillingDecision.productQueryFor(
            result.billingResult.responseCode == GoogleBillingClient.BillingResponseCode.OK,
            googleProducts.map { it.toShared() },
        )
    }

    override suspend fun launchPurchase(productId: String): PurchaseResult = purchaseMutex.withLock {
        if (usableActivity() == null) {
            return@withLock PurchaseResult.Error(productId, MESSAGE_NO_ACTIVITY, PurchaseErrorKind.UNSUPPORTED)
        }
        if (!ensureConnected()) {
            return@withLock PurchaseResult.Error(
                productId,
                MESSAGE_SERVICE_UNAVAILABLE,
                PurchaseErrorKind.NETWORK_UNAVAILABLE,
            )
        }
        val googleDetails = cachedProductDetails[productId] ?: queryGoogleDetails(listOf(productId)).firstOrNull()
            ?: return@withLock PurchaseResult.Error(
                productId,
                MESSAGE_PRODUCT_MISSING,
                PurchaseErrorKind.PRODUCT_NOT_FOUND,
            )
        val activity = usableActivity()
            ?: return@withLock PurchaseResult.Error(productId, MESSAGE_NO_ACTIVITY, PurchaseErrorKind.UNSUPPORTED)
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(googleDetails)
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()
        val deferred = CompletableDeferred<PurchaseResult>()
        synchronized(pendingLock) {
            purchaseContinuation = deferred
            pendingProductId = productId
        }
        deferred.invokeOnCompletion {
            clearPendingPurchaseIfSame(deferred)
        }
        try {
            val launchResult = withContext(mainDispatcher) {
                client.launchBillingFlow(activity, flowParams)
            }
            if (launchResult.responseCode != GoogleBillingClient.BillingResponseCode.OK) {
                clearPendingPurchaseIfSame(deferred)
                deferred.complete(
                    PurchaseResult.Error(
                        productId,
                        launchResult.debugMessage.ifBlank { "Launch failed ${launchResult.responseCode}" },
                        BillingDecision.purchaseErrorKindForPlayCode(launchResult.responseCode),
                    ),
                )
            }
            withTimeoutOrNull(PURCHASE_FLOW_TIMEOUT_MS) { deferred.await() }
                ?: PurchaseResult.Error(
                    productId,
                    MESSAGE_PURCHASE_TIMEOUT,
                    PurchaseErrorKind.PURCHASE_FAILED,
                )
        } finally {
            clearPendingPurchaseIfSame(deferred)
        }
    }

    override suspend fun queryOwnedPurchases(): PurchaseQueryResult {
        if (!ensureConnected()) return PurchaseQueryResult.Unavailable
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(GoogleBillingClient.ProductType.INAPP)
            .build()
        val result = withContext(ioDispatcher) { client.queryPurchasesAsync(params) }
        val responseOk = result.billingResult.responseCode == GoogleBillingClient.BillingResponseCode.OK
        return BillingDecision.queryResultFor(responseOk, result.purchasesList.map { it.toOwned() })
    }

    override suspend fun acknowledge(purchaseToken: String): Boolean {
        if (!ensureConnected()) return false
        val params = AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build()
        val result = withContext(ioDispatcher) { client.acknowledgePurchase(params) }
        return result.responseCode == GoogleBillingClient.BillingResponseCode.OK
    }

    override suspend fun consume(purchaseToken: String): Boolean {
        if (!ensureConnected()) return false
        val params = ConsumeParams.newBuilder().setPurchaseToken(purchaseToken).build()
        val result = withContext(ioDispatcher) { client.consumePurchase(params) }
        return result.billingResult.responseCode == GoogleBillingClient.BillingResponseCode.OK
    }

    override fun close() {
        val pending = synchronized(pendingLock) {
            val activeId = pendingProductId
            val activeCont = purchaseContinuation
            purchaseContinuation = null
            pendingProductId = null
            activeId to activeCont
        }
        val (productId, cont) = pending
        if (cont != null && productId != null) {
            cont.complete(PurchaseResult.Cancelled(productId))
        }
        client.endConnection()
    }

    private fun clearPendingPurchaseIfSame(deferred: CompletableDeferred<PurchaseResult>) {
        synchronized(pendingLock) {
            if (purchaseContinuation === deferred) {
                purchaseContinuation = null
                pendingProductId = null
            }
        }
    }

    private fun usableActivity(): Activity? = activityProvider()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private suspend fun queryGoogleDetails(productIds: List<String>): List<GoogleProductDetails> {
        val products = productIds.map { id ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(id)
                .setProductType(GoogleBillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder().setProductList(products).build()
        val result = withContext(ioDispatcher) { client.queryProductDetails(params) }
        if (result.billingResult.responseCode != GoogleBillingClient.BillingResponseCode.OK) {
            return emptyList()
        }
        return result.productDetailsList.orEmpty().also { list ->
            list.forEach { cachedProductDetails[it.productId] = it }
        }
    }

    private suspend fun ensureConnected(): Boolean = connectMutex.withLock {
        if (client.isReady) return@withLock true
        val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                client.startConnection(
                    object : BillingClientStateListener {
                        override fun onBillingSetupFinished(billingResult: BillingResult) {
                            if (cont.isActive) {
                                cont.resume(
                                    billingResult.responseCode == GoogleBillingClient.BillingResponseCode.OK,
                                )
                            }
                        }

                        override fun onBillingServiceDisconnected() {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                )
            }
        } ?: false
        connected && client.isReady
    }

    private fun Purchase.toOwned(): OwnedPurchase = OwnedPurchase(
        productIds = products,
        purchaseToken = purchaseToken,
        state = when (purchaseState) {
            Purchase.PurchaseState.PURCHASED -> PurchaseState.PURCHASED
            Purchase.PurchaseState.PENDING -> PurchaseState.PENDING
            else -> PurchaseState.UNSPECIFIED
        },
        isAcknowledged = isAcknowledged,
    )

    private companion object {
        const val MESSAGE_NO_ACTIVITY = "No activity for billing sheet"
        const val MESSAGE_PRODUCT_MISSING = "Product not found in Play Catalog"
        const val MESSAGE_NO_PURCHASE = "Purchase completed without product"
        const val MESSAGE_SERVICE_UNAVAILABLE = "Google Play Billing service unavailable"
        const val MESSAGE_PURCHASE_TIMEOUT = "Purchase flow timed out"
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val PURCHASE_FLOW_TIMEOUT_MS = 300_000L
        const val PURCHASE_UPDATE_BUFFER_CAPACITY = 64
    }
}

private fun GoogleProductDetails.toShared(): ProductDetails = ProductDetails(
    productId = productId,
    title = title,
    description = description,
    formattedPrice = oneTimePurchaseOfferDetails?.formattedPrice.orEmpty(),
)
