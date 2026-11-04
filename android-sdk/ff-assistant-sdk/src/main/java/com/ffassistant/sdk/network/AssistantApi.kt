package com.ffassistant.sdk.network

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.POST

/** REST contract implemented by the FastAPI RAG service. */
interface AssistantApi {
    @POST("chat")
    suspend fun chat(@Body request: ChatRequest): Response<ChatResponse>

    @POST("tickets")
    suspend fun createTicket(@Body request: TicketRequest): Response<TicketResponse>
}

data class ChatRequest(
    val query: String,
    val language: String = "auto",
    val image_base64: String? = null,
    val image_mime_type: String? = null
)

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
    val source: String = "chat"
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
    val imageAttached: Boolean = false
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