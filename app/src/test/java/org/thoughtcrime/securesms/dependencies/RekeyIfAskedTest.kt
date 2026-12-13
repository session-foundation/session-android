package org.thoughtcrime.securesms.dependencies

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import org.junit.Test
import org.session.libsession.utilities.MutableGroupConfigs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The rekey a group merge issues when libsession asks for one.
 *
 * libsession only asks an admin, and stops asking for the supplementals' size once a rekey is pending.
 * [MergeRekeyTest] shows that against the real library through the real merge. These pin the checks the
 * client makes on its own, which the real library can't reach: a member told to rekey, and a rekey already
 * pending while libsession still asks.
 */
class RekeyIfAskedTest {

    private val keys = mockk<MutableGroupKeysConfig>()
    private val configs = mockk<MutableGroupConfigs>(relaxUnitFun = true).also {
        every { it.groupKeys } returns keys
    }

    private fun given(needsRekey: Boolean, pending: ByteArray? = null) {
        every { keys.needsRekey() } returns needsRekey
        every { keys.pendingConfig() } returns pending
    }

    @Test
    fun `an admin rekeys when libsession asks`() {
        given(needsRekey = true)

        assertTrue(configs.rekeyIfAsked(isAdmin = true))
        verify(exactly = 1) { configs.rekey() }
    }

    @Test
    fun `an admin does not rekey when libsession does not ask`() {
        given(needsRekey = false)

        assertFalse(configs.rekeyIfAsked(isAdmin = true))
        verify(exactly = 0) { configs.rekey() }
    }

    @Test
    fun `a member does not rekey even when libsession asks`() {
        given(needsRekey = true)

        assertFalse(configs.rekeyIfAsked(isAdmin = false))
        verify(exactly = 0) { configs.rekey() }
    }

    /** libsession keeps asking after two admins' rekeys share a generation, until the new message is loaded. */
    @Test
    fun `an admin does not rekey again while its rekey is pending`() {
        given(needsRekey = true, pending = "pending-rekey".toByteArray())

        assertFalse(configs.rekeyIfAsked(isAdmin = true))
        verify(exactly = 0) { configs.rekey() }
    }
}
