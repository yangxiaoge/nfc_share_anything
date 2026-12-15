import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.bufferedReader(Charsets.UTF_8).use { load(it) }
    }
}

android {
    namespace = "name.yxg.nfcshare"
    compileSdk = 35

    defaultConfig {
        applicationId = "name.yxg.nfcshare"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val path = System.getenv("SIGN_KEY_PATH") ?: localProps.getProperty("sign.storeFile")
            if (!path.isNullOrBlank() && file(path).exists()) {
                storeFile = file(path)
                storePassword = System.getenv("SIGN_STORE_PASSWORD") ?: localProps.getProperty("sign.storePassword")
                keyAlias = System.getenv("SIGN_KEY_ALIAS") ?: localProps.getProperty("sign.keyAlias")
                keyPassword = System.getenv("SIGN_KEY_PASSWORD") ?: localProps.getProperty("sign.keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSign = signingConfigs.findByName("release")
            signingConfig = if (releaseSign?.storeFile != null) releaseSign else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            val releaseSign = signingConfigs.findByName("release")
            if (releaseSign?.storeFile != null) {
                signingConfig = releaseSign
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
