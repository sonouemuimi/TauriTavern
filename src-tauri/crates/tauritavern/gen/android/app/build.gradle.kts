import java.io.File
import java.io.FileInputStream
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("rust")
}

val tauriProperties = Properties().apply {
    val propFile = file("tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}
val releaseKeyAlias = keystoreProperties.getProperty("keyAlias")?.trim().orEmpty()
val releaseKeyPassword = keystoreProperties.getProperty("password")?.trim().orEmpty()
val releaseStoreFilePath = keystoreProperties.getProperty("storeFile")?.trim().orEmpty()
val resolvedReleaseStoreFile: File? =
    if (releaseStoreFilePath.isEmpty()) {
        null
    } else {
        val rawFile = File(releaseStoreFilePath)
        when {
            rawFile.isAbsolute -> rawFile
            rootProject.file(releaseStoreFilePath).exists() -> rootProject.file(releaseStoreFilePath)
            else -> file(releaseStoreFilePath)
        }
    }
val hasReleaseSigning =
    releaseKeyAlias.isNotEmpty() &&
        releaseKeyPassword.isNotEmpty() &&
        resolvedReleaseStoreFile != null &&
        resolvedReleaseStoreFile.exists()

android {
    compileSdk = 36
    namespace = "com.tauritavern.client"
    defaultConfig {
        manifestPlaceholders["usesCleartextTraffic"] = "false"
        applicationId = "com.tauritavern.client"
        minSdk = 26
        targetSdk = 36
        versionCode = tauriProperties.getProperty("tauri.android.versionCode", "1").toInt()
        versionName = tauriProperties.getProperty("tauri.android.versionName", "1.0")
    }
    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                storeFile = resolvedReleaseStoreFile
                storePassword = releaseKeyPassword
            }
            // Some OEM installers read the v1 (JAR) certificate even though Android 7+ ignores it.
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            packaging {                jniLibs.keepDebugSymbols.add("*/arm64-v8a/*.so")
                jniLibs.keepDebugSymbols.add("*/armeabi-v7a/*.so")
                jniLibs.keepDebugSymbols.add("*/x86/*.so")
                jniLibs.keepDebugSymbols.add("*/x86_64/*.so")
            }
        }
        getByName("release") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                logger.warn(
                    "Android release signing config is unavailable (missing keystore.properties or keystore file); falling back to debug signing."
                )
                signingConfig = signingConfigs.getByName("debug")
            }
            proguardFiles(
                *fileTree(".") {
                    include("**/*.pro")
                    exclude("build/**")
                }
                    .plus(getDefaultProguardFile("proguard-android-optimize.txt"))
                    .toList().toTypedArray()
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    buildFeatures {
        buildConfig = true
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        // Compress native libraries in sideloaded release APKs.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
    }
}

rust {
    rootDirRel = "../../../"
}

tasks.withType<KotlinCompile>().configureEach {
    exclude("**/com/tauritavern/client/generated/RustWebChromeClient.kt")
    exclude("**/com/tauritavern/client/generated/RustWebViewClient.kt")
}

dependencies {
    implementation("androidx.core:core:1.18.0-rc01")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("com.google.android.material:material:1.12.0")
}

apply(from = file("tauri.build.gradle.kts"))
