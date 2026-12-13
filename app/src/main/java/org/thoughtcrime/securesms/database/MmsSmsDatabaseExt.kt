package org.thoughtcrime.securesms.database

import android.database.Cursor
import androidx.annotation.VisibleForTesting
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.withUserConfigs
import org.thoughtcrime.securesms.database.model.MessageId
import org.thoughtcrime.securesms.database.model.MessageRecord
import org.thoughtcrime.securesms.util.get

object MmsSmsDatabaseExt {
    // The query parts that fetch all reactions for a given message, and group them into a JSON array
    //language=roomsql
    private const val REACTIONS_QUERY_PARTS = """
        SELECT json_group_array(
            json_object(
                '${ReactionDatabase.ROW_ID}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.ROW_ID},
                '${ReactionDatabase.MESSAGE_ID}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.MESSAGE_ID},
                '${ReactionDatabase.IS_MMS}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.IS_MMS}, 
                '${ReactionDatabase.AUTHOR_ID}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.AUTHOR_ID}, 
                '${ReactionDatabase.EMOJI}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.EMOJI}, 
                '${ReactionDatabase.SERVER_ID}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.SERVER_ID}, 
                '${ReactionDatabase.COUNT}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.COUNT}, 
                '${ReactionDatabase.SORT_ID}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.SORT_ID}, 
                '${ReactionDatabase.DATE_SENT}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.DATE_SENT}, 
                '${ReactionDatabase.DATE_RECEIVED}', ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.DATE_RECEIVED}
            )
        )
        FROM ${ReactionDatabase.TABLE_NAME}
        """

    // Subquery to grab sms' server hash
    //language=roomsql
    private const val SMS_HASH_QUERY = """
        SELECT server_hash
        FROM ${LokiMessageDatabase.smsHashTable} sms_hash
        WHERE sms_hash.message_id = ${SmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID}
    """

    // Subquery to grab mms' server hash
    //language=roomsql
    private const val MMS_HASH_QUERY = """
        SELECT server_hash
        FROM ${LokiMessageDatabase.mmsHashTable} mms_hash
        WHERE mms_hash.message_id = ${MmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID}
    """

