package io.github.jamesgallagher.wordgames.data.update

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Updates through Screen Time's kid app (D48). On a device it manages, that app
 * is Device Owner and may install without asking; it accepts only Word Games,
 * signed with the release key, and only a newer version. Everywhere else
 * [available] is false and the system installer is used as before.
 */
class ScreenTimeInstaller(private val context: Context) {

    /** The kid app is here, is Device Owner, and is new enough to take updates. */
    fun available(): Boolean = runCatching {
        // The provider first: Android below 12 has no Screen Time and needs no further look.
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.packageManager.resolveContentProvider(AUTHORITY, 0)?.packageName == KID_PACKAGE &&
            context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(KID_PACKAGE)
    }.getOrDefault(false)

    suspend fun install(apkFile: File): Boolean = withContext(Dispatchers.IO) {
        try {
            // Unstable: if the kid app stops half-way we get an exception instead of being stopped with it.
            val client = context.contentResolver.acquireUnstableContentProviderClient(Uri.parse("content://$AUTHORITY"))
                ?: return@withContext false
            client.use {
                ParcelFileDescriptor.open(apkFile, ParcelFileDescriptor.MODE_READ_ONLY).use { apk ->
                    val answer = it.call(METHOD_INSTALL, null, Bundle().apply { putParcelable(KEY_APK, apk) })
                    val installed = answer?.getBoolean(KEY_INSTALLED) == true
                    if (!installed) Log.w(TAG, "Screen Time did not install: ${answer?.getString(KEY_REASON)}")
                    installed
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Screen Time did not install: $e")
            false
        }
    }

    private companion object {
        const val TAG = "ScreenTimeInstaller"

        // The contract with the kid app's PartnerInstallProvider.
        const val KID_PACKAGE = "au.screentime.kid"
        const val AUTHORITY = "au.screentime.kid.partnerinstall"
        const val METHOD_INSTALL = "install"
        const val KEY_APK = "apk"
        const val KEY_INSTALLED = "installed"
        const val KEY_REASON = "reason"
    }
}
