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
import org.thoughtcrime.securesms.configs.loadStoredKeysMessage
import org.thoughtcrime.securesms.auth.LoginStateRepository
import org.thoughtcrime.securesms.database.ConfigDatabase
import org.thoughtcrime.securesms.groups.MemberInvite
import org.thoughtcrime.securesms.groups.issueKeysForInvites
import org.thoughtcrime.securesms.preferences.SharedPreferenceStorage
import java.io.File

/**
 * This runs the real [ConfigFactory.mergeGroupConfigMessages] on an admin's supplementals until libsession
 * asks for a rekey, then the rekey a poll makes at its end, [rekeyIfAskedWhenLevel], on the same factory.
 *
 * libsession asks an admin to rekey once enough supplementals against the newest generation outweigh its
 * full rekey message. The poll must then rekey, and report a change, since the change notification is what
 * has the uploader push the new keys message. libsession stops asking while that rekey is pending, and once
 * it comes back the supplementals belong to an older generation, so the poll rekeys only once. A member is
 * never asked.
 *
 * The rekey has to reach the member whose invite made libsession ask. A poll that brings that member's add
 * with the supplemental merges both before it rekeys, and a poll that is not level with the swarm does not
 * rekey at all, so the member is not left out when the add comes in a later poll.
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
    private val newMember = ED25519.generate(null)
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
        val (full, supplementals) = OtherAdminDevice().supplementalsOutweighingTheirRekey()
        assertEquals(-1, generation())

        poll(full)
        awaitUpdates(1)
        assertEquals(0, generation())

        // Short of the threshold, a poll changes nothing that needs pushing and does not rekey.
        poll(*supplementals.dropLast(1).toTypedArray())
        assertNull(pendingKeysMessage())
        settleThenAssertUpdates(1)

        // The supplemental that crosses it makes the poll rekey and report the change.
        poll(supplementals.last())
        val pending = pendingKeysMessage()
        assertNotNull(pending)
        awaitUpdates(2)

        // A poll before the new message comes back does not rekey again.
        poll(supplementals.first())
        assertArrayEquals(pending, pendingKeysMessage())
        settleThenAssertUpdates(2)

        // The new message comes back, as the uploader loads it once its store lands, and starts a new
        // generation. The supplementals then count for the old one, so the next poll does not rekey.
        factory.withMutableGroupConfigs(groupId) { it.groupKeys.loadKey(pending!!, REKEY_HASH, now + 100_000) }
        assertEquals(1, generation())
        poll(supplementals.first())
        assertNull(pendingKeysMessage())
        factory.withGroupConfigs(groupId) { assertFalse(it.groupKeys.needsRekey()) }
    }

    @Test
    fun aMemberNeverRekeys() {
        start(asAdmin = false)
        val (full, supplementals) = OtherAdminDevice(alsoFor = account.accountId.hexString)
            .supplementalsOutweighingTheirRekey()

        poll(full, *supplementals.toTypedArray())

        assertEquals(0, generation())
        assertNull(pendingKeysMessage())
        factory.withGroupConfigs(groupId) { assertFalse(it.groupKeys.needsRekey()) }
    }

    @Test
    fun aRekeyReachesTheMemberAddedInTheSamePollAsTheSupplementalThatAskedForIt() {
        start(asAdmin = true)
        val otherDevice = OtherAdminDevice()
        val (full, supplementals) = otherDevice.supplementalsOutweighingTheirRekey(lastFor = newMemberId)
        poll(full, *supplementals.dropLast(1).toTypedArray())
        assertNull(pendingKeysMessage())

        // One poll brings the new member's supplemental, which crosses the threshold, and their add.
        poll(keys = listOf(supplementals.last()), members = listOf(otherDevice.membersMessageAdding(newMemberId)))

        assertNewMemberCanReadTheRekey()
    }

    @Test
    fun aPollThatIsNotLevelLeavesTheRekeyToOneThatHasTheNewMember() {
        start(asAdmin = true)
        val otherDevice = OtherAdminDevice()
        val (full, supplementals) = otherDevice.supplementalsOutweighingTheirRekey(lastFor = newMemberId)
        poll(full, *supplementals.dropLast(1).toTypedArray())

        // The supplemental arrives without the add, on a poll that did not take in all the swarm holds.
        poll(supplementals.last(), levelWithSwarm = false)
        assertNull(pendingKeysMessage())
        factory.withGroupConfigs(groupId) { assertTrue(it.groupKeys.needsRekey()) }

        // A later poll brings the add, is level, and rekeys.
        poll(keys = emptyList(), members = listOf(otherDevice.membersMessageAdding(newMemberId)))

        assertNewMemberCanReadTheRekey()
    }

    /**
     * After a merge fails, a poll fetches the config from the start and hands the merge every message it has
     * already merged. Each counts as taken in, keys included, so that poll can be level, and merging them
     * again changes nothing.
     */
    @Test
    fun configMessagesMergedAgainAreAllTakenInAndChangeNothing() {
        start(asAdmin = true)
        val otherDevice = OtherAdminDevice()
        val (full, supplementals) = otherDevice.supplementalsOutweighingTheirRekey()
        val keys = listOf(full) + supplementals.take(2)
        val info = listOf(otherDevice.infoMessageRenaming(GROUP_NAME))
        val members = listOf(otherDevice.membersMessageAdding(newMemberId))
        val given = keys.size + info.size + members.size

        fun state() = factory.withGroupConfigs(groupId) { configs ->
            listOf(
                configs.groupKeys.currentGeneration(),
                configs.groupKeys.activeHashes().sorted(),
                configs.groupKeys.keys().map { it.toList() },
                configs.groupInfo.getName(),
                configs.groupInfo.activeHashes().sorted(),
                configs.groupMembers.all().map { it.accountId() }.sorted(),
                configs.groupMembers.activeHashes().sorted(),
            )
        }

        assertEquals(given, factory.mergeGroupConfigMessages(groupId, keys, info, members))
        val merged = state()

        assertEquals(given, factory.mergeGroupConfigMessages(groupId, keys, info, members))
        assertEquals(merged, state())
    }

    /**
     * libsession asks for a rekey that this device has not made, as after a poll that was not level. The
     * uploader opens the configs for writing to look for something to push and finds nothing; that reports
     * no change, so it is not woken again for as long as the request stands.
     */
    @Test
    fun aRekeyAskedForButNotMadeIsNotReportedAsAChange() {
        start(asAdmin = true)
        val (full, supplementals) = OtherAdminDevice().supplementalsOutweighingTheirRekey()
        poll(full, *supplementals.toTypedArray(), levelWithSwarm = false)
        factory.withGroupConfigs(groupId) { assertTrue(it.groupKeys.needsRekey()) }
        assertNull(pendingKeysMessage())
        Thread.sleep(SETTLE_MS)
        val updatesBefore = updateCount()

        factory.withMutableGroupConfigs(groupId) { configs ->
            configs.groupMembers.needsPush()
            configs.groupInfo.needsPush()
            configs.groupKeys.pendingConfig()
        }

        settleThenAssertUpdates(updatesBefore)
    }

    /**
     * An admin removes a member, which rekeys, and re-invites them with history before that rekey has come
     * back. The supplemental carries only the keys the admin holds, so the invite rekeys as well, and the
     * member can read what the admin sends with the newest key.
     */
    @Test
    fun aMemberReinvitedWithHistoryWhileARekeyIsPendingCanReadTheNewKey() {
        start(asAdmin = true)
        poll(OtherAdminDevice().fullRekey())

        factory.withMutableGroupConfigs(groupId) { it.rekey() }
        val removalRekey = pendingKeysMessage()
        assertNotNull(removalRekey)

        val supplemental = factory.withMutableGroupConfigs(groupId) { configs ->
            configs.groupMembers.set(configs.groupMembers.getOrConstruct(newMemberId))
            configs.issueKeysForInvites(listOf(MemberInvite(AccountId(newMemberId), shareHistory = true)))
        }

        assertNotNull(supplemental)
        assertFalse(removalRekey!!.contentEquals(pendingKeysMessage()))
        assertNewMemberCanReadTheRekey()
    }

    /**
     * The uploader stores a pending rekey, and the admin adds a member and rekeys again before the store
     * comes back, as an invite with history does while a rekey is pending. Loading
     * the stored message under its hash gives the admin that message's key, leaves the second rekey pending
     * to be pushed in turn, and reports a change so that the uploader pushes it.
     */
    @Test
    fun aRekeyMadeWhileAnotherIsStoredStaysPendingOnceTheStoredOneIsLoaded() {
        start(asAdmin = true)
        poll(OtherAdminDevice().fullRekey())

        factory.withMutableGroupConfigs(groupId) { it.rekey() }
        val stored = pendingKeysMessage()!!
        val storedKey = factory.withGroupConfigs(groupId) { it.groupKeys.pendingKey() }!!

        factory.withMutableGroupConfigs(groupId) { configs ->
            configs.groupMembers.set(configs.groupMembers.getOrConstruct(newMemberId))
            configs.rekey()
        }
        val second = pendingKeysMessage()!!
        assertFalse(stored.contentEquals(second))
        // The rekeys' own reports arrive from a coroutine, so they are let in before counting from here.
        Thread.sleep(SETTLE_MS)
        val updatesBefore = updateCount()

        factory.withMutableGroupConfigs(groupId) {
            it.groupKeys.loadStoredKeysMessage(stored, listOf(REKEY_HASH), now + 100_000)
        }

        assertTrue(factory.withGroupConfigs(groupId) { it.groupKeys.keys() }.any { it.contentEquals(storedKey) })
        assertArrayEquals(second, pendingKeysMessage())
        awaitUpdates(updatesBefore + 1)
    }

    /**
     * The admin has a rekey pending, and the new member finds a key for themselves in it and can read what
     * the admin sends with it.
     */
    private fun assertNewMemberCanReadTheRekey() {
        val pending = pendingKeysMessage()
        assertNotNull(pending)

        val memberInfo = GroupInfoConfig(group.pubKey.data, null, null)
        val memberMembers = GroupMembersConfig(group.pubKey.data, null, null)
        val memberKeys = GroupKeysConfig(
            userSecretKey = newMember.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = null,
            initialDump = null,
            info = memberInfo,
            members = memberMembers,
        )
        assertTrue(memberKeys.loadKey(pending!!, REKEY_HASH, now + 100_000))

        val sent = factory.withGroupConfigs(groupId) { it.groupKeys.encrypt(PLAINTEXT) }
        assertArrayEquals(PLAINTEXT, memberKeys.decrypt(sent)?.first)
    }

    /**
     * Another admin device of the group. The test account is one of the members its rekey is for when
     * [alsoFor] names it.
     */
    private inner class OtherAdminDevice(alsoFor: String? = null) {
        private val info = GroupInfoConfig(group.pubKey.data, group.secretKey.data, null)
        private val members = GroupMembersConfig(group.pubKey.data, group.secretKey.data, null)
        private val keys: GroupKeysConfig

        init {
            for (sessionId in listOfNotNull(sessionId(otherAdmin.pubKey.data), alsoFor)) {
                members.set(members.getOrConstruct(sessionId))
            }
            keys = GroupKeysConfig(
                userSecretKey = otherAdmin.secretKey.data,
                groupPublicKey = group.pubKey.data,
                groupAdminKey = group.secretKey.data,
                initialDump = null,
                info = info,
                members = members,
            )
        }

        /**
         * This rekeys, then issues a supplemental for each of a run of new members, until there are enough
         * of them and they hold more bytes than the rekey. The last one is for [lastFor] when it is given,
         * and is the one that crosses the threshold.
         */
        fun supplementalsOutweighingTheirRekey(lastFor: String? = null): Pair<ConfigMessage, List<ConfigMessage>> {
            val fullMessage = fullRekey()
            val full = fullMessage.data

            val last = lastFor?.let { keys.supplementFor(listOf(it)) }
            val supplementals = mutableListOf<ConfigMessage>()
            fun add(data: ByteArray) {
                supplementals += ConfigMessage("supplemental-${supplementals.size}", data, now + 1 + supplementals.size)
            }

            // Every supplemental for one member is the same size, so issuing others until [last] would
            // cross the threshold leaves them short of it on their own.
            val count = if (last == null) MIN_SUPPLEMENTALS else MIN_SUPPLEMENTALS - 1
            var bytes = 0
            while (supplementals.size < count || bytes + (last?.size ?: 0) <= full.size) {
                val data = keys.supplementFor(listOf(sessionId(ED25519.generate(null).pubKey.data)))
                bytes += data.size
                add(data)
            }
            last?.let(::add)
            return fullMessage to supplementals
        }

        /** This rekeys, and returns the keys message the rekey stores. */
        fun fullRekey(): ConfigMessage {
            val full = keys.rekey(info.pointer, members.pointer)
            check(keys.loadKey(full, FULL_HASH, now))
            return ConfigMessage(FULL_HASH, full, now)
        }

        /** This renames the group and returns the info message it pushes. */
        fun infoMessageRenaming(name: String): ConfigMessage {
            info.setName(name)
            val push = info.push()
            return ConfigMessage(INFO_HASH, push.messages.single().data, now + 40_000)
        }

        /** This adds [sessionId] to the members and returns the members message it pushes. */
        fun membersMessageAdding(sessionId: String): ConfigMessage {
            members.set(members.getOrConstruct(sessionId))
            val push = members.push()
            return ConfigMessage(MEMBERS_HASH, push.messages.single().data, now + 50_000)
        }
    }

    /**
     * One poll: the real merge of [keys] and [members], then the rekey a poll makes at its end, given
     * whether the poll left this device level with the swarm.
     */
    private fun poll(
        keys: List<ConfigMessage>,
        members: List<ConfigMessage> = emptyList(),
        levelWithSwarm: Boolean = true,
    ) {
        factory.mergeGroupConfigMessages(groupId, keys, emptyList(), members)
        factory.rekeyIfAskedWhenLevel(groupId, levelWithSwarm)
    }

    private fun poll(vararg keys: ConfigMessage, levelWithSwarm: Boolean = true) =
        poll(keys.toList(), levelWithSwarm = levelWithSwarm)

    private val newMemberId get() = sessionId(newMember.pubKey.data)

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
        const val INFO_HASH = "info-1"
        const val MEMBERS_HASH = "members-1"
        val PLAINTEXT = "sent with the new key".toByteArray()
        const val GROUP_NAME = "A group"
        /** This mirrors libsession's own minimum, which the wrapper does not expose. */
        const val MIN_SUPPLEMENTALS = 5
        const val WAIT_MS = 5_000L
        const val SETTLE_MS = 500L
    }
}
