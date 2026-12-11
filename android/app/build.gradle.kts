import java.util.Properties
import java.io.FileInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun getConfigSecret(keyName: String): String {
    // 1. Try Environment Variable (GitHub Actions Secret / System env)
    val envKey = System.getenv(keyName)
    if (!envKey.isNullOrBlank()) return envKey

    // 2. Try local.properties in android directory
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        try {
            val properties = Properties()
            properties.load(FileInputStream(localPropertiesFile))
            val key = properties.getProperty(keyName)
            if (!key.isNullOrBlank()) return key
        } catch (_: Exception) {}
    }

    // 3. Try .env in root directory
    val rootEnvFile = rootProject.file("../.env")
    if (rootEnvFile.exists()) {
        try {
            for (line in rootEnvFile.readLines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("$keyName=")) {
                    val key = trimmed.substringAfter("$keyName=").trim().trim('"', '\'')
                    if (key.isNotBlank()) return key
                }
            }
        } catch (_: Exception) {}
    }
    return ""
}

android {
    namespace = "com.jarvis.assistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jarvis.assistant"
        minSdk = 26
        targetSdk = 34
        versionCode = 34
        versionName = "1.4.1"

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val ksPath = System.getenv("KEYSTORE_FILE") ?: getConfigSecret("KEYSTORE_FILE")
        val ksPass = System.getenv("KEYSTORE_PASSWORD") ?: getConfigSecret("KEYSTORE_PASSWORD")
        val kAlias = System.getenv("KEY_ALIAS") ?: getConfigSecret("KEY_ALIAS")
        val kPass = System.getenv("KEY_PASSWORD") ?: getConfigSecret("KEY_PASSWORD")
        if (ksPath.isNotBlank() && ksPass.isNotBlank() && kAlias.isNotBlank() && kPass.isNotBlank() && file(ksPath).exists()) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = ksPass
                keyAlias = kAlias
                keyPassword = kPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        jniLibs {
            pickFirsts += listOf("lib/**/libc++_shared.so")
        }
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Security: EncryptedSharedPreferences backed by Android Keystore
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Networking & JSON for Gemini API and ElevenLabs
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")

    // Offline low-power wake-word detection ("Jarvis") without stealing Audio Focus from Hotstar/Reels
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")

    testImplementation("junit:junit:4.13.2")
}
