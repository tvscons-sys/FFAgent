package com.ffassistant.sdk.data

import android.content.Context
import com.ffassistant.sdk.FfAssistant
import com.ffassistant.sdk.network.AssistantResult
import com.ffassistant.sdk.network.ChatMessage
import com.ffassistant.sdk.network.ChatIssueCandidate
import com.ffassistant.sdk.network.ChatIssueRequest
import com.ffassistant.sdk.network.ChatHistoryMessage
import com.ffassistant.sdk.network.ChatRequest
import com.ffassistant.sdk.network.ChatTitleRequest
import com.ffassistant.sdk.network.ChatTicketSummaryRequest
import com.ffassistant.sdk.network.Sender
import com.ffassistant.sdk.network.TicketRequest
import com.ffassistant.sdk.R
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

internal data class TicketDraft(val title: String, val summary: String)
internal data class IssueDecision(val action: String, val issueId: String?, val title: String)

internal class ChatRepository(context: Context) {
    private val gson = Gson()
    private val preferences = context.getSharedPreferences("ff_assistant_cache", Context.MODE_PRIVATE)
    private val storage = ChatStorage(context.applicationContext, preferences)
    private val retryMessage = context.getString(R.string.chat_retry_message)
    val sessionId: String get() = storage.currentSessionId()

    fun loadMessages(): List<ChatMessage> = storage.loadMessages(sessionId)

    fun saveMessage(message: ChatMessage, sessionId: String = this.sessionId) = storage.saveMessage(sessionId, message)

    fun clearMessages() = storage.clearMessages(sessionId)

    fun listSessions(): List<ChatSession> = storage.listSessions()
    fun searchSessions(query: String): List<ChatSession> = storage.searchSessions(query)
    fun createSession(): ChatSession = storage.createSession()
    fun selectSession(id: String) = storage.selectSession(id)
    fun deleteSession(id: String) = storage.deleteSession(id)
    fun renameSession(id: String, title: String) = storage.renameSession(id, title)
    fun setPinned(id: String, pinned: Boolean) = storage.setPinned(id, pinned)
    fun issues(sessionId: String): List<ChatIssue> = storage.issues(sessionId)
    fun createIssue(sessionId: String, issueId: String, title: String) = storage.createIssue(sessionId, issueId, title)
    fun selectIssue(sessionId: String, issueId: String) = storage.selectIssue(sessionId, issueId)
    fun currentIssueId(sessionId: String): String? = storage.currentIssueId(sessionId)
    fun issueTicketReference(sessionId: String, issueId: String): String? = storage.issueTicketReference(sessionId, issueId)
    fun saveIssueTicketReference(sessionId: String, issueId: String, reference: String) =
        storage.saveIssueTicketReference(sessionId, issueId, reference)

    suspend fun resolveIssue(sessionId: String, query: String): IssueDecision {
        val existing = storage.issues(sessionId)
        if (existing.isEmpty()) return IssueDecision("new", UUID.randomUUID().toString(), query.trim().take(160))
        val request = ChatIssueRequest(query, existing.take(20).map {
            ChatIssueCandidate(it.id, it.title, it.lastUserMessage, it.lastAssistantMessage, it.isCurrent)
        })
        return when (val result = FfAssistant.service.classifyIssue(request)) {
            is AssistantResult.Success -> IssueDecision(result.value.action, result.value.issue_id, result.value.title)
            is AssistantResult.Failure -> IssueDecision("clarify", storage.currentIssueId(sessionId), "")
        }
    }

    suspend fun createTicketDraft(sessionId: String, issueId: String, throughMessageId: String): TicketDraft {
        val savedMessages = storage.loadMessages(sessionId)
        val endIndex = savedMessages.indexOfFirst { it.id == throughMessageId }.takeIf { it >= 0 }
            ?: savedMessages.lastIndex
        val conversation = savedMessages.take(endIndex + 1).filter { it.issueId == issueId }
            .filter { it.text.isNotBlank() && !isErrorMessage(it.text) }
            .filterNot { it.sender == Sender.ASSISTANT && it.text.startsWith("Hi there! I’m here to help") }
            .takeLast(10)
        val userQuestion = conversation.lastOrNull { it.sender == Sender.USER }?.text
            ?: return TicketDraft("Support issue", "The customer reported an unresolved support issue.")
        val request = ChatTicketSummaryRequest(conversation.map {
            ChatHistoryMessage(if (it.sender == Sender.USER) "user" else "assistant", historyText(it.text))
        })
        when (val result = FfAssistant.service.summarizeTicket(request)) {
            is AssistantResult.Success -> return TicketDraft(result.value.title, result.value.summary)
            is AssistantResult.Failure -> Unit
        }
        val fallbackSummary = conversation.joinToString("\n\n") { message ->
            val label = if (message.sender == Sender.USER) "Customer" else "Support"
            "$label: ${message.text}"
        }.take(4500)
        return TicketDraft(userQuestion.trim().take(160), fallbackSummary)
    }

