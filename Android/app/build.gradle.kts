import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseSigningValues = listOf("ANDROID_KEYSTORE_PATH", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it).orNull }
val devSigningValues = listOf("ANDROID_DEV_KEYSTORE_PATH", "ANDROID_DEV_KEYSTORE_PASSWORD", "ANDROID_DEV_KEY_ALIAS", "ANDROID_DEV_KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it).orNull }
val releaseRepository = providers.environmentVariable("GG_RELEASE_REPOSITORY").orElse("120221393-dot/huixingqiao")

// 网络代理内核 libbox 默认只打包 arm64-v8a（真机），x86_64 模拟器调试时传 -PproxyAbis=arm64-v8a,x86_64
val proxyAbis = ((project.findProperty("proxyAbis") as String?) ?: "arm64-v8a")
    .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
val excludedProxyAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64") - proxyAbis

android {
    namespace = "com.gggateway.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        // 独立包名（与旧 GG Gateway 的 com.gggateway.app 不同），使汇星桥可与旧版同机共存
        applicationId = "com.huixingqiao.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 63
        versionName = "0.3.50"
        resValue("string", "gg_release_repository", releaseRepository.get())
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
        release {
            resValue("string", "gg_release_repository", releaseRepository.get())
        }
    }

    if (releaseSigningValues.values.all { !it.isNullOrBlank() }) {
        val releaseSigning = signingConfigs.create("sideLoadRelease") {
            storeFile = file(requireNotNull(releaseSigningValues["ANDROID_KEYSTORE_PATH"]))
            storePassword = releaseSigningValues["ANDROID_KEYSTORE_PASSWORD"]
            keyAlias = releaseSigningValues["ANDROID_KEY_ALIAS"]
            keyPassword = releaseSigningValues["ANDROID_KEY_PASSWORD"]
        }
        buildTypes.getByName("release").signingConfig = releaseSigning
    }

    if (devSigningValues.values.all { !it.isNullOrBlank() }) {
        val devSigning = signingConfigs.create("sideLoadDev") {
            storeFile = file(requireNotNull(devSigningValues["ANDROID_DEV_KEYSTORE_PATH"]))
            storePassword = devSigningValues["ANDROID_DEV_KEYSTORE_PASSWORD"]
            keyAlias = devSigningValues["ANDROID_DEV_KEY_ALIAS"]
            keyPassword = devSigningValues["ANDROID_DEV_KEY_PASSWORD"]
        }
        buildTypes.getByName("debug").signingConfig = devSigning
    }

    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.dex.useLegacyPackaging = true
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.excludes += excludedProxyAbis.map { "**/$it/libbox.so" }
    packaging.resources.excludes += setOf(
        "META-INF/INDEX.LIST",
        "META-INF/DEPENDENCIES",
        "META-INF/AL2.0",
        "META-INF/LGPL2.1",
        "META-INF/io.netty.versions.properties",
    )
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}

val hookSource = layout.projectDirectory.file("../../shared/scripts/playground-hook.js")
val siteKeySource = layout.projectDirectory.file("../../shared/config/playground-site-key.txt")
val iconSource = layout.projectDirectory.file("../../shared/assets/AppIcon.png")
val gatewayAssets = layout.buildDirectory.dir("generated/gatewayAssets")
val gatewayResources = layout.buildDirectory.dir("generated/gatewayResources")

val prepareLauncherIcon by tasks.registering(Sync::class) {
    from(iconSource) {
        into("drawable-nodpi")
        rename { "gg_gateway_artwork.png" }
    }
    into(gatewayResources)
}

val prepareGatewayAssets by tasks.registering(Sync::class) {
    from(hookSource, siteKeySource)
    into(gatewayAssets)
    doLast {
        val assets = gatewayAssets.get().asFile
        check(assets.resolve("playground-hook.js").readText().isNotBlank()) { "Shared playground-hook.js is empty" }
        check(assets.resolve("playground-site-key.txt").readText().trim().isNotBlank()) { "Shared playground-site-key.txt is empty" }
    }
}

android.sourceSets.getByName("main").assets.srcDir(gatewayAssets)
android.sourceSets.getByName("main").res.srcDir(gatewayResources)
tasks.named("preBuild") { dependsOn(prepareGatewayAssets, prepareLauncherIcon) }

dependencies {
    implementation(project(":gateway"))
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.webkit:webkit:1.15.0")
    implementation(files("libs/libbox.aar"))
    implementation(files("libs/snakeyaml-2.2.jar"))
}
