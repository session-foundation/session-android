package org.thoughtcrime.securesms.conversation.v2.messages

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.text.Spannable
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.URLSpan
import android.util.AttributeSet
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.core.text.getSpans
import androidx.core.text.toSpannable
import androidx.core.view.children
import androidx.core.view.isVisible
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestManager
import dagger.hilt.android.AndroidEntryPoint
import network.loki.messenger.R
import network.loki.messenger.databinding.ViewVisibleMessageContentBinding
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.session.libsession.messaging.sending_receiving.attachments.AttachmentState
import org.session.libsession.messaging.sending_receiving.attachments.DatabaseAttachment
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.ThemeUtil
import org.session.libsession.utilities.applyCollapsedEllipsisMinWidth
import org.session.libsession.utilities.clearCollapsedMinWidth
import org.session.libsession.utilities.getColorFromAttr
import org.session.libsession.utilities.modifyLayoutParams
import org.session.libsession.utilities.needsCollapsing
import org.session.libsession.utilities.recipients.Recipient
import org.session.libsession.utilities.recipients.displayName
import org.thoughtcrime.securesms.audio.model.PlayableAudioMapper
import org.thoughtcrime.securesms.conversation.v2.ConversationActivityV2
import org.thoughtcrime.securesms.conversation.v2.Util.addUrlSpansWithAutolink
import org.thoughtcrime.securesms.conversation.v2.messages.AttachmentControlView.AttachmentType.AUDIO
import org.thoughtcrime.securesms.conversation.v2.messages.AttachmentControlView.AttachmentType.DOCUMENT
import org.thoughtcrime.securesms.conversation.v2.messages.AttachmentControlView.AttachmentType.IMAGE
import org.thoughtcrime.securesms.conversation.v2.messages.AttachmentControlView.AttachmentType.VIDEO
import org.thoughtcrime.securesms.conversation.v2.messages.AttachmentControlView.AttachmentType.VOICE
import org.thoughtcrime.securesms.conversation.v2.utilities.MentionUtilities
import org.thoughtcrime.securesms.conversation.v2.utilities.ModalURLSpan
import org.thoughtcrime.securesms.conversation.v2.utilities.TextUtilities.getIntersectedModalSpans
import org.thoughtcrime.securesms.database.RecipientRepository
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.database.model.MmsMessageRecord
import org.thoughtcrime.securesms.mms.PartAuthority
import org.thoughtcrime.securesms.util.GlowViewUtilities
import org.thoughtcrime.securesms.util.SearchUtil
import org.thoughtcrime.securesms.util.getAccentColor
import java.util.Locale
import javax.inject.Inject
import kotlin.math.roundToInt

@AndroidEntryPoint
class VisibleMessageContentView : ConstraintLayout {
    private val binding: ViewVisibleMessageContentBinding by lazy { ViewVisibleMessageContentBinding.bind(this) }
    var onContentDoubleTap: (() -> Unit)? = null
    var delegate: VisibleMessageViewDelegate? = null

    private val MAX_COLLAPSED_LINE_COUNT = 25

    @Inject
    lateinit var recipientRepository: RecipientRepository

    // region Lifecycle
    constructor(context: Context) : super(context)
    constructor(context: Context, attrs: AttributeSet) : super(context, attrs)
    constructor(context: Context, attrs: AttributeSet, defStyleAttr: Int) : super(context, attrs, defStyleAttr)
    // endregion

