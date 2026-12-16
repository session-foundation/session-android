package org.thoughtcrime.securesms.groups

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.lifecycle.viewModelScope
import org.session.libsession.utilities.Phrase
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import network.loki.messenger.R
import network.loki.messenger.libsession_util.getOrNull
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupInviteException
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.groups.GroupMemberLimitException
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.ConfigFactoryProtocol
import org.session.libsession.utilities.StringSubstitutionConstants.COUNT_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.GROUP_NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.OTHER_NAME_KEY
import org.session.libsession.utilities.withGroupConfigs
import org.session.libsignal.utilities.AccountId
import org.thoughtcrime.securesms.conversation.v3.ConversationV3Destination
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.ui.CollapsibleFooterItemData
import org.thoughtcrime.securesms.ui.GetString
import org.thoughtcrime.securesms.ui.UINavigator
import org.thoughtcrime.securesms.util.AvatarUtils


@HiltViewModel(assistedFactory = ManageGroupMembersViewModel.Factory::class)
class ManageGroupMembersViewModel @AssistedInject constructor(
    @Assisted private val groupAddress: Address.Group,
    @Assisted private val navigator: UINavigator<ConversationV3Destination>,
    @param:ApplicationContext private val context: Context,
    storage: StorageProtocol,
    private val configFactory: ConfigFactoryProtocol,
    private val groupManager: GroupManagerV2,
    private val recipientRepository: RecipientRepository,
    avatarUtils: AvatarUtils,
    private val groupMemberLimits: GroupMemberLimits,
) : BaseGroupMembersViewModel(groupAddress, context, storage, configFactory, avatarUtils, recipientRepository) {
    private val groupId = groupAddress.accountId

    // Output: whether we should show the "add members" button
    val showAddMembers: StateFlow<Boolean> = groupInfo
        .map { it?.first?.isUserAdmin == true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), false)

    // Output:
    val excludingAccountIDsFromContactSelection: Set<String>
        get() = groupInfo.value?.second?.mapTo(hashSetOf()) { it.accountId.hexString }.orEmpty()

    private val _mutableSelectedMembers = MutableStateFlow(emptySet<GroupMemberState>())
    val selectedMembers: StateFlow<Set<GroupMemberState>> = _mutableSelectedMembers

    private val footerCollapsed = MutableStateFlow(false)

   private val optionsList: List<OptionsItem> by lazy {
        listOf(
            OptionsItem(
                name = context.getString(R.string.membersInvite),
                icon = R.drawable.ic_user_round_plus,
                onClick = ::navigateToInviteContacts,
                qaTag = R.string.qa_manage_members_invite_contacts
            ),
            OptionsItem(
                name = context.getString(R.string.accountIdOrOnsInvite),
                icon = R.drawable.ic_user_round_search,
                onClick = ::navigateToInviteAccountId,
                qaTag = R.string.qa_manage_members_invite_account_id
            )
        )
    }

    private val adminOptionsList: List<OptionsItem> by lazy {
        listOf(
            OptionsItem(
                // use plural version of this string resource
                name = context.resources.getQuantityString(R.plurals.promoteMember,2,2),
                icon = R.drawable.ic_add_admin_custom,
                onClick = ::navigateToInviteContacts
            ),
        )
    }

    private val _uiState =
        MutableStateFlow(UiState(options = optionsList, adminOptions = adminOptionsList))
    val uiState: StateFlow<UiState> = _uiState

    private val showRemoveMembersDialog = MutableStateFlow(false)

    init {
        viewModelScope.launch {
            combine(showRemoveMembersDialog, selectedMembers, groupName) { showRemove, selected, group ->
                buildRemoveMembersDialogState(showRemove, selected, group)
            }.collect { state ->
                _uiState.update { it.copy(removeMembersDialog = state) }
            }
        }

        viewModelScope.launch {
            combine(selectedMembers, footerCollapsed) { selected, isCollapsed ->
                buildFooterState(selected, isCollapsed)
            }.collect { footer ->
                _uiState.update { it.copy(footer = footer) }
            }
        }
    }
    fun onMemberItemClicked(member: GroupMemberState) {
        val newSet = _mutableSelectedMembers.value.toHashSet()
        if (!newSet.remove(member)) {
            newSet.add(member)
        }
        _mutableSelectedMembers.value = newSet
    }
    fun onSearchFocusChanged(isFocused :Boolean){
        _uiState.update { it.copy(isSearchFocused = isFocused) }
    }

    /**
     * Returns whether the group has room for at least one more member. When it hasn't, this tells
     * an admin whose proof isn't usable yet that their Pro status is being checked, offers the admin
     * Pro if buying it would raise the limit, and otherwise says what the limit is.
     */
    private fun checkRoomForInvites(): Boolean {
        // The invite itself checks the limit again, so a status that isn't known yet lets the
        // admin carry on.
        val status = memberLimit.value ?: return true
        if (status.room > 0) return true

        // An admin who can upgrade the group picks members first, and the picker offers the upgrade.
        val isAdmin = groupInfo.value?.first?.isUserAdmin == true
        val hasProConfig = groupMemberLimits.hasProofForGroups()
        if (groupUpgradeLimit(isAdmin, status.pro, hasProConfig, groupMemberLimits.proLimit) != null) {
            return true
        }

        // An admin who is already paying but whose proof is still loading is told so, not sold Pro.
        val pending = pendingGroupUpgradeLimit(
            isAdmin = isAdmin,
            proEnabled = groupMemberLimits.proEnabled,
            groupIsPro = status.pro,
            hasProConfig = hasProConfig,
            planActive = groupMemberLimits.planActive,
            proLimit = groupMemberLimits.proLimit,
        )
        if (pending != null) {
            showToast(context.getString(R.string.checkingProStatusContinue))
            return false
        }

        val canRaise = canRaiseGroupLimit(
            isAdmin = isAdmin,
            proEnabled = groupMemberLimits.proEnabled,
            groupIsPro = status.pro,
            planActive = groupMemberLimits.planActive,
        )
        if (canRaise) {
            _uiState.update {
                it.copy(largerGroupsCTA = LargerGroupsCTAState(
                    expired = groupMemberLimits.planExpired,
                    limit = status.limit,
                ))
            }
        } else {
            showToast(groupMemberLimitMessage(context, status.limit))
        }
        return false
    }

    private fun navigateToInviteContacts() {
        if (!checkRoomForInvites()) return
        viewModelScope.launch {
            navigator.navigate(
                ConversationV3Destination.RouteInviteToGroup(
                    groupAddress,
                    excludingAccountIDsFromContactSelection.toList()
                )
            )
        }
    }

    private fun navigateToInviteAccountId(){
        if (!checkRoomForInvites()) return
        viewModelScope.launch {
            navigator.navigate(
                ConversationV3Destination.RouteInviteAccountIdToGroup(
                    groupAddress,
                    excludingAccountIDsFromContactSelection.toList()
                )
            )
        }
    }

    fun onSendInviteClicked(contacts: Set<Address>, shareHistory : Boolean) {
        val sendInviteText = context.resources.getQuantityString(
            R.plurals.groupInviteSending,
            contacts.size,
            contacts.size
        )

        showToast(sendInviteText)

        performGroupOperationCore(
            showLoading = false,
            setLoading = ::setLoading,
            errorMessage = { err ->
                when (err) {
                    is GroupInviteException -> err.format(context, recipientRepository).toString()
                    is GroupMemberLimitException -> groupMemberLimitMessage(context, err.limit)
                    else -> null
                }
            }
        ) {
            groupManager.inviteMembers(
                groupId,
                contacts.map { AccountId(it.toString()) }.toList(),
                shareHistory = shareHistory,
                isReinvite = false,
            )
        }
    }

    fun onResendInviteClicked() {
        if (selectedMembers.value.isEmpty()) return
        performGroupOperationCore(
            showLoading = false,
            setLoading = ::setLoading,
            errorMessage = { err ->
                if (err is GroupInviteException) {
                    err.format(context, recipientRepository).toString()
                } else {
                    null
                }
            }
        ) {
            // Look up current member configs once
            val invites: List<MemberInvite> = configFactory.withGroupConfigs(groupId) { cfg ->
                selectedMembers.value.map { member ->
                    val shareHistory =
                        cfg.groupMembers.getOrNull(member.accountId.hexString)?.supplement == true
                    MemberInvite(id = member.accountId, shareHistory = shareHistory)
                }
            }

            removeSearchState(true)

            val errorText = context.resources.getQuantityString(
                R.plurals.resendingInvite,
                invites.size,
                invites.size
            )

            // is it better move the invites list outside the operation?
            withContext(Dispatchers.Main) {
                showToast(errorText) // now safely on main thread
            }

            // Reinvite with per-member shareHistory
            groupManager.reinviteMembers(
                group = groupId,
                invites = invites
            )
        }
    }

    fun removeSearchState(clearSelection : Boolean){
        onSearchFocusChanged(false)
        onSearchQueryChanged("")

        if(clearSelection){
            clearSelection()
        }
    }

    fun onRemoveContact(removeMessages: Boolean) {
        val removeText = context.resources.getQuantityString(
            R.plurals.removingMember,
            selectedMembers.value.size,
            selectedMembers.value.size
        )

        showToast(removeText)

        performGroupOperationCore(showLoading = false, setLoading = ::setLoading) {
            val accountIdList = selectedMembers.value.map { it.accountId }

            removeSearchState(true)

            groupManager.removeMembers(
                groupAccountId = groupId,
                removedMembers = accountIdList,
                removeMessages = removeMessages
            )
        }
    }

    fun clearSelection(){
        _mutableSelectedMembers.value = emptySet()
    }

    fun toggleFooter() {
        footerCollapsed.update { !it }
    }

    private fun toggleRemoveMembersDialog(visible : Boolean){
        showRemoveMembersDialog.value = visible
    }

    private fun setLoading(isLoading : Boolean){
        _uiState.update { it.copy(inProgress = true) }
    }

    fun onCommand(command: Commands) {
        when (command) {
            is Commands.ShowRemoveMembersDialog -> toggleRemoveMembersDialog(true)

            is Commands.DismissRemoveMembersDialog -> toggleRemoveMembersDialog(false)

            is Commands.RemoveMembers -> onRemoveContact(command.removeMessages)

            is Commands.ClearSelection,

            is Commands.CloseFooter -> clearSelection()

            is Commands.ToggleFooter -> toggleFooter()

            is Commands.MemberClick -> onMemberItemClicked(command.member)

            is Commands.RemoveSearchState -> removeSearchState(command.clearSelection)

            is Commands.SearchFocusChange -> onSearchFocusChanged(command.focus)

            is Commands.SearchQueryChange -> onSearchQueryChanged(command.query)

            is Commands.SendInvites -> onSendInviteClicked(command.address, command.shareHistory)

            is Commands.HideLargerGroupsCTA -> _uiState.update { it.copy(largerGroupsCTA = null) }
        }
    }

    private fun buildRemoveMembersDialogState(
        visible: Boolean,
        selected: Set<GroupMemberState>,
        group: String
    ): RemoveMembersDialogState {
        val count = selected.size
        val sortedMembers = selected.sortedBy { it.accountId }
        val firstMember = sortedMembers.firstOrNull()

        val body: CharSequence = when (count) {
            1 -> Phrase.from(context, R.string.groupRemoveDescription)
                .put(NAME_KEY, firstMember?.name)
                .put(GROUP_NAME_KEY, group)
                .format()

            2 -> {
                val secondMember = sortedMembers.elementAtOrNull(1)?.name
                Phrase.from(context, R.string.groupRemoveDescriptionTwo)
                    .put(NAME_KEY, firstMember?.name)
                    .put(OTHER_NAME_KEY, secondMember)
                    .put(GROUP_NAME_KEY, group)
                    .format()
            }

            0 -> ""
            else -> Phrase.from(context, R.string.groupRemoveDescriptionMultiple)
                .put(NAME_KEY, firstMember?.name)
                .put(COUNT_KEY, count - 1)
                .put(GROUP_NAME_KEY, group)
                .format()
        }

        val removeMemberOnly =
            context.resources.getQuantityString(R.plurals.removeMemberLowercase, count, count)
        val removeMessages =
            context.resources.getQuantityString(R.plurals.removeMemberMessages, count, count)

        return RemoveMembersDialogState(
            visible = visible,
            removeMemberBody = body,
            removeMemberText = removeMemberOnly,
            removeMessagesText = removeMessages
        )
    }

    private fun buildFooterState(
        selected: Set<GroupMemberState>,
        isCollapsed: Boolean
    ): CollapsibleFooterState {
        val count = selected.size
        val visible = count > 0
        val title = if (count == 0) GetString("") else GetString(
            context.resources.getQuantityString(R.plurals.memberSelected, count, count)
        )

        val trayItems = listOf(
            CollapsibleFooterItemData(
                label = GetString(
                    context.resources.getQuantityString(R.plurals.resendInvite, count, count)
                ),
                buttonLabel = GetString(context.getString(R.string.resend)),
                isDanger = false,
                onClick = { onResendInviteClicked() }
            ),
            CollapsibleFooterItemData(
                label = GetString(
                    context.resources.getQuantityString(R.plurals.removeMember, count, count)
                ),
                buttonLabel = GetString(context.getString(R.string.remove)),
                isDanger = true,
                onClick = { onCommand(Commands.ShowRemoveMembersDialog) }
            )
        )

        return CollapsibleFooterState(
            visible = visible,
            collapsed = if (!visible) false else isCollapsed,
            footerActionTitle = title,
            footerActionItems = trayItems
        )
    }

    data class UiState(
        val options : List<OptionsItem> = emptyList(),
        val adminOptions : List<OptionsItem> = emptyList(),

        val inProgress: Boolean = false,

        // search UI state:
        val searchQuery: String = "",
        val isSearchFocused: Boolean = false,

        // Remove member dialog
        val removeMembersDialog: RemoveMembersDialogState = RemoveMembersDialogState(),

        //Collapsible footer
        val footer: CollapsibleFooterState = CollapsibleFooterState(),

        val largerGroupsCTA: LargerGroupsCTAState? = null,
    )

    data class CollapsibleFooterState(
        val visible: Boolean = false,
        val collapsed: Boolean = false,
        val footerActionTitle : GetString = GetString(""),
        val footerActionItems : List<CollapsibleFooterItemData> = emptyList()
    )

    data class RemoveMembersDialogState(
        val visible : Boolean = false,
        val removeMemberBody : CharSequence = "",
        val removeMemberText : String = "",
        val removeMessagesText : String = ""
    )

    data class OptionsItem(
        val name: String,
        @DrawableRes val icon: Int,
        @StringRes val qaTag: Int? = null,
        val onClick: () -> Unit
    )

    sealed interface Commands {
        data object ShowRemoveMembersDialog : Commands
        data object DismissRemoveMembersDialog : Commands

        data object ToggleFooter : Commands

        data object CloseFooter : Commands

        data object ClearSelection : Commands

        data class SendInvites(val address : Set<Address>, val shareHistory: Boolean) : Commands

        data class RemoveSearchState(val clearSelection : Boolean) : Commands

        data class SearchQueryChange(val query : String) : Commands

        data class SearchFocusChange(val focus : Boolean) : Commands
        data class RemoveMembers(val removeMessages: Boolean) : Commands

        data class MemberClick(val member: GroupMemberState) : Commands

        data object HideLargerGroupsCTA : Commands
    }

    @AssistedFactory
    interface Factory {
        fun create(
            groupAddress: Address.Group,
            navigator: UINavigator<ConversationV3Destination>
        ): ManageGroupMembersViewModel
    }
}
