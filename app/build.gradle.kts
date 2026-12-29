import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Fixed signing (0.14.4): earlier builds silently used whatever
// ephemeral ~/.android/debug.keystore the build environment had,
// so the signer changed between versions and an update could not
// install over the previous install. The one fixed Kaeni keystore
// now lives OUTSIDE this public repo in
// ~/workspace/private/kaeni-signing/ (signing.properties there).
// KAENI_SIGNING_PROPERTIES may point elsewhere. When the private
// file is absent (fresh public clone / CI) the build falls back to
// the platform debug key and must not be shipped to the user; the
// acceptance gate checks the signer fingerprint.
val kaeniSigningPropsFile: File? = listOfNotNull(
    System.getenv("KAENI_SIGNING_PROPERTIES")?.takeIf { it.isNotBlank() }
        ?.let { file(it) },
    file("${rootDir}/../private/kaeni-signing/signing.properties")
).firstOrNull { it.isFile }
val kaeniSigningProps: Properties? =
    kaeniSigningPropsFile?.let { propsFile ->
        Properties().also { props ->
            propsFile.inputStream().use { props.load(it) }
        }
    }
val kaeniStoreFile: File? =
    if (kaeniSigningProps != null && kaeniSigningPropsFile != null) {
        val raw = kaeniSigningProps.getProperty("storeFile", "kaeni.keystore")
        val asFile = File(raw)
        if (asFile.isAbsolute) asFile
        else File(kaeniSigningPropsFile.absoluteFile.parentFile, raw)
    } else {
        null
    }

android {
    namespace = "com.kaeni.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kaeni.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 25
        versionName = "0.14.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Acceptance gate (docs/ACCEPTANCE.md): the phone flavour is the
    // only user build. The emulator flavour exists so the same code
    // can actually run in an x86_64 emulator (all three native
    // libraries ship x86_64 .so files); it is never recommended to
    // the user and keeps the same applicationId for upgrade tests.
    flavorDimensions += "abi"
    productFlavors {
        create("phone") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
        create("emulator") {
            dimension = "abi"
            versionNameSuffix = "-emulator"
            ndk {
                abiFilters += listOf("x86_64")
            }
        }
    }

    testOptions {
        unitTests {
            // Robolectric + Compose UI tests need merged resources
            // and the debug manifest (ui-test-manifest activity).
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "1536m"
                it.maxParallelForks = 1
                // Robolectric on JDK 17.
                it.jvmArgs(
                    "--add-opens=java.base/java.lang=ALL-UNNAMED",
                    "--add-opens=java.base/java.util=ALL-UNNAMED",
                    "--add-opens=java.base/java.io=ALL-UNNAMED",
                    "--add-opens=java.base/java.net=ALL-UNNAMED",
                    "--add-opens=java.base/java.nio=ALL-UNNAMED",
                    "--add-opens=java.base/java.security=ALL-UNNAMED",
                    "--add-opens=java.base/java.text=ALL-UNNAMED",
                    "--add-opens=java.base/java.time=ALL-UNNAMED",
                    "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
                    "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
                    "--add-opens=java.base/java.util.concurrent.locks=ALL-UNNAMED",
                    "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                    "--add-opens=java.base/sun.security.provider=ALL-UNNAMED",
                    "--add-opens=java.base/sun.security.util=ALL-UNNAMED",
                    "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
                    "--add-opens=java.desktop/sun.java2d=ALL-UNNAMED"
                )
                // Offline android-all provisioned by the acceptance
                // gate script into .robolectric-deps (not committed).
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty(
                    "robolectric.dependency.dir",
                    file("${rootDir}/.robolectric-deps").absolutePath
                )
            }
        }
    }

    signingConfigs {
        if (kaeniSigningProps != null && kaeniStoreFile != null) {
            create("kaeniFixed") {
                storeFile = kaeniStoreFile
                storePassword = kaeniSigningProps.getProperty("storePassword")
                keyAlias = kaeniSigningProps.getProperty("keyAlias")
                keyPassword = kaeniSigningProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            if (kaeniSigningProps != null && kaeniStoreFile != null) {
                signingConfig = signingConfigs.getByName("kaeniFixed")
            }
        }
        release {
            if (kaeniSigningProps != null && kaeniStoreFile != null) {
                signingConfig = signingConfigs.getByName("kaeniFixed")
            }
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
    // Registers the empty ComponentActivity createComposeRule needs;
    // merged into the debug manifest Robolectric reads.
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Acceptance gate: Android framework + Compose on the JVM.
    // Versions matched to AGP 8.5.2 / Kotlin 2.0.21 / SDK 35 /
    // Compose BOM 2024.12.01 (see docs/ACCEPTANCE.md).
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.ext:junit-ktx:1.2.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.test.ext:junit-ktx:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}

// Acceptance-gate unit/Robolectric/Compose execution. This runs the
// exact testPhoneDebugUnitTest classpath through JUnitCore in a
// plain JavaExec process. It exists because some sandboxed build
// environments block the socket Gradle's test worker uses to report
// results (worker exits before any test runs); CI still runs the
// standard testPhoneDebugUnitTest task. Same tests, same classpath,
// no cherry-picking: every *Test*.kt class under src/test runs.
tasks.register<JavaExec>("acceptanceUnitTests") {
    group = "verification"
    description = "Runs all unit/Robolectric/Compose tests via JUnitCore."
    val unitTestTask = tasks.named<Test>("testPhoneDebugUnitTest").get()
    dependsOn(
        "compilePhoneDebugUnitTestKotlin",
        "processPhoneDebugUnitTestJavaRes",
        "packagePhoneDebugUnitTestForUnitTest",
        "generatePhoneDebugUnitTestConfig"
    )
    classpath = unitTestTask.classpath
    mainClass.set("org.junit.runner.JUnitCore")
    // Persist JUnitCore's verdict to a file: build-log tails lose
    // the final «OK (N tests)» line, and the acceptance gate must
    // count executed tests from evidence, not from a scrolled log.
    val resultFile =
        layout.buildDirectory.file("acceptance-unit-tests.txt").get().asFile
    outputs.file(resultFile)
    doFirst {
        resultFile.parentFile.mkdirs()
        standardOutput = resultFile.outputStream()
    }
    workingDir = projectDir
    maxHeapSize = "1536m"
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-opens=java.base/java.security=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.base/java.time=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
        "--add-opens=java.base/java.util.concurrent.locks=ALL-UNNAMED",
        "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens=java.base/sun.security.provider=ALL-UNNAMED",
        "--add-opens=java.base/sun.security.util=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.java2d=ALL-UNNAMED"
    )
    systemProperty("robolectric.offline", "true")
    systemProperty(
        "robolectric.dependency.dir",
        file("${rootDir}/.robolectric-deps").absolutePath
    )
    val testClasses = fileTree("src/test") {
        include("**/*Test*.kt")
    }.files.sorted().map { file ->
        file.relativeTo(file("src/test/java")).path
            .removeSuffix(".kt").replace('/', '.')
    }
    args(testClasses)
}
