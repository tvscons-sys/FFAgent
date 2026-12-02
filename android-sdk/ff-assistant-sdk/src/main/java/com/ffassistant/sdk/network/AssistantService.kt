package com.ffassistant.sdk.network

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Response
import java.io.IOException

internal class AssistantService(private val api: AssistantApi) {
    suspend fun sendMessage(request: ChatRequest): AssistantResult<ChatResponse> =
        execute { api.chat(request) }

    suspend fun streamMessage(
        request: ChatRequest,
        onToken: (String) -> Unit
    ): AssistantResult<ChatResponse> = withContext(Dispatchers.IO) {
        try {
            val response = api.chatStream(request)
            if (!response.isSuccessful) {
                val message = response.errorBody()?.string()
                return@withContext AssistantResult.Failure(AssistantError.Http(response.code(), message))
            }
            val body = response.body()
                ?: return@withContext AssistantResult.Failure(AssistantError.InvalidResponse())
            var completedResponse: ChatResponse? = null
            body.use { responseBody ->
                val source = responseBody.source()
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data: ")) continue
                    val event = JsonParser.parseString(line.substring(6)).asJsonObject
                    when (event.get("type")?.asString) {
                        "token" -> event.get("text")?.asString?.takeIf(String::isNotEmpty)?.let(onToken)
                        "done" -> completedResponse = Gson().fromJson(
                            event.getAsJsonObject("response"), ChatResponse::class.java
                        )
                        "error" -> return@withContext AssistantResult.Failure(
                            AssistantError.InvalidResponse(IOException(event.get("message")?.asString))
                        )
                    }
                }
            }
            completedResponse?.let { AssistantResult.Success(it) }
                ?: AssistantResult.Failure(AssistantError.InvalidResponse(IOException("Stream ended before completion")))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (io: IOException) {
            AssistantResult.Failure(AssistantError.Network(io))
        } catch (unexpected: Exception) {
            AssistantResult.Failure(AssistantError.InvalidResponse(unexpected))
        }
    }

    suspend fun generateTitle(request: ChatTitleRequest): AssistantResult<ChatTitleResponse> =
        execute { api.chatTitle(request) }

    suspend fun summarizeTicket(request: ChatTicketSummaryRequest): AssistantResult<ChatTicketSummaryResponse> =
        execute { api.ticketSummary(request) }

    suspend fun classifyIssue(request: ChatIssueRequest): AssistantResult<ChatIssueResponse> =
        execute { api.classifyIssue(request) }

    suspend fun createTicket(request: TicketRequest): AssistantResult<TicketResponse> =
        execute { api.createTicket(request) }

    private suspend fun <T> execute(call: suspend () -> Response<T>): AssistantResult<T> = try {
        val response = call()
        if (response.isSuccessful) {
            response.body()?.let { AssistantResult.Success(it) }
                ?: AssistantResult.Failure(AssistantError.InvalidResponse())
        } else {
            AssistantResult.Failure(AssistantError.Http(response.code(), response.errorBody()?.string()))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (io: IOException) {
        AssistantResult.Failure(AssistantError.Network(io))
    } catch (unexpected: Exception) {
        AssistantResult.Failure(AssistantError.InvalidResponse(unexpected))
    }
}