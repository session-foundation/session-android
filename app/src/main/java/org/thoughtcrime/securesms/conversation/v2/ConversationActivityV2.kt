package org.thoughtcrime.securesms.conversation.v2

import android.Manifest
import android.animation.FloatEvaluator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.AsyncTask
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.ImageSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.applyCanvas
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.doOnNextLayout
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.loader.app.LoaderManager
import androidx.loader.content.Loader
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import org.session.libsession.utilities.Phrase
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import network.loki.messenger.R
import network.loki.messenger.databinding.ActivityConversationV2Binding
import network.loki.messenger.libsession_util.util.ExpiryMode
import org.session.libsession.database.StorageProtocol
import org.session.libsession.messaging.groups.GroupManagerV2
import org.session.libsession.messaging.messages.applyExpiryMode
import org.session.libsession.messaging.messages.control.DataExtractionNotification
import org.session.libsession.messaging.messages.signal.OutgoingMediaMessage
import org.session.libsession.messaging.messages.signal.OutgoingTextMessage
import org.session.libsession.messaging.messages.visible.Reaction
import org.session.libsession.messaging.messages.visible.VisibleMessage
import org.session.libsession.messaging.open_groups.OpenGroupApi
import org.session.libsession.messaging.open_groups.api.AddReactionApi
import org.session.libsession.messaging.open_groups.api.CommunityApiExecutor
import org.session.libsession.messaging.open_groups.api.CommunityApiRequest
import org.session.libsession.messaging.open_groups.api.DeleteReactionApi
import org.session.libsession.messaging.open_groups.api.execute
import org.session.libsession.messaging.sending_receiving.MessageSender
import org.session.libsession.messaging.sending_receiving.attachments.Attachment
import org.session.libsession.messaging.sending_receiving.link_preview.LinkPreview
import org.session.libsession.messaging.sending_receiving.quotes.QuoteModel
import org.session.libsession.network.SnodeClock
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.Address.Companion.fromSerialized
import org.session.libsession.utilities.MediaTypes
import org.session.libsession.utilities.StringSubstitutionConstants.CONVERSATION_NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.GROUP_NAME_KEY
import org.session.libsession.utilities.StringSubstitutionConstants.NAME_KEY
import org.session.libsession.utilities.Stub
import org.session.libsession.utilities.TextSecurePreferences
import org.session.libsession.utilities.TextSecurePreferences.Companion.CALL_NOTIFICATIONS_ENABLED
import org.session.libsession.utilities.getColorFromAttr
import org.session.libsession.utilities.isBlinded
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.displayName
import org.session.libsignal.crypto.MnemonicCodec
import org.session.libsignal.utilities.ListenableFuture
import org.session.libsignal.utilities.Log
import org.session.libsignal.utilities.toHexString
import org.thoughtcrime.securesms.FullComposeActivity.Companion.applyCommonPropertiesForCompose
import org.thoughtcrime.securesms.ScreenLockActionBarActivity
import org.thoughtcrime.securesms.audio.AudioPlaybackManager
import org.thoughtcrime.securesms.audio.AudioRecorderHandle
import org.thoughtcrime.securesms.audio.model.AudioPlaybackState
import org.thoughtcrime.securesms.audio.recordAudio
import org.thoughtcrime.securesms.components.TypingStatusSender
import org.thoughtcrime.securesms.components.emoji.RecentEmojiPageModel
import org.thoughtcrime.securesms.conversation.v2.ConversationReactionOverlay.OnActionSelectedListener
import org.thoughtcrime.securesms.conversation.v2.ConversationReactionOverlay.OnReactionSelectedListener
import org.thoughtcrime.securesms.conversation.v2.ConversationViewModel.Commands.HandleLink
import org.thoughtcrime.securesms.conversation.v2.MessageDetailActivity.Companion.ON_COPY
import org.thoughtcrime.securesms.conversation.v2.MessageDetailActivity.Companion.ON_DELETE
import org.thoughtcrime.securesms.conversation.v2.MessageDetailActivity.Companion.ON_REPLY
import org.thoughtcrime.securesms.conversation.v2.MessageDetailActivity.Companion.ON_RESEND
import org.thoughtcrime.securesms.conversation.v2.MessageDetailActivity.Companion.ON_SAVE
import org.thoughtcrime.securesms.conversation.v2.input_bar.InputBarButton
import org.thoughtcrime.securesms.conversation.v2.input_bar.InputBarDelegate
import org.thoughtcrime.securesms.conversation.v2.input_bar.InputBarRecordingViewDelegate
import org.thoughtcrime.securesms.conversation.v2.input_bar.VoiceRecorderConstants
import org.thoughtcrime.securesms.conversation.v2.input_bar.VoiceRecorderState
import org.thoughtcrime.securesms.conversation.v2.input_bar.mentions.MentionCandidateAdapter
import org.thoughtcrime.securesms.conversation.v2.mention.MentionViewModel
import org.thoughtcrime.securesms.conversation.v2.menus.ConversationActionModeCallback
import org.thoughtcrime.securesms.conversation.v2.menus.ConversationActionModeCallbackDelegate
import org.thoughtcrime.securesms.conversation.v2.messages.ControlMessageView
import org.thoughtcrime.securesms.conversation.v2.messages.VisibleMessageView
import org.thoughtcrime.securesms.conversation.v2.messages.VisibleMessageViewDelegate
import org.thoughtcrime.securesms.conversation.v2.search.SearchBottomBar
import org.thoughtcrime.securesms.conversation.v2.search.SearchViewModel
import org.thoughtcrime.securesms.conversation.v2.utilities.AttachmentManager
import org.thoughtcrime.securesms.conversation.v2.utilities.MentionUtilities
import org.thoughtcrime.securesms.conversation.v2.utilities.ResendMessageUtilities
import org.thoughtcrime.securesms.conversation.v3.ConversationActivityV3
import org.thoughtcrime.securesms.conversation.v3.ConversationV3Destination
import org.thoughtcrime.securesms.conversation.v3.settings.ConversationSettingsActivity
import org.thoughtcrime.securesms.conversation.v3.settings.GroupActivatedProCTA
import org.thoughtcrime.securesms.conversation.v3.settings.notification.NotificationSettingsActivity
import org.thoughtcrime.securesms.crypto.MnemonicUtilities
import org.thoughtcrime.securesms.database.GroupDatabase
import org.thoughtcrime.securesms.database.LokiMessageDatabase
import org.thoughtcrime.securesms.database.MmsDatabase
import org.thoughtcrime.securesms.database.MmsSmsDatabase
import org.thoughtcrime.securesms.database.ReactionDatabase
import org.thoughtcrime.securesms.database.SmsDatabase
import org.thoughtcrime.securesms.database.ThreadDatabase
import org.thoughtcrime.securesms.database.model.GroupThreadStatus
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.database.model.ReactionRecord
import org.thoughtcrime.securesms.dependencies.ConfigFactory
import org.thoughtcrime.securesms.dependencies.ManagerScope
import org.thoughtcrime.securesms.giph.ui.GiphyActivity
import org.thoughtcrime.securesms.groups.GroupMembersActivity
import org.thoughtcrime.securesms.groups.OpenGroupManager
import org.thoughtcrime.securesms.home.HomeActivity
import org.thoughtcrime.securesms.home.search.searchName
import org.thoughtcrime.securesms.linkpreview.LinkPreviewRepository
import org.thoughtcrime.securesms.linkpreview.LinkPreviewUtil
import org.thoughtcrime.securesms.linkpreview.LinkPreviewViewModel
import org.thoughtcrime.securesms.linkpreview.LinkPreviewViewModel.LinkPreviewState
import org.thoughtcrime.securesms.mediasend.Media
import org.thoughtcrime.securesms.mediasend.MediaSendActivity
import org.thoughtcrime.securesms.mms.AudioSlide
import org.thoughtcrime.securesms.mms.GifSlide
import org.thoughtcrime.securesms.mms.ImageSlide
import org.thoughtcrime.securesms.mms.MediaConstraints
import org.thoughtcrime.securesms.mms.MmsException
import org.thoughtcrime.securesms.mms.SlideDeck
import org.thoughtcrime.securesms.mms.VideoSlide
import org.thoughtcrime.securesms.permissions.Permissions
import org.thoughtcrime.securesms.onboarding.OnBoardingPreferences.countSentMessageForRecoveryBanner
import org.thoughtcrime.securesms.preferences.PreferenceStorage
import org.thoughtcrime.securesms.preferences.PrivacySettingsActivity
import org.thoughtcrime.securesms.pro.ProStatusManager
import org.thoughtcrime.securesms.reactions.ReactionsDialogFragment
import org.thoughtcrime.securesms.reactions.any.ReactWithAnyEmojiDialogFragment
import org.thoughtcrime.securesms.showSessionDialog
import org.thoughtcrime.securesms.sskenvironment.TypingStatusRepository
import org.thoughtcrime.securesms.ui.LatchedAnimatedVisibility
import org.thoughtcrime.securesms.ui.components.AudioMiniPlayer
import org.thoughtcrime.securesms.ui.components.ConversationAppBar
import org.thoughtcrime.securesms.ui.setThemedContent
import org.thoughtcrime.securesms.util.ActivityDispatcher
import org.thoughtcrime.securesms.util.DateUtils
import org.thoughtcrime.securesms.util.FilenameUtils
import org.thoughtcrime.securesms.util.MediaUtil
import org.thoughtcrime.securesms.util.PaddedImageSpan
import org.thoughtcrime.securesms.util.SaveAttachmentTask
import org.thoughtcrime.securesms.util.adapter.runWhenLaidOut
import org.thoughtcrime.securesms.util.fadeIn
import org.thoughtcrime.securesms.util.fadeOut
import org.thoughtcrime.securesms.util.isFullyScrolled
import org.thoughtcrime.securesms.util.isNearBottom
import org.thoughtcrime.securesms.util.push
import org.thoughtcrime.securesms.util.toPx
import org.thoughtcrime.securesms.webrtc.WebRtcCallActivity
import org.thoughtcrime.securesms.webrtc.WebRtcCallActivity.Companion.ACTION_START_CALL
import org.thoughtcrime.securesms.webrtc.WebRtcCallBridge.Companion.EXTRA_RECIPIENT_ADDRESS
import java.io.File
import java.util.LinkedList
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.minutes

private const val TAG = "ConversationActivityV2"
private const val TAG_REACTION_FRAGMENT = "ReactionsDialog"

