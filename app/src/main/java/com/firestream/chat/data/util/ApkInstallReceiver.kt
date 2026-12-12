package com.firestream.chat.data.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import androidx.core.content.IntentCompat

/**
 * Receives [PackageInstaller] session commit callbacks from [ApkInstaller].
 *
 * When the system asks for user confirmation (`STATUS_PENDING_USER_ACTION`),
 * this receiver starts the system installer dialog carried in
 * [Intent.EXTRA_INTENT].
 */
class ApkInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = IntentCompat.getParcelableExtra(
                    intent,
                    Intent.EXTRA_INTENT,
                    Intent::class.java,
                )
                if (confirmIntent == null) {
                    Log.w(TAG, "STATUS_PENDING_USER_ACTION without EXTRA_INTENT")
                    return
                }
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(confirmIntent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch install confirmation dialog", e)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "APK update installed successfully")
            }
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Log.w(TAG, "APK install failed: status=$status message=$message")
            }
        }
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.firestream.chat.action.APK_INSTALL_STATUS"
        private const val TAG = "ApkInstallReceiver"
    }
}
