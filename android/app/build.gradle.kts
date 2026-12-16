import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// На Windows JUnit-воркер Gradle может не загрузить тестовые классы из
// classpath с кириллицей. Поэтому по умолчанию build-каталог выносится
// в ASCII-путь во временной папке. Свой путь задаётся через VSIP_BUILD_DIR.
val vsipBuildRoot = System.getenv("VSIP_BUILD_DIR")
    ?.takeIf { it.isNotBlank() }
    ?: File(System.getProperty("java.io.tmpdir"), "vsip-android-build")
        .absolutePath
layout.buildDirectory.set(file("$vsipBuildRoot/app"))

// Ключ подписи никогда не хранится в репозитории. Параметры читаются из
// android/keystore.properties (файл в .gitignore) или из переменных
// окружения VSIP_RELEASE_*. Без них assembleRelease создаст неподписанный APK.
val releaseProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use { load(it) }
    }
}

fun releaseValue(envName: String, propertyName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: releaseProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseStoreFile = releaseValue("VSIP_RELEASE_STORE_FILE", "storeFile")
val releaseStorePassword = releaseValue("VSIP_RELEASE_STORE_PASSWORD", "storePassword")
val releaseKeyAlias = releaseValue("VSIP_RELEASE_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = releaseValue("VSIP_RELEASE_KEY_PASSWORD", "keyPassword")
val releaseSigningReady = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }

android {
    namespace = "ru.andreygeben.vsip"
    compileSdk = 36

    defaultConfig {
        applicationId = "ru.andreygeben.vsip"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0-alpha1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningReady) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // WebRTC-SDK (Maven Central), webRTC M150.
    implementation("io.github.webrtc-sdk:android:150.7871.10")

    // QR-генерация и сканирование приглашений.
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // PJSIP SIP-стек для режима FreePBX (JitPack, сборка VoiSmart).
    implementation("com.github.VoiSmart:pjsip-android:2.21.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
