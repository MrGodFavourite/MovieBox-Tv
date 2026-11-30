plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vasim.moviebox"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.vasim.moviebox"
        minSdk = 24
        targetSdk = 28
        versionCode = 1
        versionName = "0.1.30"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }

    // Signing: the key and password come from GitHub Secrets (never stored in the repo).
    // Without them (e.g. a fork or local build) Gradle falls back to the default debug key.
    val ksFile = file("moviebox.keystore")
    val ksPass: String? = System.getenv("KEYSTORE_PASSWORD")
    signingConfigs {
        if (ksFile.exists() && !ksPass.isNullOrEmpty()) {
            create("fixed") {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = "moviebox"
                keyPassword = ksPass
            }
        }
    }
    buildTypes {
        getByName("debug") { signingConfigs.findByName("fixed")?.let { signingConfig = it } }
        getByName("release") { signingConfigs.findByName("fixed")?.let { signingConfig = it } }
    }

    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val v = providers.gradleProperty("termuxVer").getOrElse("v0.118.0")
    implementation("com.github.termux.termux-app:terminal-view:$v")
    implementation("com.github.termux.termux-app:terminal-emulator:$v")
}
