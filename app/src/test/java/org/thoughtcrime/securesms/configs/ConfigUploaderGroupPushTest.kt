package org.thoughtcrime.securesms.configs

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.ConfigUpdateNotification
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.util.NetworkConnectivity
import kotlin.test.assertEquals

/**
 * When the uploader pushes each group's configs after a change.
 *
 * A change waits a second before its push, and that wait is kept for each group on its own, so a change to
 * one group never holds back or drops the push of another.
 */
class ConfigUploaderGroupPushTest {

    private val groupA = AccountId(IdPrefix.GROUP, ByteArray(32) { 1 })
    private val groupB = AccountId(IdPrefix.GROUP, ByteArray(32) { 2 })

    private val notifications = MutableSharedFlow<ConfigUpdateNotification>(extraBufferCapacity = 16)

    private val uploader = ConfigUploader(
        configFactory = mockk<ConfigFactoryProtocol>().also {
            every { it.configUpdateNotifications } returns notifications
        },
        storageProtocol = mockk(),
        clock = mockk(),
        // Offline, so the onion path never becomes available and only changes make a group due.
        networkConnectivity = mockk<NetworkConnectivity>().also {
            every { it.networkAvailable } returns MutableStateFlow(false)
        },
        swarmDirectory = mockk(),
        pathManager = mockk(),
        snodeApiExecutor = mockk(),
        storeMessageApiFactory = mockk(),
        deleteMessageApiFactory = mockk(),
    )

    @Test
    fun `two groups that change within a second of each other are both pushed`() = runTest {
        val pushed = mutableListOf<AccountId>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            uploader.groupsToPush().collect { pushed += it }
        }

        changed(groupA)
        advanceTimeBy(500)
        changed(groupB)
        advanceTimeBy(2_000)
        runCurrent()

        assertEquals(listOf(groupA, groupB), pushed)
    }

    @Test
    fun `a group that changes again within a second is pushed once, a second after its last change`() = runTest {
        val pushed = mutableListOf<AccountId>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            uploader.groupsToPush().collect { pushed += it }
        }

        changed(groupA)
        advanceTimeBy(500)
        changed(groupA)
        advanceTimeBy(900)
        runCurrent()
        assertEquals(emptyList(), pushed)

        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(groupA), pushed)
    }

    private suspend fun changed(group: AccountId) {
        notifications.emit(ConfigUpdateNotification.GroupConfigsUpdated(group, fromMerge = false))
    }
}
