package one.meshcore.billing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.theme.AppTheme
import one.meshcore.theme.ThemeAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeFulfiller : PurchaseFulfiller {
    val acknowledged = mutableListOf<String>()
    val consumed = mutableListOf<String>()

    override suspend fun acknowledge(purchaseToken: String): Boolean {
        acknowledged += purchaseToken
        return true
    }

    override suspend fun consume(purchaseToken: String): Boolean {
        consumed += purchaseToken
        return true
    }
}

private class FlakyAcknowledgeFulfiller(private val succeedFromAttempt: Int) : PurchaseFulfiller {
    val acknowledged = mutableListOf<String>()

    override suspend fun acknowledge(purchaseToken: String): Boolean {
        acknowledged += purchaseToken
        return acknowledged.size >= succeedFromAttempt
    }

    override suspend fun consume(purchaseToken: String): Boolean = true
}

private fun purchased(productId: String, token: String = "token-$productId", acknowledged: Boolean = false) =
    OwnedPurchase(listOf(productId), token, PurchaseState.PURCHASED, acknowledged)

private fun available(vararg purchases: OwnedPurchase) = PurchaseQueryResult.Available(purchases.toList())

class EntitlementReconcilerTest {
    @Test
    fun grantsThenAcknowledgesNonConsumable() = runTest {
        val store = EntitlementStore()
        val fulfiller = FakeFulfiller()
        EntitlementReconciler(store, fulfiller).reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }

