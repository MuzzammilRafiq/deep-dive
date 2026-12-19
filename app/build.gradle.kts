import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.util.Properties

val isReleaseBuild = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

if (isReleaseBuild) {
    apply(plugin = libs.plugins.aboutlibraries.get().pluginId)
}

android {
    namespace = "com.phoneuse"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.vd.agent"
        // S24 Ultra debug builds target API 34+ (Android 14+) and arm64-v8a / English only for faster D8 & packaging.
        minSdk = if (isReleaseBuild) 30 else 34
        targetSdk = 36
        versionCode = 10
        versionName = "0.0.10"

        if (!isReleaseBuild) {
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
    }

    if (!isReleaseBuild) {
        androidResources {
            localeFilters += "en"
        }
    }

    // The release key stays outside the repository: in ~/.openphoneuse/keystore.properties on the maintainer's
    // machine, or in RELEASE_* environment variables in the release workflow. A build without either stays unsigned.
    if (isReleaseBuild) {
        val releaseKeys = Properties().apply {
            val file = File(System.getProperty("user.home"), ".openphoneuse/keystore.properties")
            if (file.isFile) file.inputStream().use { load(it) }
            mapOf(
                "storeFile" to "RELEASE_STORE_FILE",
                "storePassword" to "RELEASE_STORE_PASSWORD",
                "keyAlias" to "RELEASE_KEY_ALIAS",
                "keyPassword" to "RELEASE_KEY_PASSWORD",
            ).forEach { (key, env) -> System.getenv(env)?.takeIf { it.isNotEmpty() }?.let { setProperty(key, it) } }
        }
        signingConfigs {
            if (releaseKeys.isNotEmpty()) create("release") {
                storeFile = file(releaseKeys.getProperty("storeFile"))
                storePassword = releaseKeys.getProperty("storePassword")
                keyAlias = releaseKeys.getProperty("keyAlias")
                keyPassword = releaseKeys.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // User-facing text follows the device language (i18n/Lang); tests pin it to Korean.
        unitTests.all {
            it.systemProperty("user.language", "ko")
            it.systemProperty("user.country", "KR")
        }
    }

    // Only compress dex on release builds; uncompressed dex speeds up debug packaging & ART mmap on Android 14+.
    packaging {
        dex { useLegacyPackaging = isReleaseBuild }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

composeCompiler {
    if (!isReleaseBuild) {
        includeSourceInformation = false
        includeTraceMarkers = false
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        // Match the 4 Apple Silicon P-cores (0 spawns threads on slow E-cores and contends).
        freeCompilerArgs.add("-Xbackend-threads=4")
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.text.google.fonts)
    implementation(libs.activity.compose)
    implementation(libs.fragment) // A library brings 1.1.0, too old for registerForActivityResult (release lint).
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.service)
    implementation(libs.savedstate)
    implementation(libs.exifinterface)
    implementation(libs.osmdroid)
    implementation(libs.window)
    // Place routines: geofences (Galaxy phones have Play services; without them place routines are off).
    implementation(libs.play.services.location)
    // Home-screen widgets (widget/): Glance, and WorkManager for the Today brief's background refresh.
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)
    implementation(libs.work.runtime)
    // Claude (Anthropic API key). Its Jackson Kotlin module needs kotlin-reflect at the compiler's version.
    implementation(libs.anthropic.java)
    implementation(libs.kotlin.reflect)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Runs the chat.db schema and its FTS queries on real SQLite in JVM tests.
    testImplementation(libs.sqlite.jdbc)
}
