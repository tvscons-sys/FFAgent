package com.ffassistant.sdk.data

import android.content.Context
import com.ffassistant.sdk.FfAssistant
import com.ffassistant.sdk.network.AssistantResult
import com.ffassistant.sdk.network.ChatMessage
import com.ffassistant.sdk.network.ChatRequest
import com.ffassistant.sdk.network.Sender
import com.ffassistant.sdk.network.TicketRequest
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

internal class ChatRepository(context: Context) {
    private val gson = Gson()
    private val preferences = context.getSharedPreferences("ff_assistant_cache", Context.MODE_PRIVATE)
    val sessionId: String = preferences.getString("session_id", null) ?: UUID.randomUUID().toString().also {
        preferences.edit().putString("session_id", it).apply()
    }

    fun loadMessages(): List<ChatMessage> {
        val json = preferences.getString("messages", null) ?: return emptyList()
        return runCatching {
            gson.fromJson<List<ChatMessage>>(json, object : TypeToken<List<ChatMessage>>() {}.type)
        }.getOrDefault(emptyList())
    }

    fun saveMessage(message: ChatMessage) {
        val updated = (loadMessages() + message).takeLast(100)
        preferences.edit().putString("messages", gson.toJson(updated)).apply()
    }

    fun clearMessages() {
        preferences.edit().remove("messages").apply()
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
        imageMimeType: String? = null
    ): AssistantResult<com.ffassistant.sdk.network.ChatResponse> {
        return FfAssistant.service.sendMessage(
            ChatRequest(
                query = text,
                language = language.code,
                image_base64 = imageBase64,
                image_mime_type = imageMimeType
            )
        )
    }

    suspend fun createTicket(title: String, description: String, source: String): AssistantResult<com.ffassistant.sdk.network.TicketResponse> {
        return FfAssistant.service.createTicket(TicketRequest(title, description, source))
    }

    fun updateMessage(message: ChatMessage) {
        val updated = loadMessages().map { if (it.id == message.id) message else it }
        preferences.edit().putString("messages", gson.toJson(updated)).apply()
    }

    fun userMessage(text: String, imageAttached: Boolean = false) =
        ChatMessage(UUID.randomUUID().toString(), text, Sender.USER, imageAttached = imageAttached)
    fun assistantMessage(text: String, retrievedCount: Int = -1) =
        ChatMessage(UUID.randomUUID().toString(), text, Sender.ASSISTANT, retrievedCount = retrievedCount)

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