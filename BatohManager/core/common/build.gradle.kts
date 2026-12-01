plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    namespace = "com.batoh.core.common"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Basic utils
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
