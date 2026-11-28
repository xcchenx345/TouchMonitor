plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.touchmonitor"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.touchmonitor"
        minSdk = 26
        targetSdk = 28
        versionCode = 1
        versionName = "1.0.0"

        // 32 位：只打包 armeabi-v7a。本工程无 native 代码，
        // 该过滤器用于声明目标架构并防止依赖意外带入 64 位 so。
        ndk {
            abiFilters += listOf("armeabi-v7a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            // 未配置正式签名，直接复用 debug 签名，保证产物可安装。
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA"
            )
        }
    }
}

dependencies {
    // 刻意零第三方依赖：只用 android.jar + Kotlin 标准库。
    // 好处是 32 位设备可用、APK 体积小、无需拉取额外依赖。
}
