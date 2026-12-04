plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.repl.keepplay"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.repl.keepplay"
        minSdk = 36
        targetSdk = 37
        // 与 MeiWindow 同策略：-PversionCode=N 覆盖，便于 LSPosed 模块列表区分每次构建。
        versionCode = providers.gradleProperty("versionCode").orNull?.toIntOrNull() ?: 1
        versionName = providers.gradleProperty("versionName").orNull ?: "1.0.0"
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // Xposed module metadata must stay verbatim inside the APK (LSPosed reads it)
    packaging {
        resources {
            merges += "META-INF/xposed/*"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
    // FreeformLockAudio 反射 @hide 的 AudioPlaybackConfiguration.getClientUid/getPlayerState，
    // SystemUI 进程需要豁免（ModuleMain 里 blanket exemption）。
    implementation(libs.hiddenapibypass)
}