    // region Updating
    fun bind(
        message: MessageRecord,
        isStartOfMessageCluster: Boolean = true,
        isEndOfMessageCluster: Boolean = true,
        glide: RequestManager = Glide.with(this),
        thread: Recipient,
        searchQuery: String? = null,
        downloadPendingAttachment: (DatabaseAttachment) -> Unit,
        retryFailedAttachments: (List<DatabaseAttachment>) -> Unit,
        confirmCommunityJoin: (String, String) -> Unit,
        confirmAttachmentDownload: (DatabaseAttachment)->Unit,
        suppressThumbnails: Boolean = false,
        isTextExpanded: Boolean = false,
        onTextExpanded: ((MessageId) -> Unit)? = null
    ) {
        // Background
        val color = if (message.isOutgoing) context.getAccentColor()
        else context.getColorFromAttr(R.attr.message_received_background_color)
        binding.contentParent.mainColor = color
        binding.documentView.root.backgroundTintList = ColorStateList.valueOf(color)
        binding.voiceMessageView.root.backgroundTintList = ColorStateList.valueOf(color)
        binding.contentParent.cornerRadius = resources.getDimension(R.dimen.message_corner_radius)

        // we considered all media downloaded if all are done, barring potential 404s.
        // Meaning if the one or all attachments are 404 we consider the overall attachment expired
        // But in the case of random errors where one image in a set of many somehow reaches a 404 state
        // we still want the rest of the images to show up as downloaded
        val hasExpired = haveAttachmentsExpired(message)
        val mediaDownloaded = !hasExpired && // it is not done if ALL attachments have expired
                message is MmsMessageRecord &&
                // we filter out potential expiry in the set, which would be rare errors, and consider the rest
                message.slideDeck.asAttachments().filter { it.transferState != AttachmentState.EXPIRED.value }.all { it.isDone }
        val mediaInProgress = message is MmsMessageRecord && message.slideDeck.asAttachments().any { it.isInProgress }
        val hasFailed = message is MmsMessageRecord && message.slideDeck.asAttachments().any { it.isFailed }
        val overallAttachmentState = when {
            mediaDownloaded -> AttachmentState.DONE
            hasExpired -> AttachmentState.EXPIRED
            hasFailed -> AttachmentState.FAILED
            mediaInProgress -> AttachmentState.DOWNLOADING
            else -> AttachmentState.PENDING
        }

        val databaseAttachments = (message as? MmsMessageRecord)?.slideDeck?.asAttachments()?.filterIsInstance<DatabaseAttachment>()

        // reset visibilities / containers
        onContentClick.clear()
        // The album is hidden below and only shown again by an image message, so its cells are
        // kept: AlbumThumbnailView reuses them when the album needs the same layout (one, two, or
        // three or more images), and a cell already showing a slide doesn't load it again.
        onContentDoubleTap = null

        if (message.isDeleted || message.isUnsupportedMessage) {
            binding.contentParent.isVisible = true
            binding.deletedMessageView.root.isVisible = true
            if (message.isUnsupportedMessage) {
                binding.deletedMessageView.root.bindUnsupported(getTextColor(context, message))
            } else {
                binding.deletedMessageView.root.bind(message, getTextColor(context, message))
            }
            binding.bodyTextView.isVisible = false
            binding.readMore.isVisible = false
            binding.quoteView.root.isVisible = false
            binding.linkPreviewView.root.isVisible = false
            binding.voiceMessageView.root.isVisible = false
            binding.documentView.root.isVisible = false
            binding.albumThumbnailView.root.isVisible = false
            binding.openGroupInvitationView.root.isVisible = false
            binding.attachmentControlView.root.isVisible = false
            return
        } else {
            binding.deletedMessageView.root.isVisible = false
        }

        // Note: Need to clear the body to prevent the message bubble getting incorrectly
        // sized based on text content from a recycled view
        binding.bodyTextView.text = null
        binding.quoteView.root.isVisible = message is MmsMessageRecord && message.quote != null
        // if a quote is by itself we should add bottom padding
        binding.quoteView.root.setPadding(
            binding.quoteView.root.paddingStart,
            binding.quoteView.root.paddingTop,
            binding.quoteView.root.paddingEnd,
            if(message.body.isNotEmpty()) 0 else
                context.resources.getDimensionPixelSize(R.dimen.message_spacing)
        )
        binding.linkPreviewView.root.isVisible = message is MmsMessageRecord && message.linkPreviews.isNotEmpty()
        binding.attachmentControlView.root.isVisible = false
        binding.voiceMessageView.root.isVisible = false
        binding.documentView.root.isVisible = false
        binding.albumThumbnailView.root.isVisible = false
        binding.openGroupInvitationView.root.isVisible = message.isOpenGroupInvitation

        var hideBody = false

        if (message is MmsMessageRecord && message.quote != null) {
            binding.quoteView.root.isVisible = true
            val quote = message.quote!!
            val quoteText = if (quote.isOriginalMissing) {
                context.getString(R.string.messageErrorOriginal)
            } else {
                quote.text
            }
            binding.quoteView.root.bind(quote.author, quoteText, quote.attachment, thread,
                message.isOutgoing, message.isOpenGroupInvitation, message.threadId,
                quote.isOriginalMissing, glide)
            onContentClick.add { event ->
                val r = Rect()
                binding.quoteView.root.getGlobalVisibleRect(r)
                if (r.contains(event.rawX.roundToInt(), event.rawY.roundToInt())) {
                    delegate?.gotoMessageByTimestamp(timestamp = quote.id, smoothScroll = true, highlight = true)
                }
            }
        }

        if (message is MmsMessageRecord) {
            databaseAttachments?.forEach { attach ->
                downloadPendingAttachment(attach)
            }
            message.linkPreviews.forEach { preview ->
                val previewThumbnail = preview.thumbnail as? DatabaseAttachment ?: return@forEach
                downloadPendingAttachment(previewThumbnail)
            }
        }

        when {
            // LINK PREVIEW
            message is MmsMessageRecord && message.linkPreviews.isNotEmpty() -> {
                binding.linkPreviewView.root.bind(message, glide, isStartOfMessageCluster, isEndOfMessageCluster)
                onContentClick.add { event -> binding.linkPreviewView.root.calculateHit(event) }

                // When in a link preview ensure the bodyTextView can expand to the full width
                binding.bodyTextView.maxWidth = binding.linkPreviewView.root.layoutParams.width
            }

            // AUDIO
            message is MmsMessageRecord && message.slideDeck.audioSlide != null -> {

                // Show any text message associated with the audio message (which may be a voice clip - but could also be a mp3 or such)
                hideBody = false

                // Audio attachment
                if (overallAttachmentState == AttachmentState.DONE || message.isOutgoing) {
                    binding.voiceMessageView.root.isVisible = true
                    binding.voiceMessageView.root.delegate = context as? ConversationActivityV2
                    val sender = if(message.isOutgoing){
                        recipientRepository.getSelf()
                    } else message.individualRecipient

                    val audioSlide = message.slideDeck.audioSlide!!
                    val playable = PlayableAudioMapper.fromAudioSlide(
                        slide = audioSlide,
                        messageId = message.messageId ,
                        thread = thread.address as Address.Conversable,
                        senderName = sender.displayName(),
                        senderAvatar = sender.avatar
                    )

                    binding.voiceMessageView.root.bind(
                        playable = playable,
                        message = message
                    )

                    binding.attachmentControlView.root.isVisible = false
                } else {
                    val attachment = message.slideDeck.audioSlide?.asAttachment() as? DatabaseAttachment
                    attachment?.let {
                        showAttachmentControl(
                            thread = thread,
                            message = message,
                            attachments = listOf(it),
                            type = if (it.isVoiceNote) VOICE
                            else AUDIO,
                            overallAttachmentState,
                            retryFailedAttachments = retryFailedAttachments,
                            confirmAttachmentDownload = confirmAttachmentDownload
                        )
                    }
                }
            }

            //todo: ATTACHMENT should the glowView encompass the whole message instead of just the body? Currently tapped quotes only highlight text messages, not images nor attachment control

            // DOCUMENT
            message is MmsMessageRecord && message.slideDeck.documentSlide != null -> {
                // Show any message that came with the attached document
                hideBody = false

                // Document attachment
                if (overallAttachmentState == AttachmentState.DONE  || message.isOutgoing) {
                    binding.attachmentControlView.root.isVisible = false

                    binding.documentView.root.isVisible = true
                    binding.documentView.root.bind(message, getTextColor(context, message))

                    message.slideDeck.documentSlide?.let { slide ->
                        if(!mediaInProgress) { // do not attempt to open a doc in progress of downloading
                            onContentClick.add {
                                // An outgoing document is shown without waiting for DONE, so its
                                // part may have no data to open.
                                val uri = slide.uri
                                if (uri == null) {
                                    Log.w("VisibleMessageContentView", "Document has no data URI")
                                    Toast.makeText(
                                        context,
                                        R.string.attachmentsErrorOpen,
                                        Toast.LENGTH_LONG
                                    ).show()
                                    return@add
                                }

                                // open the document when tapping it
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW)
                                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    intent.setDataAndType(
                                        PartAuthority.getAttachmentPublicUri(uri),
                                        slide.contentType
                                    )

                                    context.startActivity(intent)
                                } catch (e: ActivityNotFoundException) {
                                    Log.e("VisibleMessageContentView", "Error opening document", e)
                                    Toast.makeText(
                                        context,
                                        R.string.attachmentsErrorOpen,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    }
                } else {
                    (message.slideDeck.documentSlide?.asAttachment() as? DatabaseAttachment)?.let {
                        showAttachmentControl(
                            thread = thread,
                            message = message,
                            attachments = listOf(it),
                            type = DOCUMENT,
                            overallAttachmentState,
                            retryFailedAttachments = retryFailedAttachments,
                            confirmAttachmentDownload = confirmAttachmentDownload
                        )
                    }
                }
            }

            // IMAGE / VIDEO
            message is MmsMessageRecord && message.slideDeck.asAttachments().isNotEmpty() -> {
                hideBody = false

                if (overallAttachmentState == AttachmentState.DONE || message.isOutgoing) {
                    if(!suppressThumbnails) { // suppress thumbnail should hide the image, but we still want to show the attachment control if the state demands it

                        binding.attachmentControlView.root.isVisible = false

                        // isStart and isEnd of cluster needed for calculating the mask for full bubble image groups
                        // bind after add view because views are inflated and calculated during bind
                        binding.albumThumbnailView.root.isVisible = true
                        binding.albumThumbnailView.root.bind(
                            glideRequests = glide,
                            message = message,
                            isStart = isStartOfMessageCluster,
                            isEnd = isEndOfMessageCluster
                        )
                        binding.albumThumbnailView.root.modifyLayoutParams<LayoutParams> {
                            horizontalBias = if (message.isOutgoing) 1f else 0f
                        }
                        onContentClick.add { event ->
                            binding.albumThumbnailView.root.calculateHitObject(
                                event,
                                message,
                                thread.address as Address.Conversable,
                                downloadPendingAttachment
                            )
                        }
                    }
                } else {
                    databaseAttachments?.let {
                        showAttachmentControl(
                            thread = thread,
                            message = message,
                            attachments = it,
                            type = if (message.slideDeck.hasVideo()) VIDEO
                            else IMAGE,
                            state = overallAttachmentState,
                            retryFailedAttachments = retryFailedAttachments,
                            confirmAttachmentDownload = confirmAttachmentDownload
                        )
                    }
                }
            }
            message.isOpenGroupInvitation -> {
                hideBody = true
                binding.openGroupInvitationView.root.bind(message, getTextColor(context, message))
                onContentClick.add {
                    binding.openGroupInvitationView.root.getCommunityInviteData()?.let{
                        confirmCommunityJoin(it.first, it.second)
                    }
                }
            }
        }

        binding.bodyTextView.isVisible = message.body.isNotEmpty() && !hideBody
        // set a max lines
        binding.bodyTextView.maxLines = if(isTextExpanded) Int.MAX_VALUE else MAX_COLLAPSED_LINE_COUNT

        binding.readMore.isVisible = false

        binding.contentParent.apply { isVisible = children.any { it.isVisible } }

        if (message.body.isNotEmpty() && !hideBody) {
            val color = getTextColor(context, message)
            binding.bodyTextView.setTextColor(color)
            binding.bodyTextView.setLinkTextColor(color)
            val body = getBodySpans(context, message, searchQuery)
            binding.bodyTextView.text = body
            onContentClick.add { e: MotionEvent ->
                binding.bodyTextView.getIntersectedModalSpans(e).iterator().forEach { span ->
                    span.onClick(binding.bodyTextView)
                }
            }

            // if the text was already manually expanded, we can skip this logic
            if(!isTextExpanded && binding.bodyTextView.needsCollapsing(
                    availableWidthPx = binding.bodyTextView.maxWidth,
                    maxLines = MAX_COLLAPSED_LINE_COUNT)
            ){
                binding.bodyTextView.applyCollapsedEllipsisMinWidth( binding.bodyTextView.maxWidth)
                // show the "Read mode" button
                binding.readMore.setTextColor(color)
                binding.readMore.isVisible = true

                // add read more click listener
                val readMoreClickHandler: (MotionEvent) -> Unit = { event ->
                    val r = Rect()
                    binding.readMore.getGlobalVisibleRect(r)
                    if (r.contains(event.rawX.roundToInt(), event.rawY.roundToInt())) {
                        binding.bodyTextView.maxLines = Int.MAX_VALUE
                        binding.bodyTextView.clearCollapsedMinWidth()
                        binding.readMore.isVisible = false
                        onTextExpanded?.invoke(message.messageId) // Notify that text was expanded
                    }
                }
                onContentClick.add(readMoreClickHandler)
            } else {
                binding.bodyTextView.clearCollapsedMinWidth()
                binding.readMore.isVisible = false
            }
        }

        // handle bias for our views
        val bias = if (message.isOutgoing) 1f else 0f
        binding.contentParent.modifyLayoutParams<LayoutParams> {
            horizontalBias = bias
        }

        binding.documentView.root.modifyLayoutParams<LayoutParams> {
            horizontalBias = bias
        }

        binding.voiceMessageView.root.modifyLayoutParams<LayoutParams> {
            horizontalBias = bias
        }

        binding.attachmentControlView.root.modifyLayoutParams<LayoutParams> {
            horizontalBias = bias
        }
    }

    private fun showAttachmentControl(
        thread: Recipient,
        message: MmsMessageRecord,
        attachments: List<DatabaseAttachment>,
        type: AttachmentControlView.AttachmentType,
        state: AttachmentState,
        retryFailedAttachments: (List<DatabaseAttachment>) -> Unit,
        confirmAttachmentDownload: (DatabaseAttachment)->Unit
    ){
        binding.attachmentControlView.root.isVisible = true
        binding.albumThumbnailView.root.clearViews()

        binding.attachmentControlView.root.bind(
            attachmentType = type,
            textColor = getTextColor(context,message),
            state = state,
            allMessageAttachments = message.slideDeck.slides
        )

        when(state) {
            // While downloads haven't been enabled for this convo, show a confirmation dialog
            AttachmentState.PENDING -> {
                onContentClick.add {
                    if (thread.autoDownloadAttachments != true) {
                        confirmAttachmentDownload(attachments.first())
                    }
                }
            }

            // Attempt to redownload a failed attachment on tap
            AttachmentState.FAILED -> {
                onContentClick.add {
                    retryFailedAttachments(attachments)
                }
            }

            // no click actions for other cases
            else -> {}
        }
    }

    private fun haveAttachmentsExpired(message: MessageRecord): Boolean =
    // expired attachments are for Mms records only
    message is MmsMessageRecord &&
            // with a state marked as expired
            (message.slideDeck.asAttachments().all { it.transferState == AttachmentState.EXPIRED.value } ||
            // with a state marked as downloaded yet without a URI attached
            (!message.hasAttachmentUri() && message.slideDeck.asAttachments().all { it.isDone }))

    private val onContentClick: MutableList<((event: MotionEvent) -> Unit)> = mutableListOf()

    fun onContentClick(event: MotionEvent) {
        onContentClick.forEach { clickHandler -> clickHandler.invoke(event) }
    }

    private fun ViewVisibleMessageContentBinding.barrierViewsGone(): Boolean =
        listOf<View>(albumThumbnailView.root, linkPreviewView.root, voiceMessageView.root, quoteView.root).none { it.isVisible }

    fun recycle() {
        binding.voiceMessageView.root.recycle()
        arrayOf(
            binding.deletedMessageView.root,
            binding.attachmentControlView.root,
            binding.voiceMessageView.root,
            binding.openGroupInvitationView.root,
            binding.documentView.root,
            binding.quoteView.root,
            binding.linkPreviewView.root,
            binding.albumThumbnailView.root,
            binding.bodyTextView
        ).forEach { view: View -> view.isVisible = false }
    }

    fun playVoiceMessage() {
        binding.voiceMessageView.root.onPlayPauseClicked()
    }

    fun playHighlight() {
        // Show the highlight colour immediately then slowly fade out
        val targetColor = if (ThemeUtil.isDarkTheme(context)) context.getAccentColor() else resources.getColor(R.color.black, context.theme)
        val startColor = ColorUtils.setAlphaComponent(targetColor, (0.5f * 255).toInt())
        val endColor = ColorUtils.setAlphaComponent(targetColor, 0)
        binding.contentParent.numShadowRenders = if (ThemeUtil.isDarkTheme(context)) 3 else 1
        binding.contentParent.sessionShadowColor = targetColor
        GlowViewUtilities.animateShadowColorChange(binding.contentParent, startColor, endColor, 1600)
    }

    fun getBodySpans(context: Context, message: MessageRecord, searchQuery: String?): Spannable {
        var body = message.body.toSpannable()

        body = MentionUtilities.highlightMentions(
            recipientRepository = recipientRepository,
            text = body,
            isOutgoingMessage = message.isOutgoing,
            context = context
        )
        body = SearchUtil.getHighlightedSpan(Locale.getDefault(),
            {
                BackgroundColorSpan(context.getColorFromAttr(R.attr.colorPrimary))
            }, body, searchQuery)
        body = SearchUtil.getHighlightedSpan(Locale.getDefault(),
            {
                ForegroundColorSpan(context.getColorFromAttr(android.R.attr.textColorPrimary))
            }, body, searchQuery)

        body.addUrlSpansWithAutolink()
        // replace URLSpans with ModalURLSpans
        body.getSpans<URLSpan>(0, body.length).toList().forEach { urlSpan ->
            val updatedUrl = urlSpan.url.toHttpUrlOrNull()?.toString() ?: urlSpan.url
            val replacementSpan = ModalURLSpan(updatedUrl) { url ->
                val activity = context as? ConversationActivityV2
                activity?.handleLink(url)
            }
            val start = body.getSpanStart(urlSpan)
            val end = body.getSpanEnd(urlSpan)
            val flags = body.getSpanFlags(urlSpan)
            body.removeSpan(urlSpan)
            body.setSpan(replacementSpan, start, end, flags)
        }

        return body
    }

    // endregion

    // region Convenience
    companion object {

        @ColorInt
        fun getTextColor(context: Context, message: MessageRecord): Int = context.getColorFromAttr(
            if (message.isOutgoing) R.attr.message_sent_text_color else R.attr.message_received_text_color
        )
    }
    // endregion
}
