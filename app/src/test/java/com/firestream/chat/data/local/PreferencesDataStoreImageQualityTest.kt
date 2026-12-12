package com.firestream.chat.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import com.firestream.chat.domain.model.ImageQuality
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PreferencesDataStoreImageQualityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `imageQualityFlow defaults to STANDARD and includePhotoMetadataFlow defaults to false`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "prefs_default.preferences_pb") },
        )
        val prefs = PreferencesDataStore(dataStore)

        assertEquals(ImageQuality.STANDARD, prefs.imageQualityFlow.first())
        assertFalse(prefs.includePhotoMetadataFlow.first())
    }

    @Test
    fun `legacy send_images_full_quality true migrates seamlessly to ImageQuality ORIGINAL`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "prefs_legacy_true.preferences_pb") },
        )
        val legacyKey = booleanPreferencesKey("send_images_full_quality")
        dataStore.edit { it[legacyKey] = true }

        val prefs = PreferencesDataStore(dataStore)

        assertEquals(ImageQuality.ORIGINAL, prefs.imageQualityFlow.first())

        prefs.setImageQuality(ImageQuality.HIGH)
        assertEquals(ImageQuality.HIGH, prefs.imageQualityFlow.first())
        assertNull(dataStore.data.first()[legacyKey])
    }

    @Test
    fun `legacy send_images_full_quality false resolves to ImageQuality STANDARD`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "prefs_legacy_false.preferences_pb") },
        )
        dataStore.edit { it[booleanPreferencesKey("send_images_full_quality")] = false }

        val prefs = PreferencesDataStore(dataStore)

        assertEquals(ImageQuality.STANDARD, prefs.imageQualityFlow.first())
    }

    @Test
    fun `setIncludePhotoMetadata persists toggle value`() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { File(tempFolder.root, "prefs_metadata.preferences_pb") },
        )
        val prefs = PreferencesDataStore(dataStore)

        assertFalse(prefs.includePhotoMetadataFlow.first())
        prefs.setIncludePhotoMetadata(true)
        assertTrue(prefs.includePhotoMetadataFlow.first())
    }
}
