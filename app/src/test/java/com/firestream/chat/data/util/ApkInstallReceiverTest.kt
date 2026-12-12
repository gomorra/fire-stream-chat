package com.firestream.chat.data.util

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ApkInstallReceiverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val receiver = ApkInstallReceiver()

    @Test
    fun `launches confirmation activity on STATUS_PENDING_USER_ACTION`() {
        val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")
        val broadcast = Intent(ApkInstallReceiver.ACTION_INSTALL_STATUS).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
            putExtra(Intent.EXTRA_INTENT, confirm)
        }

        receiver.onReceive(app, broadcast)

        val started = shadowOf(app).nextStartedActivity
        assertNotNull(started)
        assertEquals("android.content.pm.action.CONFIRM_INSTALL", started.action)
        assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }

    @Test
    fun `ignores STATUS_PENDING_USER_ACTION when EXTRA_INTENT is absent`() {
        val broadcast = Intent(ApkInstallReceiver.ACTION_INSTALL_STATUS).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
        }

        receiver.onReceive(app, broadcast)

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `starts no activity on STATUS_SUCCESS or STATUS_FAILURE`() {
        for (status in listOf(PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE)) {
            val broadcast = Intent(ApkInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, status)
                putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "test")
            }

            receiver.onReceive(app, broadcast)
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }
}
