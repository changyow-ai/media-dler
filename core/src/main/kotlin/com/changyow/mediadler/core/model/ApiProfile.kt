package com.changyow.mediadler.core.model

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class ApiProvider(val label: String, val defaultBaseUrl: String) {
    OPENAI("OpenAI", "https://api.openai.com/v1"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1"),
}

@Serializable
data class ApiProfile(
    val id: String,
    val name: String,
    val provider: ApiProvider,
    val baseUrl: String,
    val apiKey: String,
) {
    val validUrl: Boolean get() {
        val url = baseUrl.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && baseUrl.none(Char::isWhitespace)
    }

    val validKey: Boolean get() = apiKey.isNotEmpty() && apiKey.all { it in '!'..'~' }

    val isReady: Boolean get() = name.isNotBlank() && validUrl && validKey

    val maskedKey: String get() = when {
        apiKey.isBlank() -> "未設定金鑰"
        apiKey.length <= 4 -> "••••"
        else -> "•••• ${apiKey.takeLast(4)}"
    }

    override fun toString() = "ApiProfile(id=$id, provider=$provider)"
}

data class CloudTranscribeConfig(
    val profileId: String? = null,
    val openRouterModel: String = "",
    val compressAudio: Boolean = false,
)

data class PostAiConfig(
    val profileId: String? = null,
    val model: String = "gpt-6.1-terra",
    val effort: String = "low",
)
