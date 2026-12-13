package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.data.update.ApkInstaller
import java.io.File

/**
 * Fake at the **PackageManager/install-intent boundary** (AGENTS.md D26):
 * records what the ViewModel asked the system to do, never launches anything.
 */
class FakeApkInstaller(var canInstall: Boolean = true) : ApkInstaller {

    val installedFiles = mutableListOf<File>()
    var settingsOpened = 0

    /** Whether Screen Time manages the device, and its answer to an install (D48). */
    var screenTime = false
    var screenTimeAnswer = true
    val screenTimeFiles = mutableListOf<File>()

    override fun screenTimeInstalls(): Boolean = screenTime

    override suspend fun installWithScreenTime(apkFile: File): Boolean {
        screenTimeFiles += apkFile
        return screenTimeAnswer
    }

    override fun canRequestPackageInstalls(): Boolean = canInstall

    override fun installApk(apkFile: File) {
        installedFiles += apkFile
    }

    override fun openUnknownSourcesSettings() {
        settingsOpened++
    }
}