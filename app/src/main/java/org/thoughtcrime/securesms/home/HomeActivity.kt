package org.thoughtcrime.securesms.home

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import org.session.libsession.utilities.Phrase
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import network.loki.messenger.BuildConfig
import network.loki.messenger.R
import network.loki.messenger.databinding.ActivityHomeBinding
import network.loki.messenger.libsession_util.PRIORITY_HIDDEN
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.groups.LegacyGroupDeprecationManager
import org.session.libsession.messaging.jobs.JobQueue
import org.session.libsession.messaging.sending_receiving.UnsupportedMessageBannerStore
import org.session.libsession.network.SnodeClock
import org.session.libsession.network.model.PathStatus
import org.session.libsession.network.onion.PathManager
import org.session.libsession.network.snode.SnodeDirectory
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.StringSubstitutionConstants.GROUP_NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.NAME_KEY
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.recipients.RecipientData
import org.session.libsession.utilities.recipients.displayName
import org.session.libsession.utilities.updateContact
import org.session.libsession.utilities.withMutableUserConfigs
import org.session.libsignal.utilities.Log
import org.thoughtcrime.securesms.ScreenLockActionBarActivity
import org.thoughtcrime.securesms.audio.model.AudioPlaybackState
import org.thoughtcrime.securesms.conversation.v2.ConversationActivityV2
import org.thoughtcrime.securesms.conversation.v2.messages.MessageFormatter
import org.thoughtcrime.securesms.conversation.v3.ConversationActivityV3
import org.thoughtcrime.securesms.conversation.v3.settings.notification.NotificationSettingsActivity
import org.thoughtcrime.securesms.crypto.IdentityKeyUtil
import org.thoughtcrime.securesms.database.GroupDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabaseExt.getUnreadCount
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.database.Storage
import org.thoughtcrime.securesms.database.model.ThreadRecord
import org.thoughtcrime.securesms.debugmenu.DebugMenuViewModel
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.groups.OpenGroupManager
import org.thoughtcrime.securesms.home.search.GlobalSearchAdapter
import org.thoughtcrime.securesms.home.search.GlobalSearchInputLayout
import org.thoughtcrime.securesms.home.search.GlobalSearchResult
import org.thoughtcrime.securesms.home.search.GlobalSearchViewModel
import org.thoughtcrime.securesms.home.search.SearchContactActionBottomSheet
import org.thoughtcrime.securesms.messagerequests.MessageRequestsActivity
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.HAS_VIEWED_SEED
import org.thoughtcrime.securesms.permissions.Permissions
import org.thoughtcrime.securesms.preferences.AppPreferences
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import org.thoughtcrime.securesms.preferences.SettingsActivity
import org.thoughtcrime.securesms.preferences.prosettings.ProSettingsActivity
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.qa.QaLaunchConfig
import org.thoughtcrime.securesms.recoverypassword.RecoveryPasswordActivity
import org.thoughtcrime.securesms.reviews.InAppReviewManager
import org.thoughtcrime.securesms.showSessionDialog
import org.thoughtcrime.securesms.tokenpage.TokenPageNotificationManager
import org.thoughtcrime.securesms.ui.LatchedAnimatedVisibility
import org.thoughtcrime.securesms.ui.PathDot
import org.thoughtcrime.securesms.ui.components.AudioMiniPlayer
import org.thoughtcrime.securesms.ui.components.Avatar
import org.thoughtcrime.securesms.ui.requestDozeWhitelist
import org.thoughtcrime.securesms.ui.setThemedContent
import org.thoughtcrime.securesms.ui.theme.LocalColors
import org.thoughtcrime.securesms.ui.theme.LocalDimensions
import org.thoughtcrime.securesms.ui.theme.primaryGreen
import org.thoughtcrime.securesms.util.AvatarBadge
import org.thoughtcrime.securesms.util.AvatarUtils
import org.thoughtcrime.securesms.util.DateUtils
import org.thoughtcrime.securesms.util.applyBottomInsetMargin
import org.thoughtcrime.securesms.util.applySafeInsetsPaddings
import org.thoughtcrime.securesms.util.disableClipping
import org.thoughtcrime.securesms.util.fadeIn
import org.thoughtcrime.securesms.util.fadeOut
import org.thoughtcrime.securesms.util.push
import org.thoughtcrime.securesms.util.show
import org.thoughtcrime.securesms.util.start
import org.thoughtcrime.securesms.webrtc.WebRtcCallActivity
import javax.inject.Inject
import javax.inject.Provider

// Intent extra keys so we know where we came from
private const val NEW_ACCOUNT = "HomeActivity_NEW_ACCOUNT"
private const val FROM_ONBOARDING = "HomeActivity_FROM_ONBOARDING"

