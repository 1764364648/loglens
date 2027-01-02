import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 签名材料放在仓库根的 keystore.properties（已被 .gitignore 排除），没有就不配 release 签名
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystorePropsFile.exists()

android {
    namespace = "dev.loglens"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.loglens"
        minSdk = 26
        targetSdk = 36
        versionCode = 157
        versionName = "1.6.116"
        vectorDrawables { useSupportLibrary = true }
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    ndkVersion = "27.2.12479018"

    // 纯 JVM 单测里 android.jar 全是 stub，默认会抛 "Stub!"。
    // 打开 returnDefaultValues 后这些方法返回 null/0/false，测试才能构造 ContextWrapper
    // 之类的壳子（protocol 层单测只需要 packageName 与 applicationContext 两个面）。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseKeystore) signingConfig = signingConfigs.getByName("release")
            // 开启 R8：proguard-rules.pro 里的 -assumenosideeffects 才会真正剥离 Log.v/d/i
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.animation:animation")

    // Miuix（小米 HyperOS 风格 Compose UI 库，跨平台 Compose Multiplatform 构件）
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.2")
    // Miuix 的窗口级组件（WindowDialog）内部用 navigationevent 处理返回手势。
    // 该库在 Miuix 的 pom 里是 runtime scope：APK 里本来就有这个类，但编译期看不见，
    // 所以我们只需要让编译器看到它。用 compileOnly + isTransitive=false：
    //   - 不把它带进依赖图（否则会把 Compose 从 1.7.6 强拉到 1.11.0-rc01）
    //   - 运行时的类由 Miuix 自己那份提供，不重复打包
    compileOnly("androidx.navigationevent:navigationevent:1.1.1") { isTransitive = false }
    compileOnly("androidx.navigationevent:navigationevent-compose:1.1.1") { isTransitive = false }
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.2")

    // 代码里直接用了 Dispatchers/withContext/StateFlow/sample，显式声明，不靠 androidx 传递
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    debugImplementation("androidx.compose.ui:ui-tooling")

    // 纯 JVM 单测：解析、查询语法、过滤、ps 表解析这些不需要真机的逻辑
    testImplementation("junit:junit:4.13.2")
    // Android 的 org.json 在 JVM 单测里是 stub（not mocked），换成同 API 的官方实现，
    // 这样 MCP 的协议层能在真机上跑之前先握手一遍
    testImplementation("org.json:json:20240303")


}

// Kotlin 2.4 起 kotlinOptions DSL 已移除，统一使用 compilerOptions
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
