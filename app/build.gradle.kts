import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---- 模块信息：从 module/module.prop 读取，App 版本与模块版本保持一致 ----
val moduleDir = rootProject.file("module")
val moduleProp = Properties().apply { moduleDir.resolve("module.prop").inputStream().use { load(it) } }
val moduleId: String = moduleProp.getProperty("id")
val moduleVersion: String = moduleProp.getProperty("version")
val moduleVersionCode: Int = moduleProp.getProperty("versionCode").trim().toInt()
// 7 = 原生 Jetpack Compose 界面（替换 WebView）
// 8 = 移植 web 全部动效（motion.css / app.js Motion 档位 + 掉帧降级）
val appUiRev: Int = 8
// CI 构建号（GitHub Actions run_number）；本地编译为 0。App 内「检查更新」按它比较新旧
val buildNum: Int = System.getenv("CLARITY_BUILD")?.toIntOrNull() ?: 0
// 更新来源仓库（发布 clarity-b<构建号> release 的仓库）
val updateRepo: String = System.getenv("GITHUB_REPOSITORY") ?: "qaz69s/Clarity"

// 用固定目录（AGP 9 不允许往 SourceSet 里加 Provider）
val genAssets: File = layout.buildDirectory.dir("generated/clarityAssets").get().asFile

// 把整个模块打成 zip 放进 assets（App 内一键安装/更新模块用）
val packModule = tasks.register<Zip>("packModule") {
    from(moduleDir) { exclude("webroot/cache/**") }
    archiveFileName.set("module.zip")
    destinationDirectory.set(genAssets)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
// 界面已改为原生 Compose，不再把 webroot 复制进 assets（webroot 只剩一个跳转页，打开后拉起 App）
val clarityAssets = tasks.register("clarityAssets") {
    dependsOn(packModule)
}

android {
    namespace = "com.clarity.app"
    // material3 1.5（Compose BOM 2026.12.00）需要 compileSdk 37.1，与 Honk Box 相同
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.clarity.app"
        minSdk = 26
        targetSdk = 35
        // CI：2000000 + 构建号，保证每次推送都比上一版新；本地沿用旧算法
        versionCode = if (buildNum > 0) 2_000_000 + buildNum else moduleVersionCode * 10 + appUiRev
        versionName = if (buildNum > 0) "b$buildNum" else "$moduleVersion-ui$appUiRev-compose"
        buildConfigField("int", "BUILD_NUM", "$buildNum")
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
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

    buildFeatures {
        buildConfig = true
        compose = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild") { dependsOn(clarityAssets) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("com.caverock:androidsvg-aar:1.4")   // SVG 解码：策略组 SVG 图标 + 出口国旗
}
