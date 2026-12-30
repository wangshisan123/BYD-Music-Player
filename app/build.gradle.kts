import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use(::load)
}
val bydAppId = (project.findProperty("bydAppId") as? String)?.trim()?.takeIf { it.isNotEmpty() }

android {
    namespace = "com.cheji.music"
    compileSdk = 34

    defaultConfig {
        applicationId = bydAppId ?: "com.cheji.music"
        minSdk = 24
        targetSdk = 34
        versionCode = 24
        versionName = "3.6.5"
        testInstrumentationRunner = "com.cheji.music.CabinChecks"
    }

    signingConfigs {
        val storePath = keystoreProps.getProperty("storeFile")
        val storePass = keystoreProps.getProperty("storePassword") ?: System.getenv("CHEJI_STORE_PASSWORD")
        val alias = keystoreProps.getProperty("keyAlias") ?: System.getenv("CHEJI_KEY_ALIAS")
        val keyPass = keystoreProps.getProperty("keyPassword") ?: System.getenv("CHEJI_KEY_PASSWORD")
        if (!storePath.isNullOrBlank() && !storePass.isNullOrBlank() && !alias.isNullOrBlank() && !keyPass.isNullOrBlank()) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug { applicationIdSuffix = ".dev" }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// 把 release APK 复制到 dist/车机音乐.apk（传 -PbydAppId=... 时同时输出比亚迪小迪版 APK）
val exportApk by tasks.registering(Copy::class) {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    rename {
        if (bydAppId != null) "车机音乐-BYD小迪版-v${android.defaultConfig.versionName}.apk"
        else "车机音乐.apk"
    }
}

tasks.named("clean") {
    doLast {
        val distDir = rootProject.layout.projectDirectory.dir("dist").asFile
        distDir.resolve("车机音乐.apk").delete()
        distDir.listFiles { f -> f.name.startsWith("车机音乐-BYD小迪版-") && f.name.endsWith(".apk") }
            ?.forEach { it.delete() }
    }
}
