package io.github.jamesgallagher.wordgames.data.update

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Class test: install-intent/URI construction (Stage B4 card: "intent/action/
 * URI construction testable").
 *
 * Platform note: androidx.core's FileProvider matches paths with a hardcoded
 * '/' separator ([belongsToRoot] in FileProvider.java — verified identical in
 * core 1.13.0 … 1.18.0 bytecode), so on Windows — where [File.getCanonicalPath]
 * returns '\' separators — the REAL matching under Robolectric cannot succeed.
 * On real Android devices (Linux paths) it works. The tests below therefore
 * prove the wiring in a platform-independent way (manifest declaration, paths
 * XML, intent construction via the URI seam) and run the real end-to-end
 * FileProvider URI only where the separator permits; the full device-level
 * check lands in the Stage C2/D manual pass.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ApkInstallIntentTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `the merged manifest declares the FileProvider with the updater authority`() {
        val component = ComponentName(context.packageName, "androidx.core.content.FileProvider")
        val info = context.packageManager.getProviderInfo(component, 0)

        assertEquals("androidx.core.content.FileProvider", info.name)
        assertTrue(
            "authority must be <applicationId>.fileprovider",
            info.authority == "${context.packageName}.fileprovider",
        )
        assertFalse("the provider must not be exported", info.exported)
        assertTrue(
            "the provider must grant URI permissions to the installer",
            info.grantUriPermissions,
        )
        // NOTE: Robolectric's ShadowPackageManager does not populate
        // ProviderInfo.metaData, so the meta-data → @xml/apk_paths link is
        // not assertable here; the paths resource itself is verified in the
        // next test, and the full device-level wiring lands in Stage C2.
    }

    @Test
    fun `apk_paths maps the provider root onto the directory the downloader writes to`() {
        // UpdateDownloader writes verified APKs into <cacheDir>/downloads
        // (AppContainer wires downloadDir = cacheDir); the provider must
        // expose exactly that directory.
        val parser = context.resources.getXml(R.xml.apk_paths)
        var cachePathName: String? = null
        var cachePathValue: String? = null
        var depth = 0
        while (true) {
            when (parser.next()) {
                org.xmlpull.v1.XmlPullParser.START_TAG -> {
                    if (parser.name == "cache-path" && depth >= 1) {
                        cachePathName = parser.getAttributeValue(null, "name")
                        cachePathValue = parser.getAttributeValue(null, "path")
                    }
                    depth++
                }

                org.xmlpull.v1.XmlPullParser.END_TAG -> depth--
                org.xmlpull.v1.XmlPullParser.END_DOCUMENT -> break
                else -> Unit
            }
        }
        parser.close()
        assertEquals("update_apks", cachePathName)
        assertEquals("downloads/", cachePathValue)
    }

    @Test
    fun `install intent carries ACTION_VIEW, the APK mime, the content URI and the read grant`() {
        val uri = Uri.parse("content://${context.packageName}.fileprovider/downloads/app-release.apk")
        val intent = ApkInstallIntents.buildInstallIntent(uri, ApkInstallIntents.APK_MIME_TYPE)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(ApkInstallIntents.APK_MIME_TYPE, intent.type)
        assertEquals(uri, intent.data)
        assertEquals("content", intent.data!!.scheme)
        assertTrue(
            "install intent must grant the installer read access to the URI",
            intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
        )
    }

    @Test
    fun `a real FileProvider URI is produced for a verified APK in the download dir`() {
        // Real end-to-end FileProvider matching — only where the platform's
        // path separators agree with androidx's hardcoded '/' (see class KDoc).
        assumeTrue(
            "FileProvider path matching requires '/' separators (skipped on Windows)",
            File.separatorChar == '/',
        )
        val dir = File(context.cacheDir, "downloads").apply { mkdirs() }
        val apk = File(dir, "app-release.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val uri = ApkInstallIntents.apkUri(context, apk)
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        // FileProvider maps the file under the configured cache-path root, but
        // builds the URI path from the configured NAME segment, NOT the real
        // subdirectory: androidx SimplePathStrategy.getUriForFile does
        //   path = Uri.encode(name) + '/' + Uri.encode(fileName)
        // so the path is /update_apks/app-release.apk. The real "downloads/"
        // directory is deliberately hidden behind the name segment — that is the
        // security purpose of <cache-path name="..."> (the docs: "this value
        // hides the name of the subdirectory you're sharing"). Uri.Builder then
        // prepends the leading '/' because the URI has a scheme + authority
        // (PathPart.makeAbsolute in Uri.Builder.build). Asserting the path
        // contains "downloads" would assert a property FileProvider
        // intentionally does NOT have; the correct, platform-independent
        // contract is the name-segment path asserted below. It is deterministic
        // from apk_paths.xml (name="update_apks") + the file name, so it holds
        // whatever cacheDir resolves to under Robolectric.
        assertEquals("/update_apks/app-release.apk", uri.path)

        val intent = ApkInstallIntents.buildInstallIntent(context, apk)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(ApkInstallIntents.APK_MIME_TYPE, intent.type)
    }

    @Test
    fun `a file outside the provider paths is refused by FileProvider`() {
        // Guards the apk_paths.xml wiring: paths the provider does not know
        // about must never become installable URIs. (Platform note as above:
        // on Windows the refusal happens for the separator reason, which is
        // still a refusal — the assertion holds on every platform.)
        val outside = File(context.filesDir, "outside.apk").apply { writeBytes(byteArrayOf(1)) }
        val thrown = runCatching { ApkInstallIntents.apkUri(context, outside) }
        assertTrue(
            "FileProvider must refuse files outside its configured paths",
            thrown.exceptionOrNull() is IllegalArgumentException,
        )
    }
}