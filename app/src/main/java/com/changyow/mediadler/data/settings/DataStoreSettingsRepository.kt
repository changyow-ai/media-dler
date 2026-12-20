package com.changyow.mediadler.data.settings

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.AudioFormat
import com.changyow.mediadler.core.model.CloudTranscribeConfig
import com.changyow.mediadler.core.model.MediaKind
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.core.model.ShareMode
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.model.TranscribeLanguage
import com.changyow.mediadler.core.model.TranscribeModel
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.util.enumOrDefault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.settingsDataStore by preferencesDataStore(
    name = "settings",
    produceMigrations = { listOf(DataStoreSettingsRepository.CloudProfileMigration) },
)

class DataStoreSettingsRepository internal constructor(private val store: DataStore<Preferences>) : SettingsRepository {

    constructor(context: Context) : this(context.settingsDataStore)

    private object Keys {
        val shareMode = stringPreferencesKey("share_mode")
        val mediaKind = stringPreferencesKey("media_kind")
        val videoQuality = stringPreferencesKey("video_quality")
        val audioFormat = stringPreferencesKey("audio_format")
        val storageMode = stringPreferencesKey("storage_mode")
        val safTreeUri = stringPreferencesKey("saf_tree_uri")
        val downloadAllWhenMultiple = booleanPreferencesKey("download_all_when_multiple")
        val downloadRateLimit = longPreferencesKey("download_rate_limit_bytes_per_second")
        val adRemovalEnabled = booleanPreferencesKey("ad_removal_enabled")
        val weightedAdAnalysisEnabled = booleanPreferencesKey("weighted_ad_analysis_enabled")
        val autoUpdateYtDlpOnStartup = booleanPreferencesKey("auto_update_ytdlp_on_startup")
        val transcribeLanguage = stringPreferencesKey("transcribe_language")
        val transcribeEngine = stringPreferencesKey("transcribe_engine")
        val transcribeModel = stringPreferencesKey("transcribe_model")
        val apiProfiles = stringPreferencesKey("api_profiles")
        val cloudProfileId = stringPreferencesKey("cloud_profile_id")
        val cloudModel = stringPreferencesKey("cloud_model")
        val cloudCompress = booleanPreferencesKey("cloud_compress")
        val postProfileId = stringPreferencesKey("post_profile_id")
        val postModel = stringPreferencesKey("post_model")
        val postEffort = stringPreferencesKey("post_effort")
    }

    internal object CloudProfileMigration : DataMigration<Preferences> {
        private val baseUrl = stringPreferencesKey("cloud_base_url")
        private val apiKey = stringPreferencesKey("cloud_api_key")

        override suspend fun shouldMigrate(currentData: Preferences): Boolean =
            baseUrl in currentData || apiKey in currentData

        override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
            val url = remove(baseUrl).orEmpty().trimEnd('/')
            val key = remove(apiKey).orEmpty()
            if ((url.isNotBlank() || key.isNotBlank()) && Keys.apiProfiles !in this) {
                val profile = ApiProfile(UUID.randomUUID().toString(), "OpenRouter", ApiProvider.OPENROUTER, url, key)
                this[Keys.apiProfiles] = Json.encodeToString(listOf(profile))
                this[Keys.cloudProfileId] = profile.id
            }
        }

