plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.kaeni.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kaeni.assistant"
        minSdk = 26
        targetSdk = 35
        // ONNX Runtime ships native libraries per ABI; keep the APK lean
        // with the phone ABIs only (no x86 emulator build).
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        versionCode = 14
        versionName = "0.12.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        // llamacpp-kotlin 0.5.3 is compiled with Kotlin 2.3.20 while
        // this project is on Kotlin 2.0.21; without this flag the
        // compiler refuses to read its (2.3) metadata. The library's
        // public signatures use only basic types (ContentResolver,
        // CoroutineScope, MutableSharedFlow, Map), and its stdlib
        // dependency is excluded below so the app stays on 2.0.21.
        // Remove this flag when the project moves to Kotlin >= 2.3.
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // MasryBrain is arm64-only by design (a 1.5B model has no
            // place in a 32-bit process) and never loads the llama
            // library on armeabi-v7a, so do not ship its ~4 MB .so.
            excludes += "lib/armeabi-v7a/librnllama.so"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.onnxruntime.android)
    implementation(libs.mediapipe.tasks.genai)
    // Egyptian GGUF brain runtime. Exclusions, verified against the
    // library's published sources (its three .kt files import only
    // android.*, java.*, kotlin.* and kotlinx.coroutines — the last
    // is already provided above, and is missing from its POM):
    //  - kotlin-stdlib 2.3.20 would silently upgrade the whole app's
    //    stdlib past the project's Kotlin 2.0.21;
    //  - core-ktx 1.18 / appcompat 1.8 / material 1.14 are unused by
    //    the library and newer than this project's compileSdk 35 /
    //    AGP 8.5.2 setup expects.
    implementation(libs.llamacpp.kotlin) {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
        exclude(group = "androidx.core", module = "core-ktx")
        exclude(group = "androidx.appcompat", module = "appcompat")
        exclude(group = "com.google.android.material", module = "material")
    }

    debugImplementation(libs.androidx.ui.tooling)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
