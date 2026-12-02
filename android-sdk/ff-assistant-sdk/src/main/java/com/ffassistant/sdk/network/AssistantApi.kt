package com.ffassistant.sdk.network

import retrofit2.Response
import retrofit2.http.Streaming
import retrofit2.http.Body
import retrofit2.http.POST

/** REST contract implemented by the FastAPI RAG service. */
interface AssistantApi {
    @POST("chat")
    suspend fun chat(@Body request: ChatRequest): Response<ChatResponse>

    @Streaming
    @POST("chat/stream")
    suspend fun chatStream(@Body request: ChatRequest): Response<okhttp3.ResponseBody>

    @POST("chat/title")
    suspend fun chatTitle(@Body request: ChatTitleRequest): Response<ChatTitleResponse>

    @POST("chat/ticket-summary")
    suspend fun ticketSummary(@Body request: ChatTicketSummaryRequest): Response<ChatTicketSummaryResponse>

    @POST("chat/issue")
    suspend fun classifyIssue(@Body request: ChatIssueRequest): Response<ChatIssueResponse>

    @POST("tickets")
    suspend fun createTicket(@Body request: TicketRequest): Response<TicketResponse>
}

data class ChatRequest(
    val query: String,
    val language: String = "auto",
    val image_base64: String? = null,
    val image_mime_type: String? = null,
    val session_id: String? = null,
    val history: List<ChatHistoryMessage> = emptyList()
)

data class ChatHistoryMessage(val role: String, val text: String)

data class ChatTitleRequest(val messages: List<ChatHistoryMessage>)
data class ChatTitleResponse(val title: String)
data class ChatTicketSummaryRequest(val messages: List<ChatHistoryMessage>)
data class ChatTicketSummaryResponse(val title: String, val summary: String)
data class ChatIssueCandidate(
    val issue_id: String,
    val title: String,
    val last_user_message: String? = null,
    val last_assistant_message: String? = null,
    val is_current: Boolean = false
)
data class ChatIssueRequest(val query: String, val issues: List<ChatIssueCandidate>)
data class ChatIssueResponse(val action: String, val issue_id: String? = null, val title: String)

data class ChatSource(
    val document: String? = null,
    val type: String? = null,
    val location: Any? = null,
    val relevance: Double? = null
)

data class ChatResponse(
    val answer: String,
    val language: String = "en",
    val sources: List<ChatSource> = emptyList(),
    val retrieved_count: Int = 0,
    val suggestions: List<String> = emptyList(),
    val faq_match: Boolean = false
)

data class TicketRequest(
    val title: String,
    val description: String,
    val source: String = "chat",
    val session_id: String? = null,
    val issue_id: String? = null
)

data class TicketResponse(
    val reference_id: String,
    val status: String
)

data class ChatMessage(
    val id: String,
    val text: String,
    val sender: Sender,
    val timestamp: Long = System.currentTimeMillis(),
    // UI-only fields (not sent to the backend): drive the "no answer found ->
    // raise a ticket" prompt and the persisted thumbs-up/down feedback state.
    val retrievedCount: Int = -1,
    val feedback: Feedback? = Feedback.NONE,
    val imageAttached: Boolean = false,
    val issueId: String? = null,
    val isStreaming: Boolean = false
)

enum class Feedback { NONE, UP, DOWN }

enum class Sender { USER, ASSISTANT }

sealed class AssistantResult<out T> {
    data class Success<T>(val value: T) : AssistantResult<T>()
    data class Failure(val error: AssistantError) : AssistantResult<Nothing>()
}

sealed class AssistantError(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause) {
    data class Http(val code: Int, val serverMessage: String? = null) : AssistantError(
        "The assistant service returned an error ($code)."
    )
    data class Network(val exception: Throwable) : AssistantError("Unable to reach the assistant service.", exception)
    data class InvalidResponse(val exception: Throwable? = null) : AssistantError("The assistant returned an invalid response.", exception)
}