// Some things that seemingly belong to the input bar (e.g. the voice message recording UI) are actually
// part of the conversation activity layout. This is just because it makes the layout a lot simpler. The
// price we pay is a bit of back and forth between the input bar and the conversation activity.
@AndroidEntryPoint
class ConversationActivityV2 : ScreenLockActionBarActivity(), InputBarDelegate,
    InputBarRecordingViewDelegate, AttachmentManager.AttachmentListener, ActivityDispatcher,
    ConversationActionModeCallbackDelegate, VisibleMessageViewDelegate,
    SearchBottomBar.EventListener, LoaderManager.LoaderCallbacks<ConversationLoader.Data>,
    OnReactionSelectedListener, ReactWithAnyEmojiDialogFragment.Callback, ReactionsDialogFragment.Callback {

    private lateinit var binding: ActivityConversationV2Binding

    @Inject lateinit var textSecurePreferences: TextSecurePreferences
    @Inject lateinit var threadDb: ThreadDatabase
    @Inject lateinit var mmsSmsDb: MmsSmsDatabase
    @Inject lateinit var groupDb: GroupDatabase
    @Inject lateinit var smsDb: SmsDatabase
    @Inject lateinit var mmsDb: MmsDatabase
    @Inject lateinit var lokiMessageDb: LokiMessageDatabase
    @Inject lateinit var storage: StorageProtocol
    @Inject lateinit var reactionDb: ReactionDatabase
    @Inject lateinit var dateUtils: DateUtils
    @Inject lateinit var configFactory: ConfigFactory
    @Inject lateinit var groupManagerV2: GroupManagerV2
    @Inject lateinit var typingStatusRepository: TypingStatusRepository
    @Inject lateinit var typingStatusSender: TypingStatusSender
    @Inject lateinit var openGroupManager: OpenGroupManager
    @Inject lateinit var clock: SnodeClock
    @Inject lateinit var messageSender: MessageSender
    @Inject lateinit var resendMessageUtilities: ResendMessageUtilities

    @Inject lateinit var proStatusManager: ProStatusManager
    @Inject lateinit var snodeClock: SnodeClock
    @Inject lateinit var audioPlaybackManager: AudioPlaybackManager
    @Inject lateinit var prefStorage: PreferenceStorage
    @Inject @ManagerScope
    lateinit var scope: CoroutineScope

    @Inject
    lateinit var conversationLoaderFactory: ConversationLoader.Factory

    @Inject
    lateinit var communityApiExecutor: CommunityApiExecutor

    @Inject
    lateinit var addReactionApiFactory: AddReactionApi.Factory

    @Inject
    lateinit var deleteReactionApiFactory: DeleteReactionApi.Factory

    @Inject
    lateinit var recentEmojiPageModel: RecentEmojiPageModel

    override val applyDefaultWindowInsets: Boolean
        get() = false

    override val applyAutoScrimForNavigationBar: Boolean
        get() = false

    private val screenWidth = Resources.getSystem().displayMetrics.widthPixels
    private val linkPreviewViewModel: LinkPreviewViewModel by lazy {
        ViewModelProvider(this, LinkPreviewViewModel.Factory(LinkPreviewRepository()))
            .get(LinkPreviewViewModel::class.java)
    }

    private val address: Address.Conversable by lazy {
        val fromExtras =
            IntentCompat.getParcelableExtra(intent, ADDRESS, Address.Conversable::class.java)
        if (fromExtras != null) {
            return@lazy fromExtras
        }

        // Fallback: parse from URI
        val serialized = intent.data?.getQueryParameter(ADDRESS)
        if (!serialized.isNullOrEmpty()) {
            val parsed = fromSerialized(serialized)
            if (parsed is Address.Conversable) {
                return@lazy parsed
            }
        }

        throw IllegalArgumentException("Address must be provided in the intent extras or URI")
    }

    private val viewModel: ConversationViewModel by viewModels(extrasProducer = {
        defaultViewModelCreationExtras.withCreationCallback<ConversationViewModel.Factory> {
            it.create(address = address)
        }
    })

    private var actionMode: ActionMode? = null
    private var unreadCount = Int.MAX_VALUE
    // Attachments
    private var voiceMessageStartTimestamp: Long = 0L
    private var audioRecorderHandle: AudioRecorderHandle? = null
    private val stopAudioHandler = Handler(Looper.getMainLooper())
    private val stopVoiceMessageRecordingTask = Runnable { sendVoiceMessage() }
    private val attachmentManager by lazy { AttachmentManager(this, this) }
    private var isLockViewExpanded = false
    private var isShowingAttachmentOptions = false
    // Mentions
    private val mentionViewModel: MentionViewModel by viewModels(extrasProducer = {
        defaultViewModelCreationExtras.withCreationCallback<MentionViewModel.Factory> {
            it.create(address)
        }
    })

    private val mentionCandidateAdapter = MentionCandidateAdapter {
        mentionViewModel.onCandidateSelected(it.member.publicKey)

        // make sure to reverify text length here as the onTextChanged happens before this step
        viewModel.onTextChanged(mentionViewModel.deconstructMessageMentions())
    }
    // Search
    val searchViewModel: SearchViewModel by viewModels()

    // The channel where we buffer the last seen data to be saved in the db
    // The data can be:
    // 1. A `MessageId`, which indicates what message we should mark the last seen until (inclusive of reactions)
    // 2. A `Long` (timestamp), which indicates we should mark all messages until that timestamp as seen
    private val bufferedLastSeenChannel = Channel<Any>(capacity = 10, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private var emojiPickerVisible = false

    // Queue of timestamps used to rate-limit emoji reactions
    private val emojiRateLimiterQueue = LinkedList<Long>()

    // Constants used to enforce the given maximum emoji reactions allowed per minute (emoji reactions
    // that occur above this limit will result in a "Slow down" toast rather than adding the reaction).
    private val EMOJI_REACTIONS_ALLOWED_PER_MINUTE = 20
    private val ONE_MINUTE_IN_MILLISECONDS = 1.minutes.inWholeMilliseconds

    private var conversationLoadAnimationJob: Job? = null


    private val layoutManager: LinearLayoutManager?
        get() { return binding.conversationRecyclerView.layoutManager as LinearLayoutManager? }

    private val seed by lazy {
        val seedHex = loginStateRepository.peekLoginState()?.seeded?.seed?.data?.toHexString()

        if (seedHex.isNullOrBlank()) {
            return@lazy ""
        }

        val appContext = applicationContext
        val loadFileContents: (String) -> String = { fileName ->
            MnemonicUtilities.loadFileContents(appContext, fileName)
        }
        MnemonicCodec(loadFileContents).encode(seedHex, MnemonicCodec.Language.Configuration.english)
    }

    private val lastCursorLoaded = MutableSharedFlow<Long>(extraBufferCapacity = 1)

    private val adapter by lazy {
        val adapter = ConversationAdapter(
            this,
            storage.getLastSeen(viewModel.address),
            false,
            onItemPress = { message, position, view, event ->
                handlePress(message, position, view, event)
            },
            onItemSwipeToReply = { message, _ ->
                handleSwipeToReply(message)
            },
            onItemLongPress = { message, position, view ->
                // long pressing message for blocked users should show unblock dialog
                if (viewModel.recipient.blocked) unblock()
                else {
                    if (!viewModel.isMessageRequestThread) {
                        if (isKeyboardVisible) {
                            showConversationReactionAfterKeyboardHides(message, view)
                        } else {
                            showConversationReaction(message, view)
                        }
                    } else {
                        selectMessage(message)
                    }
                }
            },
            onDeselect = { message ->
                actionMode?.let {
                    onDeselect(message, it)
                }
            },
            downloadPendingAttachment = viewModel::downloadPendingAttachment,
            retryFailedAttachments = viewModel::retryFailedAttachments,
            confirmCommunityJoin = viewModel::confirmCommunityJoin,
            confirmAttachmentDownload = viewModel::confirmAttachmentDownload,
            glide = glide,
            threadRecipientProvider = viewModel::recipient,
            messageDB = mmsSmsDb,
        )
        adapter.visibleMessageViewDelegate = this
        adapter
    }

    private val glide by lazy { Glide.with(this) }
    private val lockViewHitMargin by lazy { toPx(40, resources) }

    private val gifButton      by lazy { InputBarButton(this, R.drawable.ic_gif,    hasOpaqueBackground = true) }
    private val documentButton by lazy { InputBarButton(this, R.drawable.ic_file,   hasOpaqueBackground = true) }
    private val libraryButton  by lazy { InputBarButton(this, R.drawable.ic_images, hasOpaqueBackground = true) }
    private val cameraButton   by lazy { InputBarButton(this, R.drawable.ic_camera, hasOpaqueBackground = true) }

    private var messageToScrollTo: MessageToScrollTo? = null
    data class MessageToScrollTo(
        val id: MessageId,
        val smoothScroll: Boolean
    )

    private val firstLoad = AtomicBoolean(true)

    // The loader outlives a configuration change, but only restartLoader/initLoader bind it to
    // this instance's callbacks, so each instance must restart it once before coalescing.
    private var conversationLoaderBound = false

    private var isKeyboardVisible = false
    private var showReactionWhenKeyboardHidden: (() -> Unit)? = null

    private var pendingRecyclerViewScrollState: Parcelable? = null
    private var hasRestoredRecyclerViewScrollState: Boolean = false

    private lateinit var reactionDelegate: ConversationReactionDelegate
    private val reactWithAnyEmojiStartPage = -1

    private val voiceNoteTooShortToast: Toast by lazy {
        Toast.makeText(
            applicationContext,
            applicationContext.getString(R.string.messageVoiceErrorShort),
            Toast.LENGTH_SHORT
        ).apply {
            // On Android API 30 and above we can use callbacks to control our toast visible flag.
            // Note: We have to do this hoop-jumping to prevent the possibility of a window layout
            // crash when attempting to show a toast that is already visible should the user spam
            // the microphone button, and because `someToast.view?.isShown` is deprecated.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                addCallback(object : Toast.Callback() {
                    override fun onToastShown()  { isVoiceToastShowing = true  }
                    override fun onToastHidden() { isVoiceToastShowing = false }
                })
            }
        }
    }

    private var isVoiceToastShowing = false

    // launcher that handles getting results back from the settings page
    private val settingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK &&
            res.data?.getBooleanExtra(SHOW_SEARCH, false) == true) {
            onSearchOpened()
        }
    }

    // Only show a toast related to voice messages if the toast is not already showing (used if to
    // rate limit & prevent toast queueing when the user spams the microphone button).
    private fun showVoiceMessageToastIfNotAlreadyVisible() {
        if (!isVoiceToastShowing) {
            voiceNoteTooShortToast.show()

            // Use a delayed callback to reset the toast visible flag after Toast.LENGTH_SHORT duration (~2000ms) ONLY on
            // Android APIs < 30 which lack the onToastShown & onToastHidden callbacks.
            // Note: While Toast.LENGTH_SHORT is roughly 2000ms, it is subject to change with varying Android versions or
            // even between devices - we have no control over this.
            // TODO: Remove the lines below and just use the callbacks when our minimum API is >= 30.
            isVoiceToastShowing = true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                Handler(Looper.getMainLooper()).postDelayed( { isVoiceToastShowing = false }, 2000)
            }
        }
    }

    private val isScrolledToBottom: Boolean
        get() = with(binding.conversationRecyclerView){
            !canScrollVertically(1) || isNearBottom
        }

    // When the user clicks on the original message in a reply then we scroll to and highlight that original
    // message. To do this we keep track of the replied-to message's location in the recycler view.
    private var pendingHighlightMessagePosition: Int? = null

    private var currentTargetedScrollOffsetPx: Int = 0
    private val scrollingBreathingRoom by lazy { resources.getDimensionPixelSize(R.dimen.massive_spacing) }

    // The coroutine job that was used to submit a message approval response to the snode
    private var conversationApprovalJob: Job? = null

    // region Settings
    companion object {
        private const val KEYBOARD_HIDE_TIMEOUT_MS = 1000L

        // Extras
        const val ADDRESS = "address"
        private const val SCROLL_MESSAGE_ID = "scroll_message_id"
        private const val CONVERSATION_SCROLL_STATE = "conversation_scroll_state"

        const val SHOW_SEARCH = "show_search"

        // Request codes
        const val PICK_DOCUMENT = 2
        const val TAKE_PHOTO = 7
        const val PICK_GIF = 10
        const val PICK_FROM_LIBRARY = 12

        // Shared by every conversation screen, since a reaction can outlive the one it came from
        private val reactionDispatcher = Dispatchers.IO.limitedParallelism(1)

        @JvmOverloads
        fun createIntent(
            context: Context,
            address: Address.Conversable,
            // If provided, this will scroll to the message with the given message id
            scrollToMessage: MessageId? = null
        ): Intent {
            require(!address.isBlinded) {
                "Cannot create a conversation for a blinded address. Use a \"Community inbox\" address instead."
            }

            return Intent(context, ConversationActivityV2::class.java).apply {
                putExtra(ADDRESS, address)
                scrollToMessage?.let {
                    putExtra(SCROLL_MESSAGE_ID, it)
                }
            }
        }
    }
    // endregion

    fun handleLink(url: String) = viewModel.onCommand(HandleLink(url))

    // region Lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        applyCommonPropertiesForCompose()
        super.onCreate(savedInstanceState)
    }

    override fun onCreate(savedInstanceState: Bundle?, isReady: Boolean) {
        super.onCreate(savedInstanceState, isReady)

        pendingRecyclerViewScrollState = savedInstanceState?.getParcelable(CONVERSATION_SCROLL_STATE)
        hasRestoredRecyclerViewScrollState = false

        // Check if address is null before proceeding with initialization
        if (
            IntentCompat.getParcelableExtra(
                intent,
                ADDRESS,
                Address.Conversable::class.java
            ) == null &&
            intent.data?.getQueryParameter(ADDRESS).isNullOrEmpty()
        ) {
            Log.w(TAG, "ConversationActivityV2 launched without ADDRESS extra - Returning home")
            val intent = Intent(this, HomeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            finish()
            return
        }

        binding = ActivityConversationV2Binding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWindowInsets()

        startConversationLoaderWithDelay()

        // set the compose dialog content
        binding.dialogOpenUrl.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setThemedContent {
                val dialogsState by viewModel.dialogsState.collectAsState()
                val inputBarDialogState by viewModel.inputBarStateDialogsState.collectAsState()
                ConversationV2Dialogs(
                    dialogsState = dialogsState,
                    inputBarDialogsState = inputBarDialogState,
                    sendCommand = viewModel::onCommand,
                    sendInputBarCommand = viewModel::onInputBarCommand,
                    onPostUserProfileModalAction = {
                        // this function is to perform logic once an action
                        // has been taken in the UPM, like messaging a user
                        // in this case we want to make sure the reaction dialog is dismissed
                        dismissReactionsDialog()
                    }
                )
            }
        }

        // setup the compose content for the mini player
        binding.miniPlayer.apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setThemedContent {
                val playbackState by viewModel.audioPlaybackState.collectAsStateWithLifecycle()
                val active = playbackState as? AudioPlaybackState.Active

                // We need to calculate the player's height to make up for it with padding
                // in the conversation's content (so that nothing is hidden behind the player)
                var miniPlayerHeightPx by remember { mutableIntStateOf(0) }
                val baseTopPaddingPx = remember { binding.conversationRecyclerView.paddingTop }

                LaunchedEffect(active != null, miniPlayerHeightPx) {
                    val inset = if (active != null) miniPlayerHeightPx else 0
                    val recycler = binding.conversationRecyclerView
                    recycler.updatePadding(top = baseTopPaddingPx + inset)
                }

                LatchedAnimatedVisibility(
                    value = active,
                    enter = slideInVertically { -it },
                    exit = slideOutVertically(
                        targetOffsetY = { -it },
                        animationSpec = tween(durationMillis = 100, easing = FastOutLinearInEasing)
                    ),
                    animateEnterOnFirstAttach = false
                ) { audio ->
                    AudioMiniPlayer(
                        modifier = Modifier.onSizeChanged { miniPlayerHeightPx = it.height },
                        audio = audio,
                        onPlayerTap = {
                            // if we are in the conversation where the audio is from, scroll to it
                            if(viewModel.address == audio.playable.thread) {
                                gotoMessageById(audio.playable.messageId, smoothScroll = true, highlight = true)
                            } else {
                                // otherwise we go to the right conversation first
                                val intent = ConversationActivityV2.createIntent(
                                    this@ConversationActivityV2,
                                    address = audio.playable.thread,
                                    scrollToMessage = audio.playable.messageId
                                )

                                startActivity(intent)
                                finish()
                            }
                        },
                        onPlayPause = viewModel::togglePlayPause,
                        onPlaybackSpeedToggle = viewModel::cyclePlaybackSpeed,
                        onClose = viewModel::stopAudio
                    )
                }
            }
        }

        // messageIdToScroll
        IntentCompat.getParcelableExtra(intent, SCROLL_MESSAGE_ID, MessageId::class.java)?.let{
            messageToScrollTo = MessageToScrollTo(
                id = it,
                smoothScroll = false
            )
        }

        setUpToolBar()
        setUpInputBar()
        setUpLinkPreviewObserver()
        restoreDraftIfNeeded()
        setUpUiStateObserver()

        binding.scrollToBottomButton.setOnClickListener {
            gotoConversationEnd()
        }

        // in case a phone call is in progress, this banner is visible and should bring the user back to the call
        binding.conversationHeader.callInProgress.setOnClickListener {
            startActivity(WebRtcCallActivity.getCallActivityIntent(this))
        }

        setUpExpiredGroupBanner()
        binding.searchBottomBar.setEventListener(this)
        setUpMessageRequests()

        setUpRecyclerView()
        setUpTypingObserver()
        setUpSearchResultObserver()
        setUpLegacyGroupUI()

        val reactionOverlayStub: Stub<ConversationReactionOverlay> =
            ViewUtil.findStubById(this, R.id.conversation_reaction_scrubber_stub)
        reactionDelegate = ConversationReactionDelegate(reactionOverlayStub)
        reactionDelegate.setOnReactionSelectedListener(this)
        lifecycleScope.launch {
            @Suppress("OPT_IN_USAGE")
            bufferedLastSeenChannel.receiveAsFlow()
                .flowWithLifecycle(lifecycle, Lifecycle.State.RESUMED)
                .distinctUntilChanged()
                .debounce(500L)
                .collectLatest {
                    withContext(Dispatchers.Default) {
                        try {
                            when (it) {
                                is Long -> {
                                    storage.updateConversationLastSeenIfNeeded(
                                        viewModel.address,
                                        it
                                    )
                                }

                                is MessageId -> {
                                    storage.markConversationAsReadUpToMessage(it)
                                }

                                else -> error("Unsupported type sent to bufferedLastSeenChannel: $it")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error handling last seen", e)
                        }
                    }
                }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.conversationReloadNotification
                    .collect {
                        if (!firstLoad.get()) {
                            restartConversationLoader()
                        }
                    }
            }
        }

        setupMentionView()
        setupUiEventsObserver()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        // Make sure we scroll on new intent
        // This is used, for example, in the case of an audio notification tap
        val messageId = IntentCompat.getParcelableExtra(intent, SCROLL_MESSAGE_ID, MessageId::class.java)
        if (messageId != null) {
            gotoMessageById(messageId, smoothScroll = false, highlight = true)
        }
    }

    private fun restartConversationLoader() {
        val loaderManager = LoaderManager.getInstance(this)
        val loader = loaderManager.getLoader<ConversationLoader.Data>(0) as? ConversationLoader

        // restartLoader abandons the running load rather than stopping it, and its query keeps a
        // database connection until the cursor is filled. Reloads arrive faster than a large
        // conversation loads, so restarting on each one piles loads up and starves the pool.
        // A content change on the same loader runs one load at a time and coalesces the rest.
        if (conversationLoaderBound && loader != null && loader.threadID == viewModel.threadId) {
            loader.onContentChanged()
        } else {
            loaderManager.restartLoader(0, null, this)
            conversationLoaderBound = true
        }
    }

    private fun startConversationLoaderWithDelay() {
        conversationLoadAnimationJob = lifecycleScope.launch {
            delay(700)
            binding.conversationLoader.isVisible = true
        }
    }

    private fun stopConversationLoader() {
        // Cancel the delayed load animation
        conversationLoadAnimationJob?.cancel()
        conversationLoadAnimationJob = null

        binding.conversationLoader.isVisible = false
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val navInsets = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val imeInsets = windowInsets.getInsets(WindowInsetsCompat.Type.ime())

            val systemBarsInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())

            val keyboardVisible = imeInsets.bottom > 0

            if (keyboardVisible != isKeyboardVisible) {
                isKeyboardVisible = keyboardVisible
                if (!keyboardVisible) {
                    showReactionWhenKeyboardHidden?.let { show ->
                        showReactionWhenKeyboardHidden = null
                        // Posted so the overlay isn't shown from inside this layout pass, where it
                        // would place itself before it has been laid out.
                        binding.conversationRecyclerView.doOnNextLayout { it.post(show) }
                    }
                }
                if (keyboardVisible) {
                    // when showing the keyboard, we should auto scroll the conversation recyclerview
                    // if we are near the bottom (within 50dp of bottom)
                    if (binding.conversationRecyclerView.isNearBottom) {
                        gotoConversationEnd()
                    }
                }
            }

            binding.bottomSpacer.updateLayoutParams<LayoutParams> {
                height = if (keyboardVisible) imeInsets.bottom else navInsets.bottom
            }

            binding.contentContainer.updatePadding(
                left = systemBarsInsets.left,
                right = systemBarsInsets.right
            )

            windowInsets
        }
    }

    private fun setupUiEventsObserver() {
        lifecycleScope.launch {
            viewModel.uiEvents.collect { event ->
                when (event) {
                    is ConversationUiEvent.NavigateToConversation -> {
                        startActivity(
                            createIntent(this@ConversationActivityV2, event.address)
                                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        )
                    }

                    is ConversationUiEvent.ShowDisappearingMessages -> {
                        val intent = ConversationSettingsActivity.createIntent(
                            context = this@ConversationActivityV2,
                            address = event.address,
                            startDestination = ConversationV3Destination.RouteDisappearingMessages(event.address)
                        )
                        startActivity(intent)
                    }

                    is ConversationUiEvent.ShowGroupMembers -> {
                        val intent = GroupMembersActivity.createIntent(this@ConversationActivityV2, event.groupAddress)
                        startActivity(intent)
                    }

                    is ConversationUiEvent.ShowNotificationSettings -> {
                        val intent = Intent(this@ConversationActivityV2, NotificationSettingsActivity::class.java).apply {
                            putExtra(NotificationSettingsActivity.ARG_ADDRESS, event.address)
                        }
                        startActivity(intent)
                    }

                    is ConversationUiEvent.ShowUnblockConfirmation -> {
                        unblock()
                    }

                    is ConversationUiEvent.ShowConversationSettings -> {
                        val intent = ConversationSettingsActivity.createIntent(
                            context = this@ConversationActivityV2,
                            address = event.threadAddress
                        )
                        startActivity(intent)
                    }
                }
            }
        }
    }

    private fun setupMentionView() {
        binding.conversationMentionCandidates.apply {
            adapter = mentionCandidateAdapter
            itemAnimator = null
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                mentionViewModel.autoCompleteState
                    .collectLatest { state ->
                        mentionCandidateAdapter.candidates =
                            (state as? MentionViewModel.AutoCompleteState.Result)?.members.orEmpty()
                    }
            }
        }

        binding.inputBar.setInputBarEditableFactory(mentionViewModel.editableFactory)
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onPause() {
        super.onPause()
    }

    override fun getSystemService(name: String): Any? {
        return if (name == ActivityDispatcher.SERVICE) { this } else { super.getSystemService(name) }
    }

    override fun dispatchIntent(body: (Context) -> Intent?) {
        body(this)?.let { push(it, false) }
    }

    override fun showDialog(dialogFragment: DialogFragment, tag: String?) {
        dialogFragment.show(supportFragmentManager, tag)
    }

    override fun onCreateLoader(id: Int, bundle: Bundle?): Loader<ConversationLoader.Data> {
        return conversationLoaderFactory.create(
            threadID = viewModel.threadId,
            threadAddress = viewModel.address,
            reverse = false,
        )
    }

    override fun onLoadFinished(loader: Loader<ConversationLoader.Data>, data: ConversationLoader.Data?) {
        val cursor = data?.messageCursor
        adapter.changeCursor(cursor)

        if (cursor != null) {
            val firstLoad = firstLoad.getAndSet(false)

            unreadCount = data.threadUnreadCount
            updateUnreadCountIndicator()

            // If we have a saved RecyclerView scroll state (after rotation), restore it and skip first-load autoscroll.
            if (!hasRestoredRecyclerViewScrollState && pendingRecyclerViewScrollState != null) {
                val lm = binding.conversationRecyclerView.layoutManager
                binding.conversationRecyclerView.runWhenLaidOut {
                    lm?.onRestoreInstanceState(pendingRecyclerViewScrollState)
                    hasRestoredRecyclerViewScrollState = true
                    pendingRecyclerViewScrollState = null
                }
            }

            if (messageToScrollTo != null) {
                if(gotoMessageById(messageToScrollTo!!.id, smoothScroll = messageToScrollTo!!.smoothScroll, highlight = firstLoad)){
                    messageToScrollTo = null
                }
            } else {
                val shouldAutoScrollOnFirstLoad = firstLoad &&
                    pendingRecyclerViewScrollState == null &&
                    !hasRestoredRecyclerViewScrollState

                if (shouldAutoScrollOnFirstLoad) {
                    scrollToFirstUnreadMessageOrBottom()
                } else {
                    // If there are new data updated, we'll try to stay scrolled at the bottom (if we were at the bottom).
                    // scrolled to bottom has a leniency of 50dp, so if we are within the 50dp but not fully at the bottom, scroll down
                    if (binding.conversationRecyclerView.isNearBottom &&
                        !binding.conversationRecyclerView.isFullyScrolled) {
                        gotoConversationEnd()
                    }
                }

                handleRecyclerViewScrolled()
            }
        }

        lastCursorLoaded.tryEmit(SystemClock.elapsedRealtime());

        stopConversationLoader()

        viewModel.recipient.let {
            setUpOutdatedClientBanner()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        // Persist the current scroll position so rotations (e.g., portrait <-> landscape) don't jump to bottom.
        val lm = binding.conversationRecyclerView.layoutManager
        val state = lm?.onSaveInstanceState()
        if (state != null) {
            outState.putParcelable(CONVERSATION_SCROLL_STATE, state)
        }
    }

    override fun onLoaderReset(cursor: Loader<ConversationLoader.Data>) = adapter.changeCursor(null)

    // called from onCreate
    private fun setUpRecyclerView() {
        binding.conversationRecyclerView.adapter = adapter
        val layoutManager = LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
        binding.conversationRecyclerView.layoutManager = layoutManager
        // Workaround for the fact that CursorRecyclerViewAdapter doesn't auto-update automatically (even though it says it will)
        restartConversationLoader()
        binding.conversationRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                handleRecyclerViewScrolled()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                // If we were scrolling towards a specific message to highlight when scrolling stops then do so
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    pendingHighlightMessagePosition?.let { position ->
                        recyclerView.findViewHolderForLayoutPosition(position)?.let { viewHolder ->
                            (viewHolder.itemView as? VisibleMessageView)?.playHighlight()
                                ?: Log.w(TAG, "View at position $position is not a VisibleMessageView - cannot highlight.")
                        } ?: Log.w(TAG, "ViewHolder at position $position is null - cannot highlight.")
                        pendingHighlightMessagePosition = null
                    }
                }
            }
        })

        lifecycleScope.launch {
            viewModel.isAdmin.collect{
                adapter.isAdmin = it
            }
        }

        lifecycleScope.launch {
            viewModel
                .lastSeenMessageId
                .collectLatest { adapter.lastSentMessageId = it }
        }
    }

    // called from onCreate
    private fun setUpToolBar() {
        binding.conversationAppBar.setThemedContent {
            val data by viewModel.appBarData.collectAsState()
            val query by searchViewModel.searchQuery.collectAsState()
            val recipient by viewModel.recipientFlow.collectAsState()
            var showGroupActivated by remember { mutableStateOf(false) }

            ConversationAppBar(
                data = data,
                onBackPressed = ::finish,
                onCallPressed = ::callRecipient,
                searchQuery = query ?: "",
                onSearchQueryChanged = ::onSearchQueryUpdated,
                onSearchQueryClear = {  onSearchQueryUpdated("") },
                onSearchCanceled = ::onSearchClosed,
                switchConvoVersion = {
                    startActivity(ConversationActivityV3.createIntent(this, address = IntentCompat.getParcelableExtra(intent,
                        ADDRESS, Address.Conversable::class.java)!!))
                    finish()
                },
                onAvatarPressed = {
                    val intent = ConversationSettingsActivity.createIntent(this, address)
                    settingsLauncher.launch(intent)
                },
                // Only a group's badge has an action of its own: the Group Activated modal that the
                // group's settings also show. Any other badge stays part of the title, which opens
                // the conversation settings.
                onProBadgePressed = if (recipient.isGroupV2Recipient) {
                    { showGroupActivated = true }
                } else {
                    null
                },
            )

            if (showGroupActivated) {
                GroupActivatedProCTA(onDismissRequest = { showGroupActivated = false })
            }
        }
    }

    // called from onCreate
    private fun setUpInputBar() {
        binding.inputBar.delegate = this
        binding.inputBarRecordingView.delegate = this
        // GIF button
        binding.gifButtonContainer.addView(gifButton, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        gifButton.onUp = { showGIFPicker() }
        // Document button
        binding.documentButtonContainer.addView(documentButton, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        documentButton.onUp = { showDocumentPicker() }
        // Library button
        binding.libraryButtonContainer.addView(libraryButton, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        libraryButton.onUp = { pickFromLibrary() }
        // Camera button
        binding.cameraButtonContainer.addView(cameraButton, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        cameraButton.onUp = { showCamera() }
    }

    // called from onCreate
    private fun restoreDraftIfNeeded() {
        // Handle Multiple Streams (ACTION_SEND_MULTIPLE)
        if (intent.action == Intent.ACTION_SEND_MULTIPLE && intent.hasExtra(Intent.EXTRA_STREAM)) {
            val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            if (!uris.isNullOrEmpty()) {
                val mediaList = uris.mapNotNull { uri ->
                    val mime = MediaUtil.getMimeType(this, uri)
                    if (mime != null) {
                        val filename = FilenameUtils.getFilenameFromUri(this, uri)
                        Media(uri, filename, mime, 0, 0, 0, 0, null, null)
                    } else null
                }

                if (mediaList.isNotEmpty()) {
                    startActivityForResult(MediaSendActivity.buildEditorIntent(
                        this,
                        mediaList,
                        viewModel.recipient.address,
                        getMessageBody()
                    ), PICK_FROM_LIBRARY)
                    return
                }
            }
        }

        val mediaURI = intent.data
        val mediaType = AttachmentManager.MediaType.from(intent.type)
        val mimeType =  MediaUtil.getMimeType(this, mediaURI)

        if (mediaURI != null && mediaType != null) {
            val filename = FilenameUtils.getFilenameFromUri(this, mediaURI)

            if (mimeType != null &&
                (AttachmentManager.MediaType.IMAGE == mediaType ||
                        AttachmentManager.MediaType.GIF    == mediaType ||
                        AttachmentManager.MediaType.VIDEO  == mediaType)
            ) {
                val media = Media(mediaURI, filename, mimeType, 0, 0, 0, 0, null, null)
                startActivityForResult(MediaSendActivity.buildEditorIntent(
                    this,
                    listOf( media ),
                    viewModel.recipient.address,
                    getMessageBody()
                ), PICK_FROM_LIBRARY)
                return
            } else {
                prepMediaForSending(mediaURI, mediaType).addListener(object : ListenableFuture.Listener<Boolean> {

                    // Nothing to do on success: prepMediaForSending stages the attachment in the input
                    // bar, and the send is the user's to make once they can see what they shared.
                    override fun onSuccess(result: Boolean?) {}

                    override fun onFailure(e: ExecutionException?) {
                        Toast.makeText(this@ConversationActivityV2, R.string.attachmentsErrorLoad, Toast.LENGTH_LONG).show()
                    }
                })
                return
            }
        } else if (intent.hasExtra(Intent.EXTRA_TEXT)) {
            val dataTextExtra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: ""
            binding.inputBar.text = dataTextExtra.toString()
        } else {
            viewModel.getDraft()?.let { text ->
                binding.inputBar.text = text
            }
        }
    }

    // called from onCreate
    private var typistsLiveData: LiveData<TypingStatusRepository.TypingState>? = null
    private fun setUpTypingObserver() {
        // Observe typists only when we have a real threadId,
        // and swap if it changes, example: message request was created then accepted
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.threadIdFlow
                    .collect { threadId ->
                        // Detach any previous observer
                        typistsLiveData?.removeObservers(this@ConversationActivityV2)
                        typistsLiveData = null

                        if (threadId == null) {
                            binding.typingIndicatorViewContainer.isVisible = false
                            return@collect
                        }

                        // Attach observer for the real threadId
                        typistsLiveData =
                            typingStatusRepository.getTypists(threadId).also { liveData ->
                                liveData.observe(this@ConversationActivityV2) { state ->
                                    val recipients = state?.typists ?: emptyList()

                                    val shouldShowTypingIndicator = recipients.isNotEmpty() &&
                                            isScrolledToBottom

                                    if (shouldShowTypingIndicator) {
                                        binding.typingIndicatorViewContainer.isVisible = true
                                        binding.typingIndicatorViewContainer.startAnimation()

                                        // Make sure we are actually at the end
                                        gotoConversationEnd(smoothScroll = false)
                                    } else {
                                        binding.typingIndicatorViewContainer.stopAnimation()
                                        binding.typingIndicatorViewContainer.isVisible = false
                                    }
                                }
                            }
                    }
            }
        }
        if (textSecurePreferences.isTypingIndicatorsEnabled()) {
            binding.inputBar.addTextChangedListener {
                if (it.isNotEmpty()) {
                    viewModel.threadId?.let { threadId ->
                        typingStatusSender.onTypingStarted(threadId)
                    }
                }
            }
        }
    }

    // called from onCreate
    private fun setUpExpiredGroupBanner() {
        lifecycleScope.launch {
            viewModel.showExpiredGroupBanner
                .collectLatest {
                    binding.conversationHeader.groupExpiredBanner.isVisible = it
                }
        }
    }

    private fun setUpOutdatedClientBanner() {
        val legacyRecipient = viewModel.legacyBannerRecipient(this)

        val shouldShowLegacy = legacyRecipient != null

        binding.conversationHeader.outdatedDisappearingBanner.isVisible = shouldShowLegacy
        if (shouldShowLegacy) {

            val txt = Phrase.from(this, R.string.disappearingMessagesLegacy)
                .put(NAME_KEY, legacyRecipient.displayName())
                .format()
            binding.conversationHeader.outdatedDisappearingBannerTextView.text = txt
        }
    }

    private fun setUpLegacyGroupUI() {
        lifecycleScope.launch {
            viewModel.legacyGroupBanner
                .collectLatest { banner ->
                    if (banner == null) {
                        binding.conversationHeader.outdatedGroupBanner.isVisible = false
                        binding.conversationHeader.outdatedGroupBanner.text = null
                    } else {
                        binding.conversationHeader.outdatedGroupBanner.isVisible = true
                        binding.conversationHeader.outdatedGroupBanner.text = SpannableStringBuilder(banner)
                            .apply {
                                // Append a space as a placeholder
                                append(" ")

                                // we need to add the inline icon
                                val drawable = ContextCompat.getDrawable(this@ConversationActivityV2, R.drawable.ic_square_arrow_up_right)!!
                                val imageSize = toPx(10, resources)
                                val imagePadding = toPx(4, resources)
                                drawable.setBounds(0, 0, imageSize, imageSize)
                                drawable.setTint(getColorFromAttr(R.attr.message_sent_text_color))

                                setSpan(
                                    PaddedImageSpan(drawable, ImageSpan.ALIGN_BASELINE,
                                        paddingStart = imagePadding,
                                        paddingTop = imagePadding
                                    ),
                                    length - 1,
                                    length,
                                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                                )
                            }

                        binding.conversationHeader.outdatedGroupBanner.setOnClickListener {
                            handleLink("https://getsession.org/groups")
                        }
                    }
                }
        }

        lifecycleScope.launch {
            viewModel.showRecreateGroupButton
                .collectLatest { show ->
                    binding.recreateGroupButtonContainer.isVisible = show
                }
        }

        binding.recreateGroupButton.setOnClickListener {
            viewModel.onCommand(ConversationViewModel.Commands.RecreateGroup)
        }
    }

    private fun setUpLinkPreviewObserver() {
        if (!textSecurePreferences.isLinkPreviewsEnabled()) {
            linkPreviewViewModel.onUserCancel(); return
        }
        linkPreviewViewModel.linkPreviewState.observe(this) { previewState: LinkPreviewState? ->
            if (previewState == null) return@observe
            when {
                previewState.isLoading -> {
                    binding.inputBar.draftLinkPreview()
                }
                previewState.linkPreview != null -> {
                    binding.inputBar.updateLinkPreviewDraft(glide, previewState.linkPreview)
                }
                else -> {
                    binding.inputBar.cancelLinkPreviewDraft()
                }
            }
        }
    }

    private fun setUpUiStateObserver() {
        // Observe toast messages
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiMessages
                    .mapNotNull { it.firstOrNull() }
                    .collect { msg ->
                        Toast.makeText(this@ConversationActivityV2, msg.message, Toast.LENGTH_LONG).show()
                        viewModel.messageShown(msg.id)
                    }
            }
        }

        // When we see "shouldExit", we finish the activity once for all.
        lifecycleScope.launch {
            // Wait for exit signal
            viewModel.shouldExit.first()

            if (!isFinishing) {
                Toast.makeText(
                    this@ConversationActivityV2,
                    getString(R.string.conversationsDeleted),
                    Toast.LENGTH_LONG
                ).show()

                finish()
            }
        }

        // React to input bar state changes
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.inputBarState.collectLatest(binding.inputBar::setState)
            }
        }

        // React to loader visibility changes
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.showLoader
                    .collectLatest { show ->
                        binding.loader.isVisible = show
                    }
            }
        }

        // React to placeholder related changes
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.recipientFlow,
                    viewModel.openGroupFlow,
                    viewModel.groupV2ThreadState,
                    lastCursorLoaded,
                ) { r, og, groupState, _ ->
                    Triple(r, og, groupState)
                } .collectLatest { (r, og, groupState) ->
                    updatePlaceholder(
                        recipient = r,
                        openGroup = og,
                        groupThreadStatus = groupState,
                        adapterItemCount = adapter.itemCount,
                    )
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.callBanner.collect { callBanner ->
                    when (callBanner) {
                        null -> binding.conversationHeader.callInProgress.fadeOut()
                        else -> {
                            binding.conversationHeader.callInProgress.text = callBanner
                            binding.conversationHeader.callInProgress.fadeIn()
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.showSendAfterApprovalText
                    .collectLatest {
                        binding.textSendAfterApproval.isVisible = it
                    }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                audioPlaybackManager.events.collectLatest { event ->
                    when (event){
                        is AudioPlaybackManager.AudioPlaybackEvent.Ended -> {
                            // safety to wait until player is back to idle before doing anything else
                            audioPlaybackManager.playbackState.first { it is AudioPlaybackState.Idle }
                            // now try to play the next message in the conversation, if it is a voice note
                            playVoiceMessageAtIndexIfPossible(event.playable.messageId)
                        }
                    }
                }
            }
        }

        // bottom search bar
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.searchOpened.collectLatest { isSearchOpen ->

                    if (isSearchOpen) {
                        binding.searchBottomBar.visibility = View.VISIBLE
                    } else {
                        binding.searchBottomBar.visibility = View.GONE

                        adapter.onSearchQueryUpdated(null)
                        invalidateOptionsMenu()
                    }

                    binding.root.requestApplyInsets()
                }
            }
        }
    }

    private fun scrollToFirstUnreadMessageOrBottom() {
        // if there are no unread messages, go straight to the very bottom of the list
        if (unreadCount == 0) {
            binding.conversationRecyclerView.runWhenLaidOut {
                layoutManager?.scrollToPositionWithOffset(adapter.itemCount - 1, Int.MIN_VALUE)
            }
            return
        }

        val lastSeenTimestamp = storage.getLastSeen(viewModel.address)
        val lastSeenItemPosition = lastSeenTimestamp?.let(adapter::findLastSeenItemPosition) ?: return

        binding.conversationRecyclerView.runWhenLaidOut {
            layoutManager?.scrollToPositionWithOffset(
                lastSeenItemPosition,
                ((layoutManager?.height ?: 0) / 2)
            )
        }
    }

    override fun onDestroy() {
        if(::binding.isInitialized) {
            viewModel.saveDraft(binding.inputBar.text.trim())
            cancelVoiceMessage()
        }

        // Delete any files we might have locally cached when sharing (which we need to do
        // when passing through files when the app is locked).
        cleanupCachedFiles()

        super.onDestroy()
    }
    // endregion

    // region Animation & Updating

    private fun setUpMessageRequests() {
        binding.messageRequestBar.acceptMessageRequestButton.setOnClickListener {
            conversationApprovalJob = viewModel.acceptMessageRequest()
        }

        binding.messageRequestBar.messageRequestBlock.setOnClickListener {
            block()
        }

        binding.messageRequestBar.declineMessageRequestButton.setOnClickListener {
            fun doDecline() {
                viewModel.declineMessageRequest()
                finish()
            }

            showSessionDialog {
                title(R.string.delete)
                text(resources.getString(R.string.messageRequestsContactDelete))
                dangerButton(R.string.delete) { doDecline() }
                button(R.string.cancel)
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.messageRequestState
                    .collectLatest { state ->
                        binding.messageRequestBar.root.isVisible = state is MessageRequestUiState.Visible

                        if (state is MessageRequestUiState.Visible) {
                            binding.messageRequestBar.sendAcceptsTextView.setText(state.acceptButtonText)
                            binding.messageRequestBar.messageRequestBlock.isVisible = state.blockButtonText != null
                            binding.messageRequestBar.messageRequestBlock.text = state.blockButtonText
                        }
                    }
            }
        }
    }

    override fun inputBarEditTextContentChanged(newContent: CharSequence) {
        val inputBarText = binding.inputBar.text
        if (textSecurePreferences.isLinkPreviewsEnabled()) {
            linkPreviewViewModel.onTextChanged(this, inputBarText)
        }

        // use the normalised version of the text's body to get the characters amount with the
        // mentions as their account id
        viewModel.onTextChanged(mentionViewModel.deconstructMessageMentions())
    }

    override fun onInputBarEditTextPasted() {
        val inputBarText = binding.inputBar.text
        if ( !textSecurePreferences.isLinkPreviewsEnabled() && !textSecurePreferences.hasSeenLinkPreviewSuggestionDialog()
                && LinkPreviewUtil.findWhitelistedUrls(inputBarText).isNotEmpty()) {
            viewModel.showLinkDownloadDialog {
                textSecurePreferences.setLinkPreviewsEnabled(true)
                setUpLinkPreviewObserver()
                linkPreviewViewModel.onEnabled()
                linkPreviewViewModel.onTextChanged(this, inputBarText)
            }
            textSecurePreferences.setHasSeenLinkPreviewSuggestionDialog()
        }
    }

    override fun toggleAttachmentOptions() {
        val targetAlpha = if (isShowingAttachmentOptions) 0.0f else 1.0f
        val allButtonContainers = listOfNotNull(
            binding.cameraButtonContainer,
            binding.libraryButtonContainer,
            binding.documentButtonContainer,
            binding.gifButtonContainer
        )
        val isReversed = isShowingAttachmentOptions // Run the animation in reverse
        val count = allButtonContainers.size
        allButtonContainers.indices.forEach { index ->
            val view = allButtonContainers[index]
            val animation = ValueAnimator.ofObject(FloatEvaluator(), view.alpha, targetAlpha)
            animation.duration = 250L
            animation.startDelay = if (isReversed) 50L * (count - index.toLong()) else 50L * index.toLong()
            animation.addUpdateListener { animator ->
                view.alpha = animator.animatedValue as Float
            }
            animation.start()
        }
        isShowingAttachmentOptions = !isShowingAttachmentOptions

        // Note: These custom buttons exist invisibly in the layout even when the attachments bar is not
        // expanded so they MUST be disabled in such circumstances.
        val allButtons = listOf( cameraButton, libraryButton, documentButton, gifButton )
        allButtons.forEach { it.isEnabled = isShowingAttachmentOptions }
    }

    override fun showVoiceMessageUI() {
        binding.inputBarRecordingView.show(lifecycleScope)

        // Cancel any previous input bar animations and fade out the bar
        val inputBar = binding.inputBar
        inputBar.animate().cancel()
        inputBar.animate()
            .alpha(0f)
            .setDuration(VoiceRecorderConstants.SHOW_HIDE_VOICE_UI_DURATION_MS)
            .start()
    }

    private fun expandVoiceMessageLockView() {
        val lockView = binding.inputBarRecordingView.lockView

        lockView.animate().cancel()
        lockView.animate()
            .scaleX(1.10f)
            .scaleY(1.10f)
            .setDuration(VoiceRecorderConstants.ANIMATE_LOCK_DURATION_MS)
            .start()
    }

    private fun collapseVoiceMessageLockView() {
        val lockView = binding.inputBarRecordingView.lockView

        lockView.animate().cancel()
        lockView.animate()
            .scaleX(1.0f)
            .scaleY(1.0f)
            .setDuration(VoiceRecorderConstants.ANIMATE_LOCK_DURATION_MS)
            .start()
    }

    private fun hideVoiceMessageUI() {
        listOf(
            binding.inputBarRecordingView.chevronImageView,
            binding.inputBarRecordingView.slideToCancelTextView
        ).forEach { view ->
            view.animate().cancel()
            view.animate()
                .translationX(0.0f)
                .setDuration(VoiceRecorderConstants.ANIMATE_LOCK_DURATION_MS)
                .start()
        }

        binding.inputBarRecordingView.hide()
    }

    override fun handleVoiceMessageUIHidden() {
        val inputBar = binding.inputBar

        // Cancel any previous input bar animations and fade in the bar
        inputBar.animate().cancel()
        inputBar.animate()
            .alpha(1.0f)
            .setDuration(VoiceRecorderConstants.SHOW_HIDE_VOICE_UI_DURATION_MS)
            .start()
    }

    private fun handleRecyclerViewScrolled() {
        // Note: The typing indicate is whether the other person / other people are typing - it has
        // nothing to do with the IME keyboard state.
        val wasTypingIndicatorVisibleBefore = binding.typingIndicatorViewContainer.isVisible
        binding.typingIndicatorViewContainer.isVisible = wasTypingIndicatorVisibleBefore && isScrolledToBottom

        showScrollToBottomButtonIfApplicable()

        val maybeTargetVisiblePosition = layoutManager?.findLastVisibleItemPosition()
        val targetVisiblePosition = maybeTargetVisiblePosition ?: RecyclerView.NO_POSITION
        if (!firstLoad.get() && targetVisiblePosition != RecyclerView.NO_POSITION) {
            if (binding.conversationRecyclerView.isFullyScrolled) {
                adapter.getMessageIdAt(targetVisiblePosition)?.let { lastSeenMessageId ->
                    bufferedLastSeenChannel.trySend(lastSeenMessageId)
                }
            } else {
                adapter.getMessageTimestampAt(targetVisiblePosition)?.let { timestamp ->
                    bufferedLastSeenChannel.trySend(timestamp)
                }
            }

        }

        val layoutUnreadCount = layoutManager?.let { (it.itemCount - 1) - it.findLastVisibleItemPosition() }
            ?: RecyclerView.NO_POSITION
        unreadCount = min(unreadCount, layoutUnreadCount).coerceAtLeast(0)

        updateUnreadCountIndicator()
    }

    // Update placeholder / control messages in a conversation
    private fun updatePlaceholder(recipient: Recipient,
                                  openGroup: OpenGroupApi.RoomInfo?,
                                  groupThreadStatus: GroupThreadStatus,
                                  adapterItemCount: Int) {
        // Special state handling for kicked/destroyed groups
        if (groupThreadStatus != GroupThreadStatus.None) {
            binding.placeholderText.isVisible = true
            binding.conversationRecyclerView.isVisible = false
            binding.placeholderText.text = when (groupThreadStatus) {
                GroupThreadStatus.Kicked -> Phrase.from(this, R.string.groupRemovedYou)
                    .put(GROUP_NAME_KEY, recipient.displayName())
                    .format()
                    .toString()

                GroupThreadStatus.Destroyed -> Phrase.from(this, R.string.groupDeletedMemberDescription)
                    .put(GROUP_NAME_KEY, recipient.displayName())
                    .format()
                    .toString()
            }
            return
        }

        // Get the correct placeholder text for this type of empty conversation
        val txtCS: CharSequence = when {
            // note to self
            recipient.isLocalNumber -> getString(R.string.noteToSelfEmpty)

            // If this is a community which we cannot write to
            openGroup != null && !openGroup.write -> {
                Phrase.from(applicationContext, R.string.conversationsEmpty)
                    .put(CONVERSATION_NAME_KEY, openGroup.details.name)
                    .format()
            }

            // If we're trying to message someone who has blocked community message requests
            recipient.address.isBlinded && !recipient.acceptsBlindedCommunityMessageRequests -> {
                Phrase.from(applicationContext, R.string.messageRequestsTurnedOff)
                    .put(NAME_KEY, recipient.displayName())
                    .format()
            }

            // 10n1 and groups and blinded 1on1
            recipient.isCommunityInboxRecipient ||
                    recipient.is1on1 || recipient.isGroupOrCommunityRecipient -> {
                Phrase.from(applicationContext, R.string.groupNoMessages)
                    .put(GROUP_NAME_KEY, recipient.displayName())
                    .format()
            }

            else -> {
                Log.w(TAG, "Something else happened in updatePlaceholder - we're not sure what.")
                ""
            }
        }

        val showPlaceholder = adapterItemCount == 0 || isDestroyed
        binding.placeholderText.isVisible = showPlaceholder
        binding.conversationRecyclerView.visibility = if (showPlaceholder) View.INVISIBLE else View.VISIBLE
        if (showPlaceholder) {
            binding.placeholderText.text = txtCS
        }
    }

    private fun showScrollToBottomButtonIfApplicable() {
        binding.scrollToBottomButton.isVisible = !emojiPickerVisible && !isScrolledToBottom && adapter.itemCount > 0
    }

    private fun updateUnreadCountIndicator() {
        val formattedUnreadCount = if (unreadCount < 10000) unreadCount.toString() else "9999+"
        binding.unreadCountTextView.text = formattedUnreadCount
        val textSize = if (unreadCount < 10000) 12.0f else 9.0f
        binding.unreadCountTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, textSize)
        binding.unreadCountTextView.setTypeface(Typeface.DEFAULT, if (unreadCount < 100) Typeface.BOLD else Typeface.NORMAL)
        binding.unreadCountIndicator.isVisible = (unreadCount != 0)
    }

    // endregion

    // region Interaction
    private fun callRecipient() {

        // if the user is blocked, show unblock modal
        if(viewModel.recipient.blocked){
            unblock()
            return
        }

        // if the user has not enabled voice/video calls
        if (!TextSecurePreferences.isCallNotificationsEnabled(this)) {
            showSessionDialog {
                title(R.string.callsPermissionsRequired)
                text(R.string.callsPermissionsRequiredDescription)
                button(R.string.sessionSettings, R.string.AccessibilityId_sessionSettings) {
                    val intent = Intent(context, PrivacySettingsActivity::class.java)
                    // allow the screen to auto scroll to the appropriate toggle
                    intent.putExtra(PrivacySettingsActivity.SCROLL_AND_TOGGLE_KEY, CALL_NOTIFICATIONS_ENABLED)
                    context.startActivity(intent)
                }
                cancelButton()
            }
            return
        }
        // or if the user has not granted audio/microphone permissions
        else if (!Permissions.hasAll(this, Manifest.permission.RECORD_AUDIO)) {
            Log.d("Loki", "Attempted to make a call without audio permissions")

            Permissions.with(this)
                .request(Manifest.permission.RECORD_AUDIO)
                .withPermanentDenialDialog(
                    getString(R.string.permissionsMicrophoneAccessRequired)
                )
                .execute()

            return
        }

        WebRtcCallActivity.getCallActivityIntent(this)
            .apply {
                action = ACTION_START_CALL
                putExtra(EXTRA_RECIPIENT_ADDRESS, viewModel.recipient.address)
            }
            .let(::startActivity)
    }

    fun block() {
        val recipient = viewModel.recipient
        val invitingAdmin = viewModel.invitingAdmin

        val name = if (recipient.isGroupV2Recipient && invitingAdmin != null) {
            invitingAdmin.searchName
        } else {
            recipient.displayName()
        }

        showSessionDialog {
            title(R.string.block)
            text(
                Phrase.from(context, R.string.blockDescription)
                    .put(NAME_KEY, name)
                    .format()
            )
            dangerButton(R.string.block, R.string.AccessibilityId_blockConfirm) {
                viewModel.block()

                // Block confirmation toast added as per SS-64
                val txt = Phrase.from(context, R.string.blockBlockedUser).put(NAME_KEY, name).format().toString()
                Toast.makeText(context, txt, Toast.LENGTH_LONG).show()

                finish()
            }
            cancelButton()
        }
    }

    fun unblock() {
        val recipient = viewModel.recipient

        if (!recipient.isStandardRecipient) {
            return Log.w("Loki", "Cannot unblock a user who is not a contact recipient - aborting unblock attempt.")
        }

        showSessionDialog {
            title(R.string.blockUnblock)
            text(
                Phrase.from(context, R.string.blockUnblockName)
                    .put(NAME_KEY, recipient.displayName())
                    .format()
            )
            dangerButton(R.string.blockUnblock, R.string.AccessibilityId_unblockConfirm) { viewModel.unblock() }
            cancelButton()
        }
    }

    // `position` is the adapter position; not the visual position
    private fun handlePress(message: MessageRecord, position: Int, view: VisibleMessageView, event: MotionEvent) {
        val actionMode = this.actionMode
        if (actionMode != null) {
            onDeselect(message, actionMode)
        } else {
            // NOTE: We have to use onContentClick (rather than a click listener directly on
            // the view) so as to not interfere with all the other gestures. Do not add
            // onClickListeners directly to message content views!
            view.onContentClick(event)
        }
    }

    private fun onDeselect(message: MessageRecord, actionMode: ActionMode) {
        adapter.toggleSelection(message)
        val actionModeCallback = ConversationActionModeCallback(
            adapter = adapter,
            threadRecipient = viewModel.recipient,
            context = this,
            deprecationManager = viewModel.legacyGroupDeprecationManager,
        )
        actionModeCallback.delegate = this
        actionModeCallback.updateActionModeMenu(actionMode.menu)
        if (adapter.selectedItems.isEmpty()) {
            actionMode.finish()
            this.actionMode = null
        }
    }

    // `position` is the adapter position; not the visual position
    private fun handleSwipeToReply(message: MessageRecord) {
        if (message.isOpenGroupInvitation) return
        reply(setOf(message))
    }

    // `position` is the adapter position; not the visual position
    private fun selectMessage(message: MessageRecord) {
        val actionMode = this.actionMode
        val actionModeCallback = ConversationActionModeCallback(
            adapter = adapter,
            threadRecipient = viewModel.recipient,
            context = this,
            deprecationManager = viewModel.legacyGroupDeprecationManager,
        )
        actionModeCallback.delegate = this
        if(binding.searchBottomBar.isVisible) onSearchClosed()
        if (actionMode == null) { // Nothing should be selected if this is the case
            adapter.toggleSelection(message)
            this.actionMode = startActionMode(actionModeCallback, ActionMode.TYPE_PRIMARY)
        } else {
            adapter.toggleSelection(message)
            actionModeCallback.updateActionModeMenu(actionMode.menu)
            if (adapter.selectedItems.isEmpty()) {
                actionMode.finish()
                this.actionMode = null
            }
        }
    }

    private fun showConversationReactionAfterKeyboardHides(message: MessageRecord, messageView: View) {
        // The list resizes as the keyboard closes, so take the message's position only once it has.
        // Its row is found by id because rows above it can come or go meanwhile, and the request is
        // dropped if the keyboard isn't reported hidden soon after.
        val requestedAt = SystemClock.uptimeMillis()
        showReactionWhenKeyboardHidden = show@{
            if (SystemClock.uptimeMillis() - requestedAt > KEYBOARD_HIDE_TIMEOUT_MS) return@show
            val position = adapter.getItemPositionForId(message.messageId) ?: return@show
            binding.conversationRecyclerView.findViewHolderForAdapterPosition(position)
                ?.itemView?.let { showConversationReaction(message, it) }
        }
        ViewUtil.hideKeyboard(this, messageView)
    }

    private fun showConversationReaction(message: MessageRecord, messageView: View) {
        val messageContentView = when(messageView){
            is VisibleMessageView -> messageView.messageContentView
            is ControlMessageView -> messageView.controlContentView
            else -> null
        } ?: return Log.w(TAG, "Failed to show reaction because the messageRecord is not of a known type: $messageView")

        val messageTopLeft = intArrayOf(0, 0).also { messageContentView.getLocationInWindow(it) }
        val listTopLeft = intArrayOf(0, 0).also { binding.conversationRecyclerView.getLocationInWindow(it) }
        // Only the part of the message inside the list is captured: it's all the overlay shows, and
        // capturing the whole of a very long message could run out of memory.
        val visibleBounds = Rect(
            messageTopLeft[0],
            messageTopLeft[1],
            messageTopLeft[0] + messageContentView.width,
            messageTopLeft[1] + messageContentView.height
        )
        if (!visibleBounds.intersect(
                listTopLeft[0],
                listTopLeft[1],
                listTopLeft[0] + binding.conversationRecyclerView.width,
                listTopLeft[1] + binding.conversationRecyclerView.height
            )) return
        val messageContentBitmap = try {
            Bitmap.createBitmap(visibleBounds.width(), visibleBounds.height(), Bitmap.Config.ARGB_8888).applyCanvas {
                translate(
                    (messageTopLeft[0] - visibleBounds.left - messageContentView.scrollX).toFloat(),
                    (messageTopLeft[1] - visibleBounds.top - messageContentView.scrollY).toFloat()
                )
                messageContentView.draw(this)
            }
        } catch (e: Exception) {
            Log.e("Loki", "Failed to show emoji picker", e)
            return
        }
        emojiPickerVisible = true
        binding.scrollToBottomButton.isVisible = false
        binding.conversationRecyclerView.suppressLayout(true)
        reactionDelegate.setOnActionSelectedListener(ReactionsToolbarListener(message))
        reactionDelegate.setOnHideListener(object: ConversationReactionOverlay.OnHideListener {
            override fun startHide() {
                emojiPickerVisible = false
                showScrollToBottomButtonIfApplicable()
            }

            override fun onHide() {
                binding.conversationRecyclerView.suppressLayout(false)
            }

        })
        val selectedConversationModel = SelectedConversationModel(
            messageContentBitmap,
            visibleBounds.left.toFloat(),
            visibleBounds.top.toFloat(),
            message.isOutgoing
        )
        reactionDelegate.show(this, viewModel.recipient,message, selectedConversationModel)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = reactionDelegate.applyTouchEvent(ev) || super.dispatchTouchEvent(ev)

    override fun onReactionSelected(messageRecord: MessageRecord, emoji: String) {
        reactionDelegate.hide()
        val oldRecord = messageRecord.reactions.find { it.author == loginStateRepository.getLocalNumber() }
        if (oldRecord != null && oldRecord.emoji == emoji) {
            sendEmojiRemoval(emoji, messageRecord)
        } else {
            sendEmojiReaction(emoji, messageRecord)
            recentEmojiPageModel.onEmojiUsed(emoji) // Save to recently used reaction emojis
        }
    }

    // Method to add an emoji to a queue and remove it a short while later - this is used as a
    // rate-limiting mechanism and is called from the `sendEmojiReaction` method, below.
    fun canPerformEmojiReaction(timestamp: Long): Boolean {
        // If the emoji reaction queue is full..
        if (emojiRateLimiterQueue.size >= EMOJI_REACTIONS_ALLOWED_PER_MINUTE) {
            // ..grab the timestamp of the oldest emoji reaction.
            val headTimestamp = emojiRateLimiterQueue.peekFirst()
            if (headTimestamp == null) {
                Log.w(TAG, "Could not get emoji react head timestamp - should never happen, but we'll allow the emoji reaction.")
                return true
            }

            // With the queue full, if the earliest emoji reaction occurred less than 1 minute ago
            // then we reject it..
            if (System.currentTimeMillis() - headTimestamp <= ONE_MINUTE_IN_MILLISECONDS) {
                return false
            } else {
                // ..otherwise if the earliest emoji reaction was more than a minute ago we'll
                // remove that early reaction to move the timestamp at index 1 into index 0, add
                // our new timestamp and return true to accept the emoji reaction.
                emojiRateLimiterQueue.removeFirst()
                emojiRateLimiterQueue.addLast(timestamp)
                return true
            }
        } else {
            // If the queue isn't already full then we add the new timestamp to the back of the queue and allow the emoji reaction
            emojiRateLimiterQueue.addLast(timestamp)
            return true
        }
    }

    private fun sendEmojiReaction(emoji: String, originalMessage: MessageRecord) {
        // Only allow the emoji reaction if we aren't currently rate limited
        if (!canPerformEmojiReaction(System.currentTimeMillis())) {
            Toast.makeText(this, getString(R.string.emojiReactsCoolDown), Toast.LENGTH_SHORT).show()
            return
        }

        // Create the message
        val recipient = viewModel.recipient
        val reactionMessage = VisibleMessage()
        val emojiTimestamp = snodeClock.currentTimeMillis()
        reactionMessage.sentTimestamp = emojiTimestamp
        val author = loginStateRepository.getLocalNumber()

        if (author == null) {
            Log.w(TAG, "Unable to locate local number when sending emoji reaction - aborting.")
            return
        } else applyReactionInBackground {
            // Put the message in the database
            val messageId = originalMessage.messageId
            val count = if (recipient.isCommunityRecipient) {
                // ReactionRecord count is total number of reactions for this emoji/messageId in community,
                // regardless of the author of each ReactionRecord.
                // We set to the existing number for now and we'll increase all of them
                // by 1 below.
                originalMessage.reactions.firstOrNull { it.messageId == messageId && it.emoji == emoji }
                    ?.count ?: 0
            } else {
                1
            }

            val reaction = ReactionRecord(
                messageId = messageId,
                author = author,
                emoji = emoji,
                count = count,
                dateSent = emojiTimestamp,
                dateReceived = emojiTimestamp
            )
            reactionDb.addReaction(reaction)

            val originalAuthor = if (originalMessage.isOutgoing) {
                fromSerialized(viewModel.blindedPublicKey ?: loginStateRepository.requireLocalNumber())
            } else originalMessage.individualRecipient.address

            // Send it
            reactionMessage.reaction = Reaction.from(originalMessage.timestamp, originalAuthor.toString(), emoji, true)
            if (recipient.address is Address.Community) {
                // Increment the reaction count locally immediately. This
                // has to apply on all the ReactionRecords with the same messageId/emoji per design.
                reactionDb.updateAllCountFor(messageId, emoji, 1)

                val messageServerId = lokiMessageDb.getServerID(messageId) ?: run {
                    Log.w(TAG, "Failed to find message server ID when adding emoji reaction")
                    return@applyReactionInBackground
                }

                scope.launch {
                    runCatching {
                        communityApiExecutor.execute(
                            CommunityApiRequest(
                                serverBaseUrl = recipient.address.serverUrl,
                                api = addReactionApiFactory.create(
                                    room = recipient.address.room,
                                    messageId = messageServerId,
                                    emoji = emoji
                                )
                            )
                        )
                    }.onFailure {
                        Log.e(TAG, "Failed to send emoji reaction to community message", it)
                    }
                }
            } else {
                messageSender.send(reactionMessage, recipient.address)
            }
        }
    }

    // Method to remove a emoji reaction from a message.
    // Note: We do not count emoji removal towards the emojiRateLimiterQueue.
    private fun sendEmojiRemoval(emoji: String, originalMessage: MessageRecord) {
        val recipient = viewModel.recipient
        val message = VisibleMessage()
        val emojiTimestamp = snodeClock.currentTimeMillis()
        message.sentTimestamp = emojiTimestamp
        val author = loginStateRepository.getLocalNumber()

        if (author == null) {
            Log.w(TAG, "Unable to locate local number when removing emoji reaction - aborting.")
            return
        } else applyReactionInBackground {
            reactionDb.deleteReaction(
                emoji,
                originalMessage.messageId,
                author
            )

            val originalAuthor = if (originalMessage.isOutgoing) {
                fromSerialized(viewModel.blindedPublicKey ?: author)
            } else originalMessage.individualRecipient.address

            message.reaction = Reaction.from(
                timestamp = originalMessage.timestamp,
                author = originalAuthor.address,
                emoji = emoji,
                react = false
            )

            if (recipient.address is Address.Community) {
                // Decrement the reaction count locally immediately (they will
                // get overwritten when we get the server update back)
                reactionDb.updateAllCountFor(originalMessage.messageId, emoji, -1)


                val messageServerId = lokiMessageDb.getServerID(originalMessage.messageId) ?: run {
                    Log.w(TAG, "Failed to find message server ID when removing emoji reaction")
                    return@applyReactionInBackground
                }

                scope.launch {
                    runCatching {
                        communityApiExecutor.execute(
                            CommunityApiRequest(
                                serverBaseUrl = recipient.address.serverUrl,
                                api = deleteReactionApiFactory.create(
                                    room = recipient.address.room,
                                    messageId = messageServerId,
                                    emoji = emoji
                                )
                            )
                        )
                    }
                }
            } else {
                messageSender.send(message, recipient.address)
            }
        }
    }

    // A reaction's database writes and send can wait on a busy connection pool, so they run off
    // the main thread, in [scope] so that closing the screen doesn't drop a reaction half-written.
    // One lane keeps them in the order they were made, so a removal can't overtake its add.
    private fun applyReactionInBackground(block: () -> Unit) {
        lifecycleScope.launch {
            scope.launch(reactionDispatcher) { block() }.join()
            restartConversationLoader()
        }
    }

    override fun onCustomReactionSelected(messageRecord: MessageRecord, hasAddedCustomEmoji: Boolean) {
        val oldRecord = messageRecord.reactions.find { record -> record.author == loginStateRepository.getLocalNumber() }

        if (oldRecord != null && hasAddedCustomEmoji) {
            reactionDelegate.hide()
            sendEmojiRemoval(oldRecord.emoji, messageRecord)
        } else {
            reactionDelegate.hideForReactWithAny()

            ReactWithAnyEmojiDialogFragment
                .createForMessageRecord(messageRecord, reactWithAnyEmojiStartPage)
                .show(supportFragmentManager, "BOTTOM")
        }
    }

    override fun onReactWithAnyEmojiDialogDismissed() = reactionDelegate.hide()

    override fun onReactWithAnyEmojiSelected(emoji: String, messageId: MessageId) {
        reactionDelegate.hide()
        lifecycleScope.launch {
            // In the reaction lane, so the lookup sees a reaction that is still being written
            val (message, oldRecord) = withContext(reactionDispatcher) {
                val message = mmsSmsDb.getMessageById(messageId) ?: return@withContext null
                message to reactionDb.getReactions(messageId).find { it.author == loginStateRepository.getLocalNumber() }
            } ?: return@launch

            if (oldRecord?.emoji == emoji) {
                sendEmojiRemoval(emoji, message)
            } else {
                sendEmojiReaction(emoji, message)
            }
        }
    }

    override fun onRemoveReaction(emoji: String, messageId: MessageId) {
        val message = mmsSmsDb.getMessageById(messageId) ?: return
        sendEmojiRemoval(emoji, message)
    }

    override fun onEmojiReactionUserTapped(recipient: Recipient) {
        showUserProfileModal(recipient)
    }

    // Called when the user is attempting to clear all instance of a specific emoji
    override fun onClearAll(emoji: String, messageId: MessageId) = viewModel.onEmojiClear(emoji, messageId)

    override fun onMicrophoneButtonMove(event: MotionEvent) {
        val rawX = event.rawX
        val chevronImageView = binding.inputBarRecordingView.chevronImageView
        val slideToCancelTextView = binding.inputBarRecordingView.slideToCancelTextView
        if (rawX < screenWidth / 2) {
            val translationX = rawX - screenWidth / 2
            val sign = -1.0f
            val chevronDamping = 4.0f
            val labelDamping = 3.0f
            val chevronX = (chevronDamping * (sqrt(abs(translationX)) / sqrt(chevronDamping))) * sign
            val labelX = (labelDamping * (sqrt(abs(translationX)) / sqrt(labelDamping))) * sign
            chevronImageView.translationX = chevronX
            slideToCancelTextView.translationX = labelX
        } else {
            chevronImageView.translationX = 0.0f
            slideToCancelTextView.translationX = 0.0f
        }
        if (isValidLockViewLocation(event.rawX.roundToInt(), event.rawY.roundToInt())) {
            if (!isLockViewExpanded) {
                expandVoiceMessageLockView()
                isLockViewExpanded = true
            }
        } else {
            if (isLockViewExpanded) {
                collapseVoiceMessageLockView()
                isLockViewExpanded = false
            }
        }
    }

    override fun onMicrophoneButtonCancel(event: MotionEvent) = hideVoiceMessageUI()

    override fun onMicrophoneButtonUp(event: MotionEvent) {
        if(binding.inputBar.voiceRecorderState != VoiceRecorderState.Recording){
            cancelVoiceMessage()
            return
        }

        val x = event.rawX.roundToInt()
        val y = event.rawY.roundToInt()

        // Lock voice recording on if the button is released over the lock area. AND the
        // voice recording has currently lasted for at least the time it takes to animate
        // the lock area into position. Without this time check we can accidentally lock
        // to recording audio on a quick tap as the lock area animates out from the record
        // audio message button and the pointer-up event catches it mid-animation.
        val currentVoiceMessageDurationMS = System.currentTimeMillis() - voiceMessageStartTimestamp
        if (isValidLockViewLocation(x, y) && currentVoiceMessageDurationMS >= VoiceRecorderConstants.ANIMATE_LOCK_DURATION_MS) {
            binding.inputBarRecordingView.lock()

            // If the user put the record audio button into the lock state then we are still recording audio
            binding.inputBar.voiceRecorderState = VoiceRecorderState.Recording
        }
        else
        {
            // If the user didn't lock voice recording on then we're stopping voice recording
            binding.inputBar.voiceRecorderState = VoiceRecorderState.ShuttingDownAfterRecord

            val recordButtonOverlay = binding.inputBarRecordingView.recordButtonOverlay

            val location = IntArray(2) { 0 }
            recordButtonOverlay.getLocationOnScreen(location)
            val hitRect = Rect(location[0], location[1], location[0] + recordButtonOverlay.width, location[1] + recordButtonOverlay.height)

            // If the up event occurred over the record button overlay we send the voice message..
            if (hitRect.contains(x, y)) {
                sendVoiceMessage()
            } else {
                // ..otherwise if they've released off the button we'll cancel sending.
                cancelVoiceMessage()
            }
        }
    }

    override fun onCharLimitTapped() {
        viewModel.onCharLimitTapped()
    }

    private fun isValidLockViewLocation(x: Int, y: Int): Boolean {
        // We can be anywhere above the lock view and a bit to the side of it (at most `lockViewHitMargin`
        // to the side)
        val lockViewLocation = IntArray(2) { 0 }
        binding.inputBarRecordingView.lockView.getLocationOnScreen(lockViewLocation)
        val hitRect = Rect(lockViewLocation[0] - lockViewHitMargin, 0,
            lockViewLocation[0] + binding.inputBarRecordingView.lockView.width + lockViewHitMargin, lockViewLocation[1] + binding.inputBarRecordingView.lockView.height)
        return hitRect.contains(x, y)
    }

    override fun gotoMessageByTimestamp(timestamp: Long, smoothScroll: Boolean, highlight: Boolean) {
        // Try to find the message with the given timestamp
        val targetMessagePosition = adapter.getItemPositionForTimestamp(timestamp)

        if(targetMessagePosition != null){
            gotoMessage(targetMessagePosition, smoothScroll = smoothScroll, highlight = highlight)
        } else {
            Log.i(TAG, "Could not find message with timestamp: $timestamp")
        }
    }

    private fun gotoMessageById(messageId: MessageId, smoothScroll: Boolean, highlight: Boolean): Boolean {
        // Try to find the message with the given id
        val targetMessagePosition = adapter.getItemPositionForId(messageId)

        if(targetMessagePosition != null){
            gotoMessage(targetMessagePosition, smoothScroll = smoothScroll, highlight = highlight)
            return true
        } else {
            Log.i(TAG, "Could not find message with id: $messageId")
            return false
        }
    }

    private fun gotoConversationEnd(smoothScroll: Boolean = true, highlight: Boolean = false){
        val lastIndex = adapter.itemCount - 1
        if (lastIndex >= 0) {
            gotoMessage(lastIndex, smoothScroll = smoothScroll, highlight = highlight)
        }
    }

    private fun gotoMessage(position: Int, smoothScroll: Boolean, highlight: Boolean) {
        val rv = binding.conversationRecyclerView
        val lm = rv.layoutManager as? LinearLayoutManager ?: return

        // Unified offset calculation
        val offset = if (position > 0) scrollingBreathingRoom else 0

        if (smoothScroll) {
            rv.stopScroll()

            // if we are trying to smooth scroll somewhere really far away
            // the animation feels too long. So if the target is far enough away
            // we can first jump closish and then smooth scroll from there
            val firstVisible = lm.findFirstVisibleItemPosition()
            val distance = position - firstVisible

            // Directional Proximity Jump
            if (abs(distance) > 20) {
                // If moving DOWN (distance > 0), jump to 10 items ABOVE target
                // If moving UP (distance < 0), jump to 10 items BELOW target
                val jumpToProxy = if (distance > 0) (position - 10).coerceAtLeast(0)
                else (position + 10).coerceAtMost(adapter.itemCount - 1)

                // Jump instantly
                lm.scrollToPositionWithOffset(jumpToProxy, 0)

                // We must wait for the jump to finish before smooth scrolling
                rv.post {
                    startSmoothScroll(position, offset, highlight)
                }
            } else {
                // Target is close, just scroll
                startSmoothScroll(position, offset, highlight)
            }
        } else {
            // Instant
            lm.scrollToPositionWithOffset(position, offset)
            if (highlight) {
                // Since we aren't scrolling, the idle state won't trigger,
                // so we can't rely on `pendingHighlightMessagePosition`
                // Trigger highlight manually after layout.
                rv.post {
                    (rv.findViewHolderForAdapterPosition(position)?.itemView as? VisibleMessageView)
                        ?.playHighlight()
                    pendingHighlightMessagePosition = null
                }
            }
        }
    }

    private fun startSmoothScroll(position: Int, offset: Int, highlight: Boolean) {
        val rv = binding.conversationRecyclerView
        val lm = rv.layoutManager as? LinearLayoutManager ?: return

        currentTargetedScrollOffsetPx = offset
        pendingHighlightMessagePosition = if (highlight) position else null

        val lastIndex = adapter.itemCount - 1
        val snapToEnd = (position == lastIndex)

        val scroller = object : LinearSmoothScroller(rv.context) {
            override fun getVerticalSnapPreference(): Int =
                if (snapToEnd) SNAP_TO_END else SNAP_TO_START

            override fun calculateDyToMakeVisible(view: View, snapPreference: Int): Int {
                val dy = super.calculateDyToMakeVisible(view, snapPreference)
                return if (snapToEnd) dy else dy + currentTargetedScrollOffsetPx
            }
        }
        scroller.targetPosition = position
        lm.startSmoothScroll(scroller)
    }

    override fun onReactionClicked(emoji: String, messageId: MessageId, userWasSender: Boolean) {
        val message = mmsSmsDb.getMessageById(messageId) ?: return
        if (userWasSender && viewModel.canRemoveReaction) {
            sendEmojiRemoval(emoji, message)
        } else if (!userWasSender && viewModel.canReactToMessages) {
            sendEmojiReaction(emoji, message)
        }
    }

    override fun onReactionLongClicked(messageId: MessageId, emoji: String?) {
        if (viewModel.recipient.isGroupOrCommunityRecipient) {
            val isUserCommunityModerator = viewModel.recipient.takeIf { it.isCommunityRecipient }?.currentUserRole?.canModerate == true
            val fragment = ReactionsDialogFragment.create(
                messageId,
                isUserCommunityModerator,
                emoji,
                viewModel.canRemoveReaction,
                viewModel.recipient.isCommunityRecipient
            )
            fragment.show(supportFragmentManager, TAG_REACTION_FRAGMENT)
        }
    }

    private fun dismissReactionsDialog() {
        val fragment = supportFragmentManager.findFragmentByTag(TAG_REACTION_FRAGMENT) as? ReactionsDialogFragment
        fragment?.dismissAllowingStateLoss()
    }

    private fun playVoiceMessageAtIndexIfPossible(messageId: MessageId) {
        if (!textSecurePreferences.isAutoplayAudioMessagesEnabled()) return

        val finishedMessageIndex = adapter.getItemPositionForId(messageId) ?: return
        val nextIndex = finishedMessageIndex + 1

        if (nextIndex < 0 || nextIndex >= adapter.itemCount) { return }
        val viewHolder = binding.conversationRecyclerView.findViewHolderForAdapterPosition(nextIndex) as? ConversationAdapter.VisibleMessageViewHolder ?: return
        viewHolder.view.playVoiceMessage()
    }

    override fun showUserProfileModal(recipient: Recipient){
        viewModel.showUserProfileModal(recipient.address)
    }

    override fun sendMessage() {
        val recipient = viewModel.recipient

        // It shouldn't be possible to send a message to a blocked user anymore.
        // But as a safety net:
        // show the unblock dialog when trying to send a message to a blocked contact
        if (recipient.isStandardRecipient && recipient.blocked) {
            unblock()
            return
        }

        // validate message length before sending
        if(!viewModel.validateMessageLength()) return

        viewModel.beforeSendMessage()

        if (attachmentManager.isAttachmentPresent()) {
            sendAttachments(
                attachmentManager.buildSlideDeck().asAttachments(),
                getMessageBody(),
                binding.inputBar.quote,
                binding.inputBar.linkPreview
            )
        } else if (binding.inputBar.linkPreview != null || binding.inputBar.quote != null) {
            sendAttachments(listOf(), getMessageBody(), binding.inputBar.quote, binding.inputBar.linkPreview)
        } else {
            sendTextOnlyMessage()
        }
    }

    override fun commitInputContent(contentUri: Uri) {
        val recipient = viewModel.recipient
        val mimeType = MediaUtil.getMimeType(this, contentUri)!!
        val filename = FilenameUtils.getFilenameFromUri(this, contentUri, mimeType)
        val media = Media(contentUri, filename, mimeType, 0, 0, 0, 0, null, null)
        startActivityForResult(MediaSendActivity.buildEditorIntent(
            this,
            listOf( media ),
            recipient.address,
            getMessageBody()
        ), PICK_FROM_LIBRARY)
    }

    // If we previously approve this recipient, either implicitly or explicitly, we need to wait for
    // that submission to complete first.
    private suspend fun waitForApprovalJobToBeSubmitted() {
        withContext(Dispatchers.Main) {
            conversationApprovalJob?.join()
            conversationApprovalJob = null
        }
    }

    private fun sendTextOnlyMessage(hasPermissionToSendSeed: Boolean = false): MessageId? {
        val recipient = viewModel.recipient
        val sentTimestamp = snodeClock.currentTimeMillis()
        viewModel.implicitlyApproveRecipient()?.let { conversationApprovalJob = it }
        val text = getMessageBody()
        val isNoteToSelf = recipient.isLocalNumber
        if (seed in text && !isNoteToSelf && !hasPermissionToSendSeed) {
            showSessionDialog {
                title(R.string.warning)
                text(R.string.recoveryPasswordWarningSendDescription)
                button(R.string.send) { sendTextOnlyMessage(true) }
                cancelButton()
            }

            return null
        }

        // Create the message
        val message = VisibleMessage().applyExpiryMode(viewModel.address)
        message.sentTimestamp = sentTimestamp
        message.text = text
        // pro features
        proStatusManager.addProFeatures(message)
        val expiresInMillis = viewModel.recipient.expiryMode.expiryMillis
        val outgoingTextMessage = OutgoingTextMessage(
            message = message,
            recipient = recipient.address,
            expiresInMillis = expiresInMillis,
            expireStartedAtMillis = 0
        )

        // Clear the input bar
        binding.inputBar.text = ""
        binding.inputBar.cancelQuoteDraft()
        binding.inputBar.cancelLinkPreviewDraft()

        lifecycleScope.launch(Dispatchers.Default) {
            // Put the message in the database and send it
            prefStorage.countSentMessageForRecoveryBanner(recipient.address)
            message.id = MessageId(smsDb.insertMessageOutbox(
                viewModel.threadIdFlow.filterNotNull().first(),
                outgoingTextMessage,
                false,
                message.sentTimestamp!!
            ), false)

            message.id?.let{
                messageToScrollTo = MessageToScrollTo(
                    id = it,
                    smoothScroll = true
                )
            }

            waitForApprovalJobToBeSubmitted()
            messageSender.send(message, recipient.address)
        }

        stopTyping()
        return message.id
    }

    private fun sendAttachments(
        attachments: List<Attachment>,
        body: String?,
        quotedMessage: MessageRecord? = binding.inputBar.quote,
        linkPreview: LinkPreview? = null,
        deleteAttachmentFilesAfterSave: Boolean = false,
    ): MessageId? {
        val recipient = viewModel.recipient
        val sentTimestamp = snodeClock.currentTimeMillis()
        viewModel.implicitlyApproveRecipient()?.let { conversationApprovalJob = it }

        // Create the message
        val message = VisibleMessage().applyExpiryMode(viewModel.address)
        message.sentTimestamp = sentTimestamp
        message.text = body
        val quote = quotedMessage?.let {
            val quotedAttachments =
                (it as? MmsMessageRecord)?.slideDeck?.asAttachments() ?: listOf()
            val sender = if (it.isOutgoing) {
                fromSerialized(
                    viewModel.blindedPublicKey ?: loginStateRepository.requireLocalNumber()
                )
            } else it.individualRecipient.address
            QuoteModel(it.dateSent, sender, it.body, false, quotedAttachments)
        }
        val localQuote = quotedMessage?.let {
            val sender =
                if (it.isOutgoing) fromSerialized(loginStateRepository.requireLocalNumber())
                else it.individualRecipient.address
            quote?.copy(author = sender)
        }
        val expiresInMs = viewModel.recipient.expiryMode.expiryMillis ?: 0
        val expireStartedAtMs = if (viewModel.recipient.expiryMode is ExpiryMode.AfterSend) {
            sentTimestamp
        } else 0
        // pro features
        proStatusManager.addProFeatures(message)
        val outgoingTextMessage = OutgoingMediaMessage(
            message = message,
            recipient = recipient.address,
            attachments = attachments,
            outgoingQuote = localQuote,
            linkPreview = linkPreview,
            expiresInMillis = expiresInMs,
            expireStartedAt = expireStartedAtMs
        )

        // Clear the input bar
        binding.inputBar.text = ""
        binding.inputBar.cancelQuoteDraft()
        binding.inputBar.cancelLinkPreviewDraft()

        // Reset the attachment manager
        attachmentManager.clear()

        // Reset attachments button if needed
        if (isShowingAttachmentOptions) {
            toggleAttachmentOptions()
        }

        // do the heavy work in the bg
        lifecycleScope.launch(Dispatchers.Default) {
            runCatching {
                // Put the message in the database and send it
                prefStorage.countSentMessageForRecoveryBanner(recipient.address)
                message.id = MessageId(
                    mmsDb.insertMessageOutbox(
                        outgoingTextMessage,
                        viewModel.threadIdFlow.filterNotNull().first(),
                        false
                    ), mms = true
                )

                message.id?.let{
                    messageToScrollTo = MessageToScrollTo(
                        id = it,
                        smoothScroll = true
                    )
                }

                if (deleteAttachmentFilesAfterSave) {
                    attachments
                        .asSequence()
                        .mapNotNull { a -> a.dataUri?.takeIf { it.scheme == "file" }?.path?.let(::File) }
                        .filter { it.exists() }
                        .forEach { it.delete() }
                }

                waitForApprovalJobToBeSubmitted()

                messageSender.send(message, recipient.address, quote, linkPreview)
            }.onFailure {
                withContext(Dispatchers.Main){
                    when (it) {
                        is MmsException -> Toast.makeText(this@ConversationActivityV2, R.string.attachmentsErrorSending, Toast.LENGTH_LONG).show()
                        else -> Toast.makeText(this@ConversationActivityV2, R.string.errorGeneric, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        stopTyping()
        return message.id
    }

    private fun stopTyping(){
        // Send a typing stopped message
        viewModel.threadId?.let { threadId ->
            typingStatusSender.onTypingStopped(threadId)
        }
    }

    private fun showGIFPicker() {
        val hasSeenGIFMetaDataWarning: Boolean = textSecurePreferences.hasSeenGIFMetaDataWarning()
        if (!hasSeenGIFMetaDataWarning) {
            showSessionDialog {
                title(R.string.giphyWarning)
                text(Phrase.from(context, R.string.giphyWarningDescription).format())
                button(R.string.theContinue) {
                    textSecurePreferences.setHasSeenGIFMetaDataWarning()
                    selectGif()
                }
                cancelButton()
            }
        } else {
            selectGif()
        }
    }

    private fun selectGif() = AttachmentManager.selectGif(this, PICK_GIF)

    private fun showDocumentPicker() = AttachmentManager.selectDocument(this, PICK_DOCUMENT)

    private fun pickFromLibrary() {
        val recipient = viewModel.recipient
        binding.inputBar.text?.trim()?.let { text ->
            AttachmentManager.selectGallery(
                this,
                PICK_FROM_LIBRARY,
                recipient.address,
                getMessageBody()
            )
        }
    }

    private fun showCamera() {
        attachmentManager.capturePhoto(
            this,
            TAKE_PHOTO,
            viewModel.address,
            getMessageBody()
        )
    }

    override fun onAttachmentChanged() {
        val slide = attachmentManager.getSlide()
        if (slide != null) binding.inputBar.showAttachmentDraft(glide, slide)
        else binding.inputBar.clearAttachmentDraft()
    }

    override fun cancelAttachmentDraft() {
        attachmentManager.clear()
        if (isShowingAttachmentOptions) { toggleAttachmentOptions() }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Permissions.onRequestPermissionsResult(this, requestCode, permissions, grantResults)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, intent: Intent?) {
        super.onActivityResult(requestCode, resultCode, intent)

        val mediaPreppedListener = object : ListenableFuture.Listener<Boolean> {

            override fun onSuccess(result: Boolean?) {
                if (result == null) {
                    Log.w(TAG, "Media prepper returned a null result - bailing.")
                    return
                }

                // If the attachment was too large or MediaConstraints.isSatisfied failed for some
                // other reason then we reset the attachment manager & shown buttons then bail..
                // Otherwise it is left staged in the input bar, so that the user can see what they
                // picked, add a message to it, and choose to send.
                if (!result) {
                    attachmentManager.clear()
                    if (isShowingAttachmentOptions) { toggleAttachmentOptions() }
                }
            }

            override fun onFailure(e: ExecutionException?) {
                Toast.makeText(this@ConversationActivityV2, R.string.attachmentsErrorLoad, Toast.LENGTH_LONG).show()
            }
        }

        // Note: In the case of documents or GIFs, filename provision is performed as part of the
        // `prepMediaForSending` operations, while for images it occurs when Media is created in
        // this class' `commitInputContent` method.
        when (requestCode) {
            PICK_DOCUMENT -> {
                intent ?: return Log.w(TAG, "Failed to get document Intent")
                val uri = intent.data ?: return Log.w(TAG, "Failed to get document Uri")
                prepMediaForSending(uri, AttachmentManager.MediaType.DOCUMENT).addListener(mediaPreppedListener)
            }
            PICK_GIF -> {
                intent ?: return Log.w(TAG, "Failed to get GIF Intent")
                val uri = intent.data ?: return Log.w(TAG, "Failed to get picked GIF Uri")
                val type   = AttachmentManager.MediaType.GIF
                val width  = intent.getIntExtra(GiphyActivity.EXTRA_WIDTH, 0)
                val height = intent.getIntExtra(GiphyActivity.EXTRA_HEIGHT, 0)
                prepMediaForSending(uri, type, width, height).addListener(mediaPreppedListener)
            }
            PICK_FROM_LIBRARY,
            TAKE_PHOTO -> {
                intent ?: return
                val body = intent.getStringExtra(MediaSendActivity.EXTRA_MESSAGE)
                val mediaList = intent.getParcelableArrayListExtra<Media>(MediaSendActivity.EXTRA_MEDIA) ?: return
                val slideDeck = SlideDeck()
                for (media in mediaList) {
                    val mediaFilename: String? = media.filename
                    when {
                        MediaUtil.isVideoType(media.mimeType) -> { slideDeck.addSlide(VideoSlide(this, media.uri, mediaFilename, 0, media.caption))                            }
                        MediaUtil.isGif(media.mimeType)       -> { slideDeck.addSlide(GifSlide(this, media.uri, mediaFilename, 0, media.width, media.height, media.caption))   }
                        MediaUtil.isImageType(media.mimeType) -> { slideDeck.addSlide(ImageSlide(this, media.uri, mediaFilename, 0, media.width, media.height, media.caption)) }
                        else -> {
                            Log.d(TAG, "Asked to send an unexpected media type: '" + media.mimeType + "'. Skipping.")
                        }
                    }
                }
                sendAttachments(slideDeck.asAttachments(), body)
            }
        }
    }

    private fun prepMediaForSending(uri: Uri, type: AttachmentManager.MediaType): ListenableFuture<Boolean>  =  prepMediaForSending(uri, type, null, null)

    private fun prepMediaForSending(uri: Uri, type: AttachmentManager.MediaType, width: Int?, height: Int?): ListenableFuture<Boolean> {
        return attachmentManager.setMedia(glide, uri, type, MediaConstraints.getPushMediaConstraints(), width ?: 0, height ?: 0)
    }

    override fun startRecordingVoiceMessage() {
        Log.i(TAG, "Starting voice message recording at: ${System.currentTimeMillis()} --- ${binding.inputBar.voiceRecorderState}")
        binding.inputBar.voiceRecorderState = VoiceRecorderState.SettingUpToRecord

        if (Permissions.hasAll(this, Manifest.permission.RECORD_AUDIO)) {
            // Cancel any previous recording attempt
            audioRecorderHandle?.cancel()
            audioRecorderHandle = null

            audioRecorderHandle = recordAudio(lifecycleScope, this@ConversationActivityV2).also {
                it.addOnStartedListener { result ->
                    if (result.isSuccess) {
                        showVoiceMessageUI()
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                        voiceMessageStartTimestamp = System.currentTimeMillis()
                        binding.inputBar.voiceRecorderState = VoiceRecorderState.Recording

                        // Limit voice messages to 5 minute each
                        stopAudioHandler.postDelayed(stopVoiceMessageRecordingTask, 5.minutes.inWholeMilliseconds)
                    } else {
                        Log.e(TAG, "Error while starting voice message recording", result.exceptionOrNull())
                        hideVoiceMessageUI()
                        binding.inputBar.voiceRecorderState = VoiceRecorderState.Idle
                        Toast.makeText(
                            this@ConversationActivityV2,
                            R.string.audioUnableToRecord,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        } else {
            binding.inputBar.voiceRecorderState = VoiceRecorderState.Idle

            Permissions.with(this)
                .request(Manifest.permission.RECORD_AUDIO)
                .withPermanentDenialDialog(Phrase.from(applicationContext, R.string.permissionsMicrophoneAccessRequired)
                    .format().toString())
                .execute()
        }
    }

    private fun stopRecording(send: Boolean) {
        // When the record voice message button is released we always need to reset the UI and cancel
        // any further recording operation.
        hideVoiceMessageUI()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.inputBar.voiceRecorderState = VoiceRecorderState.Idle

        // Clear the audio session immediately for the next recording attempt
        val handle = audioRecorderHandle
        audioRecorderHandle = null
        stopAudioHandler.removeCallbacks(stopVoiceMessageRecordingTask)

        if (handle == null) {
            Log.w(TAG, "Audio recorder handle is null - cannot stop recording")
            return
        }

        if (!MediaUtil.voiceMessageMeetsMinimumDuration(System.currentTimeMillis() - voiceMessageStartTimestamp)) {
            handle.cancel()
            // If the voice message is too short, we show a toast and return early
            Log.w(TAG, "Voice message is too short: ${System.currentTimeMillis() - voiceMessageStartTimestamp}ms")
            voiceNoteTooShortToast.setText(applicationContext.getString(R.string.messageVoiceErrorShort))
            showVoiceMessageToastIfNotAlreadyVisible()
            return
        }

        // If we don't send, we'll cancel the audio recording
        if (!send) {
            handle.cancel()
            return
        }

        // If we do send, we will stop the audio recording, wait for it to complete successfully,
        // then send the audio message as an attachment.
        lifecycleScope.launch {
            try {
                val result = handle.stop()

                // Generate a filename from the current time such as: "Session-VoiceMessage_2025-01-08-152733.aac"
                val voiceMessageFilename = FilenameUtils.constructNewVoiceMessageFilename(applicationContext)

                val audioSlide = AudioSlide(this@ConversationActivityV2,
                    Uri.fromFile(result.file),
                    voiceMessageFilename,
                    result.length,
                    MediaTypes.AUDIO_MP4,
                    true,
                    result.duration.inWholeMilliseconds)

                val slideDeck = SlideDeck()
                slideDeck.addSlide(audioSlide)
                sendAttachments(slideDeck.asAttachments(), body = null, deleteAttachmentFilesAfterSave = true)

            } catch (ec: CancellationException) {
                // If we get cancelled then do nothing
                throw ec
            } catch (ec: Exception) {
                Log.e(TAG, "Error while recording", ec)
                Toast.makeText(this@ConversationActivityV2, R.string.audioUnableToRecord, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun sendVoiceMessage() {
        Log.i(TAG, "Sending voice message at: ${System.currentTimeMillis()}")

        stopRecording(true)
    }

    // Cancel voice message is called when the user is press-and-hold recording a voice message and then
    // slides the microphone icon left, or when they lock voice recording on but then later click Cancel.
    override fun cancelVoiceMessage() {
        stopRecording(false)
    }

    override fun selectMessages(messages: Set<MessageRecord>) {
        selectMessage(messages.first())
    }

    // Note: The messages in the provided set may be a single message, or multiple if there are a
    // group of selected messages.
    override fun deleteMessages(messages: Set<MessageRecord>) {
        viewModel.handleMessagesDeletion(messages)
        endActionMode()
    }

    override fun banUser(messages: Set<MessageRecord>) {
        showSessionDialog {
            title(R.string.banUser)
            text(
                Phrase.from(applicationContext, R.string.communityBanUserDescription)
                    .put(NAME_KEY, messages.first().individualRecipient.displayName())
                    .format()
            )
            dangerButton(R.string.theContinue) { viewModel.banUser(messages.first().individualRecipient.address); endActionMode() }
            cancelButton(::endActionMode)
        }
    }

    override fun unbanUser(messages: Set<MessageRecord>) {
        showSessionDialog {
            title(R.string.banUnbanUser)
            text(
                Phrase.from(applicationContext, R.string.communityUnbanUserDescription)
                    .put(NAME_KEY, messages.first().individualRecipient.displayName())
                    .format()
            )
            dangerButton(R.string.theContinue) { viewModel.unbanUser(messages.first().individualRecipient.address); endActionMode() }
            cancelButton(::endActionMode)
        }
    }

    override fun banAndDeleteAll(messages: Set<MessageRecord>) {
        showSessionDialog {
            title(R.string.banDeleteAll)
            text(R.string.communityBanDeleteDescription)
            dangerButton(R.string.theContinue) { viewModel.banAndDeleteAll(messages.first()); endActionMode() }
            cancelButton(::endActionMode)
        }
    }

    override fun copyMessages(messages: Set<MessageRecord>) {
        val sortedMessages = messages.sortedBy { it.dateSent }
        val messageSize = sortedMessages.size
        val builder = StringBuilder()
        val messageIterator = sortedMessages.iterator()
        while (messageIterator.hasNext()) {
            val message = messageIterator.next()
            val body = MentionUtilities.highlightMentions(
                recipientRepository = viewModel.recipientRepository,
                text = message.body,
                formatOnly = true, // no styling here, only text formatting
                context = this
            )

            if (TextUtils.isEmpty(body)) { continue }
            if (messageSize > 1) {
                val formattedTimestamp = dateUtils.getDisplayFormattedTimeSpanString(
                    message.timestamp
                )
                builder.append("$formattedTimestamp: ")
            }
            builder.append(body)
            if (messageIterator.hasNext()) {
                builder.append('\n')
            }
        }
        if (builder.isNotEmpty() && builder[builder.length - 1] == '\n') {
            builder.deleteCharAt(builder.length - 1)
        }
        val result = builder.toString()
        if (TextUtils.isEmpty(result)) { return }
        val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Message Content", result))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        endActionMode()
    }

    private fun copyAccountID(messages: Set<MessageRecord>) {
        val accountID = messages.first().individualRecipient.address.toString()
        val clip = ClipData.newPlainText("Account ID", accountID)
        val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(clip)
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        endActionMode()
    }

    override fun resyncMessage(messages: Set<MessageRecord>) {
        val accountId = loginStateRepository.getLocalNumber()
        scope.launch {
            messages.iterator().forEach { messageRecord ->
                runCatching {
                    resendMessageUtilities.resend(
                        accountId,
                        messageRecord,
                        viewModel.blindedPublicKey,
                        isResync = true
                    )
                }
            }
        }

        endActionMode()
    }

    override fun resendMessage(messages: Set<MessageRecord>) {
        val accountId = loginStateRepository.getLocalNumber()
        scope.launch {
            messages.iterator().forEach { messageRecord ->
                runCatching {
                    resendMessageUtilities.resend(
                        accountId,
                        messageRecord,
                        viewModel.blindedPublicKey
                    )
                }
            }
        }
        endActionMode()
    }

    private val handleMessageDetail = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result: ActivityResult ->
        val message = result.data?.let { IntentCompat.getParcelableExtra(it, MessageDetailActivity.MESSAGE_ID, MessageId::class.java) }
            ?.let(mmsSmsDb::getMessageById)

        val set = setOfNotNull(message)

        when (result.resultCode) {
            ON_REPLY -> reply(set)
            ON_RESEND -> resendMessage(set)
            ON_DELETE -> deleteMessages(set)
            ON_COPY -> copyMessages(set)
            ON_SAVE -> {
                if(message is MmsMessageRecord) saveAttachmentsIfPossible(setOf(message))
            }
        }
    }

    override fun showMessageDetail(messages: Set<MessageRecord>) {
        Intent(this, MessageDetailActivity::class.java)
            .apply { putExtra(MessageDetailActivity.MESSAGE_ID, messages.first().let {
                MessageId(it.id, it.isMms)
            }) }
            .let {
                handleMessageDetail.launch(it)
                overridePendingTransition(R.anim.slide_from_right, R.anim.slide_to_left)
            }

        endActionMode()
    }

    private fun saveAttachments(message: MmsMessageRecord) {
        val attachments: List<SaveAttachmentTask.Attachment> =
            message.slideDeck.slides
                .asSequence()
                .filter { s ->
                    s.uri != null && (s.hasImage() || s.hasVideo() || s.hasAudio() || s.hasDocument())
                }
                .map { s ->
                    SaveAttachmentTask.Attachment(s.uri!!, s.contentType, message.dateReceived, s.filename)
                }
                .toList()

        if (attachments.isNotEmpty()) {
            val saveTask = SaveAttachmentTask(this)
            saveTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR, *attachments.toTypedArray())
            if (!message.isOutgoing) sendMediaSavedNotification()
            return
        }
        // Implied else that there were no attachment(s)
        Toast.makeText(this, resources.getString(R.string.attachmentsSaveError), Toast.LENGTH_LONG).show()
    }

    private fun hasPermission(permission: String): Boolean {
        val result = ContextCompat.checkSelfPermission(this, permission)
        return result == PackageManager.PERMISSION_GRANTED
    }

    override fun saveAttachmentsIfPossible(messages: Set<MessageRecord>) {
        val message = messages.first() as MmsMessageRecord

        // Note: The save option is only added to the menu in ConversationReactionOverlay.getMenuActionItems
        // if the attachment has finished downloading, so we don't really have to check for message.isMediaPending
        // here - but we'll do it anyway and bail should that be the case as a defensive programming strategy.
        if (message.isMediaPending) {
            Log.w(TAG, "Somehow we were asked to download an attachment before it had finished downloading - aborting download.")
            return
        }

        // Before saving an attachment, regardless of Android API version or permissions, we always want to ensure
        // that we've warned the user just _once_ that any attachments they save can be accessed by other apps.
        val haveWarned = TextSecurePreferences.getHaveWarnedUserAboutSavingAttachments(this)
        if (haveWarned) {
            // On Android versions below 29 we require the WRITE_EXTERNAL_STORAGE permission to save attachments.
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                // Save the attachment(s) then bail if we already have permission to do so
                if (hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                    saveAttachments(message)
                    return
                } else {
                    /* If we don't have the permission then do nothing - which means we continue on to the SaveAttachmentTask part below where we ask for permissions */
                }
            } else {
                // On more modern versions of Android on API 30+ WRITE_EXTERNAL_STORAGE is no longer used and we can just
                // save files to the public directories like "Downloads", "Pictures" etc.
                saveAttachments(message)
                return
            }
        }

        // ..otherwise we must ask for it first (only on Android APIs up to 28).
        SaveAttachmentTask.showOneTimeWarningDialogOrSave(this) {
            Permissions.with(this)
                .request(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                .maxSdkVersion(Build.VERSION_CODES.P) // P is 28
                .withPermanentDenialDialog(Phrase.from(applicationContext, R.string.permissionsStorageDeniedLegacy)
                    .format().toString())
                .onAnyDenied {
                    endActionMode()

                    // If permissions were denied inform the user that we can't proceed without them and offer to take the user to Settings
                    showSessionDialog {
                        title(R.string.permissionsRequired)

                        val txt = Phrase.from(applicationContext, R.string.permissionsStorageDeniedLegacy)
                            .format().toString()
                        text(txt)

                        // Take the user directly to the settings app for Session to grant the permission if they
                        // initially denied it but then have a change of heart when they realise they can't
                        // proceed without it.
                        dangerButton(R.string.theContinue) {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            val uri = Uri.fromParts("package", packageName, null)
                            intent.setData(uri)
                            startActivity(intent)
                        }

                        button(R.string.cancel)
                    }
                }
                .onAllGranted {
                    endActionMode()
                    saveAttachments(message)
                }
                .execute()
        }
    }

    override fun reply(messages: Set<MessageRecord>) {
        val recipient = viewModel.recipient

        // hide search if open
        if(binding.searchBottomBar.isVisible) onSearchClosed()

        messages.firstOrNull()?.let { binding.inputBar.draftQuote(recipient, it, glide) }
        endActionMode()
    }

    override fun destroyActionMode() {
        this.actionMode = null
    }

    private fun sendMediaSavedNotification() {
        val recipient = viewModel.recipient
        if (recipient.isGroupOrCommunityRecipient) { return }
        val timestamp = snodeClock.currentTimeMillis()
        val kind = DataExtractionNotification.Kind.MediaSaved(timestamp)
        val message = DataExtractionNotification(kind)
        messageSender.send(message, recipient.address)
    }

    private fun endActionMode() {
        actionMode?.finish()
        actionMode = null
    }
    // endregion

    // region General
    private fun getMessageBody(): String {
        return mentionViewModel.normalizeMessageBody()
    }
    // endregion

    // region Search
    private fun setUpSearchResultObserver() {
        searchViewModel.searchResults.observe(this) { result ->
            if (result == null) return@observe

            val query = searchViewModel.searchQuery.value

            try {
                val results = result.getResults()
                val size = results.size
                val position = result.position

                if (position in 0 until size) {
                    results[position]?.let { message ->
                        if (!gotoMessageById(message.messageId, smoothScroll = false, highlight = true)) {
                            searchViewModel.onMissingResult()
                        }
                    }
                }

                binding.searchBottomBar.setData(position, size, query)
            } catch (e: android.database.StaleDataException) {
                binding.searchBottomBar.setData(0, 0, query)
            }
        }
    }

    fun onSearchOpened() {
        viewModel.onSearchOpened()
        searchViewModel.onSearchOpened()
        binding.searchBottomBar.setData(
            0,
            0,
            searchViewModel.searchQuery.value
        )
    }

    fun onSearchClosed() {
        viewModel.onSearchClosed()
        searchViewModel.onSearchClosed()
    }

    fun onSearchQueryUpdated(query: String) {
        viewModel.threadId?.let {  threadId ->
            binding.searchBottomBar.showLoading()
            searchViewModel.onQueryUpdated(query, threadId)
            adapter.onSearchQueryUpdated(query.takeUnless { it.length < 2 })
        }
    }

    override fun onSearchMoveUpPressed() {
        this.searchViewModel.onMoveUp()
    }

    override fun onSearchMoveDownPressed() {
        this.searchViewModel.onMoveDown()
    }

    // endregion

    inner class ReactionsToolbarListener constructor(val message: MessageRecord) : OnActionSelectedListener {

        override fun onActionSelected(action: ConversationReactionOverlay.Action) {
            val selectedItems = setOf(message)
            when (action) {
                ConversationReactionOverlay.Action.REPLY -> reply(selectedItems)
                ConversationReactionOverlay.Action.RESYNC -> resyncMessage(selectedItems)
                ConversationReactionOverlay.Action.RESEND -> resendMessage(selectedItems)
                ConversationReactionOverlay.Action.DOWNLOAD -> saveAttachmentsIfPossible(selectedItems)
                ConversationReactionOverlay.Action.COPY_MESSAGE -> copyMessages(selectedItems)
                ConversationReactionOverlay.Action.VIEW_INFO -> showMessageDetail(selectedItems)
                ConversationReactionOverlay.Action.SELECT -> selectMessages(selectedItems)
                ConversationReactionOverlay.Action.DELETE -> deleteMessages(selectedItems)
                ConversationReactionOverlay.Action.BAN_AND_DELETE_ALL -> banAndDeleteAll(selectedItems)
                ConversationReactionOverlay.Action.BAN_USER -> banUser(selectedItems)
                ConversationReactionOverlay.Action.UNBAN_USER -> unbanUser(selectedItems)
                ConversationReactionOverlay.Action.COPY_ACCOUNT_ID -> copyAccountID(selectedItems)
            }
        }
    }
}