    /**
     * Build a combined query to fetch both MMS and SMS messages in one go, the high level idea is to
     * use a UNION between two SELECT statements, one for MMS and one for SMS. And they will need
     * to have the same projection so we'll also do some aliasing on them. This can be illustrated as:
     *
     * For each message, we will perform sub-query to reaction/attachment database to query the relevant
     * data. We try not to use JOIN as they screw up performance by impacting the index selection.
     *
     * ```sqlite
     * SELECT sms_fields,
     *  (query reaction table) AS reactions,
     *  NULL AS attachments,
     *  (query hash table) AS server_hash
     * FROM sms
     *
     * UNION ALL
     *
     * SELECT
     *  mms_fields,
     *  (query reaction table) AS reactions,
     *  (query attachment table) AS attachments,
     *  (query hash table) AS server_hash
     * FROM mms
     * ```
     */
    private fun buildMmsSmsCombinedQuery(
        projection: String,
        selection: String?,
        includeReactions: Boolean,
        reactionSelection: String?,
        order: String?,
        limit: String?,
        querySms: Boolean = true,
        queryMms: Boolean = true,
    ): String {
        require(querySms || queryMms) {
            "At least one of querySms or queryMms must be true"
        }

        // Custom where statement for reactions if provided
        val additionalReactionSelection = reactionSelection?.let { " AND ($it)" }.orEmpty()

        // If reactions are not requested, we just return an empty JSON array
        val smsReactionQuery = if (includeReactions) {
            """($REACTIONS_QUERY_PARTS 
            WHERE 
                ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.MESSAGE_ID} = ${SmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID} 
                AND NOT ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.IS_MMS}
                $additionalReactionSelection)"""
        } else {
            "'[]'"
        }

        val whereStatement = selection?.let { "WHERE $it" }.orEmpty()

        // The main query for SMS messages
        val smsQuery = if (querySms) """
        SELECT
            ${SmsDatabase.DATE_SENT} AS ${MmsSmsColumns.NORMALIZED_DATE_SENT},
            ${SmsDatabase.DATE_RECEIVED} AS ${MmsSmsColumns.NORMALIZED_DATE_RECEIVED},
            ${MmsSmsColumns.ID},
            'SMS::' || ${MmsSmsColumns.ID} || '::' || ${SmsDatabase.DATE_SENT} AS ${MmsSmsColumns.UNIQUE_ROW_ID},
            NULL AS ${AttachmentDatabase.ATTACHMENT_JSON_ALIAS},
            $smsReactionQuery AS ${ReactionDatabase.REACTION_JSON_ALIAS},
            ${SmsDatabase.BODY},
            NULL AS ${MmsSmsColumns.MESSAGE_CONTENT},
            ${MmsSmsColumns.READ},
            ${MmsSmsColumns.THREAD_ID},
            ${SmsDatabase.TYPE},
            ${SmsDatabase.ADDRESS},
            NULL AS ${MmsDatabase.MESSAGE_TYPE},
            NULL AS ${MmsDatabase.MESSAGE_BOX},
            ${SmsDatabase.STATUS},
            NULL AS ${MmsDatabase.MESSAGE_SIZE},
            NULL AS ${MmsDatabase.EXPIRY},
            NULL AS ${MmsDatabase.STATUS},
            ${MmsSmsColumns.DELIVERY_RECEIPT_COUNT},
            ${MmsSmsColumns.READ_RECEIPT_COUNT},
            ${MmsSmsColumns.EXPIRES_IN},
            ${MmsSmsColumns.EXPIRE_STARTED},
            ${MmsSmsColumns.NOTIFIED},
            '${MmsSmsDatabase.SMS_TRANSPORT}' AS ${MmsSmsDatabase.TRANSPORT},
            NULL AS ${MmsDatabase.QUOTE_ID},
            NULL AS ${MmsDatabase.QUOTE_AUTHOR},
            NULL AS ${MmsDatabase.QUOTE_BODY},
            NULL AS ${MmsDatabase.QUOTE_MISSING},
            NULL AS ${MmsDatabase.QUOTE_ATTACHMENT},
            NULL AS ${MmsDatabase.LINK_PREVIEWS},
            ${MmsSmsColumns.HAS_MENTION},
            ($SMS_HASH_QUERY) AS ${MmsSmsColumns.SERVER_HASH},
            ${MmsSmsColumns.PRO_MESSAGE_FEATURES},
            ${MmsSmsColumns.PRO_PROFILE_FEATURES},
            ${MmsSmsColumns.IS_OUTGOING}
        FROM ${SmsDatabase.TABLE_NAME}
        $whereStatement
    """ else null

        // The subquery that fetches all attachments for a given MMS message, and group them into a JSON array
        val attachmentQuery = """
        SELECT json_group_array(
            json_object(
                '${AttachmentDatabase.ROW_ID}', a.${AttachmentDatabase.ROW_ID}, 
                '${AttachmentDatabase.UNIQUE_ID}', a.${AttachmentDatabase.UNIQUE_ID}, 
                '${AttachmentDatabase.MMS_ID}', a.${AttachmentDatabase.MMS_ID},
                '${AttachmentDatabase.SIZE}', a.${AttachmentDatabase.SIZE}, 
                '${AttachmentDatabase.FILE_NAME}', a.${AttachmentDatabase.FILE_NAME}, 
                '${AttachmentDatabase.DATA}', a.${AttachmentDatabase.DATA}, 
                '${AttachmentDatabase.THUMBNAIL}', a.${AttachmentDatabase.THUMBNAIL}, 
                '${AttachmentDatabase.CONTENT_TYPE}', a.${AttachmentDatabase.CONTENT_TYPE}, 
                '${AttachmentDatabase.CONTENT_LOCATION}', a.${AttachmentDatabase.CONTENT_LOCATION}, 
                '${AttachmentDatabase.FAST_PREFLIGHT_ID}', a.${AttachmentDatabase.FAST_PREFLIGHT_ID}, 
                '${AttachmentDatabase.VOICE_NOTE}', a.${AttachmentDatabase.VOICE_NOTE}, 
                '${AttachmentDatabase.WIDTH}', a.${AttachmentDatabase.WIDTH}, 
                '${AttachmentDatabase.HEIGHT}', a.${AttachmentDatabase.HEIGHT}, 
                '${AttachmentDatabase.QUOTE}', a.${AttachmentDatabase.QUOTE}, 
                '${AttachmentDatabase.CONTENT_DISPOSITION}', a.${AttachmentDatabase.CONTENT_DISPOSITION}, 
                '${AttachmentDatabase.NAME}', a.${AttachmentDatabase.NAME}, 
                '${AttachmentDatabase.TRANSFER_STATE}', a.${AttachmentDatabase.TRANSFER_STATE}, 
                '${AttachmentDatabase.CAPTION}', a.${AttachmentDatabase.CAPTION}, 
                '${AttachmentDatabase.STICKER_PACK_ID}', a.${AttachmentDatabase.STICKER_PACK_ID}, 
                '${AttachmentDatabase.STICKER_PACK_KEY}', a.${AttachmentDatabase.STICKER_PACK_KEY}, 
                '${AttachmentDatabase.AUDIO_DURATION}', ifnull(a.${AttachmentDatabase.AUDIO_DURATION}, -1), 
                '${AttachmentDatabase.STICKER_ID}', a.${AttachmentDatabase.STICKER_ID}
            )
        )
        FROM ${AttachmentDatabase.TABLE_NAME} AS a
        WHERE a.${AttachmentDatabase.MMS_ID} = ${MmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID}
    """

        // Custom where statement for reactions if provided
        val mmsReactionQuery = if (includeReactions) {
            """($REACTIONS_QUERY_PARTS 
            WHERE 
                ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.MESSAGE_ID} = ${MmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID} 
                AND ${ReactionDatabase.TABLE_NAME}.${ReactionDatabase.IS_MMS}
                $additionalReactionSelection)"""
        } else {
            "'[]'"
        }

        // The main query for MMS messages
        val mmsQuery = if (queryMms) """
        SELECT
            ${MmsDatabase.DATE_SENT} AS ${MmsSmsColumns.NORMALIZED_DATE_SENT},
            ${MmsDatabase.DATE_RECEIVED} AS ${MmsSmsColumns.NORMALIZED_DATE_RECEIVED},
            ${MmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID} AS ${MmsSmsColumns.ID},
            'MMS::' || ${MmsDatabase.TABLE_NAME}.${MmsSmsColumns.ID} || '::' || ${MmsDatabase.DATE_SENT} AS ${MmsSmsColumns.UNIQUE_ROW_ID},
            ($attachmentQuery) AS ${AttachmentDatabase.ATTACHMENT_JSON_ALIAS},
            $mmsReactionQuery AS ${ReactionDatabase.REACTION_JSON_ALIAS},
            ${MmsSmsColumns.BODY},
            ${MmsSmsColumns.MESSAGE_CONTENT},
            ${MmsSmsColumns.READ},
            ${MmsSmsColumns.THREAD_ID},
            NULL AS ${SmsDatabase.TYPE},
            ${MmsSmsColumns.ADDRESS},
            ${MmsDatabase.MESSAGE_TYPE},
            ${MmsDatabase.MESSAGE_BOX},
            NULL AS ${SmsDatabase.STATUS},
            ${MmsDatabase.MESSAGE_SIZE},
            ${MmsDatabase.EXPIRY},
            ${MmsDatabase.STATUS},
            ${MmsSmsColumns.DELIVERY_RECEIPT_COUNT},
            ${MmsSmsColumns.READ_RECEIPT_COUNT},
            ${MmsSmsColumns.EXPIRES_IN},
            ${MmsSmsColumns.EXPIRE_STARTED},
            ${MmsSmsColumns.NOTIFIED},
            '${MmsSmsDatabase.MMS_TRANSPORT}' AS ${MmsSmsDatabase.TRANSPORT},
            ${MmsDatabase.QUOTE_ID},
            ${MmsDatabase.QUOTE_AUTHOR},
            ${MmsDatabase.QUOTE_BODY},
            ${MmsDatabase.QUOTE_MISSING},
            ${MmsDatabase.QUOTE_ATTACHMENT},
            ${MmsDatabase.LINK_PREVIEWS},
            ${MmsSmsColumns.HAS_MENTION},
            ($MMS_HASH_QUERY) AS ${MmsSmsColumns.SERVER_HASH},
            ${MmsSmsColumns.PRO_MESSAGE_FEATURES},
            ${MmsSmsColumns.PRO_PROFILE_FEATURES},
            ${MmsSmsColumns.IS_OUTGOING}
        FROM ${MmsDatabase.TABLE_NAME}
        $whereStatement
    """ else null

        val orderStatement = order?.let { "ORDER BY $it" }.orEmpty()
        val limitStatement = limit?.let { "LIMIT $it" }.orEmpty()

        val cteQuery = when {
            smsQuery != null && mmsQuery != null -> "WITH combined AS ($smsQuery UNION ALL $mmsQuery)"
            else -> "WITH combined AS (${smsQuery ?: mmsQuery})"
        }

        return """
        $cteQuery
        
        SELECT $projection
        FROM combined
        $orderStatement
        $limitStatement
    """
    }

