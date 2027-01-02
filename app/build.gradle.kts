plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.omnilink.ht"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.omnilink.ht"
        minSdk = 22
        targetSdk = 33
        versionCode = 49
        versionName = "1.7.25-gecko"
        // The radio is 32-bit ARM; GeckoView ships per-ABI native libs of ~50 MB each.
        // Phones need the 64-bit build: gradlew assembleDebug -Pabi=arm64-v8a
        ndk { abiFilters += (project.findProperty("abi") as String? ?: "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        buildConfig = true
    }

    lint {
        // Sideloaded onto legacy PoC ROMs; Play Store target-SDK rules don't apply.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("org.mozilla.geckoview:geckoview:128.0.20240725162350")
}
