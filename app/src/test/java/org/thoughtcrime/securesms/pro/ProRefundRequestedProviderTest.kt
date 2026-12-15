package org.thoughtcrime.securesms.pro

import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_APP_STORE
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_GOOGLE_PLAY
import network.loki.messenger.libsession_util.pro.BackendRequests.PAYMENT_PROVIDER_STF
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.thoughtcrime.securesms.pro.ProStatusManager.Companion.refundRequestedFor

/**
 * The synced refund-requested flag, which only Apple's refund sheet sets, counted only while the latest
 * payment is the App Store's, or while no payment is known yet.
 */
class ProRefundRequestedProviderTest {

    @Test
    fun `the flag counts for an App Store payment`() {
        assertTrue(refundRequestedFor(flagSet = true, latestPaymentProvider = PAYMENT_PROVIDER_APP_STORE))
    }

    @Test
    fun `the flag is ignored for a Google Play payment`() {
        assertFalse(refundRequestedFor(flagSet = true, latestPaymentProvider = PAYMENT_PROVIDER_GOOGLE_PLAY))
    }

    @Test
    fun `the flag is ignored for a Session Technology Foundation grant`() {
        assertFalse(refundRequestedFor(flagSet = true, latestPaymentProvider = PAYMENT_PROVIDER_STF))
    }

    @Test
    fun `the flag counts while no payment is known`() {
        assertTrue(refundRequestedFor(flagSet = true, latestPaymentProvider = null))
    }

    @Test
    fun `no flag is no refund whatever the payment`() {
        assertFalse(refundRequestedFor(flagSet = false, latestPaymentProvider = PAYMENT_PROVIDER_APP_STORE))
        assertFalse(refundRequestedFor(flagSet = false, latestPaymentProvider = null))
    }
}
