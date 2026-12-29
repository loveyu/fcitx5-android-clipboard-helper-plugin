import java.io.File
import java.util.Properties

plugins {
    id("com.android.application") version "9.2.0"
    id("org.jetbrains.kotlin.android") version "2.2.10"
}

// 统一加载签名配置：优先级 环境变量 > local.properties > keystore.properties
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

fun resolveSigningStoreFile(rawPath: String?): File? {
    val path = rawPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val direct = rootProject.file(path)
    if (direct.exists()) return direct
    // 兼容旧版 generate-keystore.sh 生成的 app/release.keystore
    val legacyInAppDir = rootProject.file("app/$path")
    if (legacyInAppDir.exists()) return legacyInAppDir
    return direct
}

val releaseStoreFile = resolveSigningStoreFile(
    System.getenv("SIGNING_STORE_FILE")
        ?: localProps.getProperty("signing.storeFile")
        ?: keystoreProps.getProperty("STORE_FILE")
)
val releaseStorePassword = System.getenv("SIGNING_STORE_PASSWORD")
    ?: localProps.getProperty("signing.storePassword")
    ?: keystoreProps.getProperty("STORE_PASSWORD")
    ?: ""
val releaseKeyAlias = System.getenv("SIGNING_KEY_ALIAS")
    ?: localProps.getProperty("signing.keyAlias")
    ?: keystoreProps.getProperty("KEY_ALIAS")
    ?: "fcitx5-android-clipboard-plugin"
val releaseKeyPassword = System.getenv("SIGNING_KEY_PASSWORD")
    ?: localProps.getProperty("signing.keyPassword")
    ?: keystoreProps.getProperty("KEY_PASSWORD")
    ?: releaseStorePassword

val hasReleaseKey = releaseStoreFile != null
val allowDebugReleaseSigning = (findProperty("allowDebugReleaseSigning") as? String)
    ?.equals("true", ignoreCase = true) == true

val requestingReleaseTask = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true)
}
if (requestingReleaseTask && !hasReleaseKey && !allowDebugReleaseSigning) {
    throw GradleException(
        "未检测到发布签名配置（请配置 SIGNING_STORE_FILE、local.properties 或 keystore.properties）。" +
            "如需使用调试密钥本地测试 Release 包，请显式传入 -PallowDebugReleaseSigning=true。"
    )
}

android {
    namespace = "org.fcitx.fcitx5.android.plugin.clipboard"
    compileSdk = 35

    buildFeatures {
        viewBinding = true
        aidl = true
        buildConfig = true
    }

    defaultConfig {
        applicationId = "org.fcitx.fcitx5.android.plugin.clipboard"
        minSdk = 24
        targetSdk = 35
        val versionProps = Properties()
        listOf("version.properties", "version.local.properties").forEach { name ->
            val f = rootProject.file(name)
            if (f.exists()) {
                f.inputStream().use { versionProps.load(it) }
            }
        }
        val envVersionName = System.getenv("PLUGIN_VERSION")
        val envVersionCode = System.getenv("PLUGIN_VERSION_CODE")
        val fileVersionName = versionProps.getProperty("versionName")
        val fileVersionCode = versionProps.getProperty("versionCode")
        val fallbackVersionName = "0.1.0"
        val fallbackVersionCode = 1000000

        versionName = envVersionName ?: fileVersionName ?: fallbackVersionName
        versionCode = envVersionCode?.toIntOrNull()
            ?: fileVersionCode?.toIntOrNull()
            ?: fallbackVersionCode
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    signingConfigs {
        create("release") {
            storeFile = releaseStoreFile
            storeType = "PKCS12"
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["fcitxAppId"] = "org.fcitx.fcitx5.android.debug"
            buildConfigField("String", "FCITX_APP_ID", "\"org.fcitx.fcitx5.android.debug\"")
        }
        release {
            manifestPlaceholders["fcitxAppId"] = "org.fcitx.fcitx5.android"
            buildConfigField("String", "FCITX_APP_ID", "\"org.fcitx.fcitx5.android\"")
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
