package org.thoughtcrime.securesms.configs

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import org.junit.Rule
import org.junit.Test
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.snode.SwarmDirectory
import org.session.libsession.snode.model.StoreMessageResponse
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.session.libsignal.utilities.Snode
import org.thoughtcrime.securesms.util.MockLoggingRule
import java.time.Instant

/**
 * What the uploader loads once the swarm has stored an admin's pending keys message.
 *
 * A second rekey can be made while the first is being stored. The uploader must load the message it
 * stored under the hash the swarm returned, and leave the second pending so that it is pushed in turn.
 */
class ConfigUploaderKeysConfirmTest {
    @get:Rule
    val loggingRule = MockLoggingRule()

    private val groupId = AccountId(IdPrefix.GROUP, ByteArray(32) { 1 })
    private val firstRekey = "first rekey".toByteArray()
    private val secondRekey = "second rekey".toByteArray()

    private var pending: ByteArray? = firstRekey
    private val keys = mockk<MutableGroupKeysConfig>().also { keys ->
        every { keys.pendingConfig() } answers { pending }
        every { keys.loadKey(any(), any(), any()) } returns true
    }
    private val configs = mockk<MutableGroupConfigs>(relaxed = true).also { configs ->
        every { configs.groupMembers.needsPush() } returns false
        every { configs.groupInfo.needsPush() } returns false
        every { configs.groupKeys } returns keys
    }

    private val uploader = ConfigUploader(
        configFactory = mockk(),
        storageProtocol = mockk(),
        clock = mockk<SnodeClock>().also { every { it.currentTimeMillis() } returns NOW_MS },
        networkConnectivity = mockk(),
        swarmDirectory = mockk<SwarmDirectory>().also {
            coEvery { it.getSingleTargetSnode(groupId.hexString) } returns Snode("https://node", 443, null)
        },
        pathManager = mockk(),
        // The second rekey is made while the swarm is storing the first.
        snodeApiExecutor = mockk { coEvery { send(any(), any()) } answers {
            pending = secondRekey
            StoreMessageResponse(STORED_HASH, Instant.ofEpochMilli(STORED_AT_MS))
        } },
        storeMessageApiFactory = mockk(relaxed = true),
        deleteMessageApiFactory = mockk(),
    ).also { it.groupKeysNamespace = { GROUP_KEYS_NAMESPACE } }

    @Test
    fun `a rekey made while the pending one is stored is not loaded in its place`() = runTest {
        uploader.pushGroupConfigsChangesIfNeeded(ByteArray(64), groupId) { access -> access(configs) }

        verify(exactly = 1) { keys.loadKey(firstRekey, STORED_HASH, STORED_AT_MS) }
        verify(exactly = 0) { keys.loadKey(secondRekey, any(), any()) }
    }

    private companion object {
        const val NOW_MS = 1_700_000_000_000L
        const val STORED_AT_MS = NOW_MS + 5
        const val STORED_HASH = "stored-hash"
        const val GROUP_KEYS_NAMESPACE = 12
    }
}
