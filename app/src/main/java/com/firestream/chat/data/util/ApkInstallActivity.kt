package com.firestream.chat.data.util

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * Translucent trampoline launched by the "Update ready" notification tap.
 *
 * Tapping a notification activity PendingIntent brings the app into the
 * foreground under Android's background-activity-launch exemption, allowing
 * [ApkInstaller] to commit a [android.content.pm.PackageInstaller] session and
 * [ApkInstallReceiver] to present the system confirmation dialog even when the
 * app was closed. Declared with `android:noHistory="true"` so it finishes
 * automatically as soon as the confirmation dialog appears on top of it.
 */
@AndroidEntryPoint
class ApkInstallActivity : ComponentActivity() {

    @Inject
    lateinit var apkInstaller: ApkInstaller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val apkPath = intent.getStringExtra(EXTRA_APK_PATH)
        val apkFile = apkPath?.let(::File)
        if (apkFile == null || !apkFile.isFile || apkFile.length() <= 0L) {
            Log.w(TAG, "Missing or empty APK path: $apkPath")
            finish()
            return
        }
        if (!apkInstaller.canRequestInstall()) {
            startActivity(apkInstaller.installPermissionIntent())
            finish()
            return
        }
        lifecycleScope.launch {
            try {
                apkInstaller.install(apkFile)
                // Normally `android:noHistory="true"` finishes this activity as soon as
                // ApkInstallReceiver launches the confirmation dialog. The timeout guards
                // against a silent system rejection leaving a translucent activity behind.
                delay(FALLBACK_FINISH_TIMEOUT_MS)
                if (!isFinishing) finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start APK install session", e)
                finish()
            }
        }
    }

    companion object {
        const val EXTRA_APK_PATH = "com.firestream.chat.extra.APK_PATH"
        private const val FALLBACK_FINISH_TIMEOUT_MS = 10_000L
        private const val TAG = "ApkInstallActivity"
    }
}
