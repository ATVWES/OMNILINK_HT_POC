plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.omnilink.ht"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.omnilink.ht"
        minSdk = 26
        targetSdk = 33
        versionCode = 29
        versionName = "1.7.5-lite4"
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
}
