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
val releaseStorePassword = System.getenv("SIGNING_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: localProps.getProperty("signing.storePassword")?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("STORE_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: ""
val releaseKeyAlias = System.getenv("SIGNING_KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: localProps.getProperty("signing.keyAlias")?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("KEY_ALIAS")?.takeIf { it.isNotBlank() }
    ?: "fachp"
val releaseKeyPassword = System.getenv("SIGNING_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: localProps.getProperty("signing.keyPassword")?.takeIf { it.isNotBlank() }
    ?: keystoreProps.getProperty("KEY_PASSWORD")?.takeIf { it.isNotBlank() }
    ?: releaseStorePassword

val hasReleaseKey = releaseStoreFile?.isFile == true && releaseStorePassword.isNotEmpty()
val allowDebugReleaseSigning = (findProperty("allowDebugReleaseSigning") as? String)
    ?.equals("true", ignoreCase = true) == true

// 通过 taskGraph 拦截全部 Release 打包路径（含 ./gradlew assemble 与 ./gradlew build）
gradle.taskGraph.whenReady {
    val wantsReleasePackage = allTasks.any {
        it.name.contains("Release") &&
            (it.name.startsWith("assemble") || it.name.startsWith("bundle") || it.name.startsWith("package"))
    }
    if (wantsReleasePackage && !hasReleaseKey && !allowDebugReleaseSigning) {
        val detail = if (releaseStoreFile != null && !releaseStoreFile.isFile) {
            "签名文件不存在：${releaseStoreFile.absolutePath}"
        } else {
            "未检测到有效发布签名配置（请配置 SIGNING_STORE_FILE / SIGNING_STORE_PASSWORD、local.properties 或 keystore.properties）"
        }
        throw GradleException(
            "$detail。如需使用调试密钥本地测试 Release 包，请显式传入 -PallowDebugReleaseSigning=true。"
        )
    }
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
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.removePrefix("v")
        val envVersionCode = System.getenv("PLUGIN_VERSION_CODE")?.trim()?.takeIf { it.isNotEmpty() }
        val fileVersionName = versionProps.getProperty("versionName")?.trim()?.takeIf { it.isNotEmpty() }
        val fileVersionCode = versionProps.getProperty("versionCode")?.trim()?.takeIf { it.isNotEmpty() }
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
