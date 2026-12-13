package org.session.libsession.messaging.sending_receiving.pollers

import org.junit.Test
import org.session.libsession.utilities.ConfigMessage
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Whether one user config's merge, in a poll of the user's own swarm, took in everything it was given.
 * [Poller] marks the swarm level only when every config's merge did; this is the decision it asks of each.
 *
 * Driven through [mergeUserConfig], the function the poller calls. The poller itself is not: its namespaces
 * come from libsession's native library through `UserConfigType`, which no JVM unit test can load. So the
 * loop that combines the per-config answers, and its call to record them, are not under test here.
 */
class UserConfigMergeTest {
    private val messages = listOf(
        ConfigMessage("contacts-1", "one".toByteArray(), 1L),
        ConfigMessage("contacts-2", "two".toByteArray(), 2L),
        ConfigMessage("contacts-3", "three".toByteArray(), 3L),
    )

    @Test
    fun `a merge that took in everything leaves the config level`() {
        val count = mergeUserConfig(messages, onFailure = { fail("did not throw") }) { it.size }

        assertTrue(count.tookEverythingIn)
    }

    /** The merge skips a message it can't parse and returns normally, so only the count shows it. */
    @Test
    fun `a merge that took in only some of what it was given does not`() {
        val count = mergeUserConfig(messages, onFailure = { fail("did not throw") }) { 2 }

        assertEquals(3, count.given)
        assertFalse(count.tookEverythingIn)
    }

    @Test
    fun `a merge that throws took in nothing, and is reported rather than failing the poll`() {
        var reported: Exception? = null

        val count = mergeUserConfig(messages, onFailure = { reported = it }) {
            throw IllegalStateException("libsession: bad config message")
        }

        assertFalse(count.tookEverythingIn)
        assertTrue(reported is IllegalStateException)
    }

    /** Nothing new to merge: level, without a merge. The poll a device whose configs expired makes. */
    @Test
    fun `nothing to merge leaves the config level without merging`() {
        val count = mergeUserConfig(emptyList(), onFailure = { fail("did not throw") }) {
            fail("there was nothing to merge")
        }

        assertTrue(count.tookEverythingIn)
    }
}
