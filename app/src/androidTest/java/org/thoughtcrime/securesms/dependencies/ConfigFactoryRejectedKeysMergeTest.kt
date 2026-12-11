package org.thoughtcrime.securesms.dependencies

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import network.loki.messenger.libsession_util.Curve25519
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.GroupInfoConfig
import network.loki.messenger.libsession_util.GroupKeysConfig
import network.loki.messenger.libsession_util.GroupMembersConfig
import network.loki.messenger.libsession_util.util.KeyPair
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.session.libsession.messaging.MessagingModuleConfiguration
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.database.ConfigDatabase
import org.thoughtcrime.securesms.preferences.SharedPreferenceStorage
import java.io.File

/**
 * This runs the real [ConfigFactory.mergeGroupConfigMessages] on a poll's keys, info and members messages,
 * with a keys message libsession rejects among the keys, and asks it to skip that message as the poller does.
 *
 * The poller's own tests fake the merge, and the test of `loadKeyMessages` starts below it, so this is the
 * test that notices if the factory stops handing the poller's callback to the keys load. Without the
 * callback, one stored message fails every member's poll of the group.
 *
 * The factory runs on the app's own database and clock. Its login state is a generated account kept in
 * preferences of its own, so the app's account is not touched, and its database sync is replaced, since
 * building the real one needs most of the app.
 */
@RunWith(AndroidJUnit4::class)
class ConfigFactoryRejectedKeysMergeTest {

    private val target: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val group = ED25519.generate(null)
    private val admin = ED25519.generate(null)
    private val groupId = AccountId(IdPrefix.GROUP, group.pubKey.data)
    private val now = System.currentTimeMillis()

    private lateinit var account: LoggedInState
    private lateinit var configDatabase: ConfigDatabase
    private lateinit var factory: ConfigFactory
    private val synced = mutableListOf<AccountId>()

    @Before
    fun setUp() {
        val logins = LoginStateRepository(
            context = IsolatedPreferences(target),
            json = json,
            scope = scope,
            prefStorageFactory = object : SharedPreferenceStorage.Factory {
                override fun create(prefs: SharedPreferences) = SharedPreferenceStorage(prefs, json)
            },
        )
        account = LoggedInState.generate(seed = null)
        logins.update { account }

        val openHelper = EntryPointAccessors.fromApplication(target, DatabaseComponent::class.java).openHelper()
        configDatabase = ConfigDatabase(target) { openHelper }

        factory = ConfigFactory(
            configDatabase = configDatabase,
            storage = { error("the merge does not read storage") },
            loginStateRepository = logins,
            clock = MessagingModuleConfiguration.shared.snodeClock,
            configToDatabaseSync = { error("the database sync is replaced") },
            coroutineScope = scope,
        )
        factory.syncGroupConfigsToDatabase = { synchronized(synced) { synced += it } }
    }

    @After
    fun tearDown() {
        scope.cancel()
        configDatabase.deleteGroupConfigs(groupId)
        File(target.dataDir, "shared_prefs")
            .listFiles { file -> file.name.startsWith(PREFIX) }
            ?.forEach { target.deleteSharedPreferences(it.name.removeSuffix(".xml")) }
    }

    @Test
    fun aRejectedKeysMessageIsSkippedAndTheRestOfThePollMerges() {
        val messages = pollMessages()
        val skipped = mutableListOf<String>()

        val takenIn = factory.mergeGroupConfigMessages(
            groupId = groupId,
            keys = messages.keys,
            info = listOf(messages.info),
            members = listOf(messages.members),
        ) { skipped += it.hash }

        assertEquals(listOf(REJECTED_HASH), skipped)
        assertEquals(4, takenIn)
        factory.withGroupConfigs(groupId) { configs ->
            val keysHashes = configs.groupKeys.activeHashes()
            assertTrue(FIRST_KEYS_HASH in keysHashes)
            assertTrue(SECOND_KEYS_HASH in keysHashes)
            assertFalse(REJECTED_HASH in keysHashes)
            assertTrue(INFO_HASH in configs.groupInfo.activeHashes())
            assertEquals(GROUP_NAME, configs.groupInfo.getName())
            assertTrue(MEMBERS_HASH in configs.groupMembers.activeHashes())
        }
        assertEquals(listOf(groupId), synchronized(synced) { synced.toList() })
    }

    private class PollMessages(val keys: List<ConfigMessage>, val info: ConfigMessage, val members: ConfigMessage)

    /**
     * The admin builds two full keys messages, with a rejected copy of the first between them, then info and
     * members messages encrypted with the second key. The test account is a member, so every message is
     * addressed to it.
     */
    private fun pollMessages(): PollMessages {
        val info = GroupInfoConfig(group.pubKey.data, group.secretKey.data, null)
        val members = GroupMembersConfig(group.pubKey.data, group.secretKey.data, null)
        for (sessionId in listOf(sessionId(admin), account.accountId.hexString)) {
            members.set(members.getOrConstruct(sessionId))
        }
        val keys = GroupKeysConfig(
            userSecretKey = admin.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = group.secretKey.data,
            initialDump = null,
            info = info,
            members = members,
        )

        // A rekey's key stays pending until the admin loads the message back, as it does once the push lands.
        val first = keys.rekey(info.pointer, members.pointer)
        check(keys.loadKey(first, FIRST_KEYS_HASH, now))
        val second = keys.rekey(info.pointer, members.pointer)
        check(keys.loadKey(second, SECOND_KEYS_HASH, now + 1))

        info.setName(GROUP_NAME)
        val infoPush = info.push().messages.single().data
        val membersPush = members.push().messages.single().data

        return PollMessages(
            keys = listOf(
                ConfigMessage(FIRST_KEYS_HASH, first, now),
                // This is a valid message with one byte added after its signed dict, which libsession refuses
                // to load.
                ConfigMessage(REJECTED_HASH, first + byteArrayOf(0), now + 2),
                ConfigMessage(SECOND_KEYS_HASH, second, now + 1),
            ),
            info = ConfigMessage(INFO_HASH, infoPush, now + 3),
            members = ConfigMessage(MEMBERS_HASH, membersPush, now + 4),
        )
    }

    private fun sessionId(user: KeyPair): String =
        "05" + Curve25519.pubKeyFromED25519(user.pubKey.data).joinToString("") { "%02x".format(it) }

    /** Gives every preferences file a prefix of its own, so the login state here is not the app's. */
    private class IsolatedPreferences(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            super.getSharedPreferences("$PREFIX$name", mode)
    }

    private companion object {
        const val PREFIX = "config_factory_rejected_keys_test_"
        const val FIRST_KEYS_HASH = "keys-1"
        const val SECOND_KEYS_HASH = "keys-2"
        const val REJECTED_HASH = "rejected-1"
        const val INFO_HASH = "info-1"
        const val MEMBERS_HASH = "members-1"
        const val GROUP_NAME = "A group"
    }
}
