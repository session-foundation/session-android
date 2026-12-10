package org.thoughtcrime.securesms.dependencies

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import network.loki.messenger.libsession_util.Curve25519
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.GroupInfoConfig
import network.loki.messenger.libsession_util.GroupKeysConfig
import network.loki.messenger.libsession_util.GroupMembersConfig
import network.loki.messenger.libsession_util.util.Bytes
import network.loki.messenger.libsession_util.util.GroupInfo
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.session.libsession.messaging.MessagingModuleConfiguration
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.ConfigUpdateNotification
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsession.utilities.withMutableGroupConfigs
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import org.thoughtcrime.securesms.auth.LoggedInState
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.database.ConfigDatabase
import org.thoughtcrime.securesms.preferences.SharedPreferenceStorage
import java.io.File

/**
 * This runs the real [ConfigFactory.mergeGroupConfigMessages] on an admin's supplementals until libsession
 * asks for a rekey, and checks that the merge issues it.
 *
 * libsession asks an admin to rekey once enough supplementals against the newest generation outweigh its
 * full rekey message. The merge must then rekey, and report a change, since the change notification is
 * what has the uploader push the new keys message. libsession stops asking while that rekey is pending,
 * and once it comes back the supplementals belong to an older generation, so the merge rekeys only once.
 * A member is never asked.
 *
 * The factory runs on the app's own database and clock, with a generated account whose login state is
 * kept in preferences of its own. The rows it writes to the config table are deleted afterwards.
 */
@RunWith(AndroidJUnit4::class)
class MergeRekeyTest {

    private val target: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val group = ED25519.generate(null)
    private val otherAdmin = ED25519.generate(null)
    private val groupId = AccountId(IdPrefix.GROUP, group.pubKey.data)
    private val now = System.currentTimeMillis()

    private lateinit var account: LoggedInState
    private lateinit var configDatabase: ConfigDatabase
    private lateinit var factory: ConfigFactory
    private val updates = mutableListOf<ConfigUpdateNotification.GroupConfigsUpdated>()

    private fun start(asAdmin: Boolean) {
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
        factory.syncGroupConfigsToDatabase = {}

        // The factory reads whether this device is an admin from the user's groups config.
        factory.withMutableUserConfigs {
            it.userGroups.set(
                GroupInfo.ClosedGroupInfo(
                    groupAccountId = groupId.hexString,
                    adminKey = if (asAdmin) group.secretKey else null,
                    authData = if (asAdmin) null else Bytes(ByteArray(100) { 4 }),
                    priority = 0L,
                    invited = false,
                    name = GROUP_NAME,
                    kicked = false,
                    destroyed = false,
                    joinedAtSecs = 0L,
                )
            )
        }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            factory.configUpdateNotifications
                .filterIsInstance<ConfigUpdateNotification.GroupConfigsUpdated>()
                .collect { synchronized(updates) { updates += it } }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        val db = EntryPointAccessors.fromApplication(target, DatabaseComponent::class.java).openHelper().writableDatabase
        for (owner in listOf(groupId.hexString, account.accountId.hexString)) {
            db.delete("configs_table", "publicKey = ?", arrayOf<Any>(owner))
        }
        File(target.dataDir, "shared_prefs")
            .listFiles { file -> file.name.startsWith(PREFIX) }
            ?.forEach { target.deleteSharedPreferences(it.name.removeSuffix(".xml")) }
    }

    @Test
    fun anAdminRekeysOnceWhenItsSupplementalsOutweighTheRekey() {
        start(asAdmin = true)
        val (full, supplementals) = supplementalsOutweighingTheirRekey()
        assertEquals(-1, generation())

        merge(full)
        awaitUpdates(1)
        assertEquals(0, generation())

        // Short of the threshold, a merge changes nothing that needs pushing and does not rekey.
        merge(*supplementals.dropLast(1).toTypedArray())
        assertNull(pendingKeysMessage())
        settleThenAssertUpdates(1)

        // The supplemental that crosses it makes the merge rekey and report the change.
        merge(supplementals.last())
        val pending = pendingKeysMessage()
        assertNotNull(pending)
        awaitUpdates(2)

        // A merge before the new message comes back does not rekey again.
        merge(supplementals.first())
        assertArrayEquals(pending, pendingKeysMessage())
        settleThenAssertUpdates(2)

        // The new message comes back, as the uploader loads it once its store lands, and starts a new
        // generation. The supplementals then count for the old one, so the next merge does not rekey.
        factory.withMutableGroupConfigs(groupId) { it.groupKeys.loadKey(pending!!, REKEY_HASH, now + 100_000) }
        assertEquals(1, generation())
        merge(supplementals.first())
        assertNull(pendingKeysMessage())
        factory.withGroupConfigs(groupId) { assertFalse(it.groupKeys.needsRekey()) }
    }