    @JvmOverloads
    fun MmsSmsDatabase.queryTables(
        projection: String,
        selection: String?,
        includeReactions: Boolean,
        additionalReactionSelection: String?,
        order: String?,
        limit: String?,
        querySms: Boolean = true,
        queryMms: Boolean = true,
    ): Cursor {
        val query = buildMmsSmsCombinedQuery(
            projection = projection,
            selection = selection,
            includeReactions = includeReactions,
            reactionSelection = additionalReactionSelection,
            order = order,
            limit = limit,
            querySms = querySms,
            queryMms = queryMms
        )
        return readableDatabase.rawQuery(query, null)
    }

    /**
     * Build a query to get the maximum timestamp (date sent) in a thread up to and including
     * the timestamp of the given message ID.
     *
     * This query will also look at reactions associated with messages in the thread
     * to ensure that if there are reactions with later timestamps, they are considered
     * as well.
     *
     * @return A pair containing the SQL query string and an array of parameters to bind.
     *         The query will return at most one row of "maxTimestamp", "threadId".
     */
    fun buildMaxTimestampInThreadUpToQuery(id: MessageId): Pair<String, Array<Any>> {
        val msgTable = if (id.mms) MmsDatabase.TABLE_NAME else SmsDatabase.TABLE_NAME
        val dateSentColumn = if (id.mms) MmsDatabase.DATE_SENT else SmsDatabase.DATE_SENT
        val threadIdColumn = if (id.mms) MmsSmsColumns.THREAD_ID else SmsDatabase.THREAD_ID

        // The query below does this:
        // 1. Query the given message, find out its thread id and its date sent
        // 2. Find all the messages in this thread before this messages (using result from step 1)
        // 3. With this message + earlier messages, grab all the reactions associated with them
        // 4. Look at the max date among the reactions returned from step 3
        // 5. Return the max between this message's date and the max reaction date
        //language=roomsql
        return """
        SELECT 
            MAX(
                mainMessage.$dateSentColumn, 
                IFNULL(
                    (
                        SELECT MAX(r.${ReactionDatabase.DATE_SENT})
                        FROM ${ReactionDatabase.TABLE_NAME} r
                        INDEXED BY reaction_message_id_is_mms_index
                        WHERE (r.${ReactionDatabase.MESSAGE_ID}, r.${ReactionDatabase.IS_MMS}) IN (
                            SELECT s.${MmsSmsColumns.ID}, FALSE
                            FROM ${SmsDatabase.TABLE_NAME} s
                            WHERE s.${SmsDatabase.THREAD_ID} = mainMessage.${threadIdColumn} AND
                                s.${SmsDatabase.DATE_SENT} <= mainMessage.$dateSentColumn
                                
                            UNION ALL
                            
                            SELECT m.${MmsSmsColumns.ID}, TRUE
                            FROM ${MmsDatabase.TABLE_NAME} m
                            WHERE m.${MmsSmsColumns.THREAD_ID} = mainMessage.${threadIdColumn} AND
                                m.${MmsDatabase.DATE_SENT} <= mainMessage.$dateSentColumn
                        )
                    ),
                    0
                )
            ) AS maxTimestamp,
            mainMessage.$threadIdColumn AS threadId
        FROM $msgTable mainMessage
        WHERE mainMessage.${MmsSmsColumns.ID} = ?
    """ to arrayOf(id.id)
    }

