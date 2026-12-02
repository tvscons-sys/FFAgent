package com.ffassistant.sdk.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.ffassistant.sdk.network.ChatMessage
import com.ffassistant.sdk.network.Feedback
import com.ffassistant.sdk.network.Sender
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.util.UUID

internal data class ChatSession(val id: String, val title: String, val createdAt: Long, val updatedAt: Long, val pinned: Boolean = false)
internal data class ChatIssue(
    val id: String,
    val title: String,
    val lastUserMessage: String?,
    val lastAssistantMessage: String?,
    val isCurrent: Boolean,
    val ticketReference: String?
)

internal class ChatStorage(context: Context, private val preferences: SharedPreferences) :
    SQLiteOpenHelper(context, "ff_assistant_chat.db", null, 4) {

    init {
        migrate()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sessions (id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0, title_manual INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE chat_issues (id TEXT PRIMARY KEY NOT NULL, session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, title TEXT NOT NULL, created_at INTEGER NOT NULL, ticket_reference TEXT, UNIQUE(session_id, id))")
        db.execSQL("CREATE TABLE messages (sequence INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, id TEXT NOT NULL, text TEXT NOT NULL, sender TEXT NOT NULL, timestamp INTEGER NOT NULL, retrieved_count INTEGER NOT NULL, feedback TEXT, image_attached INTEGER NOT NULL, issue_id TEXT, UNIQUE(session_id, id), FOREIGN KEY(session_id, issue_id) REFERENCES chat_issues(session_id, id))")
        db.execSQL("CREATE TABLE metadata (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sessions ADD COLUMN title_manual INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN ticket_reference TEXT")
        }
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE chat_issues (id TEXT PRIMARY KEY NOT NULL, session_id TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE, title TEXT NOT NULL, created_at INTEGER NOT NULL, ticket_reference TEXT, UNIQUE(session_id, id))")
            db.execSQL("ALTER TABLE messages ADD COLUMN issue_id TEXT")
            migrateLegacyIssues(db)
        }
    }

    private fun migrateLegacyIssues(db: SQLiteDatabase) {
        db.rawQuery("SELECT id, ticket_reference FROM sessions", null).use { sessions ->
            while (sessions.moveToNext()) {
                val sessionId = sessions.getString(0)
                val legacyTicket = if (sessions.isNull(1)) null else sessions.getString(1)
                var activeIssueId: String? = null
                var activeIssueTitle = ""
                db.rawQuery("SELECT id, text, sender FROM messages WHERE session_id = ? ORDER BY sequence", arrayOf(sessionId)).use { rows ->
                    while (rows.moveToNext()) {
                        if (rows.getString(2) == Sender.USER.name) {
                            activeIssueId = UUID.randomUUID().toString()
                            activeIssueTitle = rows.getString(1).trim().take(160).ifEmpty { "Support issue" }
                            val issueValues = ContentValues().apply {
                                put("id", activeIssueId)
                                put("session_id", sessionId)
                                put("title", activeIssueTitle)
                                put("created_at", System.currentTimeMillis())
                            }
                            db.insertOrThrow("chat_issues", null, issueValues)
                        }
                        val issueId = activeIssueId
                        if (issueId != null) {
                            db.execSQL("UPDATE messages SET issue_id = ? WHERE session_id = ? AND id = ?", arrayOf(issueId, sessionId, rows.getString(0)))
                        }
                    }
                }
                val issueId = activeIssueId
                if (legacyTicket != null && issueId != null) {
                    db.execSQL("UPDATE chat_issues SET ticket_reference = ? WHERE id = ?", arrayOf(legacyTicket, issueId))
                    setMetadata(db, "active_issue:$sessionId", issueId)
                }
            }
        }
    }

    private inline fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun migrate() {
        transaction { db ->
            if (metadata(db, "migrated") == null) {
                val legacyId = preferences.getString("session_id", null)
                require(legacyId == null || (legacyId.isNotBlank() && legacyId.length <= 128)) { "Invalid legacy session ID" }
                val legacyMessages = preferences.getString("messages", null)?.let(::parseLegacyMessages) ?: emptyList()
                val id = legacyId ?: UUID.randomUUID().toString()
                insertSession(db, id)
                legacyMessages.forEach { insertMessage(db, id, it) }
                updateTitleFromFirstUser(db, id)
                setMetadata(db, "active_session", id)
                setMetadata(db, "migrated", "1")
            }
        }
        if ((preferences.contains("messages") || preferences.contains("session_id")) &&
            !preferences.edit().remove("messages").remove("session_id").commit()) {
            throw IllegalStateException("Could not remove migrated chat preferences")
        }
    }

    private fun parseLegacyMessages(json: String): List<ChatMessage> {
        return JsonReader(StringReader(json)).use { reader ->
            reader.isLenient = false
            val messages = mutableListOf<ChatMessage>()
            reader.beginArray()
            while (reader.hasNext()) {
                var id: String? = null
                var text: String? = null
                var sender: Sender? = null
                var timestamp = 0L
                var retrievedCount = 0
                var feedback: Feedback? = null
                var imageAttached = false
                val fields = mutableSetOf<String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    require(fields.add(name)) { "Duplicate legacy field: $name" }
                    when (name) {
                        "id", "text", "sender" -> {
                            require(reader.peek() == JsonToken.STRING) { "Invalid legacy $name" }
                            val value = reader.nextString()
                            when (name) {
                                "id" -> id = value
                                "text" -> text = value
                                else -> sender = Sender.valueOf(value)
                            }
                        }
                        "timestamp", "retrievedCount" -> {
                            require(reader.peek() == JsonToken.NUMBER) { "Invalid legacy $name" }
                            val value = reader.nextString()
                            if (name == "timestamp") timestamp = value.toLong() else retrievedCount = value.toInt()
                        }
                        "feedback" -> {
                            if (reader.peek() == JsonToken.NULL) reader.nextNull() else {
                                require(reader.peek() == JsonToken.STRING) { "Invalid legacy feedback" }
                                feedback = Feedback.valueOf(reader.nextString())
                            }
                        }
                        "imageAttached" -> {
                            require(reader.peek() == JsonToken.BOOLEAN) { "Invalid legacy imageAttached" }
                            imageAttached = reader.nextBoolean()
                        }
                        "issueId" -> {
                            if (reader.peek() == JsonToken.NULL) reader.nextNull() else {
                                require(reader.peek() == JsonToken.STRING) { "Invalid legacy issueId" }
                                reader.nextString()
                            }
                        }
                        else -> throw IllegalArgumentException("Unknown legacy field: $name")
                    }
                }
                reader.endObject()
                require(!id.isNullOrBlank() && text != null && sender != null) { "Invalid legacy message" }
                messages.add(ChatMessage(id, text, sender, timestamp, retrievedCount, feedback, imageAttached))
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected data after legacy messages" }
            messages
        }
    }

    private fun metadata(db: SQLiteDatabase, key: String): String? =
        db.rawQuery("SELECT value FROM metadata WHERE key = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun setMetadata(db: SQLiteDatabase, key: String, value: String) {
        val values = ContentValues().apply { put("key", key); put("value", value) }
        db.replaceOrThrow("metadata", null, values)
    }

    private fun insertSession(db: SQLiteDatabase, id: String): ChatSession {
        val now = System.currentTimeMillis()
        val session = ChatSession(id, "New chat", now, now)
        val values = ContentValues().apply {
            put("id", id); put("title", session.title); put("created_at", now); put("updated_at", now)
        }
        db.insertOrThrow("sessions", null, values)
        return session
    }

    private fun requireSession(db: SQLiteDatabase, id: String) {
        db.rawQuery("SELECT 1 FROM sessions WHERE id = ?", arrayOf(id)).use {
            require(it.moveToFirst()) { "Unknown chat session: $id" }
        }
    }

    fun currentSessionId(): String = metadata(readableDatabase, "active_session")
        ?: throw IllegalStateException("No active chat session")

    fun listSessions(): List<ChatSession> = readableDatabase.rawQuery(
        "SELECT id, title, created_at, updated_at, pinned FROM sessions ORDER BY pinned DESC, updated_at DESC, rowid DESC", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ChatSession(cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3), cursor.getInt(4) != 0))
        }
    }

    fun searchSessions(query: String): List<ChatSession> = readableDatabase.rawQuery(
        """SELECT s.id, s.title, s.created_at, s.updated_at, s.pinned FROM sessions s
           WHERE instr(lower(s.title), lower(?)) > 0 OR EXISTS (
               SELECT 1 FROM messages m WHERE m.session_id = s.id AND instr(lower(m.text), lower(?)) > 0
           ) ORDER BY s.pinned DESC, s.updated_at DESC, s.rowid DESC""",
        arrayOf(query, query)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ChatSession(cursor.getString(0), cursor.getString(1), cursor.getLong(2), cursor.getLong(3), cursor.getInt(4) != 0))
        }
    }

    fun createSession(): ChatSession = transaction { db ->
        val session = insertSession(db, UUID.randomUUID().toString())
        setMetadata(db, "active_session", session.id)
        session
    }

    fun selectSession(id: String) = transaction { db ->
        requireSession(db, id)
        setMetadata(db, "active_session", id)
    }

    fun renameSession(id: String, title: String) = transaction { db ->
        requireSession(db, id)
        require(title.isNotBlank() && title.length <= 80)
        db.execSQL("UPDATE sessions SET title = ?, title_manual = 1 WHERE id = ?", arrayOf(title.trim(), id))
    }

    fun setPinned(id: String, pinned: Boolean) = transaction { db ->
        requireSession(db, id)
        db.execSQL("UPDATE sessions SET pinned = ? WHERE id = ?", arrayOf(if (pinned) 1 else 0, id))
    }

    fun issues(sessionId: String): List<ChatIssue> = readableDatabase.rawQuery(
        """SELECT i.id, i.title, i.ticket_reference,
                  (SELECT m.text FROM messages m WHERE m.session_id = i.session_id AND m.issue_id = i.id
                   AND m.sender = ? ORDER BY m.sequence DESC LIMIT 1),
              (SELECT m.text FROM messages m WHERE m.session_id = i.session_id AND m.issue_id = i.id
               AND m.sender = ? ORDER BY m.sequence DESC LIMIT 1),
                  (SELECT value FROM metadata WHERE key = ?) = i.id
           FROM chat_issues i WHERE i.session_id = ? ORDER BY i.created_at DESC""",
        arrayOf(Sender.USER.name, Sender.ASSISTANT.name, "active_issue:$sessionId", sessionId)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ChatIssue(
                cursor.getString(0), cursor.getString(1), if (cursor.isNull(3)) null else cursor.getString(3),
                if (cursor.isNull(4)) null else cursor.getString(4), cursor.getInt(5) != 0,
                if (cursor.isNull(2)) null else cursor.getString(2)
            ))
        }
    }

    fun createIssue(sessionId: String, issueId: String, title: String, activate: Boolean = true) = transaction { db ->
        requireSession(db, sessionId)
        val values = ContentValues().apply {
            put("id", issueId); put("session_id", sessionId); put("title", title.trim().take(160))
            put("created_at", System.currentTimeMillis())
        }
        db.insertOrThrow("chat_issues", null, values)
        if (activate) setMetadata(db, "active_issue:$sessionId", issueId)
    }

    fun selectIssue(sessionId: String, issueId: String) = transaction { db ->
        db.rawQuery("SELECT 1 FROM chat_issues WHERE session_id = ? AND id = ?", arrayOf(sessionId, issueId)).use {
            require(it.moveToFirst()) { "Unknown chat issue: $issueId" }
        }
        setMetadata(db, "active_issue:$sessionId", issueId)
    }

    fun currentIssueId(sessionId: String): String? = metadata(readableDatabase, "active_issue:$sessionId")

    fun issueTicketReference(sessionId: String, issueId: String): String? = readableDatabase.rawQuery(
        "SELECT ticket_reference FROM chat_issues WHERE session_id = ? AND id = ?", arrayOf(sessionId, issueId)
    ).use { if (it.moveToFirst() && !it.isNull(0)) it.getString(0) else null }

    fun saveIssueTicketReference(sessionId: String, issueId: String, reference: String) = transaction { db ->
        db.execSQL(
            "UPDATE chat_issues SET ticket_reference = COALESCE(ticket_reference, ?) WHERE session_id = ? AND id = ?",
            arrayOf(reference, sessionId, issueId)
        )
    }

    fun usesAutomaticTitle(id: String): Boolean = readableDatabase.rawQuery(
        "SELECT title_manual FROM sessions WHERE id = ?", arrayOf(id)
    ).use { it.moveToFirst() && it.getInt(0) == 0 }

    fun setAutomaticTitle(id: String, title: String, lastMessageId: String) = transaction { db ->
        db.execSQL(
            """UPDATE sessions SET title = ? WHERE id = ? AND title_manual = 0
               AND (SELECT id FROM messages WHERE session_id = ? ORDER BY sequence DESC LIMIT 1) = ?""",
            arrayOf(title.trim().take(80), id, id, lastMessageId)
        )
    }

    fun deleteSession(id: String) = transaction { db ->
        requireSession(db, id)
        db.delete("sessions", "id = ?", arrayOf(id))
        if (metadata(db, "active_session") == id) {
            val replacement = db.rawQuery("SELECT id FROM sessions ORDER BY updated_at DESC, rowid DESC LIMIT 1", null).use {
                if (it.moveToFirst()) it.getString(0) else insertSession(db, UUID.randomUUID().toString()).id
            }
            setMetadata(db, "active_session", replacement)
        }
    }

    fun loadMessages(id: String): List<ChatMessage> {
        val db = readableDatabase
        requireSession(db, id)
        return db.rawQuery("SELECT id, text, sender, timestamp, retrieved_count, feedback, image_attached, issue_id FROM messages WHERE session_id = ? ORDER BY sequence", arrayOf(id)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ChatMessage(
                    cursor.getString(0), cursor.getString(1), Sender.valueOf(cursor.getString(2)),
                    cursor.getLong(3), cursor.getInt(4),
                    if (cursor.isNull(5)) null else Feedback.valueOf(cursor.getString(5)), cursor.getInt(6) != 0,
                    if (cursor.isNull(7)) null else cursor.getString(7)
                ))
            }
        }
    }

    private fun messageValues(message: ChatMessage) = ContentValues().apply {
        put("id", message.id); put("text", message.text); put("sender", message.sender.name)
        put("timestamp", message.timestamp); put("retrieved_count", message.retrievedCount)
        if (message.feedback == null) putNull("feedback") else put("feedback", message.feedback.name)
        put("image_attached", if (message.imageAttached) 1 else 0)
        if (message.issueId == null) putNull("issue_id") else put("issue_id", message.issueId)
    }

    private fun insertMessage(db: SQLiteDatabase, id: String, message: ChatMessage) {
        val values = messageValues(message).apply { put("session_id", id) }
        db.insertOrThrow("messages", null, values)
    }

    private fun touch(db: SQLiteDatabase, id: String) {
        db.execSQL("UPDATE sessions SET updated_at = ? WHERE id = ?", arrayOf(System.currentTimeMillis(), id))
    }

    private fun updateTitleFromFirstUser(db: SQLiteDatabase, id: String) {
        db.rawQuery("SELECT text FROM messages WHERE session_id = ? AND sender = ? ORDER BY sequence LIMIT 1", arrayOf(id, Sender.USER.name)).use {
            if (it.moveToFirst()) {
                val title = it.getString(0).trim().take(80).ifEmpty { "New chat" }
                db.execSQL("UPDATE sessions SET title = ? WHERE id = ? AND title_manual = 0 AND title = 'New chat'", arrayOf(title, id))
            }
        }
    }

    fun saveMessage(id: String, message: ChatMessage) = transaction { db ->
        requireSession(db, id)
        insertMessage(db, id, message)
        updateTitleFromFirstUser(db, id)
        touch(db, id)
    }

    fun updateMessage(id: String, message: ChatMessage) = transaction { db ->
        requireSession(db, id)
        db.update("messages", messageValues(message), "session_id = ? AND id = ?", arrayOf(id, message.id))
        updateTitleFromFirstUser(db, id)
        touch(db, id)
    }

    fun clearMessages(id: String) = transaction { db ->
        requireSession(db, id)
        db.delete("messages", "session_id = ?", arrayOf(id))
        db.execSQL("UPDATE sessions SET title = ?, title_manual = 0 WHERE id = ?", arrayOf("New chat", id))
        touch(db, id)
    }
}