    @Test
    fun aMemberNeverRekeys() {
        start(asAdmin = false)
        val (full, supplementals) = supplementalsOutweighingTheirRekey(alsoFor = account.accountId.hexString)

        merge(full, *supplementals.toTypedArray())

        assertEquals(0, generation())
        assertNull(pendingKeysMessage())
        factory.withGroupConfigs(groupId) { assertFalse(it.groupKeys.needsRekey()) }
    }

    /**
     * Another admin device of the group rekeys, then issues a supplemental for each of a run of new members,
     * until there are enough of them and they hold more bytes than the rekey. The test account is one of
     * the members the rekey is for when [alsoFor] names it.
     */
    private fun supplementalsOutweighingTheirRekey(alsoFor: String? = null): Pair<ConfigMessage, List<ConfigMessage>> {
        val info = GroupInfoConfig(group.pubKey.data, group.secretKey.data, null)
        val members = GroupMembersConfig(group.pubKey.data, group.secretKey.data, null)
        for (sessionId in listOfNotNull(sessionId(otherAdmin.pubKey.data), alsoFor)) {
            members.set(members.getOrConstruct(sessionId))
        }
        val keys = GroupKeysConfig(
            userSecretKey = otherAdmin.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = group.secretKey.data,
            initialDump = null,
            info = info,
            members = members,
        )
        val full = keys.rekey(info.pointer, members.pointer)
        check(keys.loadKey(full, FULL_HASH, now))

        val supplementals = mutableListOf<ConfigMessage>()
        var bytes = 0
        while (supplementals.size < MIN_SUPPLEMENTALS || bytes <= full.size) {
            val i = supplementals.size
            val data = keys.supplementFor(listOf(sessionId(ED25519.generate(null).pubKey.data)))
            bytes += data.size
            supplementals += ConfigMessage("supplemental-$i", data, now + 1 + i)
        }
        return ConfigMessage(FULL_HASH, full, now) to supplementals
    }

    private fun merge(vararg keys: ConfigMessage) {
        factory.mergeGroupConfigMessages(groupId, keys.toList(), emptyList(), emptyList())
    }

    private fun generation() = factory.withGroupConfigs(groupId) { it.groupKeys.currentGeneration() }

    private fun pendingKeysMessage() = factory.withGroupConfigs(groupId) { it.groupKeys.pendingConfig() }

    private fun updateCount() = synchronized(updates) { updates.count { it.groupId == groupId } }

    /** The factory reports a change from a coroutine, so the count is waited for. */
    private fun awaitUpdates(expected: Int) {
        val deadline = System.currentTimeMillis() + WAIT_MS
        while (updateCount() < expected && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(expected, updateCount())
    }

    /** This gives a report the factory might still send time to arrive before checking there was none. */
    private fun settleThenAssertUpdates(expected: Int) {
        Thread.sleep(SETTLE_MS)
        assertEquals(expected, updateCount())
    }

    private fun sessionId(ed25519PubKey: ByteArray): String =
        "05" + Curve25519.pubKeyFromED25519(ed25519PubKey).joinToString("") { "%02x".format(it) }

    /** Gives every preferences file a prefix of its own, so the login state here is not the app's. */
    private class IsolatedPreferences(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            super.getSharedPreferences("$PREFIX$name", mode)
    }

    private companion object {
        const val PREFIX = "merge_rekey_test_"
        const val FULL_HASH = "keys-1"
        const val REKEY_HASH = "keys-2"
        const val GROUP_NAME = "A group"
        /** This mirrors libsession's own minimum, which the wrapper does not expose. */
        const val MIN_SUPPLEMENTALS = 5
        const val WAIT_MS = 5_000L
        const val SETTLE_MS = 500L
    }
}
