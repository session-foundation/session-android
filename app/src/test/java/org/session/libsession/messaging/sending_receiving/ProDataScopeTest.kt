package org.session.libsession.messaging.sending_receiving

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.session.protos.SessionProtos

/**
 * [MessageSender.carriesProfileForPro], which decides the outgoing messages that get Pro data because they
 * carry the sender's profile. The builders are filled in the way [MessageSender] leaves them once the
 * profile has been attached.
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
}
