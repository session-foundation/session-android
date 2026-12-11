package org.thoughtcrime.securesms.dependencies

import androidx.test.ext.junit.runners.AndroidJUnit4
import network.loki.messenger.libsession_util.Curve25519
import network.loki.messenger.libsession_util.ED25519
import network.loki.messenger.libsession_util.GroupInfoConfig
import network.loki.messenger.libsession_util.GroupKeysConfig
import network.loki.messenger.libsession_util.GroupMembersConfig
import network.loki.messenger.libsession_util.util.KeyPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.session.libsession.utilities.ConfigMessage

/**
 * A keys message the real libsession rejects, loaded between two valid ones as a poll delivers them.
 *
 * The poller skips a rejected keys message and merges the rest of its answer. It can only tell a rejection
 * apart from other failures by the class of the exception `loadKey` raises, so that class is asserted
 * against the library here, along with libsession leaving its state untouched when it rejects a message.
 * The JVM tests of the poller use a fake merge that raises what this test shows the real one raises.
 *
 * This has to be an instrumented test: no JVM unit test in this project can load `libsession_util.so`.
 */
@RunWith(AndroidJUnit4::class)
class RejectedKeysMessageLoadTest {

    private val group = ED25519.generate(null)
    private val admin = ED25519.generate(null)
    private val addedWithHistory = ED25519.generate(null)
    private val otherMember = ED25519.generate(null)

    private val now = System.currentTimeMillis()

    @Test
    fun anAdminSkipsARejectedMessageAndLoadsTheRest() {
        assertRejectedMessageSkipped { keysFor(admin, groupAdminKey = group.secretKey.data) }
    }

    @Test
    fun aMemberSkipsARejectedMessageAndLoadsTheRest() {
        assertRejectedMessageSkipped { keysFor(otherMember, groupAdminKey = null) }
    }

    private fun assertRejectedMessageSkipped(device: () -> GroupKeysConfig) {
        val (full, supplemental) = fullAndSupplementalMessages()
        // This is a valid message with one byte added after its signed dict, which libsession refuses to load.
        val rejected = ConfigMessage("rejected-1", full.data + byteArrayOf(0), now + 2)

        // libsession raises a plain RuntimeException for it, and loads and retains nothing.
        val probe = device()
        val sizeBefore = probe.size()
        val hashesBefore = probe.activeHashes()
        val thrown = runCatching { probe.loadKey(rejected.data, rejected.hash, rejected.timestamp) }
            .exceptionOrNull()
        assertEquals(RuntimeException::class.java, thrown?.javaClass)
        assertEquals(sizeBefore, probe.size())
        assertEquals(hashesBefore, probe.activeHashes())

        // This is the production load, on a fresh device, with the rejected message between the valid ones.
        val keys = device()
        val skipped = mutableListOf<String>()
        val load = keys.loadKeyMessages(listOf(full, rejected, supplemental)) { skipped += it.hash }

        assertEquals(listOf(rejected.hash), skipped)
        assertEquals(2, load.takenIn)
        assertTrue(load.gaveUsAKey)
        assertTrue(full.hash in keys.activeHashes())
        assertTrue(supplemental.hash in keys.activeHashes())
        assertFalse(rejected.hash in keys.activeHashes())
    }

    /** A full keys message for all three members, then a supplemental giving its key to one of them. */
    private fun fullAndSupplementalMessages(): Pair<ConfigMessage, ConfigMessage> {
        val info = GroupInfoConfig(group.pubKey.data, group.secretKey.data, null)
        val members = GroupMembersConfig(group.pubKey.data, group.secretKey.data, null)
        for (user in listOf(admin, addedWithHistory, otherMember)) {
            members.set(members.getOrConstruct(sessionId(user)))
        }
        val keys = GroupKeysConfig(
            userSecretKey = admin.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = group.secretKey.data,
            initialDump = null,
            info = info,
            members = members,
        )

        val full = keys.rekey(info.pointer, members.pointer)
        // A rekey's key stays pending until the admin loads the message back, as it does once the push
        // lands; a supplemental cannot be built before then.
        check(keys.loadKey(full, "full-1", now))
        val supplemental = keys.supplementFor(listOf(sessionId(addedWithHistory)))

        return ConfigMessage("full-1", full, now) to ConfigMessage("supplemental-1", supplemental, now + 1)
    }

    private fun keysFor(user: KeyPair, groupAdminKey: ByteArray?): GroupKeysConfig {
        val info = GroupInfoConfig(group.pubKey.data, groupAdminKey, null)
        val members = GroupMembersConfig(group.pubKey.data, groupAdminKey, null)
        return GroupKeysConfig(
            userSecretKey = user.secretKey.data,
            groupPublicKey = group.pubKey.data,
            groupAdminKey = groupAdminKey,
            initialDump = null,
            info = info,
            members = members,
        )
    }

    private fun sessionId(user: KeyPair): String =
        "05" + Curve25519.pubKeyFromED25519(user.pubKey.data).joinToString("") { "%02x".format(it) }
}
