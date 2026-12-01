plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    namespace = "com.batoh.core.domain"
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
    implementation(libs.javax.inject)
    implementation(libs.kotlinx.coroutines.core)
    implementation(project(":core:common"))
    
    testImplementation(libs.junit)
}
