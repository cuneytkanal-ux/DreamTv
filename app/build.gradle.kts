plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.suprimenova.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.dreamtv.cinema"
        minSdk = 24
        targetSdk = 34
        versionCode = 38
        versionName = "2.4.0-Stable"
        buildConfigField("String", "DEFAULT_TMDB_KEY", "\"4ef0d7355d9ffb5151e987764708ce96\"")
        buildConfigField("String", "KAYNAKLAR_JSON_URL", "\"https://raw.githubusercontent.com/cuneytkanal-ux/DreamTv/main/kaynaklar.json\"")
    }

    signingConfigs {
        create("sharedOtaKey") {
            storeFile = file("suprimenova-shared.jks")
            storePassword = "suprimenova2026"
            keyAlias = "suprimenova"
            keyPassword = "suprimenova2026"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("sharedOtaKey")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sharedOtaKey")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=androidx.media3.common.util.UnstableApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api"
        )
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
            excludes += "META-INF/DEPENDENCIES"
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.2")

    implementation("androidx.tv:tv-foundation:1.0.0-alpha10")
    implementation("androidx.tv:tv-material:1.0.0-rc01")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    val media3Version = "1.3.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    // Dolby Digital Plus (EAC3), AC3, DTS, TrueHD yazilimsal ses cozucu (Mi Box & Android TV sessizlik ve dil degistirme cokmesini onler!)
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.3.1+2")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.mozilla:rhino:1.7.15")

    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("com.hierynomus:smbj:0.13.0")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
}