@AndroidEntryPoint
class HomeActivity : ScreenLockActionBarActivity(),
    ConversationClickListener,
    GlobalSearchInputLayout.GlobalSearchInputLayoutListener,
    SearchContactActionBottomSheet.Callbacks{

    private val TAG = "HomeActivity"

    private lateinit var binding: ActivityHomeBinding

    @Inject lateinit var mmsSmsDatabase: MmsSmsDatabase
    @Inject lateinit var storage: Storage
    @Inject lateinit var groupDatabase: GroupDatabase
    @Inject lateinit var textSecurePreferences: TextSecurePreferences
    @Inject lateinit var configFactory: ConfigFactory
    @Inject lateinit var tokenPageNotificationManager: TokenPageNotificationManager
    @Inject lateinit var groupManagerV2: GroupManagerV2
    @Inject lateinit var deprecationManager: LegacyGroupDeprecationManager
    @Inject lateinit var clock: SnodeClock

    @Inject lateinit var dateUtils: DateUtils
    @Inject lateinit var openGroupManager: OpenGroupManager
    @Inject lateinit var inAppReviewManager: InAppReviewManager
    @Inject lateinit var proStatusManager: ProStatusManager
    @Inject lateinit var recipientRepository: RecipientRepository
    @Inject lateinit var avatarUtils: AvatarUtils
    @Inject lateinit var messageFormatter: MessageFormatter
    @Inject lateinit var pathManager: PathManager
    @Inject lateinit var prefs: PreferenceStorage
    @Inject lateinit var contentViewFactory: GlobalSearchAdapter.ContentView.Factory
    @Inject lateinit var jobQueue: Provider<JobQueue>
    @Inject lateinit var snodeDirectory: SnodeDirectory
    @Inject lateinit var unsupportedMessageBannerStore: UnsupportedMessageBannerStore

    private val globalSearchViewModel by viewModels<GlobalSearchViewModel>()
    private val homeViewModel by viewModels<HomeViewModel>()

    private val publicKey: String by lazy { loginStateRepository.requireLocalNumber() }

    private val homeAdapter: HomeAdapter by lazy {
        HomeAdapter(
            context = this,
            messageFormatter = messageFormatter,
            listener = this,
            showMessageRequests = ::showMessageRequests,
            hideMessageRequests = ::hideMessageRequests,
        )
    }

    private val globalSearchAdapter by lazy {
        GlobalSearchAdapter(
            contentViewFactory = contentViewFactory,
            onContactClicked = { model ->
                val intent = when (model) {
                    is GlobalSearchAdapter.Model.Message -> ConversationActivityV2
                        .createIntent(
                            this,
                            address = model.messageResult.conversationRecipient.address as Address.Conversable,
                            scrollToMessage = model.messageResult.messageId
                        )

                    is GlobalSearchAdapter.Model.SavedMessages -> ConversationActivityV2
                        .createIntent(
                            this,
                            address = Address.fromSerialized(model.currentUserPublicKey) as Address.Conversable
                        )

                    is GlobalSearchAdapter.Model.Contact -> ConversationActivityV2
                        .createIntent(
                            this,
                            address = model.contact
                        )

                    is GlobalSearchAdapter.Model.GroupConversation -> ConversationActivityV2
                        .createIntent(
                            this,
                            address = model.address
                        )

                    else -> {
                        Log.d("Loki", "callback with model: $model")
                        return@GlobalSearchAdapter
                    }
                }

                push(intent)
            },
            onContactLongPressed = { model ->
                onSearchContactLongPress(model.contact, model.name)
            }
        )
    }

    private fun onSearchContactLongPress(address: Address, contactName: String) {
        val bottomSheet = SearchContactActionBottomSheet.newInstance(address, contactName)
        bottomSheet.show(supportFragmentManager, bottomSheet.tag)
    }

    private val isFromOnboarding: Boolean get() = intent.getBooleanExtra(FROM_ONBOARDING, false)
    private val isNewAccount: Boolean get() = intent.getBooleanExtra(NEW_ACCOUNT, false)

    override val applyDefaultWindowInsets: Boolean
        get() = false

    // region Lifecycle
    /**
     * This activity is the launcher target (via the `RoutingActivity` alias), so any automated-test
     * launch extras arrive on ITS intent — including when there is no account yet and the base class
     * immediately routes on to onboarding.
     *
     * The QA config is therefore applied here rather than in `onCreate(savedInstanceState, ready)`:
     * that overload is only invoked when the base class did NOT route away (`!isFinishing`), so on a
     * fresh install — exactly the automation case — it never runs. Placed after `super.onCreate` so
     * Hilt has injected `textSecurePreferences`; `finish()` having been called does not stop us from
     * persisting the preferences.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // QA/debug builds only; compiled out of release builds entirely.
        QaLaunchConfig.apply(intent, textSecurePreferences, snodeDirectory)
    }

    override fun onCreate(savedInstanceState: Bundle?, ready: Boolean) {
        super.onCreate(savedInstanceState, ready)

        // Set content view
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Set custom toolbar
        setSupportActionBar(binding.toolbar)
        // Set up toolbar buttons
        binding.profileButton.setThemedContent {
            val recipient by recipientRepository.observeSelf()
                .collectAsState(null)

            val pathStatus by pathManager.status.collectAsState()

            // Carried on the Compose node rather than as an `android:contentDescription` on the hosting
            // ComposeView, which is where it used to live. The host's attribute was unreliable: Compose
            // publishes its own semantics tree for the content (the `clickable` below already gives this
            // node a button role), so whether the host's description surfaced in the accessibility tree
            // depended on composition timing — which showed up as an intermittent "element not found" in
            // the Appium onboarding flow. On the tapped node it is deterministic, and it describes the
            // thing that is actually actionable.
            val openSettingsDescription = stringResource(R.string.AccessibilityId_profilePicture)

            Avatar(
                size = LocalDimensions.current.iconMediumAvatar,
                data = avatarUtils.getUIDataFromRecipient(recipient),
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = ::openSettings
                    )
                    .semantics { contentDescription = openSettingsDescription },
                badge = AvatarBadge.ComposeBadge(
                    content = {
                        val glowSize = LocalDimensions.current.xxxsSpacing
                        Crossfade(
                            targetState = when (pathStatus){
                            PathStatus.BUILDING -> LocalColors.current.warning
                            PathStatus.ERROR -> LocalColors.current.danger
                            else -> primaryGreen
                        }, label = "path") {
                            PathDot(
                                modifier = Modifier.offset(glowSize*0.5f, glowSize*0.5f),
                                dotSize = LocalDimensions.current.xxsSpacing,
                                glowSize = glowSize,
                                color = it
                            )
                        }
                    }
                )
            )
        }

        binding.searchViewContainer.setOnClickListener {
            homeViewModel.onSearchClicked()
        }
        binding.sessionToolbar.disableClipping()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val searchHandled = homeViewModel.isSearchOpen.value &&
                        binding.globalSearchInputLayout.handleBackPressed()
                if (searchHandled) return

                if (homeViewModel.onBackPressed()) {
                    return
                }

                finish()
            }
        })

        lifecycleScope.launch {
            homeViewModel.uiState.collectLatest {
                    binding.sessionHeaderProBadge.isVisible = it.showCurrentUserProBadge
                }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                globalSearchViewModel.uiEvents.collect { event ->
                    when(event){
                        is GlobalSearchViewModel.UiEvent.ShowUrlDialog -> {
                            homeViewModel.onCommand(HomeViewModel.Commands.ShowUrlDialog(event.linkType))
                        }

                        is GlobalSearchViewModel.UiEvent.ShowNewConversationDialog -> {
                            homeViewModel.onCommand(HomeViewModel.Commands.ShowNewConversationConfirmationDialog(event.address))
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                homeViewModel.uiEvents.collect { event ->
                    when (event) {
                        is HomeViewModel.UiEvent.OpenConversation-> {
                            push(ConversationActivityV2.createIntent(this@HomeActivity, address = event.address))
                        }

                        is HomeViewModel.UiEvent.OpenProSettings -> {
                            startActivity(
                                ProSettingsActivity.createIntent(
                                    this@HomeActivity,
                                    event.start
                                )
                            )
                        }

                        is HomeViewModel.UiEvent.ShowWhiteListSystemDialog -> {
                            requestDozeWhitelist()
                        }
                    }
                }
            }
        }

        // Set up seed reminder view
        lifecycleScope.launchWhenStarted {
            binding.seedReminderView.setThemedContent {
                val uiState by homeViewModel.uiState.collectAsStateWithLifecycle()
                if (uiState.showRecoveryPhraseBackupBanner) SeedReminder { start<RecoveryPasswordActivity>() }
            }
        }

        // Set up recycler view
        binding.globalSearchInputLayout.listener = this
        homeAdapter.setHasStableIds(true)
        binding.conversationsRecyclerView.adapter = homeAdapter
        binding.globalSearchRecycler.adapter = globalSearchAdapter

        binding.configOutdatedView.setOnClickListener {
            textSecurePreferences.setHasLegacyConfig(false)
            updateLegacyConfigView()
        }

        binding.unsupportedMessageBannerDismiss.setOnClickListener {
            unsupportedMessageBannerStore.dismiss(clock.currentTimeMillis())
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                unsupportedMessageBannerStore.state.collect { state ->
                    binding.unsupportedMessageBanner.isVisible = state.textRes != null
                    state.textRes?.let { binding.unsupportedMessageBannerTextView.setText(it) }
                }
            }
        }

        // in case a phone call is in progress, this banner is visible and should bring the user back to the call
        binding.callInProgress.setOnClickListener {
            startActivity(WebRtcCallActivity.getCallActivityIntent(this))
        }

        // Set up empty state view
        binding.emptyStateContainer.setThemedContent {
            EmptyView(isNewAccount)
        }

        // setup the compose content for the mini player
        binding.miniPlayer.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setThemedContent {
                val playbackState by homeViewModel.audioPlaybackState.collectAsStateWithLifecycle()
                val active = playbackState as? AudioPlaybackState.Active

                LatchedAnimatedVisibility(
                    value = active,
                    enter = EnterTransition.None,
                    exit = slideOutVertically(
                        targetOffsetY = { -it },
                        animationSpec = tween(durationMillis = 200, easing = FastOutLinearInEasing)
                    )
                ) { audio ->
                    val context = LocalContext.current

                    AudioMiniPlayer(
                        audio = audio,
                        onPlayerTap = {
                            push(ConversationActivityV2.createIntent(
                                context,
                                address = audio.playable.thread,
                                scrollToMessage = audio.playable.messageId
                            ))
                        },
                        onPlayPause = homeViewModel::togglePlayPause,
                        onPlaybackSpeedToggle = homeViewModel::cyclePlaybackSpeed,
                        onClose = homeViewModel::stopAudio
                    )
                }
            }
        }

        // set the compose dialog content
        binding.dialogs.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setThemedContent {
                val dialogsState by homeViewModel.dialogsState.collectAsStateWithLifecycle()
                HomeDialogs(
                    dialogsState = dialogsState,
                    sendCommand = homeViewModel::onCommand
                )
            }
        }

        // Set up new conversation button
        binding.newConversationButton.setOnClickListener { showStartConversation() }

        // subscribe to outdated config updates, this should be removed after long enough time for device migration
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                TextSecurePreferences.events.filter { it == TextSecurePreferences.HAS_RECEIVED_LEGACY_CONFIG }.collect {
                    updateLegacyConfigView()
                }
            }
        }

        // Subscribe to threads and update the UI
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                homeViewModel.data
                    .filterNotNull() // We don't actually want the null value here as it indicates a loading state (maybe we need a loading state?)
                    .collectLatest { data ->
                        val manager = binding.conversationsRecyclerView.layoutManager as LinearLayoutManager
                        val firstPos = manager.findFirstCompletelyVisibleItemPosition()
                        val offsetTop = if(firstPos >= 0) {
                            manager.findViewByPosition(firstPos)?.let { view ->
                                manager.getDecoratedTop(view) - manager.getTopDecorationHeight(view)
                            } ?: 0
                        } else 0
                        homeAdapter.data = data
                        if(firstPos >= 0) { manager.scrollToPositionWithOffset(firstPos, offsetTop) }
                        binding.emptyStateContainer.isVisible = homeAdapter.itemCount == 0
                    }
            }
        }

        lifecycleScope.launchWhenStarted {
            launch(Dispatchers.Default) {
                // update things based on TextSecurePrefs (profile info etc)
                // Set up remaining components if needed
                if (loginStateRepository.getLocalNumber() != null) {
                    jobQueue.get().resumePendingJobs()
                }
            }

            // sync view -> viewModel
            launch {
                binding.globalSearchInputLayout.query()
                    .collect(globalSearchViewModel::setQuery)
            }

            // Get group results and display them
            launch {
                globalSearchViewModel.result.map { result ->
                    result.query to when {
                        result.query.isEmpty() -> buildList {
                            add(GlobalSearchAdapter.Model.Header(R.string.contactContacts))
                            add(GlobalSearchAdapter.Model.SavedMessages(publicKey))
                            addAll(result.groupedContacts)
                        }
                        else -> buildList {
                            val conversations = result.contactAndGroupList.toMutableList()
                            if(result.showNoteToSelf){
                                conversations.add(GlobalSearchAdapter.Model.SavedMessages(publicKey))
                            }

                            conversations.takeUnless { it.isEmpty() }?.let {
                                add(GlobalSearchAdapter.Model.Header(R.string.sessionConversations))
                                addAll(it)
                            }
                            result.messageResults.takeUnless { it.isEmpty() }?.let {
                                add(GlobalSearchAdapter.Model.Header(R.string.messages))
                                addAll(it)
                            }
                        }
                    }
                }.collectLatest(globalSearchAdapter::setNewData)
            }
        }
        if (isFromOnboarding) {
            if (Build.VERSION.SDK_INT >= 33 &&
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).areNotificationsEnabled().not()) {
                Permissions.with(this)
                    .request(Manifest.permission.POST_NOTIFICATIONS)
                    .execute()
            }

            configFactory.withMutableUserConfigs {
                if (!it.userProfile.isBlockCommunityMessageRequestsSet()) {
                    it.userProfile.setCommunityMessageRequests(false)
                }
            }
        }

        // Schedule a notification about the new Token Page for 1 hour after running the updated app for the first time.
        // Note: We do NOT schedule a debug notification on startup - but one may be triggered from the Debug Menu.
        if (BuildConfig.BUILD_TYPE == "release") {
            tokenPageNotificationManager.scheduleTokenPageNotification(constructDebugNotification = false)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                homeViewModel.callBanner.collect { callBanner ->
                    when (callBanner) {
                        null -> binding.callInProgress.fadeOut()
                        else -> {
                            binding.callInProgress.text = callBanner
                            binding.callInProgress.fadeIn()
                        }
                    }
                }
            }
        }

        // Set up search layout
        lifecycleScope.launch {
            homeViewModel.isSearchOpen.collect { open ->
                setSearchShown(open)
            }
        }

        // Request the store's review prompt once a trigger has queued it and this screen is in front
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                inAppReviewManager.shouldRequestReview
                    .filter { it }
                    .collectLatest {
                        // The short delay lets this screen finish appearing before the prompt opens over it.
                        delay(1.seconds)
                        inAppReviewManager.requestReviewIfPending()
                    }
            }
        }

        rewireConversationOptionsCallbacksIfPresent()

        applyViewInsets()
    }

    override fun onCancelClicked() {
        homeViewModel.onCancelSearchClicked()
    }

    override fun onBlockContact(address: Address) {
        if (address is Address.Standard) {
            homeViewModel.blockContact(address.address)
        }
    }

    override fun onDeleteContact(address: Address) {
        if (address is Address.WithAccountId) {
            homeViewModel.deleteContact(address)
        }
    }

    private val GlobalSearchResult.groupedContacts: List<GlobalSearchAdapter.Model> get() {
        class NamedValue<T>(val name: String?, val value: T)

        // Unknown is temporarily to be grouped together with numbers title - see: SES-2287
        val numbersTitle = "#"
        val unknownTitle = numbersTitle

        return contacts
            // Remove ourself, we're shown above.
            .filter { it.address.address != publicKey }
            // Get the name that we will display and sort by, and uppercase it to
            // help with sorting and we need the char uppercased later.
            .map { NamedValue(it.displayName().uppercase(), it) }
            // Digits are all grouped under a #, the rest are grouped by their first character.uppercased()
            // If there is no name, they go under Unknown
            .groupBy { it.name?.run { first().takeUnless(Char::isDigit)?.toString() ?: numbersTitle } ?: unknownTitle }
            // place the # at the end, after all the names starting with alphabetic chars
            .toSortedMap(compareBy {
                when (it) {
                    unknownTitle -> Char.MAX_VALUE
                    numbersTitle -> Char.MAX_VALUE - 1
                    else -> it.first()
                }
            })
            // Flatten the map of char to lists into an actual List that can be displayed.
            .flatMap { (key, contacts) ->
                listOf(
                    GlobalSearchAdapter.Model.SubHeader(key)
                ) + contacts.sortedBy { it.name ?: it.value.address.address }
                    .map {
                        GlobalSearchAdapter.Model.Contact(
                            contact = it.value,
                            isSelf = it.value.isSelf,
                            showProBadge = it.value.shouldShowProBadge
                        )
                    }
            }
    }

    private val GlobalSearchResult.contactAndGroupList: List<GlobalSearchAdapter.Model> get() =
        contacts.map { GlobalSearchAdapter.Model.Contact(
            contact = it,
            isSelf = it.isSelf,
            showProBadge = it.shouldShowProBadge
        ) } +
            threads.mapNotNull {
                if(it.address is Address.GroupLike)
                    GlobalSearchAdapter.Model.GroupConversation(it)
                else null
            }

    private val GlobalSearchResult.messageResults: List<GlobalSearchAdapter.Model> get() {
        val unreadThreadMap = messages
            .asSequence()
            .mapNotNull { it.conversationRecipient.address as? Address.Conversable }
            .toSet()
            .associateWith { mmsSmsDatabase.getUnreadCount(it) }

        return messages.map {
            GlobalSearchAdapter.Model.Message(
                messageResult = it,
                unread = unreadThreadMap[it.conversationRecipient.address] ?: 0,
                isSelf = it.conversationRecipient.isLocalNumber,
                showProBadge = it.conversationRecipient.shouldShowProBadge
            )
        }
    }

    private fun setSearchShown(isSearchShown: Boolean) {
        // Request focus immediately so the user can start typing
        if (isSearchShown) {
            binding.globalSearchInputLayout.requestFocus()
        }

        binding.searchToolbar.isVisible = isSearchShown
        binding.sessionToolbar.isVisible = !isSearchShown
        binding.seedReminderView.isVisible = !prefs[HAS_VIEWED_SEED] && !isSearchShown
        binding.globalSearchRecycler.isVisible = isSearchShown


        // Show a fade in animation for the conversation list upon re-appearing
        val shouldShowHomeAnimation = !isSearchShown && !binding.conversationListContainer.isVisible

        binding.conversationListContainer.isVisible = !isSearchShown
        if (shouldShowHomeAnimation) {
            binding.conversationListContainer.animate().cancel()
            binding.conversationListContainer.alpha = 0f
            binding.conversationListContainer.animate().alpha(1f).start()
        }

    }

    private fun updateLegacyConfigView() {
        binding.configOutdatedView.isVisible = textSecurePreferences.getHasLegacyConfig()
    }

    override fun onResume() {
        super.onResume()
        if (loginStateRepository.getLocalNumber() == null) { return; } // This can be the case after a secondary device is auto-cleared
        IdentityKeyUtil.checkUpdate(this)
        if (prefs[HAS_VIEWED_SEED]) {
            binding.seedReminderView.isVisible = false
        }

        updateLegacyConfigView()
    }

    override fun onPause() {
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
    }
    // endregion

    // region Interaction

    override fun onConversationClick(thread: ThreadRecord) {
        if(prefs[DebugMenuViewModel.useConvoV3]){
            push(ConversationActivityV3.createIntent(this, address = thread.recipient.address as Address.Conversable))
        } else {
            push(ConversationActivityV2.createIntent(this, address = thread.recipient.address as Address.Conversable))
        }
    }

    override fun onLongConversationClick(thread: ThreadRecord) {
        val threadRecipient = thread.recipient
        val bottomSheet = ConversationOptionsBottomSheet.newInstance(
            publicKey = publicKey,
            threadId = thread.threadId,
            address = threadRecipient.address.toString()
        )
        attachConversationOptionsCallbacks(bottomSheet, thread)
        bottomSheet.show(supportFragmentManager, ConversationOptionsBottomSheet.FRAGMENT_TAG)
    }

    /**
     * If a ConversationOptionsBottomSheet was restored by FragmentManager after a
     * configuration change, re-attach its callbacks and refresh the ThreadRecord.
     */
    private fun rewireConversationOptionsCallbacksIfPresent() {
        val sheet = supportFragmentManager
            .findFragmentByTag(ConversationOptionsBottomSheet.FRAGMENT_TAG)
                as? ConversationOptionsBottomSheet ?: return

        val threadId = sheet.requireArguments()
            .getLong(ConversationOptionsBottomSheet.ARG_THREAD_ID)

        val threadRecord = homeViewModel.data.value?.items?.asSequence()
            ?.filterIsInstance<HomeViewModel.Item.Thread>()
            ?.firstOrNull { it.thread.threadId == threadId }?.thread

        threadRecord?.let {
            attachConversationOptionsCallbacks(sheet, it)
        }
    }

    private fun attachConversationOptionsCallbacks(
        sheet: ConversationOptionsBottomSheet,
        thread: ThreadRecord
    ) {
        val threadRecipient = thread.recipient
        sheet.onViewDetailsTapped = {
            sheet.dismiss()
            homeViewModel.showUserProfileModal(thread)
        }
        sheet.onCopyConversationId = {
            sheet.dismiss()
            if (threadRecipient.address is Address.WithAccountId && !threadRecipient.isSelf) {
                val clip = ClipData.newPlainText(
                    "Account ID",
                    threadRecipient.address.accountId.hexString
                )
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                Toast.makeText(this@HomeActivity, R.string.copied, Toast.LENGTH_SHORT).show()
            } else if (threadRecipient.data is RecipientData.Community) {
                val clip = ClipData.newPlainText("Community URL", threadRecipient.data.joinURL)
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                Toast.makeText(this@HomeActivity, R.string.copied, Toast.LENGTH_SHORT).show()
            }
        }
        sheet.onBlockTapped = {
            sheet.dismiss()
            if (!threadRecipient.blocked) blockConversation(thread)
        }
        sheet.onUnblockTapped = {
            sheet.dismiss()
            if (threadRecipient.blocked) unblockConversation(thread)
        }
        sheet.onAdminLeaveTapped = {
            sheet.dismiss()
            deleteConversation(thread, false)
        }
        sheet.onDeleteTapped = {
            sheet.dismiss()
            deleteConversation(thread, true)
        }
        sheet.onNotificationTapped = {
            sheet.dismiss()
            startActivity(Intent(this, NotificationSettingsActivity::class.java).apply {
                putExtra(NotificationSettingsActivity.ARG_ADDRESS, threadRecipient.address)
            })
        }
        sheet.onPinTapped = {
            sheet.dismiss()
            setConversationPinned(threadRecipient.address, true)
        }
        sheet.onUnpinTapped = {
            sheet.dismiss()
            setConversationPinned(threadRecipient.address, false)
        }
        sheet.onMarkAllAsReadTapped = {
            sheet.dismiss()
            markAllAsRead(thread)
        }
        sheet.onMarkAsUnreadTapped = {
            sheet.dismiss()
            markAsUnread(thread)
        }
        sheet.onDeleteContactTapped = {
            sheet.dismiss()
            confirmDeleteContact(thread)
        }
    }

    private fun blockConversation(thread: ThreadRecord) {
        showSessionDialog {
            title(R.string.block)
            text(Phrase.from(context, R.string.blockDescription)
                .put(NAME_KEY, thread.recipient.displayName())
                .format())
            dangerButton(R.string.block, R.string.AccessibilityId_blockConfirm) {
                lifecycleScope.launch(Dispatchers.Default) {
                    storage.setBlocked(listOf(thread.recipient.address), true)

                    withContext(Dispatchers.Main) {
                        binding.conversationsRecyclerView.adapter!!.notifyDataSetChanged()
                    }
                }
                // Block confirmation toast added as per SS-64
                val txt = Phrase.from(context, R.string.blockBlockedUser).put(NAME_KEY, thread.recipient.displayName()).format().toString()
                Toast.makeText(context, txt, Toast.LENGTH_LONG).show()
            }
            cancelButton()
        }
    }

    private fun unblockConversation(thread: ThreadRecord) {
        showSessionDialog {
            title(R.string.blockUnblock)
            text(Phrase.from(context, R.string.blockUnblockName).put(NAME_KEY, thread.recipient.displayName()).format())
            dangerButton(R.string.blockUnblock, R.string.AccessibilityId_unblockConfirm) {
                lifecycleScope.launch(Dispatchers.Default) {
                    storage.setBlocked(listOf(thread.recipient.address), false)
                    withContext(Dispatchers.Main) {
                        binding.conversationsRecyclerView.adapter!!.notifyDataSetChanged()
                    }
                }
            }
            cancelButton()
        }
    }

    private fun confirmDeleteContact(thread: ThreadRecord) {
        showSessionDialog {
            title(R.string.contactDelete)
            text(
                Phrase.from(context, R.string.deleteContactDescription)
                    .put(NAME_KEY, thread.recipient?.displayName().orEmpty())
                    .format()
            )
            dangerButton(R.string.delete, R.string.qa_conversation_settings_dialog_delete_contact_confirm) {
                homeViewModel.deleteContact(thread.recipient.address as Address.WithAccountId)
            }
            cancelButton()
        }
    }

    private fun setConversationPinned(address: Address, pinned: Boolean) {
        homeViewModel.setPinned(address, pinned)
    }

    private fun markAllAsRead(thread: ThreadRecord) {
        lifecycleScope.launch(Dispatchers.Default) {
            storage.updateConversationLastSeenIfNeeded(
                thread.recipient.address as Address.Conversable,
                clock.currentTimeMillis()
            )
        }
    }

    private fun markAsUnread(thread : ThreadRecord){
        lifecycleScope.launch(Dispatchers.Default) {
            storage.markConversationAsUnread(thread.threadId)
        }
    }

    /**
     * @param isAdminDeleteGroup will determine if the group will be deleted by admin
     * false : admin will only leave the group (group has > 1 admin)
     * true : admin will delete the group (can delete even if > 1 admin)
     */
    private fun deleteConversation(thread: ThreadRecord, isAdminDeleteGroup : Boolean) {
        val recipient = thread.recipient

        if (recipient.address is Address.Group) {
            confirmAndLeaveGroup(
                dialogData = homeViewModel.getLeaveGroupConfirmationDialog(thread, isAdminDeleteGroup)
            ) {
                homeViewModel.leaveGroup(recipient.address.accountId, isAdminDeleteGroup)
            }

            return
        }

        val title: String
        val message: CharSequence
        var positiveButtonId: Int = R.string.delete
        val negativeButtonId: Int = R.string.cancel

        // default delete action
        val deleteAction: () -> Unit = {
            lifecycleScope.launch(Dispatchers.Main) {
                val context = this@HomeActivity

                // Delete the conversation
                when (recipient.address) {
                    is Address.Community -> {
                        openGroupManager.delete(recipient.address.serverUrl, recipient.address.room)
                    }

                    is Address.Standard -> {
                        configFactory.withMutableUserConfigs { configs ->
                            if (recipient.isSelf) {
                                configs.userProfile.setNtsPriority(PRIORITY_HIDDEN)
                            } else {
                                configs.contacts.updateContact(recipient.address) {
                                    priority = PRIORITY_HIDDEN
                                }
                            }
                        }
                    }

                    is Address.LegacyGroup -> {
                        configFactory.withMutableUserConfigs { configs ->
                            configs.userGroups.eraseLegacyGroup(recipient.address.groupPublicKeyHex)
                        }
                    }

                    is Address.CommunityBlindedId -> {
                        configFactory.withMutableUserConfigs { configs ->
                            configs.contacts.eraseBlinded(
                                communityServerUrl = recipient.address.serverUrl,
                                blindedId = recipient.address.blindedId.blindedId.hexString
                            )
                        }
                    }

                    is Address.Blinded,
                    is Address.Group,
                    is Address.Unknown -> {
                        error("Unexpected address to delete")
                    }
                }


                // Notify the user
                val toastMessage = if (recipient.isGroupOrCommunityRecipient) R.string.groupMemberYouLeft else R.string.conversationsDeleted
                Toast.makeText(context, toastMessage, Toast.LENGTH_LONG).show()
            }
        }

        if (recipient.isLegacyGroupRecipient || recipient.isCommunityRecipient) {
            positiveButtonId = R.string.leave

            // If you are an admin of this group you can delete it
            // we do not want admin related messaging once legacy groups are deprecated
            val isGroupAdmin = if(deprecationManager.isDeprecated){
                false
            } else { // prior to the deprecated state, calculate admin rights properly
                recipient.currentUserRole.canModerate
            }

            if (isGroupAdmin) {
                title = getString(R.string.groupLeave)
                message = Phrase.from(this, R.string.groupLeaveDescriptionAdmin)
                    .put(GROUP_NAME_KEY, recipient.displayName())
                    .format()
            } else {
                // Otherwise this is either a community, or it's a group you're not an admin of
                title = if (recipient.isCommunityRecipient) getString(R.string.communityLeave) else getString(R.string.groupLeave)
                message = Phrase.from(this.applicationContext, R.string.groupLeaveDescription)
                    .put(GROUP_NAME_KEY, recipient.displayName())
                    .format()
            }
        } else {
            // Note to self
            if (recipient.isLocalNumber) {
                title = getString(R.string.noteToSelfHide)
                message = getText(R.string.hideNoteToSelfDescription)
                positiveButtonId = R.string.hide
            }
            else { // If this is a 1-on-1 conversation
                title = getString(R.string.conversationsDelete)
                message = Phrase.from(this, R.string.deleteConversationDescription)
                    .put(NAME_KEY, recipient.displayName())
                    .format()
            }
        }

        showSessionDialog {
            title(title)
            text(message)
            dangerButton(positiveButtonId) {
                deleteAction()
            }
            button(negativeButtonId)
        }
    }

    private fun confirmAndLeaveGroup(
        dialogData: GroupManagerV2.ConfirmDialogData?,
        doLeave: suspend () -> Unit,
    ) {
        if (dialogData == null) return

        showSessionDialog {
            title(dialogData.title)
            text(dialogData.message)
            dangerButton(
                dialogData.positiveText,
                contentDescriptionRes = dialogData.positiveQaTag ?: dialogData.positiveText
            ) {
                GlobalScope.launch(Dispatchers.Default) {
                    doLeave()
                }

            }
            button(
                dialogData.negativeText,
                contentDescriptionRes = dialogData.negativeQaTag ?: dialogData.negativeText
            )
        }
    }

    private fun openSettings() {
        val intent = Intent(this, SettingsActivity::class.java)
        show(intent, isForResult = true)
    }

    private fun showMessageRequests() {
        val intent = Intent(this, MessageRequestsActivity::class.java)
        push(intent)
    }

    private fun hideMessageRequests() {
        showSessionDialog {
            text(getString(R.string.hide))
            button(R.string.yes) {
                prefs[AppPreferences.HAS_HIDDEN_MESSAGE_REQUESTS] = true
                homeViewModel.tryReload()
            }
            button(R.string.no)
        }
    }

    private fun showStartConversation() {
        homeViewModel.onCommand(HomeViewModel.Commands.ShowStartConversationSheet)
    }

    private fun applyViewInsets() {
        binding.root.applySafeInsetsPaddings(
            applyBottom = false,
            consumeInsets = false,
            alsoApply = { insets ->
                binding.globalSearchRecycler.updatePadding(bottom = insets.bottom)
            }
        )

        binding.newConversationButton.applyBottomInsetMargin(
            typeMask = WindowInsetsCompat.Type.navigationBars(),
            extraBottom = resources.getDimensionPixelSize(R.dimen.new_conversation_button_bottom_offset)
        )
    }

    companion object {
        fun createIntent(context: Context, isFromOnboarding: Boolean, isNewAccount: Boolean): Intent {
            return Intent(context, HomeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra(NEW_ACCOUNT, isNewAccount)
                putExtra(FROM_ONBOARDING, isFromOnboarding)
            }
        }
    }
}

fun Context.startHomeActivity(isFromOnboarding: Boolean, isNewAccount: Boolean) {
   startActivity(HomeActivity.createIntent(this, isFromOnboarding, isNewAccount))
}
