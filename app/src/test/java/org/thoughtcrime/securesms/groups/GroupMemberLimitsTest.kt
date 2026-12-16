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

    @Test
    fun `a new group is created as Pro only when its selection needs the Pro limit`() {
        assertThat(shouldUpgradeNewGroup(proEnabled = true, hasProConfig = true, totalMembers = 51, standardLimit = 50)).isTrue()
        assertThat(shouldUpgradeNewGroup(proEnabled = true, hasProConfig = true, totalMembers = 50, standardLimit = 50)).isFalse()
        assertThat(shouldUpgradeNewGroup(proEnabled = true, hasProConfig = false, totalMembers = 51, standardLimit = 50)).isFalse()
        assertThat(shouldUpgradeNewGroup(proEnabled = false, hasProConfig = true, totalMembers = 51, standardLimit = 50)).isFalse()
    }

    private fun newGroup(selected: Int, proEnabled: Boolean = true, hasProConfig: Boolean = false, planActive: Boolean = false) =
        newGroupLimitState(selected, proEnabled, hasProConfig, planActive, preProLimit = 100, standardLimit = 50, proLimit = 300)

    @Test
    fun `a new group counts its creator`() {
        val state = newGroup(selected = 49)
        assertThat(state.count).isEqualTo(50)
        assertThat(state.limit).isEqualTo(50)
        assertThat(state.createAsPro).isFalse()
        assertThat(state.action).isEqualTo(AddMembersAction.Add)
    }

    @Test
    fun `a creator with a proof who chooses past the standard limit creates a Pro group`() {
        val state = newGroup(selected = 50, hasProConfig = true, planActive = true)
        assertThat(state.createAsPro).isTrue()
        assertThat(state.limit).isEqualTo(300)
        assertThat(state.action).isEqualTo(AddMembersAction.Add)
    }

    @Test
    fun `a Pro creator sees the standard limit until the selection passes it`() {
        val within = newGroup(selected = 49, hasProConfig = true, planActive = true)
        assertThat(within.count).isEqualTo(50)
        assertThat(within.limit).isEqualTo(50)
        assertThat(within.createAsPro).isFalse()

        val past = newGroup(selected = 50, hasProConfig = true, planActive = true)
        assertThat(past.count).isEqualTo(51)
        assertThat(past.limit).isEqualTo(300)
        assertThat(past.createAsPro).isTrue()
    }

    @Test
    fun `a Pro creator at or below the standard limit is told that choosing more creates a Pro group`() {
        val hint = CreateGroupProNote.Hint(limit = 50)
        assertThat(newGroup(selected = 0, hasProConfig = true, planActive = true).proNote).isEqualTo(hint)
        assertThat(newGroup(selected = 49, hasProConfig = true, planActive = true).proNote).isEqualTo(hint)
        assertThat(newGroup(selected = 49, hasProConfig = true).proNote).isEqualTo(hint)
        assertThat(newGroup(selected = 49, planActive = true).proNote).isEqualTo(hint)
    }

    @Test
    fun `a Pro creator past the standard limit is told that members will see they have Pro`() {
        assertThat(newGroup(selected = 50, hasProConfig = true, planActive = true).proNote)
            .isEqualTo(CreateGroupProNote.Visibility)
        assertThat(newGroup(selected = 299, hasProConfig = true).proNote).isEqualTo(CreateGroupProNote.Visibility)
        assertThat(newGroup(selected = 50, planActive = true).proNote).isEqualTo(CreateGroupProNote.Visibility)
    }

    @Test
    fun `a creator without Pro sees no Pro line`() {
        assertThat(newGroup(selected = 10).proNote).isNull()
        assertThat(newGroup(selected = 52).proNote).isNull()
        assertThat(newGroup(selected = 300).proNote).isNull()
        assertThat(newGroup(selected = 10, proEnabled = false, hasProConfig = true, planActive = true).proNote).isNull()
    }

    @Test
    fun `a selection past even the Pro limit shows no Pro line`() {
        assertThat(newGroup(selected = 300, hasProConfig = true, planActive = true).proNote).isNull()
        assertThat(newGroup(selected = 300, planActive = true).proNote).isNull()
    }

    @Test
    fun `the QA proof mock can hide our proof from the group screens but never grant one`() {
        assertThat(proofUsableForGroups(accessOverride = null, hasRealProof = true)).isTrue()
        assertThat(proofUsableForGroups(accessOverride = false, hasRealProof = true)).isFalse()
        assertThat(proofUsableForGroups(accessOverride = true, hasRealProof = false)).isFalse()
        assertThat(proofUsableForGroups(accessOverride = null, hasRealProof = false)).isFalse()
    }

    @Test
    fun `a creator without Pro who chooses past the standard limit is offered Pro`() {
        assertThat(newGroup(selected = 52).action).isEqualTo(AddMembersAction.UpgradeToPro(over = 3))
    }

    @Test
    fun `a creator whose plan is active but has no proof yet is told Pro is being checked, not offered it`() {
        val state = newGroup(selected = 52, planActive = true)
        assertThat(state.action).isEqualTo(AddMembersAction.ProLoading(over = 3))
        assertThat(state.createAsPro).isFalse()
        assertThat(state.limit).isEqualTo(50)
    }

    @Test
    fun `a selection past even the Pro limit is over the limit, whether or not the proof is loading`() {
        assertThat(newGroup(selected = 300, planActive = true).action)
            .isEqualTo(AddMembersAction.OverLimit(over = 251, room = 49))
    }

    @Test
    fun `only an admin with an active plan and no usable proof waits on it to raise a non-Pro group`() {
        fun pending(isAdmin: Boolean = true, proEnabled: Boolean = true, groupIsPro: Boolean = false,
                    hasProConfig: Boolean = false, planActive: Boolean = true) =
            pendingGroupUpgradeLimit(isAdmin, proEnabled, groupIsPro, hasProConfig, planActive, proLimit = 300)

        assertThat(pending()).isEqualTo(300)
        assertThat(pending(isAdmin = false)).isNull()
        assertThat(pending(proEnabled = false)).isNull()
        assertThat(pending(groupIsPro = true)).isNull()
        assertThat(pending(hasProConfig = true)).isNull()
        assertThat(pending(planActive = false)).isNull()
    }

    @Test
    fun `a selection past the limit says Pro is being checked when our proof would make it fit`() {
        assertThat(addMembersAction(status(count = 49, limit = 50), selected = 3, canRaise = false, pendingUpgradeLimit = 300))
            .isEqualTo(AddMembersAction.ProLoading(over = 2))
        assertThat(addMembersAction(status(count = 299, limit = 50), selected = 3, canRaise = false, pendingUpgradeLimit = 300))
            .isEqualTo(AddMembersAction.OverLimit(over = 252, room = 0))
    }

    @Test
    fun `a new group has the pre-Pro limit and no Pro offer while Pro is disabled`() {
        val state = newGroup(selected = 100, proEnabled = false, hasProConfig = true)
        assertThat(state.limit).isEqualTo(100)
        assertThat(state.createAsPro).isFalse()
        assertThat(state.action).isEqualTo(AddMembersAction.OverLimit(over = 1, room = 99))
    }

    @Test
    fun `a Pro admin of a non-Pro group is offered to upgrade it when the selection would then fit`() {
        val status = status(45, 50)
        assertThat(addMembersAction(status, selected = 7, canRaise = false, upgradeLimit = 300))
            .isEqualTo(AddMembersAction.UpgradeGroup(over = 2))
    }

    @Test
    fun `a selection past even the Pro limit isn't offered an upgrade`() {
        assertThat(addMembersAction(status(45, 50), selected = 256, canRaise = false, upgradeLimit = 300))
            .isEqualTo(AddMembersAction.OverLimit(over = 251, room = 5))
    }

    @Test
    fun `only an admin with a valid proof in a non-Pro group can upgrade it`() {
        assertThat(groupUpgradeLimit(isAdmin = true, groupIsPro = false, hasProConfig = true, proLimit = 300)).isEqualTo(300)
        assertThat(groupUpgradeLimit(isAdmin = false, groupIsPro = false, hasProConfig = true, proLimit = 300)).isNull()
        assertThat(groupUpgradeLimit(isAdmin = true, groupIsPro = true, hasProConfig = true, proLimit = 300)).isNull()
        assertThat(groupUpgradeLimit(isAdmin = true, groupIsPro = false, hasProConfig = false, proLimit = 300)).isNull()
    }

    private fun afterCTA(hasProConfig: Boolean, planActive: Boolean, selected: Int = 10): AfterLargerGroupsCTA? {
        val status = status(count = 45, limit = 50)
        val action = addMembersAction(
            status = status,
            selected = selected,
            canRaise = canRaiseGroupLimit(isAdmin = true, proEnabled = true, groupIsPro = false, planActive = planActive),
            upgradeLimit = groupUpgradeLimit(isAdmin = true, groupIsPro = false, hasProConfig = hasProConfig, proLimit = 300),
            pendingUpgradeLimit = pendingGroupUpgradeLimit(true, true, false, hasProConfig, planActive, proLimit = 300),
        )
        return afterLargerGroupsCTA(action)
    }

    @Test
    fun `after buying Pro from the picker, a usable proof leads to the upgrade confirmation`() {
        assertThat(afterCTA(hasProConfig = true, planActive = true)).isEqualTo(AfterLargerGroupsCTA.CONFIRM_UPGRADE)
    }

    @Test
    fun `after buying Pro from the picker, a proof that isn't usable yet says Pro is being checked`() {
        assertThat(afterCTA(hasProConfig = false, planActive = true)).isEqualTo(AfterLargerGroupsCTA.CHECKING_PRO_STATUS)
    }

    @Test
    fun `closing the Pro CTA without buying Pro leaves the picker as it was`() {
        assertThat(afterCTA(hasProConfig = false, planActive = false)).isNull()
    }

    @Test
    fun `after buying Pro, a selection past even the Pro limit isn't invited`() {
        assertThat(afterCTA(hasProConfig = true, planActive = true, selected = 300)).isNull()
    }

    @Test
    fun `a selection that fits once the CTA closes is invited`() {
        assertThat(afterLargerGroupsCTA(AddMembersAction.Add)).isEqualTo(AfterLargerGroupsCTA.INVITE)
    }

    private fun row(proEnabled: Boolean = true, groupIsPro: Boolean = false, isAdmin: Boolean = true,
                    ownProofStored: Boolean = false, hasProConfig: Boolean = true, planActive: Boolean = true,
                    nearlyFull: Boolean = false) =
        groupProRow(proEnabled, groupIsPro, isAdmin, ownProofStored, hasProConfig, planActive, nearlyFull)

    @Test
    fun `the Pro row never shows while Pro is disabled`() {
        assertThat(row(proEnabled = false)).isEqualTo(GroupProRow.HIDDEN)
        assertThat(row(proEnabled = false, groupIsPro = true, ownProofStored = true)).isEqualTo(GroupProRow.HIDDEN)
        assertThat(row(proEnabled = false, isAdmin = false, nearlyFull = true)).isEqualTo(GroupProRow.HIDDEN)
    }

    @Test
    fun `every admin of a group that isn't Pro can upgrade it, however full it is`() {
        assertThat(row(nearlyFull = false)).isEqualTo(GroupProRow.UPGRADE)
        assertThat(row(hasProConfig = false, planActive = false)).isEqualTo(GroupProRow.OFFER_PRO)
    }

    @Test
    fun `an admin whose plan is active but whose proof isn't usable sees the row, which says Pro is being checked`() {
        assertThat(row(hasProConfig = false, planActive = true)).isEqualTo(GroupProRow.UPGRADE_LOADING)
    }

    @Test
    fun `an admin can remove Pro only from a Pro group that stores their own proof`() {
        assertThat(row(groupIsPro = true, ownProofStored = true)).isEqualTo(GroupProRow.REMOVE_PRO)
        assertThat(row(groupIsPro = true, ownProofStored = true, hasProConfig = false, planActive = false))
            .isEqualTo(GroupProRow.REMOVE_PRO)
        assertThat(row(groupIsPro = true, ownProofStored = false)).isEqualTo(GroupProRow.HIDDEN)
        assertThat(row(groupIsPro = true, ownProofStored = true, isAdmin = false)).isEqualTo(GroupProRow.HIDDEN)
    }

    @Test
    fun `a member who isn't an admin is pointed to the admins once a group that isn't Pro is nearly full`() {
        assertThat(row(isAdmin = false, nearlyFull = true)).isEqualTo(GroupProRow.ASK_ADMIN)
        assertThat(row(isAdmin = false, nearlyFull = false)).isEqualTo(GroupProRow.HIDDEN)
        assertThat(row(isAdmin = false, nearlyFull = true, groupIsPro = true)).isEqualTo(GroupProRow.HIDDEN)
    }
}
