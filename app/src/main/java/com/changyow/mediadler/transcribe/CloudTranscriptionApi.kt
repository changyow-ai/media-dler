package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.data.api.ApiClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okio.BufferedSink
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import java.io.File
import java.io.IOException

private val transcriptionJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class TranscriptionResponse(
    val text: String,
    val language: String? = null,
    val languages: List<Language> = emptyList(),
) {
    @Serializable
    data class Language(val code: String)
}

internal suspend fun postTranscription(
    profile: ApiProfile,
    model: String,
    audio: File,
    language: String?,
): Transcript {
    val body = when (profile.provider) {
        ApiProvider.OPENAI -> {
            val mediaType = if (audio.extension == "m4a") "audio/mp4" else "audio/wav"
            MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .apply { if (language != null) addFormDataPart("languages[]", language) }
                .addFormDataPart("file", audio.name, audio.asRequestBody(mediaType.toMediaType()))
                .build()
        }
        ApiProvider.OPENROUTER -> OpenRouterAudio(model, audio, language)
    }
    val response = ApiClient.request(profile, "audio/transcriptions", body)
    val data = try {
        transcriptionJson.decodeFromJsonElement<TranscriptionResponse>(response)
    } catch (_: SerializationException) {
        throw IOException("${profile.provider.label} 轉錄回應格式有誤")
    }
    return Transcript(data.text, data.languages.firstOrNull()?.code ?: data.language)
}

private class OpenRouterAudio(model: String, private val audio: File, language: String?) : RequestBody() {
    private val prefix = buildString {
        append("{\"model\":${JsonPrimitive(model)}")
        if (language != null) append(",\"language\":${JsonPrimitive(language)}")
        append(",\"input_audio\":{\"format\":\"${audio.extension}\",\"data\":\"")
    }.encodeUtf8()
    private val suffix = "\"}}".encodeUtf8()

    override fun contentType() = "application/json".toMediaType()

    override fun contentLength() = prefix.size + 4 * ((audio.length() + 2) / 3) + suffix.size

    override fun writeTo(sink: BufferedSink) {
        sink.write(prefix)
        audio.source().buffer().use { source ->
            val block = 3 * 8192L
            while (source.request(block)) sink.writeUtf8(source.readByteString(block).base64())
            sink.writeUtf8(source.readByteString().base64())
        }
        sink.write(suffix)
    }
}
