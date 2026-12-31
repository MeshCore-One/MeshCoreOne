package one.meshcore.settings.ui

import one.meshcore.billing.EntitlementStore
import one.meshcore.billing.ProductDetails
import one.meshcore.billing.ProductQueryResult
import one.meshcore.billing.PurchaseQueryResult
import one.meshcore.billing.PurchaseResult
import one.meshcore.billing.StoreCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SupportCatalogLoadTest {
    private val themes = ProductDetails(
        productId = "themes.bundle",
        title = "All themes",
        description = "",
        formattedPrice = "$4.99",
    )

    @Test
    fun anEmptyCatalogAndAFailedQueryBothFailToLoad() {
        val loaded = supportCatalogLoad(ProductQueryResult.Available(listOf(themes)))
        assertEquals(mapOf("themes.bundle" to themes), loaded.products)
        assertFalse(loaded.failed)

        val empty = supportCatalogLoad(ProductQueryResult.Available(emptyList()))
        assertEquals(emptyMap(), empty.products)
        assertTrue(empty.failed)

        val unavailable = supportCatalogLoad(ProductQueryResult.Unavailable)
        assertEquals(emptyMap(), unavailable.products)
        assertTrue(unavailable.failed)
    }

    @Test
    fun aVerifiedPurchaseShowsThanksAndAnythingElseReportsStatus() {
        var thanks = 0
        var status = 0
        applySupportPurchaseFollowUp(PurchaseResult.Success("themes.bundle"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(0, status)
        applySupportPurchaseFollowUp(PurchaseResult.Error("tip.1", "network"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(1, status)
        applySupportPurchaseFollowUp(PurchaseResult.Cancelled("tip.1"), { thanks += 1 }, { status += 1 })
        assertEquals(1, thanks)
        assertEquals(2, status)
    }

    @Test
    fun aLivePurchaseListSucceedsAndAFailedQueryDoesNot() {
        var success = 0
        var unavailable = 0
        applySupportRestore(PurchaseQueryResult.Available(emptyList()), { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(0, unavailable)
        applySupportRestore(PurchaseQueryResult.Unavailable, { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(1, unavailable)
        applySupportRestore(null, { success += 1 }, { unavailable += 1 })
        assertEquals(1, success)
        assertEquals(1, unavailable)
    }

    @Test
    fun themeUnlockPolicyFollowsBillingFlagAndBundleEntitlement() {
        assertTrue(ownsEveryPurchasableTheme(null, billingEnabled = true))
        val store = EntitlementStore()
        assertTrue(ownsEveryPurchasableTheme(store, billingEnabled = false))
        assertFalse(ownsEveryPurchasableTheme(store, billingEnabled = true))
        store.grant(StoreCatalog.THEME_BUNDLE)
        assertTrue(ownsEveryPurchasableTheme(store, billingEnabled = true))
    }

    @Test
    fun onlyMassiveAndEpicTipsConfirmFirst() {
        assertTrue(isHighValueTip(StoreCatalog.Tip.TIP_5))
        assertTrue(isHighValueTip(StoreCatalog.Tip.TIP_6))
        listOf(
            StoreCatalog.Tip.TIP_1,
            StoreCatalog.Tip.TIP_2,
            StoreCatalog.Tip.TIP_3,
            StoreCatalog.Tip.TIP_4,
        ).forEach { assertFalse(isHighValueTip(it)) }
    }
}
