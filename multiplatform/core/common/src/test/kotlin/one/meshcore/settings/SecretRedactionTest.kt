package one.meshcore.settings

import one.meshcore.billing.OwnedPurchase
import one.meshcore.billing.PurchaseState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecretRedactionTest {
    @Test
    fun generatedIdentityToStringRedactsExpandedPrivateKey() {
        val secret = ByteArray(64) { index -> (index + 0x11).toByte() }
        val pub = ByteArray(32) { 0xAA.toByte() }
        val identity = KeyGenerationService.GeneratedIdentity(expandedPrivateKey = secret, publicKey = pub)

        val rendered = identity.toString()
        assertTrue(rendered.contains("expandedPrivateKey=<redacted>"))
        assertTrue(rendered.contains("publicKey=<32B>"))
        assertFalse(rendered.contains("17, 18, 19"))
    }

    @Test
    fun ownedPurchaseToStringRedactsPurchaseToken() {
        val token = "sensitive-play-purchase-token-xyz"
        val purchase = OwnedPurchase(
            productIds = listOf("theme_bundle"),
            purchaseToken = token,
            state = PurchaseState.PURCHASED,
            isAcknowledged = true,
        )

        val rendered = purchase.toString()
        assertTrue(rendered.contains("purchaseToken=<redacted>"))
        assertFalse(rendered.contains(token))
    }
}
