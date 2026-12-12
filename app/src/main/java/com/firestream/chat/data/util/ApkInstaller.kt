package com.firestream.chat.data.util

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.firestream.chat.data.call.FullScreenIntentAccess
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Installs a downloaded APK through [PackageInstaller.Session].
 *
 * Using a `PackageInstaller` session instead of `ACTION_VIEW` lets the installer
 * carry over `USE_FULL_SCREEN_INTENT` on Android 14+ when the current install
 * already has *Full screen notifications* granted, so updates do not force the
 * user to re-enable the toggle in system settings.
 *
 * Requires `REQUEST_INSTALL_PACKAGES` and the user must have granted
 * "Install unknown apps" for FireStream Chat. The user still sees and confirms
 * the standard Android installer dialog via [ApkInstallReceiver].
 */
@Singleton
class ApkInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val fullScreenIntentAccess: FullScreenIntentAccess,
) {
    suspend fun install(apkFile: File) = withContext(Dispatchers.IO) {
        require(apkFile.isFile && apkFile.length() > 0L) {
            "APK file is missing or empty: ${apkFile.path}"
        }
        val packageInstaller = context.packageManager.packageInstaller
        val sizeBytes = apkFile.length()
        val sessionId = createSessionWithFallback(packageInstaller, sizeBytes)
        var committed = false
        try {
            packageInstaller.openSession(sessionId).use { session ->
                session.openWrite(APK_ENTRY_NAME, 0L, sizeBytes).use { out ->
                    apkFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    session.fsync(out)
                }
                session.commit(statusIntentSender(sessionId))
                committed = true
            }
        } finally {
            if (!committed) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
    }

    private fun createSessionWithFallback(
        packageInstaller: PackageInstaller,
        sizeBytes: Long,
    ): Int {
        val wantCarryOver = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            fullScreenIntentAccess.isGranted()
        return try {
            packageInstaller.createSession(buildSessionParams(sizeBytes, wantCarryOver))
        } catch (e: SecurityException) {
            if (!wantCarryOver) throw e
            Log.w(TAG, "Installer rejected USE_FULL_SCREEN_INTENT carryover; retrying with default params", e)
            packageInstaller.createSession(buildSessionParams(sizeBytes, carryOverFullScreenAccess = false))
        }
    }

    internal fun buildSessionParams(
        sizeBytes: Long,
        carryOverFullScreenAccess: Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                fullScreenIntentAccess.isGranted(),
    ): PackageInstaller.SessionParams =
        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(sizeBytes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                carryOverFullScreenAccess
            ) {
                setPermissionState(
                    Manifest.permission.USE_FULL_SCREEN_INTENT,
                    PackageInstaller.SessionParams.PERMISSION_STATE_GRANTED,
                )
            }
        }

    internal fun statusIntentSender(sessionId: Int): IntentSender {
        val intent = Intent(context, ApkInstallReceiver::class.java).apply {
            action = ApkInstallReceiver.ACTION_INSTALL_STATUS
        }
        // PackageInstaller.Session.commit fills in EXTRA_STATUS / EXTRA_INTENT on
        // this PendingIntent, so FLAG_MUTABLE is required. Explicit component keeps
        // it compliant with Android 14's mutable-implicit-PendingIntent restriction.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender
    }

    /**
     * Activity intent for the "Update ready" notification. Launching a
     * foreground translucent activity from the notification tap qualifies for
     * Android's background-activity-launch exemption so [ApkInstallReceiver]
     * can present the system confirmation dialog even when the app was closed.
     */
    fun installActivityIntent(apkFile: File): Intent =
        Intent(context, ApkInstallActivity::class.java).apply {
            putExtra(ApkInstallActivity.EXTRA_APK_PATH, apkFile.absolutePath)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun canRequestInstall(): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /**
     * Intent that opens the per-app "Install unknown apps" settings screen so
     * the user can grant the permission. Caller is responsible for adding
     * `FLAG_ACTIVITY_NEW_TASK` if launching from a non-activity context.
     */
    fun installPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    private companion object {
        const val TAG = "ApkInstaller"
        const val APK_ENTRY_NAME = "base.apk"
    }
}
