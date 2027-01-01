plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

val appVersionName: String = (project.findProperty("appVersion") as String?)?.trim()
    ?.takeIf { it.isNotEmpty() } ?: "0.2.0"
val ciRunNumber: Int = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val derivedVersionCode: Int = run {
    val parts = appVersionName.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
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
        versionName = appVersionName
        buildConfigField("int", "RELEASE_RUN_NUMBER", ciRunNumber.toString())
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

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
                System.getenv("RELEASE_TYPE") in setOf("release", "prerelease", "draft")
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

    buildFeatures {
        compose = false
        viewBinding = true
        buildConfig = true
    }

    // Keep targetSdk 28 for direct external storage & USB download access on Android TV.
    lint { disable += "ExpiredTargetSdkVersion" }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    // Room (SQLite)
    val roomVer = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVer")
    implementation("androidx.room:room-ktx:$roomVer")
    ksp("androidx.room:room-compiler:$roomVer")

    // Networking & HTML parsing
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    implementation("org.jsoup:jsoup:1.18.1")

    // Media3 ExoPlayer
    val media3Ver = "1.4.1"
    implementation("androidx.media3:media3-exoplayer:$media3Ver")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Ver")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Ver")
    implementation("androidx.media3:media3-ui:$media3Ver")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Ver")

    // Images (View artifact, non-Compose)
    implementation("io.coil-kt:coil:2.7.0")

    // Unit testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
