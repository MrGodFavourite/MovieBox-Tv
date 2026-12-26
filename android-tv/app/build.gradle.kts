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
val ciRunNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val derivedVersionCode: Int = run {
    val parts = cargoVersion.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
    val semverCode = (parts.getOrElse(0) { 0 } * 10000) +
        (parts.getOrElse(1) { 0 } * 100) +
        parts.getOrElse(2) { 0 }
    maxOf(semverCode * 1000 + ciRunNumber, 1)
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
        buildConfigField("int", "RELEASE_RUN_NUMBER", ciRunNumber.toString())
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
            val requireReleaseSigning = System.getenv("CI") == "true" &&
                System.getenv("RELEASE_TYPE") != "artifact-only"
            signingConfig = signingConfigs.findByName("fixed")
                ?: if (requireReleaseSigning) {
                    throw org.gradle.api.GradleException(
                        "Release signing config missing: provide moviebox.keystore and KEYSTORE_PASSWORD."
                    )
                } else {
                    signingConfigs.getByName("debug")
                }
        }
    }

    val requestedAbis = System.getenv("ANDROID_ABIS")
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: listOf("armeabi-v7a", "arm64-v8a", "x86_64")

    splits {
        abi {
            isEnable = true
            reset()
            include(*requestedAbis.toTypedArray())
            isUniversalApk = requestedAbis.size > 1
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    // Required: MainActivity executes libmoviebox.so directly from applicationInfo.nativeLibraryDir.
    lint { disable += "ExpiredTargetSdkVersion" }

    packaging {
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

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

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    val media3Ver = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3Ver")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Ver")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Ver")
    implementation("androidx.media3:media3-ui:$media3Ver")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Ver")

    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
