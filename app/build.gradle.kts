plugins {
    id("com.android.application")
}

android {
    namespace = "com.incremental.reading"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.incremental.reading"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "0.1.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
}
