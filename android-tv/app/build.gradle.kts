plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Single source of truth: derive versionName and versionCode from moviebox/Cargo.toml.
val cargoVersion: String = run {
    val cargoToml = file("../../moviebox/Cargo.toml").readText()
    val match = Regex("""(?m)^version\s*=\s*"([^"]+)"""").find(cargoToml)
    match?.groupValues?.get(1) ?: "0.1.31"
}
val derivedVersionCode: Int = run {
    val parts = cargoVersion.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
    val semverCode = (parts.getOrElse(0) { 0 } * 10000) +
        (parts.getOrElse(1) { 0 } * 100) +
        parts.getOrElse(2) { 0 }
    val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
    maxOf(semverCode, ciRun, 1)
}

android {
    namespace = "com.moviebox.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.vasim.moviebox"
        minSdk = 24
        targetSdk = 28
        versionCode = derivedVersionCode
        versionName = cargoVersion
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
        getByName("debug") {
            signingConfigs.findByName("fixed")?.let { signingConfig = it }
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("fixed")
                ?: signingConfigs.getByName("debug")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    // Required: MainActivity executes libmoviebox.so directly from applicationInfo.nativeLibraryDir.
    lint { disable += "ExpiredTargetSdkVersion" }

    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val termuxVer = "v0.118.0"
    implementation("com.github.termux.termux-app:terminal-view:$termuxVer")
    implementation("com.github.termux.termux-app:terminal-emulator:$termuxVer")
}
