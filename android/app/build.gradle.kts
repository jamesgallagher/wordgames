import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.util.Properties

// Server base URL: committed placeholder default; the real value belongs in
// git-ignored local config (privacy rules). Tests never use it.
val serverBaseUrl: String = providers
    .gradleProperty("wordgames.serverBaseUrl")
    .getOrElse("https://wordgames.example.com")

// --- Release signing (Stage B4 / decision D17) --------------------------------
// The release keystore and its passwords live ONLY in git-ignored local
// config (android/local.properties or ~/.gradle/gradle.properties) — never in
// the repo. The same key must sign every release (versionCode continuity is
// what the in-app updater compares), so a release build FAILS LOUDLY when the
// properties are absent; no keystore is ever generated automatically.
val localSigningProps = Properties().apply {
    val localFile = project.rootDir.resolve("local.properties")
    if (localFile.isFile) localFile.inputStream().use { load(it) }
}

fun releaseSigningProp(name: String): String? =
    providers.gradleProperty(name).orNull ?: localSigningProps.getProperty(name)?.takeIf { it.isNotBlank() }

val signingStoreFileProp: String? = releaseSigningProp("wordgames.storeFile")
val signingStorePassword: String? = releaseSigningProp("wordgames.storePassword")
val signingKeyAlias: String? = releaseSigningProp("wordgames.keyAlias")
val signingKeyPassword: String? = releaseSigningProp("wordgames.keyPassword")

val releaseSigningReady: Boolean =
    signingStoreFileProp != null && signingStorePassword != null &&
        signingKeyAlias != null && signingKeyPassword != null

val releaseStoreFile: File? = signingStoreFileProp?.let { raw ->
    val f = File(raw)
    if (f.isAbsolute) f else project.rootDir.resolve(raw)
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
}

// Fail loudly before any release task EXECUTES when signing is not
// configured. Written with explicit Action objects because this Gradle/DSL
// combination will not SAM-convert lambdas to these wildcard-generic Java
// interfaces (configureEach/doFirst overload resolution collapses).
val releaseSigningGuard = object : org.gradle.api.Action<org.gradle.api.Task> {
    override fun execute(task: org.gradle.api.Task) {
        val needsSignedRelease = task.name == "assembleRelease" || task.name == "bundleRelease" ||
            (task.name.startsWith("assemble") && task.name.contains("Release"))
        if (!needsSignedRelease) return
        task.doFirst(object : org.gradle.api.Action<org.gradle.api.Task> {
            override fun execute(task: org.gradle.api.Task) {
                if (!releaseSigningReady) {
                    throw GradleException(
                        "Release signing is not configured. Set wordgames.storeFile, " +
                            "wordgames.storePassword, wordgames.keyAlias and " +
                            "wordgames.keyPassword in android/local.properties (see " +
                            "android/README.md for the one-time keytool setup). Refusing to " +
                            "build an unsigned release: the same signing key must be used " +
                            "for every release, and keystores are never generated " +
                            "automatically (decision D17).",
                    )
                }
                if (releaseStoreFile?.isFile != true) {
                    throw GradleException(
                        "Release keystore not found at '$signingStoreFileProp' " +
                            "(wordgames.storeFile). Restore the backup of the original " +
                            "release keystore — never generate a new one (same-key rule, " +
                            "decision D17; see android/README.md).",
                    )
                }
            }
        })
    }
}
tasks.configureEach(releaseSigningGuard)

android {
    namespace = "io.github.jamesgallagher.wordgames"
    compileSdk = 34

    // Release signing is configured ONLY when the git-ignored local properties
    // are present (see above). Debug builds keep the default debug signing.
    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    defaultConfig {
        applicationId = "io.github.jamesgallagher.wordgames"
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "0.4.8"
        buildConfigField("String", "SERVER_BASE_URL", "\"$serverBaseUrl\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            // Robolectric needs merged resources (fixtures + android_all).
            isIncludeAndroidResources = true
        }
    }
}

// Windows MAX_PATH (260) is a hard limit on the full path length. Robolectric
// builds each test's temp dir under java.io.tmpdir and embeds the test-method
// name in it, so a long method name plus a Room DB name plus SQLite's
// journal/wal/shm suffixes can exceed 260 and fail with
// SQLiteCantOpenDatabaseException (robolectric/robolectric#3838). Shortening
// one DB name only patched one instance; the class fix is to give every
// Windows unit-test JVM a short temp-dir base so ANY descriptive test name has
// headroom. Other platforms keep the platform default tmpdir.
tasks.withType<Test>().configureEach {
    if (System.getProperty("os.name").lowercase().contains("windows")) {
        val shortTmpDir = File(System.getProperty("user.home"), "wgt").apply { mkdirs() }
        systemProperty("java.io.tmpdir", shortTmpDir.absolutePath)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    // Room 2.6.x's Java codegen clashes with Kotlin 2.2's suspend wildcard
    // signatures ("name clash ... same erasure"); generating Kotlin instead
    // keeps the DAO impls signature-compatible (Room 2.6.0+ KSP option).
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization.converter)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    // Compose (versions come from the BOM).
    implementation(platform(libs.compose.bom))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Tests — mock ONLY external boundaries (HTTP, WorkManager enqueue, clock);
    // Room/DataStore are exercised for real under Robolectric (AGENTS.md D26).
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
