buildscript {
    dependencies {
        // AGP 内置 Kotlin 用这个版本的 Kotlin Gradle 插件编译（与 Honk Box 相同）
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0" apply false
}
