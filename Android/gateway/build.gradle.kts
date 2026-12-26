import java.util.Properties

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-library`
}

kotlin {
    jvmToolchain(17)
}

// Robin 渠道的 Google OAuth 客户端凭据不写进仓库：
// 构建时从 local.properties（已被 .gitignore 忽略）或环境变量读取，生成内部常量。
// 缺失时生成空字符串，Robin 渠道会提示未配置而不是泄漏任何值。
private fun localProperty(key: String): String {
    // Android 构建根目录在 Android/，桌面端（desktop/）复用本模块时需要回退到 Android/local.properties。
    val candidates = listOf(
        rootProject.file("local.properties"),
        rootProject.file("Android/local.properties"),
        rootProject.file("../Android/local.properties"),
    )
    val file = candidates.firstOrNull { it.isFile } ?: return ""
    val props = Properties()
    file.inputStream().use { props.load(it) }
    return props.getProperty(key).orEmpty()
}

val robinClientId = (localProperty("robin.client.id").ifEmpty { System.getenv("ROBIN_CLIENT_ID") ?: "" }).trim()
val robinClientSecret = (localProperty("robin.client.secret").ifEmpty { System.getenv("ROBIN_CLIENT_SECRET") ?: "" }).trim()

val generateRobinCredentials by tasks.registering {
    val outputDir = layout.buildDirectory.dir("generated/robinCredentials")
    outputs.dir(outputDir)
    inputs.property("clientId", robinClientId)
    inputs.property("clientSecret", robinClientSecret)
    doLast {
        val pkgDir = outputDir.get().asFile.resolve("com/gggateway/gateway")
        pkgDir.mkdirs()
        pkgDir.resolve("RobinCredentials.kt").writeText(
            """
            package com.gggateway.gateway

            /** 构建时生成，值来自本机 local.properties 或环境变量，不入库。 */
            internal object RobinCredentials {
                const val CLIENT_ID: String = "${robinClientId.replace("\\", "\\\\").replace("\"", "\\\"")}"
                const val CLIENT_SECRET: String = "${robinClientSecret.replace("\\", "\\\\").replace("\"", "\\\"")}"
            }
            """.trimIndent() + "\n",
        )
    }
}

kotlin.sourceSets.getByName("main").kotlin.srcDir(generateRobinCredentials)
tasks.named("compileKotlin") { dependsOn(generateRobinCredentials) }
tasks.named("compileTestKotlin") { dependsOn(generateRobinCredentials) }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.ktor:ktor-server-cio:3.3.3")
    implementation("io.netty:netty-codec-http2:4.1.141.Final")
    testImplementation(kotlin("test"))
}
