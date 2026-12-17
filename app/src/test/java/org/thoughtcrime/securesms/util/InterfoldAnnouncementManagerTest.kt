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
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.days

@RunWith(JUnit4::class)
class InterfoldAnnouncementManagerTest {

    private val start = InterfoldAnnouncementManager.END_TIME_MS - TimeUnit.DAYS.toMillis(10)
    private val prefs = InMemoryPreferenceStorage()

    @Test
    fun `an install exactly seven days old is not shown the announcement`() {
        val manager = manager(installedAt = start - TimeUnit.DAYS.toMillis(7))

        assertFalse(manager.shouldShowAnnouncement())
    }

    @Test
    fun `an install a day old is not shown the announcement`() {
        val manager = manager(installedAt = start - TimeUnit.DAYS.toMillis(1))

        assertFalse(manager.shouldShowAnnouncement())
    }

    @Test
    fun `an install older than seven days is shown the announcement`() {
        val manager = manager(installedAt = start - TimeUnit.DAYS.toMillis(7) - 1)

        assertTrue(manager.shouldShowAnnouncement())
    }

    @Test
    fun `the announcement is not shown again once dismissed, including after a restart`() {
        val installedAt = start - TimeUnit.DAYS.toMillis(30)
        val manager = manager(installedAt)

        assertTrue(manager.shouldShowAnnouncement())
        manager.onAnnouncementDismissed()
        assertFalse(manager.shouldShowAnnouncement())

        val restarted = manager(installedAt, now = start + TimeUnit.DAYS.toMillis(1))
        assertFalse(restarted.shouldShowAnnouncement())
    }

    @Test
    fun `the announcement is shown just before the end time`() {
        val manager = manager(
            installedAt = start - TimeUnit.DAYS.toMillis(30),
            now = InterfoldAnnouncementManager.END_TIME_MS - 1,
        )

        assertTrue(manager.shouldShowAnnouncement())
    }

    @Test
    fun `the announcement is never shown at or after the end time`() {
        val manager = manager(
            installedAt = start - TimeUnit.DAYS.toMillis(30),
            now = InterfoldAnnouncementManager.END_TIME_MS,
        )

        assertFalse(manager.shouldShowAnnouncement())

        manager.clock = { InterfoldAnnouncementManager.END_TIME_MS + TimeUnit.DAYS.toMillis(1) }
        assertFalse(manager.shouldShowAnnouncement())
    }

    @Test
    fun `the debug force override shows the announcement whatever has been recorded`() {
        val manager = manager(installedAt = start)
        manager.onAnnouncementDismissed()
        prefs[InterfoldAnnouncementManager.FORCE_DEBUG] = true

        assertTrue(manager.shouldShowAnnouncement())
    }

    @Test
    fun `a debug reset lets a dismissed announcement be shown again`() {
        val manager = manager(installedAt = start - TimeUnit.DAYS.toMillis(30))
        manager.shouldShowAnnouncement()
        manager.onAnnouncementDismissed()

        manager.resetForDebug()

        assertTrue(manager.shouldShowAnnouncement())
    }

    @Test
    fun `the time the announcement was closed is kept until a debug reset`() {
        val manager = manager(installedAt = start - TimeUnit.DAYS.toMillis(30))
        assertFalse(manager.wasAnnouncementShownWithin(1.days))

        manager.onAnnouncementDismissed()
        manager.clock = { start + TimeUnit.HOURS.toMillis(23) }
        assertTrue(manager.wasAnnouncementShownWithin(1.days))

        manager.resetForDebug()
        assertFalse(manager.wasAnnouncementShownWithin(1.days))
    }

    private fun manager(installedAt: Long, now: Long = start): InterfoldAnnouncementManager {
        val packageManager = mock<PackageManager> {
            on { getPackageInfo(any<String>(), any<Int>()) } doReturn PackageInfo().apply {
                firstInstallTime = installedAt
            }
        }
        val context = mock<Context> {
            on { this.packageManager } doReturn packageManager
            on { packageName } doReturn "network.loki.messenger"
        }
        return InterfoldAnnouncementManager(context, prefs).apply { clock = { now } }
    }
}
