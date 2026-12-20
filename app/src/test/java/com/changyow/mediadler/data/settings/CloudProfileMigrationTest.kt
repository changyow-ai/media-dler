package com.changyow.mediadler.data.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.settings.DataStoreSettingsRepository.CloudProfileMigration
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudProfileMigrationTest {
    @get:Rule val folder = TemporaryFolder()

    private suspend fun TestScope.upgrade(url: String, key: String): DataStoreSettingsRepository {
        val file = File(folder.root, "settings.preferences_pb")
        val legacy = Job(backgroundScope.coroutineContext.job)
        PreferenceDataStoreFactory.create(scope = backgroundScope + legacy) { file }.edit {
            it[stringPreferencesKey("cloud_base_url")] = url
            it[stringPreferencesKey("cloud_api_key")] = key
            it[stringPreferencesKey("cloud_model")] = "openai/whisper-large-v3-turbo"
            it[booleanPreferencesKey("cloud_compress")] = true
        }
        legacy.cancelAndJoin()
        val store = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            migrations = listOf(CloudProfileMigration),
        ) { file }
        val migrated = store.data.first()
        assertFalse(CloudProfileMigration.shouldMigrate(migrated))
        assertEquals(migrated, CloudProfileMigration.migrate(migrated))
        return DataStoreSettingsRepository(store)
    }

    @Test fun upgradeKeepsDestinationAndSelectionsWhenAnotherProfileIsAdded() = runTest {
        val repo = upgrade("https://proxy.example/api/v1/", "test-only")
        val original = repo.settings.first()
        val router = original.apiProfiles.single()
        assertEquals(ApiProvider.OPENROUTER, router.provider)
        assertEquals("https://proxy.example/api/v1", router.baseUrl)
        assertEquals("test-only", router.apiKey)
        assertEquals(router.id, original.cloud.profileId)
        assertEquals("openai/whisper-large-v3-turbo", original.cloud.openRouterModel)
        assertTrue(original.cloud.compressAudio)
        assertNull(original.postAi.profileId)

        val other = ApiProfile("other", "工作", ApiProvider.OPENAI, "https://api.example/v1", "other-key")
        val post = PostAiConfig(other.id, "gpt-6.2-sol", "medium")
        repo.update { it.copy(apiProfiles = it.apiProfiles + other, postAi = post) }
        val saved = repo.settings.first()
        assertEquals(listOf(router, other), saved.apiProfiles)
        assertEquals(original.cloud, saved.cloud)
        assertEquals(post, saved.postAi)
        assertEquals(router, saved.cloudProfile)
        assertEquals(other, saved.postProfile)
        repo.update { it.copy(cloud = it.cloud.copy(profileId = other.id)) }
        val rotated = other.copy(name = "工作用", apiKey = "new-key")
        repo.update { it.copy(apiProfiles = listOf(router, rotated)) }
        val shared = repo.settings.first()
        assertEquals(rotated, shared.cloudProfile)
        assertEquals(rotated, shared.postProfile)
        assertEquals("gpt-transcribe", shared.transcriptionModel)
        assertEquals(post, shared.postAi)
        repo.update { it.removeApiProfile(other.id) }
        val removed = repo.settings.first()
        assertEquals(listOf(router), removed.apiProfiles)
        assertNull(removed.cloud.profileId)
        assertNull(removed.postAi.profileId)
    }

    @Test fun aKeyWithoutADestinationStaysUnconfigured() = runTest {
        val settings = upgrade("", "test-only").settings.first()
        assertEquals("test-only", settings.apiProfiles.single().apiKey)
        assertNull(settings.cloudProfile)
    }

    @Test fun emptyCredentialsDoNotCreateAPhantomProfile() = runTest {
        val settings = upgrade("", "").settings.first()
        assertTrue(settings.apiProfiles.isEmpty())
        assertNull(settings.cloud.profileId)
        assertTrue(settings.cloud.compressAudio)
    }
}
