package org.thoughtcrime.securesms.util

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.session.libsession.utilities.TextSecurePreferences
import org.thoughtcrime.securesms.debugmenu.DebugMenuViewModel.Companion.TRUE
import java.util.concurrent.TimeUnit

@RunWith(JUnit4::class)
class DonationManagerTest {

    @Test
    fun `disabled - a due schedule does not show the CTA or write anything`() {
        val prefs = prefs()
        val manager = manager(prefs, installedDaysAgo = 30, enabled = false)

        assertFalse(manager.shouldShowDonationCTA())
        verifyNothingWritten(prefs)
    }

    @Test
    fun `disabled - a pending positive-review flag does not show the CTA and survives`() {
        val prefs = prefs(showFromReview = true)
        val manager = manager(prefs, installedDaysAgo = 0, enabled = false)

        assertFalse(manager.shouldShowDonationCTA())
        verifyNothingWritten(prefs)
    }

    @Test
    fun `disabled - the debug review override still forces the CTA`() {
        val prefs = prefs(showFromReviewDebug = TRUE)
        val manager = manager(prefs, installedDaysAgo = 0, enabled = false)

        assertTrue(manager.shouldShowDonationCTA())
    }

    @Test
    fun `enabled - a due schedule shows the CTA`() {
        val manager = manager(prefs(), installedDaysAgo = 30, enabled = true)

        assertTrue(manager.shouldShowDonationCTA())
    }

    @Test
    fun `enabled - a schedule that is not yet due does not show the CTA`() {
        val manager = manager(prefs(), installedDaysAgo = 1, enabled = true)

        assertFalse(manager.shouldShowDonationCTA())
    }

    @Test
    fun `enabled - a pending positive-review flag shows the CTA and is consumed`() {
        val prefs = prefs(showFromReview = true)
        val manager = manager(prefs, installedDaysAgo = 0, enabled = true)

        assertTrue(manager.shouldShowDonationCTA())
        verify(prefs).setShowDonationCTAFromPositiveReview(false)
    }

    @Test
    fun `enabled - a user who has donated is never shown the CTA`() {
        val prefs = prefs(showFromReview = true, hasDonated = true)
        val manager = manager(prefs, installedDaysAgo = 30, enabled = true)

        assertFalse(manager.shouldShowDonationCTA())
    }

    private fun prefs(
        showFromReview: Boolean = false,
        showFromReviewDebug: String? = null,
        hasDonated: Boolean = false,
    ): TextSecurePreferences = mock {
        on { showDonationCTAFromPositiveReview() } doReturn showFromReview
        on { showDonationCTAFromPositiveReviewDebug() } doReturn showFromReviewDebug
        on { hasDonated() } doReturn hasDonated
        on { hasCopiedDonationURL() } doReturn false
        on { seenDonationCTAAmount() } doReturn 0
        on { lastSeenDonationCTA() } doReturn 0L
    }

    private fun manager(
        prefs: TextSecurePreferences,
        installedDaysAgo: Long,
        enabled: Boolean,
    ): DonationManager {
        val packageManager = mock<PackageManager> {
            on { getPackageInfo(any<String>(), any<Int>()) } doReturn PackageInfo().apply {
                firstInstallTime = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(installedDaysAgo)
            }
        }
        val context = mock<Context> {
            on { this.packageManager } doReturn packageManager
            on { packageName } doReturn "network.loki.messenger"
        }
        return DonationManager(context, prefs).apply { automaticDonationCTAEnabled = enabled }
    }

    private fun verifyNothingWritten(prefs: TextSecurePreferences) {
        verify(prefs, never()).setShowDonationCTAFromPositiveReview(any())
        verify(prefs, never()).setSeenDonationCTAAmount(any())
        verify(prefs, never()).setLastSeenDonationCTA(any())
        verify(prefs, never()).setHasDonated(any())
        verify(prefs, never()).setHasCopiedDonationURL(any())
    }
}
