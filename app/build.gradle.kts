plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.junjo.eztranscribe"
    compileSdk = 37
    // Pinned here too (matching :transcribe-native) so AGP's stripDebugSymbols finds llvm-strip
    // and shrinks libtranscribe_cohere.so from ~49 MB unstripped down to ~3.5 MB.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "dev.junjo.eztranscribe"
        minSdk = 33
        // Held one behind compileSdk: the app opts in to 37's runtime behaviour
        // only once there is something on a device to test it against.
        targetSdk = 36
        versionCode = 8
        versionName = "0.8.0"

        ndk {
            // Native transcription is built for 64-bit ARM only: the target phone, and every phone
            // fast enough to run Cohere Transcribe 2 usefully.
            abiFilters += "arm64-v8a"
        }
    }

    // Releases are built and signed on GitHub Actions (.github/workflows/release.yml), which puts
    // the release keystore at SBOBINA_KEYSTORE. Up to 0.6.0 they were signed with the debug key of
    // the PC that built them; 0.7.0 changed signer, so it had to be installed fresh once.
    val releaseKeystore = System.getenv("SBOBINA_KEYSTORE")?.let { file(it) }?.takeIf { it.isFile }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("SBOBINA_KEYSTORE_PASSWORD")
                keyAlias = "sbobina"
                keyPassword = System.getenv("SBOBINA_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Without the release keystore, a local release build falls back to the debug key. It
            // runs, but it cannot update a copy installed from GitHub: never publish one.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":transcribe-native"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
}
