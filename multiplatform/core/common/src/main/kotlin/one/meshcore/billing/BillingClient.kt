package one.meshcore.billing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

interface BillingClient : PurchaseFulfiller {
    suspend fun queryProductDetails(productIds: List<String>): List<ProductDetails>

    suspend fun queryProductCatalog(productIds: List<String>): ProductQueryResult =
        ProductQueryResult.Available(queryProductDetails(productIds))

    suspend fun launchPurchase(productId: String): PurchaseResult

    // Returns Available with the full owned set for revocation, or Unavailable on failure so
    // transient outages never revoke.
    suspend fun queryOwnedPurchases(): PurchaseQueryResult

    // Incremental updates only; pass to EntitlementReconciler.apply, never reconcile.
    val purchaseUpdates: Flow<List<OwnedPurchase>>
}

interface PurchaseFulfiller {
    suspend fun acknowledge(purchaseToken: String): Boolean

    suspend fun consume(purchaseToken: String): Boolean
}

data class OwnedPurchase(
    val productIds: List<String>,
    val purchaseToken: String,
    val state: PurchaseState,
    val isAcknowledged: Boolean,
) {
    override fun toString(): String = "OwnedPurchase(productIds=$productIds, purchaseToken=<redacted>, " +
        "state=$state, isAcknowledged=$isAcknowledged)"
}

enum class PurchaseState {
    PURCHASED,
    PENDING,
    UNSPECIFIED,
}

sealed class PurchaseQueryResult {
    data class Available(val purchases: List<OwnedPurchase>) : PurchaseQueryResult()

    data object Unavailable : PurchaseQueryResult()
}

sealed class ProductQueryResult {
    data class Available(val products: List<ProductDetails>) : ProductQueryResult()

    data object Unavailable : ProductQueryResult()
}

data class ProductDetails(
    val productId: String,
    val title: String,
    val description: String,
    val formattedPrice: String,
)

sealed class PurchaseResult {
    data class Success(val productId: String) : PurchaseResult()

    data class Pending(val productId: String) : PurchaseResult()

    data class Cancelled(val productId: String) : PurchaseResult()

    data class Error(
        val productId: String,
        val message: String,
        val kind: PurchaseErrorKind = PurchaseErrorKind.PURCHASE_FAILED,
    ) : PurchaseResult()
}

enum class PurchaseErrorKind {
    PRODUCT_NOT_FOUND,
    VERIFICATION_FAILED,
    NOT_ENTITLED,
    NETWORK_UNAVAILABLE,
    STOREFRONT_UNAVAILABLE,
    UNSUPPORTED,
    PURCHASE_FAILED,
}

object BillingDecision {
    fun deliveryFor(responseOk: Boolean, purchases: List<OwnedPurchase>): List<OwnedPurchase>? =
        if (responseOk && purchases.isNotEmpty()) purchases else null

    fun queryResultFor(responseOk: Boolean, purchases: List<OwnedPurchase>): PurchaseQueryResult =
        if (responseOk) PurchaseQueryResult.Available(purchases) else PurchaseQueryResult.Unavailable

    fun productQueryFor(responseOk: Boolean, products: List<ProductDetails>): ProductQueryResult =
        if (responseOk) ProductQueryResult.Available(products) else ProductQueryResult.Unavailable

    fun launchOutcomeFor(productId: String, matchedState: PurchaseState?, noMatchMessage: String): PurchaseResult =
        when (matchedState) {
            PurchaseState.PURCHASED -> PurchaseResult.Success(productId)
            PurchaseState.PENDING -> PurchaseResult.Pending(productId)
            PurchaseState.UNSPECIFIED, null ->
                PurchaseResult.Error(productId, noMatchMessage, PurchaseErrorKind.VERIFICATION_FAILED)
        }

    fun purchaseErrorKindForPlayCode(responseCode: Int): PurchaseErrorKind = when (responseCode) {
        PLAY_FEATURE_NOT_SUPPORTED, PLAY_BILLING_UNAVAILABLE -> PurchaseErrorKind.UNSUPPORTED
        PLAY_SERVICE_DISCONNECTED, PLAY_SERVICE_UNAVAILABLE, PLAY_NETWORK_ERROR ->
            PurchaseErrorKind.NETWORK_UNAVAILABLE
        PLAY_ITEM_UNAVAILABLE -> PurchaseErrorKind.STOREFRONT_UNAVAILABLE
        PLAY_ITEM_NOT_OWNED -> PurchaseErrorKind.NOT_ENTITLED
        else -> PurchaseErrorKind.PURCHASE_FAILED
    }

    const val PLAY_FEATURE_NOT_SUPPORTED = -2

    const val PLAY_SERVICE_DISCONNECTED = -1

    const val PLAY_SERVICE_UNAVAILABLE = 2

    const val PLAY_BILLING_UNAVAILABLE = 3

    const val PLAY_ITEM_UNAVAILABLE = 4

    const val PLAY_ITEM_NOT_OWNED = 8

    const val PLAY_NETWORK_ERROR = 12
}

interface EntitlementCache {
    suspend fun read(): Set<String>

    suspend fun write(productIds: Set<String>)
}

