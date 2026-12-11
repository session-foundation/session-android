package org.thoughtcrime.securesms.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.session.libsession.utilities.Address
import org.session.libsession.utilities.GroupUtil
import org.thoughtcrime.securesms.database.MmsSmsDatabaseExt.SENT_MESSAGES_UP_TO_QUERY
import org.thoughtcrime.securesms.database.MmsSmsDatabaseExt.sentMessagesUpToArgs
import org.thoughtcrime.securesms.database.MmsSmsColumns.Types

/**
 * Runs the sent-message count behind the recovery password banner against the real `sms`, `mms` and
 * `thread` schemas, including the generated `is_outgoing` and `is_deleted` columns it filters on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(minSdk = 36) // Matches SnodeDatabaseTest: the app relies on a recent SQLite
class SentMessageCountTest {
    private lateinit var helper: SupportSQLiteOpenHelper
    private val sqlite: SupportSQLiteDatabase get() = helper.writableDatabase

    private val sent = Types.BASE_SENT_TYPE or Types.SECURE_MESSAGE_BIT or Types.PUSH_MESSAGE_BIT

    private var oneToOne = 0L
    private var noteToSelf = 0L
    private var legacyGroup = 0L
    private var group = 0L
    private var community = 0L
    private var communityDirectMessage = 0L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(SmsDatabase.CREATE_TABLE)
                    db.execSQL(MmsDatabase.CREATE_TABLE)
                    db.execSQL(ThreadDatabase.CREATE_TABLE)
                    db.execSQL(MmsDatabase.ADD_MESSAGE_CONTENT_COLUMN)
                    SmsDatabase.addOutgoingColumn(db)
                    MmsDatabase.addOutgoingColumn(db)
                    SmsDatabase.CREATE_INDEXS.forEach(db::execSQL)
                    MmsDatabase.CREATE_INDEXS.forEach(db::execSQL)
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(config)

        oneToOne = insertThread("05" + "aa".repeat(32))
        noteToSelf = insertThread("05" + "bb".repeat(32))
        legacyGroup = insertThread(GroupUtil.LEGACY_CLOSED_GROUP_PREFIX + "05" + "cc".repeat(32))
        group = insertThread("03" + "dd".repeat(32))
        community = insertThread(Address.Community.URI_PREFIX + "https%3A%2F%2Fopen.example?room=main")
        communityDirectMessage = insertThread(
            Address.CommunityBlindedId.URI_PREFIX + "15" + "ee".repeat(32) + "?server=https%3A%2F%2Fopen.example"
        )
    }

    private fun insertThread(address: String): Long =
        sqlite.compileStatement("INSERT INTO ${ThreadDatabase.TABLE_NAME} (${ThreadDatabase.ADDRESS}) VALUES (?)").use {
            it.bindString(1, address)
            it.executeInsert()
        }

    private fun insertSms(threadId: Long, type: Long) {
        sqlite.compileStatement(
            "INSERT INTO ${SmsDatabase.TABLE_NAME} (${MmsSmsColumns.THREAD_ID}, ${SmsDatabase.TYPE}) VALUES (?, ?)"
        ).use {
            it.bindLong(1, threadId)
            it.bindLong(2, type)
            it.executeInsert()
        }
    }

    private fun insertMms(threadId: Long, type: Long, messageContent: String? = null) {
        sqlite.compileStatement(
            "INSERT INTO ${MmsDatabase.TABLE_NAME} (${MmsSmsColumns.THREAD_ID}, ${MmsDatabase.MESSAGE_BOX}, ${MmsDatabase.MESSAGE_CONTENT}) VALUES (?, ?, ?)"
        ).use {
            it.bindLong(1, threadId)
            it.bindLong(2, type)
            if (messageContent == null) it.bindNull(3) else it.bindString(3, messageContent)
            it.executeInsert()
        }
    }

    private fun countUpTo(limit: Int): Int =
        sqlite.query(SENT_MESSAGES_UP_TO_QUERY, sentMessagesUpToArgs(limit)).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    @Test
    fun `sent messages in 1-1 conversations, groups and Note to Self all count`() {
        insertSms(oneToOne, sent)
        insertMms(noteToSelf, sent)
        insertSms(legacyGroup, sent)
        insertMms(group, sent)
        insertSms(communityDirectMessage, sent)

        assertEquals(5, countUpTo(10))
    }

    @Test
    fun `messages sent to a community do not count`() {
        insertSms(community, sent)
        insertMms(community, sent)

        assertEquals(0, countUpTo(10))

        insertSms(oneToOne, sent)
        assertEquals(1, countUpTo(10))
    }

    @Test
    fun `incoming messages do not count`() {
        insertSms(oneToOne, Types.BASE_INBOX_TYPE)
        insertMms(group, Types.BASE_INBOX_TYPE)

        assertEquals(0, countUpTo(10))

        insertMms(group, sent)
        assertEquals(1, countUpTo(10))
    }

    @Test
    fun `outgoing control messages and deleted messages do not count`() {
        insertSms(oneToOne, Types.OUTGOING_CALL_TYPE)
        insertSms(group, sent or Types.GROUP_UPDATE_MESSAGE_BIT)
        insertSms(legacyGroup, sent or Types.GROUP_UPDATE_BIT)
        insertSms(legacyGroup, sent or Types.GROUP_QUIT_BIT)
        insertMms(oneToOne, sent or Types.MESSAGE_REQUEST_RESPONSE_BIT)
        insertSms(oneToOne, sent or Types.SCREENSHOT_EXTRACTION_BIT)
        insertSms(oneToOne, sent or Types.MEDIA_SAVED_EXTRACTION_BIT)
        insertMms(oneToOne, sent, messageContent = """{"type":"disappearing_message_update"}""")
        insertSms(oneToOne, Types.BASE_DELETED_OUTGOING_TYPE)
        insertMms(oneToOne, Types.BASE_DELETED_OUTGOING_TYPE)

        assertEquals(0, countUpTo(10))

        insertSms(oneToOne, sent)
        assertEquals(1, countUpTo(10))
    }

    @Test
    fun `messages still sending or that failed to send count`() {
        insertSms(oneToOne, Types.BASE_SENDING_TYPE)
        insertMms(oneToOne, Types.BASE_SENT_FAILED_TYPE)
        insertSms(oneToOne, Types.BASE_SYNCING_TYPE)

        assertEquals(3, countUpTo(10))
    }

    @Test
    fun `the count stops at the limit`() {
        repeat(4) { insertSms(oneToOne, sent) }
        repeat(4) { insertMms(group, sent) }

        assertEquals(5, countUpTo(5))
        assertEquals(8, countUpTo(10))
    }

    @Test
    fun `the query reads messages through an index rather than scanning the message tables`() {
        val plan = sqlite.query("EXPLAIN QUERY PLAN $SENT_MESSAGES_UP_TO_QUERY", sentMessagesUpToArgs(5)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("detail"))) }
        }

        val fullScans = plan.filter { it.startsWith("SCAN ${SmsDatabase.TABLE_NAME}") || it.startsWith("SCAN ${MmsDatabase.TABLE_NAME}") }
        assertEquals("Query plan: $plan", emptyList<String>(), fullScans)
    }
}