        assertTrue(store.ownsThemeBundle())
        assertEquals(listOf("token-${StoreCatalog.THEME_BUNDLE}"), fulfiller.acknowledged)
        assertTrue(fulfiller.consumed.isEmpty())
    }

    @Test
    fun alreadyAcknowledgedIsNotReAcknowledged() = runTest {
        val store = EntitlementStore()
        val fulfiller = FakeFulfiller()
        EntitlementReconciler(store, fulfiller)
            .reconcile { available(purchased(StoreCatalog.THEME_BUNDLE, acknowledged = true)) }

        assertTrue(store.ownsThemeBundle())
        assertTrue(fulfiller.acknowledged.isEmpty())
    }

    @Test
    fun consumableIsConsumedNotGrantedNorAcknowledged() = runTest {
        val store = EntitlementStore()
        val fulfiller = FakeFulfiller()
        EntitlementReconciler(store, fulfiller).reconcile { available(purchased(StoreCatalog.Tip.TIP_1)) }

        assertEquals(listOf("token-${StoreCatalog.Tip.TIP_1}"), fulfiller.consumed)
        assertTrue(fulfiller.acknowledged.isEmpty())
        assertFalse(store.isOwned(StoreCatalog.Tip.TIP_1))
    }

    @Test
    fun fulfillingAConsumableClearsAMatchingPendingBanner() = runTest {
        val store = EntitlementStore()
        store.applyPurchaseResult(PurchaseResult.Pending(StoreCatalog.Tip.TIP_1), "Coffee")
        EntitlementReconciler(store, FakeFulfiller()).apply(listOf(purchased(StoreCatalog.Tip.TIP_1)))
        assertEquals(null, store.pendingPurchase.value)
    }

    @Test
    fun grantingTheBundleClearsAMatchingPendingBanner() = runTest {
        val store = EntitlementStore()
        store.applyPurchaseResult(PurchaseResult.Pending(StoreCatalog.THEME_BUNDLE), "All themes")
        EntitlementReconciler(store, FakeFulfiller()).apply(listOf(purchased(StoreCatalog.THEME_BUNDLE)))
        assertEquals(null, store.pendingPurchase.value)
    }

    @Test
    fun pendingPurchaseGrantsNothing() = runTest {
        val store = EntitlementStore()
        val fulfiller = FakeFulfiller()
        val pending = OwnedPurchase(listOf(StoreCatalog.THEME_BUNDLE), "t", PurchaseState.PENDING, false)
        EntitlementReconciler(store, fulfiller).reconcile { available(pending) }

        assertFalse(store.ownsThemeBundle())
        assertTrue(fulfiller.acknowledged.isEmpty())
        assertTrue(fulfiller.consumed.isEmpty())
    }

    @Test
    fun refundRevokesBundleAndFallsBackToDefaultTheme() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }
        val selectedTheme = StoreCatalog.Theme.EMBER.removePrefix("theme_")
        assertTrue(ThemeAccess.isAccessible(selectedTheme, store))

        reconciler.reconcile { available() }

        assertFalse(store.ownsThemeBundle())
        assertEquals(
            AppTheme.DEFAULT_ID,
            ThemeAccess.resolveAccessibleThemeId(selectedTheme, store, billingEnabled = true),
        )
    }

    @Test
    fun unavailableQueryRevokesNothing() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }
        assertTrue(store.ownsThemeBundle())

        reconciler.reconcile { PurchaseQueryResult.Unavailable }

        assertTrue(store.ownsThemeBundle())
    }

    @Test
    fun onlyAnAvailableQueryMakesTheOwnedSetAuthoritative() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        assertFalse(store.isAuthoritative.value)

        reconciler.reconcile { PurchaseQueryResult.Unavailable }
        assertFalse(store.isAuthoritative.value)

        reconciler.reconcile { available() }
        assertTrue(store.isAuthoritative.value)
    }

    @Test
    fun applyDoesNotRevokeOnPartialDelivery() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        store.grant(StoreCatalog.THEME_BUNDLE)

        reconciler.apply(listOf(purchased(StoreCatalog.Tip.TIP_1)))

        assertTrue(store.ownsThemeBundle())
    }

    @Test
    fun consumedTipIsNotRevokedWhenAbsent() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        store.grant(StoreCatalog.Tip.TIP_1)

        reconciler.reconcile { available() }

        assertTrue(store.isOwned(StoreCatalog.Tip.TIP_1))
    }

    @Test
    fun failedAcknowledgeIsRetriedAndGrantStaysIdempotent() = runTest {
        val store = EntitlementStore()
        val fulfiller = FlakyAcknowledgeFulfiller(succeedFromAttempt = 2)
        val reconciler = EntitlementReconciler(store, fulfiller, fulfillmentAttempts = 1)

        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }
        assertTrue(store.ownsThemeBundle())
        assertEquals(1, fulfiller.acknowledged.size)

        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }
        assertEquals(2, fulfiller.acknowledged.size)
        assertTrue(store.ownsThemeBundle())

        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE, acknowledged = true)) }
        assertEquals(2, fulfiller.acknowledged.size)
    }

    @Test
    fun transientAcknowledgeFailureRetriesInPlaceUpToBoundedLimit() = runTest {
        val store = EntitlementStore()
        val fulfiller = FlakyAcknowledgeFulfiller(succeedFromAttempt = 3)
        val reconciler = EntitlementReconciler(store, fulfiller, fulfillmentAttempts = 3, retryDelayMillis = 0L)

        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }

        assertEquals(3, fulfiller.acknowledged.size)
        assertTrue(store.ownsThemeBundle())
    }

    @Test
    fun persistentAcknowledgeFailureStopsAtMaxAttemptsAndPreservesGrant() = runTest {
        val store = EntitlementStore()
        val fulfiller = FlakyAcknowledgeFulfiller(succeedFromAttempt = 99)
        val reconciler = EntitlementReconciler(store, fulfiller, fulfillmentAttempts = 3, retryDelayMillis = 0L)

        reconciler.reconcile { available(purchased(StoreCatalog.THEME_BUNDLE)) }

        assertEquals(3, fulfiller.acknowledged.size)
        assertTrue(store.ownsThemeBundle())
    }

    @Test
    fun applyDuringReconcileQuerySuspensionKeepsFreshGrant() = runTest {
        val store = EntitlementStore()
        val reconciler = EntitlementReconciler(store, FakeFulfiller())
        val releaseQuery = CompletableDeferred<Unit>()
        val queryStarted = CompletableDeferred<Unit>()

        val reconcileJob = launch {
            reconciler.reconcile {
                queryStarted.complete(Unit)
                releaseQuery.await()
                available()
            }
        }
        queryStarted.await()

        val applyJob = launch { reconciler.apply(listOf(purchased(StoreCatalog.THEME_BUNDLE))) }
        testScheduler.runCurrent()
        assertFalse(store.ownsThemeBundle())

        releaseQuery.complete(Unit)
        reconcileJob.join()
        applyJob.join()

        assertTrue(store.ownsThemeBundle())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun tipPurchasePersistsHasTippedAndUpdatesHasSupportedAcrossLaunches() = runTest {
        val prefsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val prefs = InMemoryPreferencesStore()
            val firstStore = EntitlementStore(prefs, prefsScope)
            advanceUntilIdle()
            assertFalse(firstStore.hasTipped.value)
            assertFalse(firstStore.hasSupported())

            firstStore.applyPurchaseResult(PurchaseResult.Success(StoreCatalog.THEME_BUNDLE), "All themes")
            assertFalse(firstStore.hasTipped.value)
            firstStore.grant(StoreCatalog.THEME_BUNDLE)
            assertTrue(firstStore.hasSupported())

            val tipOnlyPrefs = InMemoryPreferencesStore()
            val tipStore = EntitlementStore(tipOnlyPrefs, prefsScope)
            advanceUntilIdle()
            tipStore.applyPurchaseResult(PurchaseResult.Success(StoreCatalog.Tip.TIP_1), "Coffee")
            advanceUntilIdle()
            assertTrue(tipStore.hasTipped.value)
            assertTrue(tipStore.hasSupported())
            assertEquals(true, tipOnlyPrefs.getBoolean(PersistenceKeys.HAS_TIPPED))

            val relaunched = EntitlementStore(tipOnlyPrefs, prefsScope)
            advanceUntilIdle()
            assertTrue(relaunched.hasTipped.value)
            assertTrue(relaunched.hasSupported())
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun reconcilerMarksTippedWhenFulfillingPurchasedConsumable() = runTest {
        val store = EntitlementStore()
        val fulfiller = FakeFulfiller()
        EntitlementReconciler(store, fulfiller).reconcile { available(purchased(StoreCatalog.Tip.TIP_2)) }
        assertTrue(store.hasTipped.value)
        assertTrue(store.hasSupported())
    }
}
