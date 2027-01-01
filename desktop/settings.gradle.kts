pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
}

rootProject.name = "GGGateway-Desktop"

// 复用 Android 仓库里的纯 JVM 网关引擎（Ktor / OkHttp / kotlinx.serialization，无 Android 依赖）
include(":gateway")
project(":gateway").projectDir = file("../Android/gateway")
