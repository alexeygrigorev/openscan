package io.github.alexeygrigorev.openscan

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import io.github.alexeygrigorev.openscan.data.DataStoreSettingsRepository
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Default-off logic against a real (file-backed) DataStore in a temp
 * directory: an empty DataStore must expose the opt-in as disabled.
 */
class SettingsRepositoryDefaultOffTest {

    private val scope = CoroutineScope(Job() + Dispatchers.IO)

    @After
    fun closeStore() {
        scope.cancel()
    }

    private fun repositoryInTempDir(): DataStoreSettingsRepository {
        val dir = Files.createTempDirectory("openscan-settings-test")
        // FileStorage uses File.renameTo, which cannot replace the existing
        // file on Windows. The Okio storage still exercises real persistence.
        val storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) {
            dir.resolve("settings.preferences_pb").toOkioPath()
        }
        val dataStore = PreferenceDataStoreFactory.create(storage = storage, scope = scope)
        return DataStoreSettingsRepository(dataStore)
    }

    @Test
    fun `default constant is off`() {
        assertEquals(false, DataStoreSettingsRepository.DEFAULT_FEEDBACK_UPLOAD_ENABLED)
    }

    @Test
    fun `empty datastore exposes feedback upload as disabled`() = runBlocking {
        val repository = repositoryInTempDir()
        assertFalse(repository.feedbackUploadEnabled.first())
    }

    @Test
    fun `setter persists the opt-in and it can be turned off again`() = runBlocking {
        val repository = repositoryInTempDir()
        assertFalse(repository.feedbackUploadEnabled.first())
        repository.setFeedbackUploadEnabled(true)
        assertTrue(repository.feedbackUploadEnabled.first())
        repository.setFeedbackUploadEnabled(false)
        assertFalse(repository.feedbackUploadEnabled.first())
    }
}
