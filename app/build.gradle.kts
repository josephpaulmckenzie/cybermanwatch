plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.joseph.cybermanwatch"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.joseph.cybermanwatch"
        minSdk = 26
        targetSdk = 34
        versionCode = 37
        versionName = "2.3.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
