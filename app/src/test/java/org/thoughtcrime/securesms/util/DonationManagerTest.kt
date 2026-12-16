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
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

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
    fun `disabled - the debug force override still forces the CTA`() {
        val prefs = prefs(forceDebug = TRUE)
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
    fun `enabled - a user who has donated is never shown the CTA`() {
        val prefs = prefs(hasDonated = true)
        val manager = manager(prefs, installedDaysAgo = 30, enabled = true)

        assertFalse(manager.shouldShowDonationCTA())
    }

    @Test
    fun `the debug force override does not show the CTA to a user who has donated`() {
        val prefs = prefs(forceDebug = TRUE, hasDonated = true)
        val manager = manager(prefs, installedDaysAgo = 0, enabled = false)

        assertFalse(manager.shouldShowDonationCTA())
    }

    @Test
    fun `a CTA that was never shown was not shown within a day`() {
        val manager = manager(prefs(), installedDaysAgo = 30, enabled = true)

        assertFalse(manager.wasDonationCTAShownWithin(1.days))
    }

    @Test
    fun `a CTA shown an hour ago was shown within a day`() {
        val prefs = prefs(lastSeen = System.currentTimeMillis() - 1.hours.inWholeMilliseconds)
        val manager = manager(prefs, installedDaysAgo = 30, enabled = true)

        assertTrue(manager.wasDonationCTAShownWithin(1.days))
    }

    @Test
    fun `a CTA shown two days ago was not shown within a day`() {
        val prefs = prefs(lastSeen = System.currentTimeMillis() - 2.days.inWholeMilliseconds)
        val manager = manager(prefs, installedDaysAgo = 30, enabled = true)

        assertFalse(manager.wasDonationCTAShownWithin(1.days))
    }

    private fun prefs(
        forceDebug: String? = null,
        hasDonated: Boolean = false,
        lastSeen: Long = 0L,
    ): TextSecurePreferences = mock {
        on { forceDonationCTADebug() } doReturn forceDebug
        on { hasDonated() } doReturn hasDonated
        on { hasCopiedDonationURL() } doReturn false
        on { seenDonationCTAAmount() } doReturn 0
        on { lastSeenDonationCTA() } doReturn lastSeen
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
        verify(prefs, never()).setSeenDonationCTAAmount(any())
        verify(prefs, never()).setLastSeenDonationCTA(any())
        verify(prefs, never()).setHasDonated(any())
        verify(prefs, never()).setHasCopiedDonationURL(any())
    }
}
