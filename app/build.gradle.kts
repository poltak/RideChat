plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The release workflow sets these. A local debug build needs none of them.
val buildNumber = System.getenv("RIDECHAT_BUILD_NUMBER")?.toInt() ?: 0
val keystore: String? = System.getenv("RIDECHAT_KEYSTORE")

android {
    namespace = "com.ridechat.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.ridechat.app"
        minSdk = 33
        targetSdk = 36
        versionCode = 2 + buildNumber
        versionName = "0.2.$buildNumber"
    }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("RIDECHAT_KEYSTORE_PASSWORD")
                keyAlias = "ridechat"
                keyPassword = storePassword
            }
        }
    }
    buildTypes {
        // Android phones use ARM64. An emulator can also use x86_64.
        debug { ndk { abiFilters += listOf("arm64-v8a", "x86_64") } }
        release {
            ndk { abiFilters += "arm64-v8a" }
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":voice"))
    implementation("androidx.core:core:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.compose.material3:material3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
