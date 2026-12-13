package org.thoughtcrime.securesms.dependencies

import androidx.test.ext.junit.runners.AndroidJUnit4
import network.loki.messenger.libsession_util.Curve25519
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.GroupInfoConfig
import network.loki.messenger.libsession_util.GroupKeysConfig
import network.loki.messenger.libsession_util.GroupMembersConfig
import network.loki.messenger.libsession_util.util.KeyPair
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.session.libsession.utilities.ConfigMessage

/**
 * A member loads a keys message for a generation above the newest key it holds, and later gets a key for
 * that generation.
 *
 * libsession keeps no bytes for such a message and lists its hash in `unretainedHashes`, so the keys
 * backfill leaves it alone. Once the member holds a key for that generation, the hash leaves the list and
 * loading the message again keeps its bytes. The ordinary poll's cursor is past the message by then, so the
 * backfill is the only way its bytes come back, and it only asks for them if the list is read again rather
 * than remembered. The JVM tests of the backfill use a fake whose list changes the way this test shows the
 * library's does.
 *
 * This has to be an instrumented test: no JVM unit test in this project can load `libsession_util.so`.
 */
@RunWith(AndroidJUnit4::class)
class KeysAboveNewestKeyTest {

    private val group = ED25519.generate(null)
    private val admin = ED25519.generate(null)
    private val member = ED25519.generate(null)
    private val addedWithHistory = ED25519.generate(null)

    private val now = System.currentTimeMillis()

    /** The supplemental for a new generation reaches the member before the rekey that gives it that key. */
    @Test
    fun aSupplementalLoadedBeforeItsRekeyIsRetainedOnceTheRekeyLoads() {
        val groupAdmin = adminKeys(admin, member, addedWithHistory)
        val first = adminRekey(groupAdmin, "keys-1", now)
        val second = adminRekey(groupAdmin, "keys-2", now + 1)
        val supplementalData = groupAdmin.keys.supplementFor(listOf(sessionId(addedWithHistory)))
        val supplemental = ConfigMessage("supplemental-2", supplementalData, now + 2)

        val keys = memberKeys()
        assertTrue(keys.loadKey(first.data, first.hash, first.timestamp))
        assertFalse(keys.loadKey(supplemental.data, supplemental.hash, supplemental.timestamp))

        assertListedUntilTheKeyLoads(keys, supplemental, keyMessage = second)
    }

    /** The member is left out of one rekey and included in the next. */
    @Test
    fun aRekeyThatLeftTheMemberOutIsRetainedOnceALaterRekeyLoads() {
        val groupAdmin = adminKeys(admin, member)
        val first = adminRekey(groupAdmin, "keys-1", now)
        groupAdmin.members.erase(sessionId(member))
        val leftOut = adminRekey(groupAdmin, "keys-2", now + 1)
        groupAdmin.members.set(groupAdmin.members.getOrConstruct(sessionId(member)))
        val third = adminRekey(groupAdmin, "keys-3", now + 2)

        val keys = memberKeys()
        assertTrue(keys.loadKey(first.data, first.hash, first.timestamp))
        assertFalse(keys.loadKey(leftOut.data, leftOut.hash, leftOut.timestamp))

        assertListedUntilTheKeyLoads(keys, leftOut, keyMessage = third)
    }

    /**
     * [keys] holds [above] with no bytes, for a generation above its newest key, and [keyMessage] carries
     * its key for that generation or a later one.
     */
    private fun assertListedUntilTheKeyLoads(keys: GroupKeysConfig, above: ConfigMessage, keyMessage: ConfigMessage) {
        assertTrue(above.hash in keys.activeHashes())
        assertTrue(above.hash in keys.unretainedHashes())
        assertFalse(above.hash in keys.activeKeyMessages())

        // Loading it again while it is listed keeps nothing, which is why the backfill does not fetch it.
        keys.loadKeyMessages(listOf(above))
        assertTrue(above.hash in keys.unretainedHashes())
        assertFalse(above.hash in keys.activeKeyMessages())

        // An ordinary poll loads the key. The hash stays active with no bytes, and is no longer listed.
        assertTrue(keys.loadKeyMessages(listOf(keyMessage)).gaveUsAKey)
        assertTrue(above.hash in keys.activeHashes())
        assertFalse(above.hash in keys.unretainedHashes())
        assertFalse(above.hash in keys.activeKeyMessages())

        // The backfill fetches it and loads it again, which keeps its bytes and asks for a dump.
        keys.dump()
        assertFalse(keys.needsDump())
        keys.loadKeyMessages(listOf(above))
        assertTrue(above.hash in keys.activeKeyMessages())
        assertTrue(keys.needsDump())
    }

    private class AdminKeys(val keys: GroupKeysConfig, val info: GroupInfoConfig, val members: GroupMembersConfig)

    private fun adminKeys(vararg users: KeyPair): AdminKeys {
        val info = GroupInfoConfig(group.pubKey.data, group.secretKey.data, null)
        val members = GroupMembersConfig(group.pubKey.data, group.secretKey.data, null)
        for (user in users) members.set(members.getOrConstruct(sessionId(user)))
        val keys = GroupKeysConfig(
            userSecretKey = admin.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = group.secretKey.data,
            initialDump = null,
            info = info,
            members = members,
        )
        return AdminKeys(keys, info, members)
    }

    /**
     * A rekey to the admin's current members, loaded back by the admin as it is once the push lands. Until
     * then the new key stays pending, and neither a supplemental nor a later rekey can build on it.
     */
    private fun adminRekey(admin: AdminKeys, hash: String, timestamp: Long): ConfigMessage {
        val data = admin.keys.rekey(admin.info.pointer, admin.members.pointer)
        check(admin.keys.loadKey(data, hash, timestamp))
        return ConfigMessage(hash, data, timestamp)
    }

    private fun memberKeys(): GroupKeysConfig = GroupKeysConfig(
        userSecretKey = member.secretKey.data,
        groupPublicKey = group.pubKey.data,
        groupAdminKey = null,
        initialDump = null,
        info = GroupInfoConfig(group.pubKey.data, null, null),
        members = GroupMembersConfig(group.pubKey.data, null, null),
    )

    private fun sessionId(user: KeyPair): String =
        "05" + Curve25519.pubKeyFromED25519(user.pubKey.data).joinToString("") { "%02x".format(it) }
}
