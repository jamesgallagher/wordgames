package io.github.jamesgallagher.wordgames.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Boundary around the system package installer (Stage B4 / D17). The Android
 * implementation launches the real system installer; tests substitute a fake
 * (AGENTS.md D26: PackageManager/install-intent is an external boundary).
 */
interface ApkInstaller {

    /** ``PackageManager.canRequestPackageInstalls()`` (API 26+, D23 minSdk). */
    fun canRequestPackageInstalls(): Boolean

    /** Offers [apkFile] to the system installer (ACTION_VIEW + APK mime). */
    fun installApk(apkFile: File)

    /**
     * Opens the system "install unknown apps" settings page for this app —
     * plain guidance, no dark patterns: the user decides whether to allow it.
     */
    fun openUnknownSourcesSettings()

    /**
     * True when Screen Time's kid app manages this device and can install the
     * update for us (D48), so no system installer or permission is needed.
     */
    fun screenTimeInstalls(): Boolean

    /**
     * Hands the verified [apkFile] to Screen Time and waits for the answer.
     * On success Android replaces this app, so the call normally never returns;
     * false means it was not installed and the system installer is next.
     */
    suspend fun installWithScreenTime(apkFile: File): Boolean
}

/**
 * Intent/URI construction for the system installer, separated from launching
 * so it is unit-testable (Stage B4 card: intent/action/URI construction test).
 */
object ApkInstallIntents {

    /** The mime type the system package installer accepts. */
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    /** FileProvider authority declared in the manifest (``apk_paths.xml``). */
    fun fileProviderAuthority(context: Context): String = "${context.packageName}.fileprovider"

    /**
     * content:// URI for the downloaded APK via androidx.core's FileProvider
     * (ships with core-ktx — no new dependency). The provider is
     * ``exported=false`` with ``grantUriPermissions=true``; the read grant is
     * attached to the install intent itself.
     */
    fun apkUri(context: Context, apkFile: File): Uri =
        FileProvider.getUriForFile(context, fileProviderAuthority(context), apkFile)

    /** ACTION_VIEW + APK mime + FileProvider URI + read-permission grant. */
    fun buildInstallIntent(context: Context, apkFile: File): Intent =
        buildInstallIntent(apkUri(context, apkFile), APK_MIME_TYPE)

    /**
     * The intent construction itself, with the URI supplied — separated so it
     * is unit-testable on every platform. (FileProvider's real path matching
     * is verified separately; see ApkInstallIntentTest.)
     *
     * NOTE: [Intent.setType] CLEARS the data on an intent that already has
     * one — [Intent.setDataAndType] must be used to keep both (the test
     * caught exactly this).
     */
    fun buildInstallIntent(uri: Uri, mimeType: String): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
}

/** Real implementation: launches the system installer from the app context. */
class SystemApkInstaller(private val context: Context) : ApkInstaller {

    private val screenTime = ScreenTimeInstaller(context)

    override fun screenTimeInstalls(): Boolean = screenTime.available()

    override suspend fun installWithScreenTime(apkFile: File): Boolean = screenTime.install(apkFile)

    override fun canRequestPackageInstalls(): Boolean =
        context.packageManager.canRequestPackageInstalls()

    override fun installApk(apkFile: File) {
        // Application context → the installer task must be started fresh.
        context.startActivity(
            ApkInstallIntents.buildInstallIntent(context, apkFile)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun openUnknownSourcesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }
}