class EntitlementStore(preferences: PreferencesStore? = null, scope: CoroutineScope? = null) {
    private val _ownedProducts = MutableStateFlow<Set<String>>(emptySet())
    private val _isAuthoritative = MutableStateFlow(false)
    private val _pendingPurchase = MutableStateFlow<PendingPurchase?>(null)
    private val hasTippedPref = if (preferences != null && scope != null) {
        ObservedPref(
            initial = PersistenceKeys.DEFAULT_HAS_TIPPED,
            scope = scope,
            flow = preferences.observeBoolean(PersistenceKeys.HAS_TIPPED)
                .map { it ?: PersistenceKeys.DEFAULT_HAS_TIPPED },
            write = { preferences.putBoolean(PersistenceKeys.HAS_TIPPED, it) },
        )
    } else {
        null
    }
    private val fallbackHasTipped = MutableStateFlow(PersistenceKeys.DEFAULT_HAS_TIPPED)

    val ownedProducts: StateFlow<Set<String>> = _ownedProducts.asStateFlow()

    val purchasedProducts: Set<String> get() = _ownedProducts.value

    val hasTipped: StateFlow<Boolean> = hasTippedPref?.state ?: fallbackHasTipped.asStateFlow()

    // False until queryOwnedPurchases returns Available; one-way so cold start or later outages
    // never revert paid themes.
    val isAuthoritative: StateFlow<Boolean> = _isAuthoritative.asStateFlow()

    val pendingPurchase: StateFlow<PendingPurchase?> = _pendingPurchase.asStateFlow()

    fun isOwned(productId: String): Boolean {
        val owned = _ownedProducts.value
        return productId in owned || (productId in StoreCatalog.Theme.all && StoreCatalog.THEME_BUNDLE in owned)
    }

    fun hydrateCached(productIds: Set<String>) {
        if (_isAuthoritative.value || productIds.isEmpty()) return
        val nonConsumables = productIds.filterNotTo(mutableSetOf()) { it in StoreCatalog.Tip.all }
        if (nonConsumables.isNotEmpty()) {
            _ownedProducts.update { it + nonConsumables }
        }
    }

    fun grant(productId: String) {
        _ownedProducts.update { it + productId }
    }

    fun revoke(productId: String) {
        _ownedProducts.update { it - productId }
    }

    fun ownsThemeBundle(): Boolean = StoreCatalog.THEME_BUNDLE in _ownedProducts.value

    fun ownsAllThemes(ownedProducts: Set<String> = _ownedProducts.value): Boolean =
        StoreCatalog.THEME_BUNDLE in ownedProducts || ownedProducts.containsAll(StoreCatalog.Theme.all)

    fun hasSupported(ownedProducts: Set<String> = _ownedProducts.value, tipped: Boolean = hasTipped.value): Boolean =
        ownsAllThemes(ownedProducts) || tipped

    fun recordTipIfNeeded(productId: String) {
        if (productId !in StoreCatalog.Tip.all || hasTipped.value) return
        if (hasTippedPref != null) {
            hasTippedPref.set(true)
        } else {
            fallbackHasTipped.value = true
        }
    }

    fun clear() {
        _ownedProducts.value = emptySet()
        _pendingPurchase.value = null
    }

    fun applyPurchaseResult(result: PurchaseResult, displayName: String) {
        if (result is PurchaseResult.Success) {
            recordTipIfNeeded(result.productId)
        }
        _pendingPurchase.value = pendingPurchaseAfterResult(_pendingPurchase.value, result, displayName)
    }

    fun reconcilePendingPurchase() {
        val pending = _pendingPurchase.value ?: return
        if (isPendingPurchaseResolved(pending, _ownedProducts.value)) {
            _pendingPurchase.value = null
        }
    }

    fun clearPendingIfProduct(productId: String) {
        if (_pendingPurchase.value?.productId == productId) {
            _pendingPurchase.value = null
        }
    }

    fun markAuthoritative() {
        _isAuthoritative.value = true
    }
}

