package org.thoughtcrime.securesms.groups

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import network.loki.messenger.libsession_util.MutableGroupKeysConfig
import org.junit.Test
import org.session.libsession.utilities.MutableGroupConfigs
import org.session.libsignal.utilities.AccountId
import org.session.libsignal.utilities.IdPrefix
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/**
 * The keys an invitation gives its members: a supplemental for those invited with history, and a new key
 * when someone is invited without it, or when a rekey is pending that the supplemental cannot carry.
 */
class IssueKeysForInvitesTest {

    private val withHistory = AccountId(IdPrefix.STANDARD, ByteArray(32) { 1 })
    private val withoutHistory = AccountId(IdPrefix.STANDARD, ByteArray(32) { 2 })
    private val supplemental = "supplemental".toByteArray()

    private val keys = mockk<MutableGroupKeysConfig>().also {
        every { it.supplementFor(any()) } returns supplemental
        every { it.pendingConfig() } returns null
    }
    private val configs = mockk<MutableGroupConfigs>(relaxUnitFun = true).also {
        every { it.groupKeys } returns keys
    }

    @Test
    fun `an invite with history sends a supplemental and does not rekey`() {
        val sent = configs.issueKeysForInvites(listOf(MemberInvite(withHistory, shareHistory = true)))

        assertContentEquals(supplemental, sent)
        verify(exactly = 1) { keys.supplementFor(listOf(withHistory.hexString)) }
        verify(exactly = 0) { configs.rekey() }
    }

    @Test
    fun `an invite without history rekeys and sends no supplemental`() {
        val sent = configs.issueKeysForInvites(listOf(MemberInvite(withoutHistory, shareHistory = false)))

        assertNull(sent)
        verify(exactly = 0) { keys.supplementFor(any()) }
        verify(exactly = 1) { configs.rekey() }
    }

    @Test
    fun `an invite with history while a rekey is pending sends a supplemental and rekeys`() {
        every { keys.pendingConfig() } returns "pending rekey".toByteArray()

        val sent = configs.issueKeysForInvites(listOf(MemberInvite(withHistory, shareHistory = true)))

        assertContentEquals(supplemental, sent)
        verify(exactly = 1) { keys.supplementFor(listOf(withHistory.hexString)) }
        verify(exactly = 1) { configs.rekey() }
    }

    @Test
    fun `a mixed invite sends a supplemental to those with history and rekeys for the rest`() {
        val sent = configs.issueKeysForInvites(
            listOf(MemberInvite(withHistory, shareHistory = true), MemberInvite(withoutHistory, shareHistory = false))
        )

        assertContentEquals(supplemental, sent)
        verify(exactly = 1) { keys.supplementFor(listOf(withHistory.hexString)) }
        verify(exactly = 1) { configs.rekey() }
    }
}
