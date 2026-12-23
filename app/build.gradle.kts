import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.aboutlibraries)
}

android {
    namespace = "com.deep.dive"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.deep.dive"
        // One display name for Android and the context-free assistant prompts.
        val appName = "deep-dive"
        resValue("string", "app_name", appName)
        buildConfigField("String", "APP_NAME", "\"$appName\"")
        minSdk = 30
        targetSdk = 36
        versionCode = 17
        versionName = "0.0.17-perf"
    }

    // The release key stays outside the repository: in ~/.vd/keystore.properties on the maintainer's
    // machine, or in RELEASE_* environment variables in the release workflow. A build without either stays unsigned.
    val releaseKeys = Properties().apply {
        val file = File(System.getProperty("user.home"), ".vd/keystore.properties")
        if (file.isFile) file.inputStream().use { load(it) }
        mapOf(
            "storeFile" to "RELEASE_STORE_FILE",
            "storePassword" to "RELEASE_STORE_PASSWORD",
            "keyAlias" to "RELEASE_KEY_ALIAS",
            "keyPassword" to "RELEASE_KEY_PASSWORD",
        ).forEach { (key, env) -> providers.environmentVariable(env).orNull?.takeIf { it.isNotEmpty() }?.let { setProperty(key, it) } }
    }
    signingConfigs {
        if (releaseKeys.isNotEmpty()) create("release") {
            storeFile = file(releaseKeys.getProperty("storeFile"))
            storePassword = releaseKeys.getProperty("storePassword")
            keyAlias = releaseKeys.getProperty("keyAlias")
            keyPassword = releaseKeys.getProperty("keyPassword")
        }
    }

    buildTypes {
        debug {
            // S24 Ultra debug builds target arm64-v8a only for faster packaging.
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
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
            it.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
}

androidComponents {
    // S24 Ultra debug builds target API 34+ (Android 14+), English resources, and uncompressed DEX for faster D8 & ART mmap.
    beforeVariants(selector().withBuildType("debug")) { variant ->
        variant.minSdk = 34
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidResources.localeFilters.add("en")
        variant.packaging.dex.useLegacyPackaging.set(false)
    }
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.dex.useLegacyPackaging.set(true)
    }
}

// Keep AboutLibraries generation release-only so debug builds use the empty debug stub without extra task cost.
tasks.configureEach {
    if (name.contains("LibraryDefinitions", ignoreCase = true) && name.contains("Debug", ignoreCase = true)) {
        enabled = false
    }
}

composeCompiler {
    includeSourceInformation = false
    includeTraceMarkers = false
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
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.runtime)
    implementation(libs.savedstate)
    implementation(libs.exifinterface)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Runs the chat.db schema and its FTS queries on real SQLite in JVM tests.
    testImplementation(libs.sqlite.jdbc)
}
