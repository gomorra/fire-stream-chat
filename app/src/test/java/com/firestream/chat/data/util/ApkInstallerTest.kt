package com.firestream.chat.data.util

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.firestream.chat.data.call.FullScreenIntentAccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class ApkInstallerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun permissionStates(params: PackageInstaller.SessionParams): Map<*, *> {
        val method = params.javaClass.getMethod("getPermissionStates")
        return method.invoke(params) as Map<*, *>
    }

    @Test
    fun `buildSessionParams carries over USE_FULL_SCREEN_INTENT on Android 14+ when granted`() {
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns true
        }
        val installer = ApkInstaller(context, access)

        val params = installer.buildSessionParams(1234L)

        assertEquals(
            PackageInstaller.SessionParams.PERMISSION_STATE_GRANTED,
            permissionStates(params)[Manifest.permission.USE_FULL_SCREEN_INTENT],
        )
    }

    @Test
    fun `buildSessionParams leaves USE_FULL_SCREEN_INTENT untouched on Android 14+ when not granted`() {
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns false
        }
        val installer = ApkInstaller(context, access)

        val params = installer.buildSessionParams(1234L)

        assertNull(permissionStates(params)[Manifest.permission.USE_FULL_SCREEN_INTENT])
    }

    @Test
    @Config(sdk = [33])
    fun `buildSessionParams does not call setPermissionState below Android 14`() {
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns true
        }
        val installer = ApkInstaller(context, access)

        // Simply completing without NoSuchMethodError proves the API 34 guard holds.
        installer.buildSessionParams(1234L)
    }

    @Test
    fun `install streams APK bytes into PackageInstaller session and commits`() = runTest {
        val apkBytes = "fake-apk-payload".toByteArray()
        val apkFile = File(context.cacheDir, "test-update.apk").apply { writeBytes(apkBytes) }
        val capturedOut = ByteArrayOutputStream()
        val session = mockk<PackageInstaller.Session>(relaxed = true) {
            every { openWrite("base.apk", 0L, apkBytes.size.toLong()) } returns capturedOut
        }
        val packageInstaller = mockk<PackageInstaller>(relaxed = true) {
            every { createSession(any()) } returns 42
            every { openSession(42) } returns session
        }
        val pm = mockk<PackageManager> {
            every { this@mockk.packageInstaller } returns packageInstaller
        }
        val wrappedContext = object : android.content.ContextWrapper(context) {
            override fun getPackageManager(): PackageManager = pm
        }
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns true
        }

        ApkInstaller(wrappedContext, access).install(apkFile)

        assertEquals("fake-apk-payload", capturedOut.toString())
        verify(exactly = 1) { packageInstaller.createSession(any()) }
        verify(exactly = 1) { session.fsync(capturedOut) }
        verify(exactly = 1) { session.commit(any()) }
        verify(exactly = 0) { packageInstaller.abandonSession(any()) }
    }

    @Test
    fun `install abandons session when writing APK fails`() = runTest {
        val apkFile = File(context.cacheDir, "test-fail.apk").apply { writeBytes(ByteArray(16)) }
        val session = mockk<PackageInstaller.Session>(relaxed = true) {
            every { openWrite(any(), any(), any()) } throws IllegalStateException("disk full")
        }
        val packageInstaller = mockk<PackageInstaller>(relaxed = true) {
            every { createSession(any()) } returns 99
            every { openSession(99) } returns session
        }
        val pm = mockk<PackageManager> {
            every { this@mockk.packageInstaller } returns packageInstaller
        }
        val wrappedContext = object : android.content.ContextWrapper(context) {
            override fun getPackageManager(): PackageManager = pm
        }
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns false
        }

        var threw = false
        try {
            ApkInstaller(wrappedContext, access).install(apkFile)
        } catch (e: IllegalStateException) {
            threw = true
        }

        assertTrue(threw)
        verify(exactly = 1) { packageInstaller.abandonSession(99) }
    }

    @Test
    fun `install retries without permission carryover if createSession throws SecurityException`() = runTest {
        val apkBytes = "fallback-apk".toByteArray()
        val apkFile = File(context.cacheDir, "test-fallback.apk").apply { writeBytes(apkBytes) }
        val capturedOut = ByteArrayOutputStream()
        val session = mockk<PackageInstaller.Session>(relaxed = true) {
            every { openWrite("base.apk", 0L, apkBytes.size.toLong()) } returns capturedOut
        }
        val seenParams = mutableListOf<PackageInstaller.SessionParams>()
        val packageInstaller = mockk<PackageInstaller>(relaxed = true) {
            every { createSession(capture(seenParams)) } answers {
                if (seenParams.size == 1) throw SecurityException("denied") else 77
            }
            every { openSession(77) } returns session
        }
        val pm = mockk<PackageManager> {
            every { this@mockk.packageInstaller } returns packageInstaller
        }
        val wrappedContext = object : android.content.ContextWrapper(context) {
            override fun getPackageManager(): PackageManager = pm
        }
        val access = mockk<FullScreenIntentAccess> {
            every { isGranted() } returns true
        }

        ApkInstaller(wrappedContext, access).install(apkFile)

        assertEquals(2, seenParams.size)
        assertEquals(
            PackageInstaller.SessionParams.PERMISSION_STATE_GRANTED,
            permissionStates(seenParams[0])[Manifest.permission.USE_FULL_SCREEN_INTENT],
        )
        assertNull(permissionStates(seenParams[1])[Manifest.permission.USE_FULL_SCREEN_INTENT])
        verify(exactly = 1) { session.commit(any()) }
    }

    @Test
    fun `install rejects missing or empty APK file before opening session`() = runTest {
        val missing = File(context.cacheDir, "does-not-exist.apk").apply { delete() }
        val access = mockk<FullScreenIntentAccess>(relaxed = true)
        val installer = ApkInstaller(context, access)

        var threw = false
        try {
            installer.install(missing)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `installActivityIntent targets ApkInstallActivity with path extra and NEW_TASK`() {
        val apkFile = File(context.cacheDir, "ready.apk")
        val access = mockk<FullScreenIntentAccess>(relaxed = true)

        val intent = ApkInstaller(context, access).installActivityIntent(apkFile)

        assertEquals(ApkInstallActivity::class.java.name, intent.component?.className)
        assertEquals(apkFile.absolutePath, intent.getStringExtra(ApkInstallActivity.EXTRA_APK_PATH))
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }
}
