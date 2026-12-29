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
        versionCode = 4
        versionName = "0.2.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources {
        // 离线 JS/CSS/HTML 零解压 mmap 直读，减少冷启动 AssetManager 解压耗时
        noCompress += listOf("js", "css", "html", "woff2")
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
