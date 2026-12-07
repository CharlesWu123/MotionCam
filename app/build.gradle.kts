import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 正式签名：优先读项目根目录的 keystore.properties（本机，不提交），其次读环境变量（GitHub Actions）
val signingProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? =
    signingProps.getProperty(key) ?: System.getenv(env)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("storeFile", "SIGNING_STORE_FILE")
val buildTime = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())

android {
    namespace = "com.local.motioncam"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.motioncam"
        minSdk = 24
        targetSdk = 34
        // 每次发版递增 versionCode，否则部分手机覆盖安装会失败
        versionCode = 6
        versionName = "1.2.2"
        buildConfigField("String", "BUILD_TIME", "\"$buildTime\"")
        // TensorFlow Lite 只带手机用的 ABI，省掉模拟器用的 x86 库
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildFeatures { buildConfig = true }

    androidResources { noCompress += "tflite" }

    signingConfigs {
        releaseStoreFile?.let { path ->
            create("release") {
                storeFile = rootProject.file(path)
                storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // 暂不开启 R8：v1.1 开启后真机上录像无画面/全黑，v1.0 未压缩时录像正常。排查清楚前保持关闭
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 没配置正式密钥时退回 debug 签名，保证本地也能打出可安装的包
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
        jniLibs { pickFirsts += "**/libc++_shared.so" }
    }
}

dependencies {
    val camerax = "1.4.2"
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-effects:$camerax")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    // 本地识别人/宠物：模型打包在 APK 内，不联网、不上传任何数据
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    testImplementation("junit:junit:4.13.2")
}
