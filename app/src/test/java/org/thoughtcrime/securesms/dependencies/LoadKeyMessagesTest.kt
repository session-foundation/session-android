package org.thoughtcrime.securesms.dependencies

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import org.junit.Test
import org.session.libsession.utilities.ConfigMessage
import org.session.libsession.utilities.KeysMessageRejectedException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How many keys messages a merge took in.
 *
 * `loadKey`'s three outcomes are libsession's: true for a message that gave this device a key, false for
 * a valid one that did not, and a throw for one it rejected. [SupplementalKeysLoadTest] asserts the false
 * case against the real library. These cover the counting on top of it, which a JVM test can reach.
 */
class LoadKeyMessagesTest {

    private val full = ConfigMessage("full-1", "full".toByteArray(), 1L)
    private val supplemental = ConfigMessage("supplemental-1", "supplemental".toByteArray(), 2L)

    @Test
    fun `a message that gives us no key is still taken in`() {
        val keys = keysAnswering(full to true, supplemental to false)

        val load = keys.loadKeyMessages(listOf(full, supplemental))

        assertEquals(2, load.takenIn)
        assertTrue(load.gaveUsAKey)
    }

    @Test
    fun `messages that give us no key change nothing, but are all taken in`() {
        val keys = keysAnswering(supplemental to false)

        val load = keys.loadKeyMessages(listOf(supplemental))

        assertEquals(1, load.takenIn)
        assertFalse(load.gaveUsAKey)
    }

    /** A message that gives us a key must not stop the ones after it from being loaded. */
    @Test
    fun `every message is loaded`() {
        val keys = keysAnswering(full to true, supplemental to false)

        keys.loadKeyMessages(listOf(full, supplemental))

        verify(exactly = 1) { keys.loadKey(supplemental.data, supplemental.hash, supplemental.timestamp) }
    }

    /**
     * Unless the caller asks for rejected messages to be skipped, a rejected message is not counted as taken
     * in, and nothing is: the merge fails as a whole. It reaches the caller typed and naming the message, so
     * a caller loading messages it did not choose, such as a keys backfill, can skip that one message and
     * nothing else.
     */
    @Test
    fun `a rejected message reaches the caller`() {
        val keys = keysAnswering(full to true)
        every { keys.loadKey(supplemental.data, supplemental.hash, supplemental.timestamp) } throws
                RuntimeException("libsession: C++ exception: Invalid supplemental key message")

        val rejected = assertFailsWith<KeysMessageRejectedException> {
            keys.loadKeyMessages(listOf(full, supplemental))
        }
        assertEquals(supplemental.hash, rejected.hash)
    }

    /**
     * A caller that asks for rejected messages to be skipped is told about each one, by hash, and the
     * messages after it still load. Only the messages that loaded count as taken in.
     */
    @Test
    fun `a rejected message is skipped when the caller asks`() {
        val junk = ConfigMessage("junk-1", "junk".toByteArray(), 3L)
        val keys = keysAnswering(full to true, supplemental to false)
        every { keys.loadKey(junk.data, junk.hash, junk.timestamp) } throws
                RuntimeException("libsession: C++ exception: Key message has no nonce")
        val rejected = mutableListOf<String>()

        val load = keys.loadKeyMessages(listOf(junk, full, supplemental)) { rejected += it.hash }

        assertEquals(listOf(junk.hash), rejected)
        assertEquals(2, load.takenIn)
        assertTrue(load.gaveUsAKey)
        verify(exactly = 1) { keys.loadKey(supplemental.data, supplemental.hash, supplemental.timestamp) }
    }

    /**
     * The wrapper raises an exception from libsession as a plain [RuntimeException]. A subclass comes from
     * the Kotlin side of the call, so it is not read as the message being rejected, even by a caller that
     * skips rejected messages.
     */
    @Test
    fun `an exception that is not from libsession is not read as a rejection`() {
        val keys = keysAnswering(full to true)
        every { keys.loadKey(supplemental.data, supplemental.hash, supplemental.timestamp) } throws
                IllegalStateException("config closed")
        val rejected = mutableListOf<String>()

        assertFailsWith<IllegalStateException> {
            keys.loadKeyMessages(listOf(full, supplemental)) { rejected += it.hash }
        }
        assertEquals(emptyList(), rejected)
    }

    private fun keysAnswering(vararg answers: Pair<ConfigMessage, Boolean>) =
        mockk<MutableGroupKeysConfig>().also { keys ->
            for ((message, answer) in answers) {
                every { keys.loadKey(message.data, message.hash, message.timestamp) } returns answer
            }
        }
}