        override suspend fun cleanUp() = Unit
    }

    override val settings: Flow<AppSettings> = store.data.map { it.toAppSettings() }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        // Read-modify-write inside a single transaction so concurrent updates
        // can't clobber each other.
        store.edit { prefs ->
            prefs.write(transform(prefs.toAppSettings()))
        }
    }

    private fun Preferences.toAppSettings() = AppSettings(
        shareMode = enumOrDefault(this[Keys.shareMode], ShareMode.ASK),
        defaultMediaKind = enumOrDefault(this[Keys.mediaKind], MediaKind.VIDEO),
        defaultVideoQuality = enumOrDefault(this[Keys.videoQuality], VideoQuality.BEST),
        audioFormat = enumOrDefault(this[Keys.audioFormat], AudioFormat.MP3),
        // Android 9 has no MediaStore.Downloads collection, including after a restored backup.
        storageMode = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) StorageMode.SAF
            else enumOrDefault(this[Keys.storageMode], StorageMode.DOWNLOADS),
        safTreeUri = this[Keys.safTreeUri],
        downloadAllWhenMultiple = this[Keys.downloadAllWhenMultiple] ?: true,
        downloadRateLimitBytesPerSecond = this[Keys.downloadRateLimit]?.takeIf { it > 0 },
        adRemovalEnabled = this[Keys.adRemovalEnabled] ?: true,
        weightedAdAnalysisEnabled = this[Keys.weightedAdAnalysisEnabled] ?: false,
        autoUpdateYtDlpOnStartup = this[Keys.autoUpdateYtDlpOnStartup] ?: false,
        transcribeLanguage = enumOrDefault(this[Keys.transcribeLanguage], TranscribeLanguage.AUTO),
        transcribeEngine = enumOrDefault(this[Keys.transcribeEngine], TranscribeEngine.ON_DEVICE),
        transcribeModel = enumOrDefault(this[Keys.transcribeModel], TranscribeModel.SENSE_VOICE),
        apiProfiles = this[Keys.apiProfiles]?.let { Json.decodeFromString<List<ApiProfile>>(it) }.orEmpty(),
        cloud = CloudTranscribeConfig(
            profileId = this[Keys.cloudProfileId],
            openRouterModel = this[Keys.cloudModel] ?: "",
            compressAudio = this[Keys.cloudCompress] ?: false,
        ),
        postAi = PostAiConfig(
            profileId = this[Keys.postProfileId],
            model = this[Keys.postModel] ?: PostAiConfig().model,
            effort = this[Keys.postEffort] ?: PostAiConfig().effort,
        ),
    )

    private fun MutablePreferences.write(settings: AppSettings) {
        this[Keys.shareMode] = settings.shareMode.name
        this[Keys.mediaKind] = settings.defaultMediaKind.name
        this[Keys.videoQuality] = settings.defaultVideoQuality.name
        this[Keys.audioFormat] = settings.audioFormat.name
        this[Keys.storageMode] = settings.storageMode.name
        this[Keys.downloadAllWhenMultiple] = settings.downloadAllWhenMultiple
        this[Keys.adRemovalEnabled] = settings.adRemovalEnabled
        this[Keys.weightedAdAnalysisEnabled] = settings.weightedAdAnalysisEnabled
        val rate = settings.downloadRateLimitBytesPerSecond
        require(rate == null || rate > 0) { "Download rate must be positive" }
        if (rate != null) this[Keys.downloadRateLimit] = rate else remove(Keys.downloadRateLimit)
        this[Keys.autoUpdateYtDlpOnStartup] = settings.autoUpdateYtDlpOnStartup
        this[Keys.transcribeLanguage] = settings.transcribeLanguage.name
        this[Keys.transcribeEngine] = settings.transcribeEngine.name
        this[Keys.transcribeModel] = settings.transcribeModel.name
        this[Keys.apiProfiles] = Json.encodeToString(settings.apiProfiles)
        setOrRemove(Keys.cloudProfileId, settings.cloud.profileId)
        this[Keys.cloudModel] = settings.cloud.openRouterModel
        this[Keys.cloudCompress] = settings.cloud.compressAudio
        setOrRemove(Keys.postProfileId, settings.postAi.profileId)
        this[Keys.postModel] = settings.postAi.model
        this[Keys.postEffort] = settings.postAi.effort
        setOrRemove(Keys.safTreeUri, settings.safTreeUri)
    }

    private fun MutablePreferences.setOrRemove(key: Preferences.Key<String>, value: String?) {
        if (value == null) remove(key) else this[key] = value
    }
}
