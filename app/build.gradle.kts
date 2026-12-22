import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing: credentials come from the environment (CI
// secrets) or a gitignored keystore.properties next to this
// project. They are never committed. Without a keystore the
// release build falls back to debug signing so forks and CI
// can still build; that APK installs fresh only, it cannot
// update a properly signed install.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(env: String, prop: String): String? =
    System.getenv(env) ?: keystoreProps.getProperty(prop)
val releaseKeystore = rootProject.file("release.keystore")

android {
    namespace = "dev.idebugger.bridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.idebugger.bridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 161
        versionName = "2.3.59"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 2.2.45: ship ARM only. The ML Kit barcode native lib
        // (libbarhopper_v3.so) is ~6MB per ABI and x86/x86_64
        // account for ~12MB of the 24MB APK; no real phone uses
        // x86 any more. Tab A is armeabi-v7a, modern phones arm64.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystore
            storePassword = signingValue("BRIDGE_KEYSTORE_PASSWORD", "storePassword")
            keyAlias = signingValue("BRIDGE_KEY_ALIAS", "keyAlias") ?: "bridge"
            keyPassword = signingValue("BRIDGE_KEY_PASSWORD", "keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (releaseKeystore.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.lz4.java)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.google.material)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