    suspend fun updateAutomaticTitle(id: String) {
        if (!storage.usesAutomaticTitle(id)) return
        val messages = try {
            storage.loadMessages(id)
        } catch (_: IllegalArgumentException) {
            return
        }
        val firstUserIndex = messages.indexOfFirst { it.sender == Sender.USER }
        if (firstUserIndex < 0) return
        val conversation = messages.drop(firstUserIndex).filter { it.text.isNotBlank() && !isErrorMessage(it.text) }.takeLast(10)
        val lastMessageId = messages.lastOrNull()?.id ?: return
        if (conversation.none { it.sender == Sender.USER }) return
        val request = ChatTitleRequest(conversation.map {
            ChatHistoryMessage(if (it.sender == Sender.USER) "user" else "assistant", historyText(it.text))
        })
        val result = FfAssistant.service.generateTitle(request)
        if (result is AssistantResult.Success && result.value.title.isNotBlank()) {
            storage.setAutomaticTitle(id, result.value.title, lastMessageId)
        }
    }

    fun loadLanguage(): AssistantLanguage {
        val savedLanguage = preferences.getString("language", "auto") ?: "auto"
        return AssistantLanguage.fromCode(savedLanguage)
    }

    fun saveLanguage(language: AssistantLanguage) {
        preferences.edit().putString("language", language.code).apply()
    }

    suspend fun send(
        text: String,
        language: AssistantLanguage,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        sessionId: String = this.sessionId,
        issueId: String? = null
    ): AssistantResult<com.ffassistant.sdk.network.ChatResponse> =
        FfAssistant.service.sendMessage(buildChatRequest(text, language, imageBase64, imageMimeType, sessionId, issueId))

    suspend fun sendStreaming(
        text: String,
        language: AssistantLanguage,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        sessionId: String = this.sessionId,
        issueId: String? = null,
        onToken: (String) -> Unit
    ): AssistantResult<com.ffassistant.sdk.network.ChatResponse> = FfAssistant.service.streamMessage(
        buildChatRequest(text, language, imageBase64, imageMimeType, sessionId, issueId),
        onToken
    )

    private fun buildChatRequest(
        text: String,
        language: AssistantLanguage,
        imageBase64: String?,
        imageMimeType: String?,
        sessionId: String,
        issueId: String?
    ): ChatRequest {
        val messages = storage.loadMessages(sessionId).filter { it.issueId == issueId }
        val priorMessages = if (messages.lastOrNull()?.sender == Sender.USER) messages.dropLast(1) else messages
        val pairs = mutableListOf<ChatHistoryMessage>()
        var pendingUser: ChatMessage? = null
        for (message in priorMessages) {
            if (message.sender == Sender.USER) {
                pendingUser = message
            } else {
                val user = pendingUser
                if (user != null && !isErrorMessage(message.text) && user.text.isNotBlank() && message.text.isNotBlank()) {
                    pairs.add(ChatHistoryMessage("user", historyText(user.text)))
                    pairs.add(ChatHistoryMessage("assistant", historyText(message.text)))
                }
                pendingUser = null
            }
        }
        return ChatRequest(
            query = text,
            language = language.code,
            image_base64 = imageBase64,
            image_mime_type = imageMimeType,
            session_id = sessionId,
            history = pairs.takeLast(10)
        )
    }

    private fun isErrorMessage(text: String): Boolean = text == retryMessage ||
        text == "Unable to reach the assistant service." ||
        text == "The assistant returned an invalid response." ||
        text.matches(Regex("The assistant service returned an error \\(\\d+\\)\\."))

    private fun historyText(text: String): String {
        val length = text.codePointCount(0, text.length).coerceAtMost(4000)
        return text.substring(0, text.offsetByCodePoints(0, length))
    }

    suspend fun createTicket(
        title: String,
        description: String,
        source: String,
        sessionId: String? = null,
        issueId: String? = null
    ): AssistantResult<com.ffassistant.sdk.network.TicketResponse> {
        return FfAssistant.service.createTicket(TicketRequest(title, description, source, sessionId, issueId))
    }

    fun updateMessage(message: ChatMessage, sessionId: String = this.sessionId) = storage.updateMessage(sessionId, message)

    fun userMessage(text: String, imageAttached: Boolean = false, issueId: String? = null) =
        ChatMessage(UUID.randomUUID().toString(), text, Sender.USER, imageAttached = imageAttached, issueId = issueId)
    fun assistantMessage(text: String, retrievedCount: Int = -1, issueId: String? = null) =
        ChatMessage(UUID.randomUUID().toString(), text, Sender.ASSISTANT, retrievedCount = retrievedCount, issueId = issueId)

    fun saveSuggestions(suggestions: List<String>) {
        preferences.edit().putString("suggestions", gson.toJson(suggestions)).apply()
    }

    fun loadSuggestions(): List<String> {
        val json = preferences.getString("suggestions", null) ?: return emptyList()
        return runCatching {
            gson.fromJson<List<String>>(json, object : TypeToken<List<String>>() {}.type)
        }.getOrDefault(emptyList())
    }
}