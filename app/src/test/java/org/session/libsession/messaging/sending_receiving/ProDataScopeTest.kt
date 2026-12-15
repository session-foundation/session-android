package org.session.libsession.messaging.sending_receiving

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import network.loki.messenger.libsession_util.protocol.ProProfileFeature
import org.junit.Test
import org.session.protos.SessionProtos
import org.thoughtcrime.securesms.pro.toProProfileBitSetValue

/**
 * [MessageSender.carriesProfileForPro], which decides the outgoing messages that carry the sender's profile
 * for Pro, and [MessageSender.needsProProof], which decides which of those and of the others get the proof.
 * The builders are filled in the way [MessageSender] leaves them once the profile has been attached.
 */
class ProDataScopeTest {

    private fun content(fill: SessionProtos.Content.Builder.() -> Unit) =
        SessionProtos.Content.newBuilder().apply(fill)

    @Test
    fun `a data message with a profile carries it`() {
        assertTrue(MessageSender.carriesProfileForPro(content {
            dataMessageBuilder.setBody("synthetic").profileBuilder.setDisplayName("synthetic")
        }))
    }

    @Test
    fun `a data message without a profile does not`() {
        assertFalse(MessageSender.carriesProfileForPro(content {
            dataMessageBuilder.setBody("synthetic")
        }))
    }

    @Test
    fun `a group update message is left out although it carries a profile`() {
        assertFalse(MessageSender.carriesProfileForPro(content {
            dataMessageBuilder.apply {
                groupUpdateMessageBuilder
                profileBuilder.setDisplayName("synthetic")
            }
        }))
    }

    @Test
    fun `a message request response with a profile carries it`() {
        assertTrue(MessageSender.carriesProfileForPro(content {
            messageRequestResponseBuilder.setIsApproved(true).profileBuilder.setDisplayName("synthetic")
        }))
    }

    @Test
    fun `a typing indicator carries no profile`() {
        assertFalse(MessageSender.carriesProfileForPro(content {
            typingMessageBuilder.setTimestamp(1L).setAction(SessionProtos.TypingMessage.Action.STARTED)
        }))
    }

    @Test
    fun `a read receipt carries no profile`() {
        assertFalse(MessageSender.carriesProfileForPro(content {
            receiptMessageBuilder.setType(SessionProtos.ReceiptMessage.Type.READ).addTimestamp(1L)
        }))
    }

    @Test
    fun `a profile with a Pro feature set gets the proof`() {
        assertTrue(MessageSender.needsProProof(profileBits = 1L, usesProMessageFeature = false))
    }

    @Test
    fun `a profile with no Pro feature and no message feature gets no proof`() {
        assertFalse(MessageSender.needsProProof(profileBits = 0L, usesProMessageFeature = false))
    }

    @Test
    fun `a message feature gets the proof without a profile feature`() {
        assertTrue(MessageSender.needsProProof(profileBits = 0L, usesProMessageFeature = true))
    }

    // The user-profile config holds the profile features as a set that the badge switch adds bit 0 to
    // and removes it from (libsession `set_pro_badge`), and the bits sent are that set's raw value, so
    // these build the bits the same way from the features left on.

    @Test
    fun `a subscriber with the badge off and no other profile feature sends no proof`() {
        val profileBits = emptySet<ProProfileFeature>().toProProfileBitSetValue()

        assertTrue(profileBits == 0L)
        assertFalse(MessageSender.needsProProof(profileBits, usesProMessageFeature = false))
    }

    @Test
    fun `a subscriber with the badge off still sends the proof on a message that uses a Pro feature`() {
        val profileBits = emptySet<ProProfileFeature>().toProProfileBitSetValue()

        assertTrue(MessageSender.needsProProof(profileBits, usesProMessageFeature = true))
    }

    @Test
    fun `a subscriber with the badge on sends the proof beside the profile`() {
        val profileBits = setOf(ProProfileFeature.PRO_BADGE).toProProfileBitSetValue()

        assertTrue(MessageSender.needsProProof(profileBits, usesProMessageFeature = false))
    }

    @Test
    fun `an animated avatar is a profile feature with the badge off`() {
        val profileBits = setOf(ProProfileFeature.ANIMATED_AVATAR).toProProfileBitSetValue()

        assertTrue(MessageSender.needsProProof(profileBits, usesProMessageFeature = false))
    }
}
