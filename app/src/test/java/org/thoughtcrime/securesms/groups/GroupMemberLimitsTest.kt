package org.thoughtcrime.securesms.groups

import com.google.common.truth.Truth.assertThat
import network.loki.messenger.libsession_util.util.GroupMember
import network.loki.messenger.libsession_util.util.GroupMemberLimit
import org.junit.Test

class GroupMemberLimitsTest {
    private fun status(count: Int, limit: Int, pro: Boolean = false) =
        GroupMemberLimit(count = count, limit = limit, pro = pro, proUntil = null)

    @Test
    fun `a new group gets the pre-Pro limit while Pro is disabled, whatever the creator has`() {
        assertThat(newGroupMemberLimit(false, creatorHasPro = true, 100, 50, 300)).isEqualTo(100)
        assertThat(newGroupMemberLimit(false, creatorHasPro = false, 100, 50, 300)).isEqualTo(100)
    }

    @Test
    fun `a new group gets the Pro limit only when its creator's proof goes in`() {
        assertThat(newGroupMemberLimit(true, creatorHasPro = true, 100, 50, 300)).isEqualTo(300)
        assertThat(newGroupMemberLimit(true, creatorHasPro = false, 100, 50, 300)).isEqualTo(50)
    }

    @Test
    fun `only ids that don't count yet are counted as new members`() {
        val statuses = mapOf(
            "accepted" to GroupMember.Status.INVITE_ACCEPTED,
            "invited" to GroupMember.Status.INVITE_SENT,
            "failed" to GroupMember.Status.INVITE_FAILED,
            "admin" to GroupMember.Status.PROMOTION_ACCEPTED,
            "removed" to GroupMember.Status.REMOVED,
            "removedWithMessages" to GroupMember.Status.REMOVED_INCLUDING_MESSAGES,
            "removedUnknown" to GroupMember.Status.REMOVED_UNKNOWN,
        )

        val count = newlyCountingMembers(statuses.keys + "new" + "new") { statuses[it] }

        // The three removed members and the one new id, counted once.
        assertThat(count).isEqualTo(4)
    }

    @Test
    fun `only an admin without an active plan in a non-Pro group can raise its limit`() {
        assertThat(canRaiseGroupLimit(isAdmin = true, proEnabled = true, groupIsPro = false, planActive = false)).isTrue()
        assertThat(canRaiseGroupLimit(isAdmin = false, proEnabled = true, groupIsPro = false, planActive = false)).isFalse()
        assertThat(canRaiseGroupLimit(isAdmin = true, proEnabled = false, groupIsPro = false, planActive = false)).isFalse()
        assertThat(canRaiseGroupLimit(isAdmin = true, proEnabled = true, groupIsPro = true, planActive = false)).isFalse()
        assertThat(canRaiseGroupLimit(isAdmin = true, proEnabled = true, groupIsPro = false, planActive = true)).isFalse()
    }

    @Test
    fun `the last fifth of the room is nearly full, for every limit`() {
        for ((limit, lastNormal) in listOf(50 to 40, 100 to 80, 300 to 240)) {
            assertThat(groupCapacityLevel(lastNormal, limit)).isEqualTo(GroupCapacityLevel.NORMAL)
            assertThat(groupCapacityLevel(lastNormal + 1, limit)).isEqualTo(GroupCapacityLevel.NEARLY_FULL)
            assertThat(groupCapacityLevel(limit - 1, limit)).isEqualTo(GroupCapacityLevel.NEARLY_FULL)
            assertThat(groupCapacityLevel(limit, limit)).isEqualTo(GroupCapacityLevel.FULL)
            assertThat(groupCapacityLevel(limit + 27, limit)).isEqualTo(GroupCapacityLevel.FULL)
        }
    }

    @Test
    fun `a selection that fits the room can be added`() {
        assertThat(addMembersAction(status(45, 50), selected = 5, canRaise = true))
            .isEqualTo(AddMembersAction.Add)
    }

    @Test
    fun `a selection past the limit offers Pro when it can raise the limit`() {
        assertThat(addMembersAction(status(45, 50), selected = 7, canRaise = true))
            .isEqualTo(AddMembersAction.UpgradeToPro(over = 2))
    }

    @Test
    fun `a selection past the limit states the overflow and the room left when Pro can't help`() {
        assertThat(addMembersAction(status(298, 300, pro = true), selected = 7, canRaise = false))
            .isEqualTo(AddMembersAction.OverLimit(over = 5, room = 2))
    }

    @Test
    fun `a group already over its limit has no room for anyone`() {
        assertThat(addMembersAction(status(127, 50), selected = 1, canRaise = false))
            .isEqualTo(AddMembersAction.OverLimit(over = 78, room = 0))
    }

}
