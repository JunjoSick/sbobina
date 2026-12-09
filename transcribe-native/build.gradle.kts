plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "dev.junjo.eztranscribe.transcribe"
    compileSdk = 37
    // r30 builds 16 KB-aligned native libraries by default, which Android 15+ devices may require.
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 33
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
