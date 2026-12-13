import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.aiutil.videodownloader"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.aiutil.videodownloader"
        minSdk = 24
        targetSdk = 35
        // CI가 실행 번호를 넘겨준다. 올라가야 안드로이드가 '업데이트'로 취급한다.
        val ciVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        val ciVersionName = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "1.0.0"
        val buildId = (project.findProperty("buildId") as String?)?.takeIf { it.isNotBlank() } ?: "local"

        versionCode = ciVersionCode
        versionName = ciVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        // CI가 -PbuildId=<커밋 해시>로 넘겨준다. 설치된 것이 어느 빌드인지
        // 앱 안에서 바로 확인할 수 있어야 "고쳤는데 그대로"를 가려낼 수 있다.
        buildConfigField("String", "BUILD_ID", "\"$buildId\"")
        buildConfigField("String", "GITHUB_REPO", "\"kkubunge/AppVideoDownloader_re2\"")
        buildConfigField("String", "APK_ASSET_NAME", "\"VideoDownloader-debug.apk\"")
    }

    signingConfigs {
        getByName("debug") {
            // 저장소에 고정해 둔 디버그 키로 서명한다.
            //
            // 이게 없으면 빌드 환경마다 키가 새로 만들어진다. CI 러너는 매번
            // 깨끗한 상태라 늘 새 키가 되고, 안드로이드는 서명이 다른 앱의
            // 업데이트를 거부해서 설치할 때마다 기존 앱을 지워야 했다.
            val fixedKeystore = rootProject.file("app/debug.keystore")
            if (fixedKeystore.exists()) {
                storeFile = fixedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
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
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    val sherpaAar = file("libs/sherpa-onnx-2.0.3.aar")
    if (!sherpaAar.exists() || sherpaAar.length() < 1_000_000L) {
        sherpaAar.parentFile?.mkdirs()
        val tmpAar = file("libs/sherpa-onnx-2.0.3.aar.tmp")
        val aarUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar"
        println("sherpa-onnx AAR 다운로드 중: $aarUrl")
        URI.create(aarUrl).toURL().openStream().use { input ->
            tmpAar.outputStream().use { output -> input.copyTo(output) }
        }
        if (sherpaAar.exists()) sherpaAar.delete()
        tmpAar.renameTo(sherpaAar)
    }

    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    debugImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    debugImplementation("androidx.compose.ui:ui-tooling")
}
