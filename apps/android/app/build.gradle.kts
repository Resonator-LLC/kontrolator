import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Play upload signing. The keystore and its passwords live OUTSIDE the repo
// (~/.config/kontrolator/keystore.properties on the machine that builds
// releases); without the file, release builds fall back to unsigned — fine
// for a local `bundleRelease` smoke test, useless for upload.
val keystoreProperties: Properties? = Properties().run {
    val file = File(System.getProperty("user.home"), ".config/kontrolator/keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
        this
    } else {
        null
    }
}

android {
    namespace = "am.resonator.kontrolator"
    compileSdk = 36

    defaultConfig {
        applicationId = "am.resonator.kontrolator"
        // 28 exactly: BluetoothHidDevice (phone-as-keyboard mode) appeared in API
        // 28, and matching it means no version gate anywhere in the HID path.
        minSdk = 28
        targetSdk = 36
        // Play rejects a versionCode it has seen; bump on every upload.
        versionCode = 18
        versionName = "0.5.1"
        // The hosted model: an Anthropic-compatible proxy on kontrolator.com
        // that meters turns at billing. The phone
        // plans on its own and sends it the same request it would send Anthropic.
        buildConfigField("String", "AI_GATEWAY_URL", "\"https://kontrolator.com/ai\"")
    }

    signingConfigs {
        keystoreProperties?.let { props ->
            create("upload") {
                storeFile = File(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            keystoreProperties?.let { signingConfig = signingConfigs.getByName("upload") }
        }
        debug {
            isMinifyEnabled = false
            // A debug build claims the same package as the Play-signed install,
            // the signatures differ, and Android refuses the install
            // (INSTALL_FAILED_UPDATE_INCOMPATIBLE) — so testing a build used to
            // mean uninstalling the real app and destroying the one piece of
            // state on that phone we cannot regenerate remotely: its device
            // secret, which is the wallet. With a suffix the two live side by side.
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Google Play Billing: credit packs as consumables (billing/PlayBilling.kt).
    // Play refuses bundles below 8.0.0 (2026-10-02, 0.4.0 (4) rejected on 7.1.1).
    // 8.1.0+ carry Kotlin 2.2 metadata: they need the Kotlin 2.4 toolchain
    // (root build.gradle.kts), which is why both moved together in 0.4.2.
    implementation("com.android.billingclient:billing-ktx:8.3.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    // The camera is a live viewfinder pointed at the target's monitor, and
    // ImageCapture takes one JPEG still per assistant step for the planner
    // (pilotator/FrameCapture.kt; in memory only, never written to disk).
    val cameraX = "1.4.0"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("org.opencv:opencv:4.13.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

// Kotlin 2.4 removed android { kotlinOptions { jvmTarget } }; same target, new DSL.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