class EntitlementReconciler(
    private val entitlements: EntitlementStore,
    private val fulfiller: PurchaseFulfiller,
    private val fulfillmentAttempts: Int = DEFAULT_FULFILLMENT_ATTEMPTS,
    private val retryDelayMillis: Long = DEFAULT_RETRY_DELAY_MILLIS,
    private val cache: EntitlementCache? = null,
) {
    init {
        require(fulfillmentAttempts >= 1) { "fulfillmentAttempts must be >= 1" }
    }
    private val consumableProductIds: Set<String> = StoreCatalog.Tip.all.toSet()

    // Serializes apply and reconcile so a fresh grant cannot interleave with query-revoke.
    private val mutex = Mutex()

    suspend fun hydrateFromCache() = mutex.withLock {
        val cached = cache?.read().orEmpty()
        if (cached.isNotEmpty()) {
            entitlements.hydrateCached(cached)
        }
    }

    suspend fun apply(purchases: List<OwnedPurchase>) = mutex.withLock {
        purchases.forEach { fulfill(it) }
        persistCache()
    }

    // Runs query() inside the lock so a concurrent apply cannot grant between snapshot and revoke.
    // Unavailable results are ignored so transient outages never revoke.
    suspend fun reconcile(query: suspend () -> PurchaseQueryResult): PurchaseQueryResult = mutex.withLock {
        val result = query()
        val purchases = when (result) {
            is PurchaseQueryResult.Available -> result.purchases
            PurchaseQueryResult.Unavailable -> return@withLock result
        }
        purchases.forEach { fulfill(it) }
        revokeRefunded(purchases)
        // Only now is the owned set Play's answer, so only now may a paid theme be reverted from it.
        entitlements.markAuthoritative()
        persistCache()
        result
    }

    private suspend fun persistCache() {
        val nonConsumables = entitlements.purchasedProducts.filterNotTo(mutableSetOf()) { it in consumableProductIds }
        cache?.write(nonConsumables)
    }

    private suspend fun fulfill(purchase: OwnedPurchase) {
        if (purchase.state != PurchaseState.PURCHASED) return
        // Only non-consumables confer lasting ownership; a consumed tip must not stay "owned" or its
        // purchase affordance never returns.
        purchase.productIds.forEach { entitlements.recordTipIfNeeded(it) }
        purchase.productIds.filterNot { it in consumableProductIds }.forEach { entitlements.grant(it) }
        val fulfilled = if (purchase.productIds.any { it in consumableProductIds }) {
            retryBounded { fulfiller.consume(purchase.purchaseToken) }
        } else if (!purchase.isAcknowledged) {
            retryBounded { fulfiller.acknowledge(purchase.purchaseToken) }
        } else {
            true
        }
        if (fulfilled || purchase.productIds.any { it in consumableProductIds }) {
            purchase.productIds.forEach { entitlements.clearPendingIfProduct(it) }
        }
    }

    private suspend fun retryBounded(action: suspend () -> Boolean): Boolean {
        repeat(fulfillmentAttempts) { attempt ->
            if (action()) return true
            if (attempt + 1 < fulfillmentAttempts && retryDelayMillis > 0L) {
                delay(retryDelayMillis)
            }
        }
        return false
    }

    private fun revokeRefunded(purchases: List<OwnedPurchase>) {
        val purchasedIds = purchases
            .filter { it.state == PurchaseState.PURCHASED }
            .flatMap { it.productIds }
            .toSet()
        // Consumables legitimately drop out of the owned set after consumption rather than on refund,
        // so they are never revocation candidates.
        entitlements.purchasedProducts
            .filter { it !in consumableProductIds && it !in purchasedIds }
            .forEach { entitlements.revoke(it) }
    }

    private companion object {
        const val DEFAULT_FULFILLMENT_ATTEMPTS = 3
        const val DEFAULT_RETRY_DELAY_MILLIS = 500L
    }
}

data class PendingPurchase(val productId: String, val displayName: String)

fun isPendingPurchaseResolved(pending: PendingPurchase, ownedProducts: Set<String>): Boolean =
    if (pending.productId == StoreCatalog.THEME_BUNDLE) {
        StoreCatalog.THEME_BUNDLE in ownedProducts || ownedProducts.containsAll(StoreCatalog.Theme.all)
    } else {
        pending.productId in ownedProducts
    }

fun pendingPurchaseAfterResult(
    current: PendingPurchase?,
    result: PurchaseResult,
    displayName: String,
): PendingPurchase? = when (result) {
    is PurchaseResult.Pending -> PendingPurchase(result.productId, displayName)
    is PurchaseResult.Success -> if (current?.productId == result.productId) null else current
    is PurchaseResult.Cancelled, is PurchaseResult.Error -> current
}

object SideloadDistribution {
    const val BILLING_ENABLED: Boolean = false

    const val SPONSORS_URL: String = "https://github.com/sponsors/Avi0n"

    val donationUrls: List<String> = listOf(SPONSORS_URL)
}

object StoreCatalog {
    const val THEME_BUNDLE = "theme_bundle"

    object Theme {
        const val EMBER = "theme_ember"
        const val FERN = "theme_fern"
        const val MARINE = "theme_marine"
        const val OLIVE = "theme_olive"
        const val LAVENDER = "theme_lavender"
        const val SPRUCE = "theme_spruce"
        const val SAKURA = "theme_sakura"
        const val SOLARIZED = "theme_solarized"
        const val NORD = "theme_nord"
        const val CATPPUCCIN = "theme_catppuccin"

        val all: List<String> = listOf(
            EMBER, FERN, MARINE, OLIVE, LAVENDER, SPRUCE, SAKURA, SOLARIZED, NORD, CATPPUCCIN,
        )
    }

    object Tip {
        const val TIP_1 = "tip_1"
        const val TIP_2 = "tip_2"
        const val TIP_3 = "tip_3"
        const val TIP_4 = "tip_4"
        const val TIP_5 = "tip_5"
        const val TIP_6 = "tip_6"

        val all: List<String> = listOf(TIP_1, TIP_2, TIP_3, TIP_4, TIP_5, TIP_6)
    }

    val allProductIds: List<String> = listOf(THEME_BUNDLE) + Theme.all + Tip.all
}
