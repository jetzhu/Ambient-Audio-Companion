plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.ksp)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.jetzhu.aac"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.jetzhu.aac"
        minSdk = 29              // Android 10
        targetSdk = 34           // Android 14
        versionCode = 13
        versionName = "0.4.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // 玩具版只支持 arm64-v8a:覆盖所有测试设备(Pixel 6a / Nova 9 / S21 / S26),
            // 避免 32 位 + x86_64 让 APK 翻倍。Step 5 朋友测试也都是 64 位 ARM 手机。
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false  // 玩具版不混淆,方便调试
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 玩具/朋友包:用 debug 签名让 release 可直接 sideload 安装(无需管理独立 keystore)。
            // 上架/正式发布时换成专用 release keystore。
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
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests {
            // Robolectric 需要 manifest / 资源
            isIncludeAndroidResources = true
        }
    }
    sourceSets {
        // 同一套测试两处跑:JVM(Robolectric)和真机 / 模拟器。共用的放 src/sharedTest。
        // 约束:方法名不能带空格(设备上的 DEX 不允许),Robolectric 的配置放 robolectric.properties。
        getByName("test").java.srcDir("src/sharedTest/java")
        getByName("androidTest").java.srcDir("src/sharedTest/java")
        // 升级测试在设备上从测试 APK 的 assets 里读旧版 schema
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
        // 写笔记的提示词:和电脑端共用 protocol/prompts/ 下的文件,作为 Java 资源打包(NotePrompts 用 getResourceAsStream 读)
        getByName("main").resources.srcDir("$rootDir/protocol/prompts")
        // 读模型答复的例子:电脑的测试读同一份文件(NoteParserTest),两端结果必须一样
        getByName("test").resources.srcDir("$rootDir/protocol/testdata")
        getByName("androidTest").resources.srcDir("$rootDir/protocol/testdata")
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // 只用 sherpa 的 JNI 库(Kotlin loadLibrary("sherpa-onnx-jni"));
            // c-api / cxx-api 是给原生 C/C++ 调用方的,App 不用 → 排除省 ~4.5MB。
            excludes += listOf(
                "**/libsherpa-onnx-c-api.so",
                "**/libsherpa-onnx-cxx-api.so",
            )
        }
    }
}

// Room schema 导出(用于校验 Migration SQL 是否精确匹配 Room 生成的 schema)
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// JVM 上的单元测试不带 App 自带的那份 TLS 库(conscrypt-android):它的原生部分只有 Android 版,
// 而且它的类和 Robolectric 自己用的 conscrypt-openjdk-uber 同名,放在一起 Robolectric 就起不来。
// 排除以后,JVM 上 HybridTls 拿到的是 Robolectric 那份旧版本(能握手,但不报混合密钥交换);
// "握手里有没有报"由设备上的那一遍测试把关。
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}

dependencies {
    // Android 核心
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Compose UI
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    debugImplementation(libs.androidx.ui.tooling)

    // Room（Step 2 用到,先引入）
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Security（Step 2 用到,先引入）
    implementation(libs.androidx.security.crypto)

    // Navigation(Step 4 三屏导航)
    implementation(libs.androidx.navigation.compose)

    // Network — Claude API 客户端(Step 4)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    // 模型首启下载 — k2-fsa fallback 是 .tar.bz2,需 commons-compress 解压(纯 Java)
    implementation("org.apache.commons:commons-compress:1.26.2")

    // VAD — Step 6 实时转写切句
    implementation(libs.vad.webrtc)

    // 直连(link 包):WebRTC 数据通道。只用数据通道,不用它的音视频
    implementation(libs.webrtc)

    // 扫直连码的二维码(设置 →「扫码」):相机取景 + 本机识别,画面不保存、不上传
    implementation(libs.zxing.embedded)
    implementation(libs.zxing.core)

    // 自带的 TLS 库:App 发出去的 HTTPS/WSS 握手里带上抗量子混合密钥交换(crypto/HybridTls.kt)。
    // 只给 OkHttp 用,不装成全局的安全提供者 —— 录音加密、密钥库那一套不经过它
    implementation(libs.conscrypt.android)

    // ML Kit 端侧翻译(②输出翻译,默认关;zh↔en 语言包各 ~30MB 按需下,离线)
    implementation("com.google.mlkit:translate:17.0.3")

    // 单元测试:bash ./gradlew :app:testDebugUnitTest
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)

    // 设备上跑同一套测试:bash scripts/dev.sh device-test
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
}
