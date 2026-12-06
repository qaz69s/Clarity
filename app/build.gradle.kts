import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- 模块信息：从 module/module.prop 读取，App 版本与模块版本保持一致 ----
val moduleDir = rootProject.file("module")
val moduleProp = Properties().apply { moduleDir.resolve("module.prop").inputStream().use { load(it) } }
val moduleId: String = moduleProp.getProperty("id")
val moduleVersion: String = moduleProp.getProperty("version")
val moduleVersionCode: Int = moduleProp.getProperty("versionCode").trim().toInt()
val appUiRev: Int = 5

val genAssets = layout.buildDirectory.dir("generated/clarityAssets")

// 把整个模块打成 zip 放进 assets（App 内一键安装/更新模块用）
val packModule by tasks.registering(Zip::class) {
    from(moduleDir) { exclude("webroot/cache/**") }
    archiveFileName.set("module.zip")
    destinationDirectory.set(genAssets)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
// 把 webroot 原样复制进 assets/webroot（WebView 直接加载）
val copyWebroot by tasks.registering(Sync::class) {
    from(moduleDir.resolve("webroot")) { exclude("cache/**") }
    into(genAssets.map { it.dir("webroot") })
}
val clarityAssets by tasks.registering {
    dependsOn(packModule, copyWebroot)
}

android {
    namespace = "com.clarity.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.clarity.app"
        minSdk = 26
        targetSdk = 35
        versionCode = moduleVersionCode * 10 + appUiRev
        versionName = "$moduleVersion-ui$appUiRev"
        buildConfigField("String", "MODULE_ID", "\"$moduleId\"")
        buildConfigField("int", "MODULE_VERSION_CODE", "$moduleVersionCode")
        buildConfigField("String", "MODULE_VERSION", "\"$moduleVersion\"")
    }

    val releaseKs = file(System.getenv("CLARITY_KEYSTORE") ?: rootProject.file("keystore/clarity.jks").path)
    signingConfigs {
        create("release") {
            // 默认用仓库里的 keystore/clarity.jks；可用环境变量换成你自己的
            storeFile = file(System.getenv("CLARITY_KEYSTORE") ?: rootProject.file("keystore/clarity.jks").path)
            storePassword = System.getenv("CLARITY_KEYSTORE_PASSWORD") ?: "clarity"
            keyAlias = System.getenv("CLARITY_KEY_ALIAS") ?: "clarity"
            keyPassword = System.getenv("CLARITY_KEY_PASSWORD") ?: "clarity"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 公开仓库不放 keystore：没有 jks 时退回 debug 签名（CI 产物不能覆盖安装正式签名的 App）
            signingConfig = signingConfigs.getByName(if (releaseKs.exists()) "release" else "debug")
        }
        debug {
            if (releaseKs.exists()) signingConfig = signingConfigs.getByName("release")
        }
    }

    sourceSets["main"].assets.srcDir(genAssets)

    androidResources {
        noCompress += listOf("zip")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

tasks.named("preBuild") { dependsOn(clarityAssets) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.webkit:webkit:1.11.0")
}
