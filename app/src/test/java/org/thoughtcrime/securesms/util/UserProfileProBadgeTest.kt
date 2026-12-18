package org.thoughtcrime.securesms.util

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import network.loki.messenger.libsession_util.util.Contact
import network.loki.messenger.libsession_util.util.ExpiryMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.Address.Companion.toAddress
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.RecipientData
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.pro.ProDataState
import org.thoughtcrime.securesms.pro.ProStatus
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.util.State as LoadState

/**
 * The Pro badge in the user profile modal opens the Pro CTA only while our plan does not read active,
 * whether or not this device holds a usable proof.
 */
@RunWith(RobolectricTestRunner::class)
class UserProfileProBadgeTest {

    private val contactAddress =
        "0538e63512fd78c04d45b83ec7f0f3d593f60276ce535d1160eb589a00cca7db59".toAddress()

    private val contact = Recipient(
        address = contactAddress,
        data = RecipientData.Contact(
            configData = Contact(
                id = "contact-1",
                name = "Test User",
                nickname = "",
                approved = true,
                approvedMe = true,
                blocked = false,
                expiryMode = ExpiryMode.NONE,
                createdEpochSeconds = 0L,
            ),
            proData = null,
        )
    )

    private fun badgeClickable(planStatus: ProStatus): Boolean {
        val proStatusManager: ProStatusManager = mock {
            on { proDataState } doReturn MutableStateFlow(
                ProDataState(type = planStatus, showProBadge = false, refreshState = LoadState.Success(Unit))
            )
        }
        val recipientRepository: RecipientRepository = mock {
            onBlocking { getRecipient(any()) } doReturn contact
        }
        val avatarUtils: AvatarUtils = mock {
            onBlocking { getUIDataFromRecipient(anyOrNull()) } doReturn AvatarUIData(elements = emptyList())
        }

        val utils = UserProfileUtils(
            context = ApplicationProvider.getApplicationContext(),
            userAddress = contactAddress,
            threadAddress = contactAddress as Address.Conversable,
            scope = CoroutineScope(Dispatchers.Default),
            avatarUtils = avatarUtils,
            blindedIdMappingRepository = mock(),
            recipientRepository = recipientRepository,
            proStatusManager = proStatusManager,
        )

        return runBlocking {
            withTimeout(5_000) { utils.userProfileModalData.filterNotNull().first() }.proBadgeClickable
        }
    }

    @Test
    fun `the badge is inert while our plan reads active`() {
        assertFalse(badgeClickable(ProStatus.Active.FromLocalState))
    }

    @Test
    fun `the badge opens the CTA while our plan has expired`() {
        assertTrue(badgeClickable(ProStatus.Expired.FromLocalState))
    }

    @Test
    fun `the badge opens the CTA when we have never subscribed`() {
        assertTrue(badgeClickable(ProStatus.NeverSubscribed))
    }
}
