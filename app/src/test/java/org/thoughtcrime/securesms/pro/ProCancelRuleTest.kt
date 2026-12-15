package org.thoughtcrime.securesms.pro

import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_APP_STORE
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_GOOGLE_PLAY
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_STF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When Manage Pro offers Cancel ([showsCancel]) and which provider's plan a tap cancels
 * ([renewingPlanProviderSlug]), including a grant made while a store subscription renews.
 */
class ProCancelRuleTest {

    private val stfPlan = previewAutoRenewingApple.copy(
        providerData = previewAppleMetaData.copy(slug = PAYMENT_PROVIDER_STF)
    )

    @Test
    fun `Cancel shows for an active plan that renews with no refund pending`() {
        assertTrue(showsCancel(previewAutoRenewingApple, autoRenewing = true, refundRequested = false))
    }

    @Test
    fun `Cancel shows before plan detail when config says the plan renews`() {
        assertTrue(showsCancel(ProStatus.Active.FromLocalState, autoRenewing = true, refundRequested = false))
    }

    @Test
    fun `Cancel shows for a grant while config says a plan renews`() {
        assertTrue(showsCancel(stfPlan, autoRenewing = true, refundRequested = false))
    }

    @Test
    fun `Cancel hides when config says nothing renews, whatever the response said`() {
        assertFalse(showsCancel(previewAutoRenewingApple, autoRenewing = false, refundRequested = false))
        assertFalse(showsCancel(stfPlan, autoRenewing = false, refundRequested = false))
    }

    @Test
    fun `Cancel hides while a refund is pending`() {
        assertFalse(showsCancel(previewAutoRenewingApple, autoRenewing = true, refundRequested = true))
    }

    @Test
    fun `Cancel hides unless the plan is active`() {
        assertFalse(showsCancel(previewExpiredApple, autoRenewing = true, refundRequested = false))
        assertFalse(showsCancel(ProStatus.NeverSubscribed, autoRenewing = true, refundRequested = false))
    }

    @Test
    fun `a store payment is cancelled with its own store`() {
        assertEquals(PAYMENT_PROVIDER_APP_STORE, renewingPlanProviderSlug(PAYMENT_PROVIDER_APP_STORE, playRenews = true))
        assertEquals(PAYMENT_PROVIDER_GOOGLE_PLAY, renewingPlanProviderSlug(PAYMENT_PROVIDER_GOOGLE_PLAY, playRenews = false))
    }

    @Test
    fun `a grant beside a plan that Play renews is cancelled with Google Play`() {
        assertEquals(PAYMENT_PROVIDER_GOOGLE_PLAY, renewingPlanProviderSlug(PAYMENT_PROVIDER_STF, playRenews = true))
    }

    @Test
    fun `a grant with no plan renewing in Play cannot be told`() {
        assertNull(renewingPlanProviderSlug(PAYMENT_PROVIDER_STF, playRenews = false))
    }
}
