buildscript {
    repositories { google() }
    dependencies {
        // LiteRT-LM 0.21.0 是 Java 25 字节码，Android 插件自带的 D8 太旧，读不了
        classpath("com.android.tools:r8:8.13.25")
    }
}

plugins {
    id("com.android.application") version "8.6.1" apply false
    // LiteRT-LM 0.21.0 带 Kotlin 2.4 元数据，编译器至少要 2.3
    id("org.jetbrains.kotlin.android") version "2.3.0" apply false
}