    fun MmsSmsDatabase.getUnreadCount(address: Address.Conversable): Int {
        //language=roomsql
        return readableDatabase.rawQuery("""
        SELECT IFNULL(
            (
                 SELECT COUNT(*)
                 FROM ${SmsDatabase.TABLE_NAME} s
                 INNER JOIN ${ThreadDatabase.TABLE_NAME} AS t 
                    ON s.${SmsDatabase.THREAD_ID} = t.${ThreadDatabase.ID} 
                        AND t.${ThreadDatabase.ADDRESS} = ?1
                 WHERE 
                 s.${SmsDatabase.DATE_SENT} > IFNULL(t.${ThreadDatabase.LAST_SEEN}, 0)
                 AND NOT s.${MmsSmsColumns.IS_OUTGOING}
                 AND NOT s.${MmsSmsColumns.IS_DELETED}
            ), 0) + IFNULL((
                SELECT COUNT(*)
                    FROM ${MmsDatabase.TABLE_NAME} m
                    INNER JOIN ${ThreadDatabase.TABLE_NAME} AS t 
                        ON m.${MmsSmsColumns.THREAD_ID} = t.${ThreadDatabase.ID} 
                            AND t.${ThreadDatabase.ADDRESS} = ?1
                    WHERE m.${MmsDatabase.DATE_SENT} > IFNULL(t.${ThreadDatabase.LAST_SEEN}, 0)
                    AND NOT m.${MmsSmsColumns.IS_OUTGOING}
                    AND NOT m.${MmsSmsColumns.IS_DELETED}
            ), 0)
    """, address.address).use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getInt(0)
            } else {
                0
            }
        }
    }

    /**
     * Find all incoming messages (including control messages) for the given thread within
     * a time range. Ordered by date sent in ascending order.
     */
    fun MmsSmsDatabase.getIncomingMessagesSorted(
        threadId: Long,
        startMsExclusive: Long,
        endMsInclusive: Long
    ): List<MessageRecord> {
        return queryTables(
            projection = MmsSmsDatabase.PROJECTION_ALL,
            selection = "${MmsSmsColumns.THREAD_ID} = $threadId AND ${MmsSmsColumns.NORMALIZED_DATE_SENT} > $startMsExclusive AND ${MmsSmsColumns.NORMALIZED_DATE_SENT} <= $endMsInclusive AND NOT ${MmsSmsColumns.IS_DELETED} AND NOT ${MmsSmsColumns.IS_OUTGOING}",
            includeReactions = false,
            additionalReactionSelection = null,
            order = "${MmsSmsColumns.NORMALIZED_DATE_SENT} ASC",
            limit = null,
        ).use {
            val reader = readerFor(it)
            generateSequence { reader.next }.toList()
        }
    }

    /**
     * Find the latest message timestamp in a thread.
     *
     * @return The latest message timestamp in a thread, or 0 if there are no messages in the thread.
     */
    fun MmsSmsDatabase.getLatestMessageTimestamp(threadAddress: Address.Conversable): Long {
        return readableDatabase.query("""
            WITH sms_max AS (
                SELECT MAX(m.${SmsDatabase.DATE_SENT}) AS last
                FROM ${SmsDatabase.TABLE_NAME} m
                INNER JOIN ${ThreadDatabase.TABLE_NAME} t ON m.${SmsDatabase.THREAD_ID} = t.${ThreadDatabase.ID}
                WHERE t.${ThreadDatabase.ADDRESS} = ?1
            ), mms_max AS (
                SELECT MAX(m.${MmsDatabase.DATE_SENT}) AS last
                FROM ${MmsDatabase.TABLE_NAME} m
                INNER JOIN ${ThreadDatabase.TABLE_NAME} t ON m.${MmsSmsColumns.THREAD_ID} = t.${ThreadDatabase.ID}
                WHERE t.${ThreadDatabase.ADDRESS} = ?1
            )
            SELECT MAX(IFNULL((SELECT last FROM sms_max LIMIT 1), 0), IFNULL((SELECT last FROM mms_max LIMIT 1), 0))
        """, arrayOf(threadAddress.address)).use { cursor ->
            require(cursor.moveToNext())
            cursor.getLong(0)
        }
    }

    /**
     * Find all incoming messages (including control messages) for the given thread.
     * Ordered by date sent in ascending order.
     */
    fun MmsSmsDatabase.getIncomingMessagesSorted(threadId: Long, startMsExclusive: Long): List<MessageRecord> {
        return queryTables(
            projection = MmsSmsDatabase.PROJECTION_ALL,
            selection = """
                ${MmsSmsColumns.THREAD_ID} = $threadId
                    AND ${MmsSmsColumns.NORMALIZED_DATE_SENT} > $startMsExclusive 
                    AND NOT ${MmsSmsColumns.IS_DELETED} 
                    AND NOT ${MmsSmsColumns.IS_OUTGOING}
            """,
            includeReactions = false,
            additionalReactionSelection = null,
            order = "${MmsSmsColumns.NORMALIZED_DATE_SENT} ASC",
            limit = null,
        ).use {
            val reader = readerFor(it)
            generateSequence { reader.next }.toList()
        }
    }

    fun MmsSmsDatabase.getMessages(messageIds: List<MessageId>, includeReactions: Boolean = false): List<MessageRecord> {
        val records = ArrayList<MessageRecord>(messageIds.size)

        if (messageIds.any { it.sms }) {
            val idSet = messageIds.asSequence().filter { it.sms }.joinToString(separator = ",") { it.id.toString() }

            queryTables(
                projection = MmsSmsDatabase.PROJECTION_ALL,
                selection = """${MmsSmsColumns.ID} IN ($idSet)""",
                includeReactions = includeReactions,
                additionalReactionSelection = null,
                order = null,
                limit = null,
                queryMms = false,
                querySms = true,
            ).use { cursor ->
                val reader = readerFor(cursor)
                records.addAll(generateSequence { reader.next })
            }
        }

        if (messageIds.any { it.mms }) {
            val idSet = messageIds.asSequence().filter { it.mms }.joinToString(separator = ",") { it.id.toString() }

            queryTables(
                projection = MmsSmsDatabase.PROJECTION_ALL,
                selection = """${MmsSmsColumns.ID} IN ($idSet)""",
                includeReactions = includeReactions,
                additionalReactionSelection = null,
                order = null,
                limit = null,
                querySms = false,
                queryMms = true,
            ).use { cursor ->
                val reader = readerFor(cursor)
                records.addAll(generateSequence { reader.next })
            }
        }

        return records
    }

    fun MmsSmsDatabase.getThreadId(messageId: MessageId): Long? {
        return if (messageId.mms) {
            mmsDatabase.get().getThreadIdForMessage(messageId.id)
        } else {
            smsDatabase.get().getThreadId(messageId.id)
        }
    }

    fun MmsSmsDatabase.trimThread(threadId: Long, timestamp: Long) {
        smsDatabase.get().deleteMessagesInThreadBeforeDate(threadId, timestamp)
        mmsDatabase.get().deleteMessagesInThreadBeforeDate(threadId, timestamp, false)
    }

    /**
     * Returns whether the user has sent at least [count] messages of their own from this device, in 1:1
     * conversations, groups and Note to Self.
     *
     * Community messages are left out. So are rows that record an action rather than a message the
     * user wrote: calls, group changes, message request responses, screenshot and media-saved notices,
     * and disappearing-message setting changes. A message the user has deleted no longer counts.
     */
    fun MmsSmsDatabase.hasSentAtLeast(count: Int): Boolean {
        return readableDatabase.rawQuery(SENT_MESSAGES_UP_TO_QUERY, *sentMessagesUpToArgs(count)).use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) >= count
        }
    }

    private const val CONTROL_MESSAGE_BITS = MmsSmsColumns.Types.GROUP_UPDATE_BIT or
            MmsSmsColumns.Types.GROUP_QUIT_BIT or
            MmsSmsColumns.Types.GROUP_UPDATE_MESSAGE_BIT or
            MmsSmsColumns.Types.MESSAGE_REQUEST_RESPONSE_BIT or
            MmsSmsColumns.Types.MEDIA_SAVED_EXTRACTION_BIT or
            MmsSmsColumns.Types.SCREENSHOT_EXTRACTION_BIT

    // The threads are selected first so that SQLite reads messages through the thread_id index and
    // never reads the rows of a large community.
    private fun sentMessagesWhere(typeColumn: String) = """
        ${MmsSmsColumns.THREAD_ID} IN (
            SELECT ${ThreadDatabase.ID} FROM ${ThreadDatabase.TABLE_NAME}
            WHERE ${ThreadDatabase.ADDRESS} NOT LIKE ?1
        )
        AND ${MmsSmsColumns.IS_OUTGOING}
        AND NOT ${MmsSmsColumns.IS_DELETED}
        AND ($typeColumn & ${MmsSmsColumns.Types.BASE_TYPE_MASK}) != ${MmsSmsColumns.Types.OUTGOING_CALL_TYPE}
        AND ($typeColumn & $CONTROL_MESSAGE_BITS) = 0
    """

    /**
     * Counts the user's own sent messages as [hasSentAtLeast] defines them, stopping at the limit
     * bound to `?2`. Bind its arguments with [sentMessagesUpToArgs].
     */
    //language=roomsql
    @VisibleForTesting
    internal val SENT_MESSAGES_UP_TO_QUERY = """
        SELECT COUNT(*) FROM (
            SELECT 1 FROM ${SmsDatabase.TABLE_NAME}
            WHERE ${sentMessagesWhere(SmsDatabase.TYPE)}
            UNION ALL
            SELECT 1 FROM ${MmsDatabase.TABLE_NAME}
            WHERE ${sentMessagesWhere(MmsDatabase.MESSAGE_BOX)}
                AND ${MmsDatabase.MESSAGE_CONTENT} IS NULL
            LIMIT ?2
        )
    """

    @VisibleForTesting
    internal fun sentMessagesUpToArgs(limit: Int): Array<Any> =
        arrayOf(Address.Community.URI_PREFIX + "%", limit)
}