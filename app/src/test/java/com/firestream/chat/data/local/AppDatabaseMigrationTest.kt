package com.firestream.chat.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.firestream.chat.di.DatabaseModule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Schema and migration harness for [AppDatabase] and [SignalDatabase].
 *
 * Every Room version bump from AppDatabase v35 and SignalDatabase v1 onward must
 * add an explicit Migration and a test here verifying both schema validity and
 * data preservation across the upgrade.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class AppDatabaseMigrationTest {

    @get:Rule
    val appHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @get:Rule
    val signalHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SignalDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun `AppDatabase baseline v35 migrates cleanly to current version and preserves rows`() {
        val dbName = "app-migration-v35-test.db"
        appHelper.createDatabase(dbName, 35).apply {
            execSQL(
                """
                INSERT INTO messages (
                    id, chatId, senderId, content, type, status, timestamp,
                    reactions, isForwarded, readBy, deliveredTo, mentions, emojiSizes,
                    isPinned, isHd, timerAlarmStyle, timerAlarmSound, isVideoCall,
                    localUri, isStarred, outboxAttempts
                ) VALUES (
                    'm1', 'c1', 'u1', 'decrypted hello', 'TEXT', 'SENT', 12345,
                    '{}', 0, '{}', '{}', '[]', '{}',
                    0, 0, 'DEFAULT', 'DEFAULT', 0,
                    '/data/local/file.jpg', 1, 0
                )
                """.trimIndent()
            )
            close()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            db.openHelper.writableDatabase
            assertEquals(AppDatabase.CURRENT_VERSION, db.openHelper.readableDatabase.version)

            val row = runBlocking { db.messageDao().getMessageById("m1") }!!
            assertEquals("decrypted hello", row.content)
            assertEquals("/data/local/file.jpg", row.localUri)
            assertTrue(row.isStarred)
            assertNull(row.localThumbUri)
            assertNull(row.mediaKey)
            assertNull(row.mediaIv)
            assertNull(row.mediaSha256)
            assertNull(row.thumbKey)
            assertNull(row.thumbIv)
            assertNull(row.thumbSha256)
            assertNull(row.outboxImageQuality)
            assertNull(row.outboxIncludeMetadata)
        } finally {
            db.close()
        }
    }

    @Test
    fun `AppDatabase v36 migrates cleanly to v37 and preserves rows`() {
        val dbName = "app-migration-v36-37-test.db"
        appHelper.createDatabase(dbName, 36).apply {
            execSQL(
                """
                INSERT INTO messages (
                    id, chatId, senderId, content, type, status, timestamp,
                    reactions, isForwarded, readBy, deliveredTo, mentions, emojiSizes,
                    isPinned, isHd, timerAlarmStyle, timerAlarmSound, isVideoCall,
                    localUri, isStarred, outboxAttempts
                ) VALUES (
                    'm36', 'c1', 'u1', 'photo', 'IMAGE', 'SENT', 99999,
                    '{}', 0, '{}', '{}', '[]', '{}',
                    0, 1, 'DEFAULT', 'DEFAULT', 0,
                    '/data/local/photo.jpg', 0, 0
                )
                """.trimIndent()
            )
            close()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            db.openHelper.writableDatabase
            assertEquals(AppDatabase.CURRENT_VERSION, db.openHelper.readableDatabase.version)

            val row = runBlocking { db.messageDao().getMessageById("m36") }!!
            assertEquals("photo", row.content)
            assertTrue(row.isHd)
            assertEquals("/data/local/photo.jpg", row.localUri)
            assertNull(row.outboxImageQuality)
            assertNull(row.outboxIncludeMetadata)
        } finally {
            db.close()
        }
    }

    @Test
    fun `SignalDatabase baseline v1 migrates cleanly to current version`() {
        val dbName = "signal-migration-v1-test.db"
        signalHelper.createDatabase(dbName, 1).apply {
            execSQL(
                "INSERT INTO signal_identity (id, identityKeyPair, registrationId) VALUES (1, X'0102', 42)"
            )
            execSQL(
                "INSERT INTO signal_prekeys (preKeyId, record) VALUES (1, X'0304')"
            )
            close()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, SignalDatabase::class.java, dbName)
            .addMigrations(*SignalDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
        try {
            db.openHelper.writableDatabase
            assertEquals(SignalDatabase.CURRENT_VERSION, db.openHelper.readableDatabase.version)

            val identity = db.signalDao().getIdentity()!!
            assertEquals(42, identity.registrationId)
            assertEquals(2, identity.nextPreKeyId)
            assertFalse(identity.bundlePublished)

            val preKey = db.signalDao().getPreKey(1)!!
            assertTrue(preKey.uploaded)
            assertEquals(0, db.signalDao().getUnuploadedPreKeys().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `destructive fallback is limited to legacy versions below 35`() {
        assertTrue(1 in AppDatabase.LEGACY_DESTRUCTIVE_VERSIONS)
        assertTrue(34 in AppDatabase.LEGACY_DESTRUCTIVE_VERSIONS)
        assertFalse(35 in AppDatabase.LEGACY_DESTRUCTIVE_VERSIONS)
        assertEquals(34, AppDatabase.LEGACY_DESTRUCTIVE_VERSIONS.size)
    }

    @Test
    fun `DatabaseModule upgrades legacy pre-v35 AppDatabase destructively`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("fire_stream_chat.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
            raw.version = 34
        }

        val appDb = DatabaseModule.provideDatabase(context)
        try {
            assertEquals(AppDatabase.CURRENT_VERSION, appDb.openHelper.writableDatabase.version)
        } finally {
            appDb.close()
        }
    }

    @Test
    fun `DatabaseModule refuses destructive migration on unmigrated AppDatabase version`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("fire_stream_chat.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
            raw.version = AppDatabase.CURRENT_VERSION + 1
        }

        val appDb = DatabaseModule.provideDatabase(context)
        try {
            assertThrows(IllegalStateException::class.java) {
                appDb.openHelper.writableDatabase
            }
        } finally {
            appDb.close()
        }
    }

    @Test
    fun `DatabaseModule refuses destructive migration on unmigrated SignalDatabase version`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = context.getDatabasePath("signal.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
            raw.version = SignalDatabase.CURRENT_VERSION + 1
        }

        val signalDb = DatabaseModule.provideSignalDatabase(context)
        try {
            assertThrows(IllegalStateException::class.java) {
                signalDb.openHelper.writableDatabase
            }
        } finally {
            signalDb.close()
        }
    }
}
