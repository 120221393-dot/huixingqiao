import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
    id("org.jetbrains.compose") version "1.9.0"
}

group = "com.gggateway.desktop"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":gateway"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.json:json:20250517")
    implementation("org.yaml:snakeyaml:2.2")
    // 内嵌 Chromium（Playground 渠道登录与 WAA 签名）；原生包首次运行时从 Maven Central 下载到数据目录
    implementation("me.friwi:jcefmaven:135.0.20")

    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

compose.desktop {
    application {
        mainClass = "com.gggateway.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8")
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            // Robin OAuth 本机回环回调使用 com.sun.net.httpserver.HttpServer（jdk.httpserver）；
            // TLS 的 ECDHE 套件需要 jdk.crypto.ec，避免精简运行时缺少模块。
            modules("jdk.httpserver", "jdk.crypto.ec")
            packageName = "HuixingqiaoDesktop"
            packageVersion = "0.1.0"
            description = "汇星桥桌面版 · 本地 Gemini 网关 + TUN 网络代理"
            vendor = "Huixingqiao"
            windows {
                menu = true
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "b3b9d6c2-8f3e-4a0e-9f4c-9f7f1a4b5c6d"
            }
        }
    }
}

// 把共享资源（应用图标）打进资源目录，便于窗口/托盘使用
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("../shared/assets/AppIcon.png")) {
        into("assets")
        rename { "app-icon.png" }
    }
    from(rootProject.file("../shared/config/playground-site-key.txt")) {
        into("assets")
        rename { "playground-site-key.txt" }
    }
}

// 输出运行时 classpath 文件，供验证脚本直接用 java -cp 快速运行自检 / 实测，避免每次都走 Gradle
tasks.register("writeRuntimeClasspath") {
    dependsOn(tasks.named("classes"))
    val outFile = layout.buildDirectory.file("runtime-classpath.txt")
    val classpath = sourceSets["main"].runtimeClasspath
    inputs.files(classpath)
    outputs.file(outFile)
    doLast {
        outFile.get().asFile.writeText(classpath.joinToString(System.getProperty("path.separator")) { it.absolutePath })
    }
}
