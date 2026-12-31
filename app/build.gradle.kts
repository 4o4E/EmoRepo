import java.util.Properties
import java.security.KeyStore
import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

base {
    archivesName.set("EmoRepo")
}

val versionProperties = Properties().apply {
    rootProject.file("version.properties").inputStream().use { input -> load(input) }
}
val baseVersion = requireNotNull(versionProperties.getProperty("baseVersion")) {
    "version.properties 缺少 baseVersion"
}
val releaseSigningCertificateSha256 = requireNotNull(
    versionProperties.getProperty("signingCertificateSha256"),
) { "version.properties 缺少 signingCertificateSha256" }
val baseVersionParts = baseVersion.split('.').map { part ->
    part.toIntOrNull() ?: error("baseVersion 必须是 SemVer：$baseVersion")
}
require(
    baseVersionParts.size == 3 &&
        baseVersionParts.all { it >= 0 } &&
        baseVersionParts[1] <= 999 &&
        baseVersionParts[2] <= 999,
) {
    "baseVersion 必须是 SemVer，且 minor/patch 必须小于 1000：$baseVersion"
}
val baseVersionCodeLong =
    baseVersionParts[0].toLong() * 1_000_000L + baseVersionParts[1] * 1_000L + baseVersionParts[2]
require(baseVersionCodeLong in 1..Int.MAX_VALUE.toLong()) {
    "baseVersion 对应的 versionCode 越界：$baseVersionCodeLong"
}
val baseVersionCode = baseVersionCodeLong.toInt()
val configuredVersionName = providers.gradleProperty("emorepo.versionName")
    .orElse("$baseVersion-dev")
val configuredVersionCode = providers.gradleProperty("emorepo.versionCode")
    .map { value -> value.toIntOrNull() ?: error("emorepo.versionCode 必须是整数") }
    .orElse(baseVersionCode)
val localSigningProperties = Properties().apply {
    rootProject.file("local-signing.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
val localTelemetryProperties = Properties().apply {
    rootProject.file("local-telemetry.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}
fun signingValue(environmentName: String, propertyName: String): String? =
    providers.environmentVariable(environmentName).orNull?.takeIf(String::isNotBlank)
        ?: localSigningProperties.getProperty(propertyName)?.takeIf(String::isNotBlank)
fun telemetryValue(environmentName: String, propertyName: String): String =
    providers.environmentVariable(environmentName).orNull?.trim().orEmpty().ifEmpty {
        localTelemetryProperties.getProperty(propertyName)?.trim().orEmpty()
    }
fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

val telemetryEndpoint = telemetryValue("EMOREPO_TELEMETRY_ENDPOINT", "endpoint")
val telemetryIngestKey = telemetryValue("EMOREPO_TELEMETRY_INGEST_KEY", "ingestKey")

val signingKeystorePath = signingValue("EMOREPO_KEYSTORE_PATH", "keystorePath")
val signingStorePassword = signingValue("EMOREPO_STORE_PASSWORD", "storePassword")
val signingKeyAlias = signingValue("EMOREPO_KEY_ALIAS", "keyAlias")
val signingKeyPassword = signingValue("EMOREPO_KEY_PASSWORD", "keyPassword")
require(listOf(signingKeystorePath, signingStorePassword, signingKeyAlias, signingKeyPassword).all { !it.isNullOrBlank() }) {
    "Debug 和 Release 必须使用生产签名；请配置 local-signing.properties 或 EMOREPO_* 环境变量"
}
val signingKeystoreFile = rootProject.file(requireNotNull(signingKeystorePath))
require(signingKeystoreFile.isFile) { "生产 keystore 不存在：$signingKeystoreFile" }
val signingCertificate = listOf("JKS", "PKCS12").firstNotNullOfOrNull { type ->
    runCatching {
        KeyStore.getInstance(type).apply {
            signingKeystoreFile.inputStream().use { input ->
                load(input, requireNotNull(signingStorePassword).toCharArray())
            }
        }.getCertificate(requireNotNull(signingKeyAlias))
    }.getOrNull()
} ?: error("无法从生产 keystore 读取别名 $signingKeyAlias")
val actualSigningCertificateSha256 = MessageDigest.getInstance("SHA-256")
    .digest(signingCertificate.encoded)
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
require(actualSigningCertificateSha256 == releaseSigningCertificateSha256) {
    "本地/CI keystore 证书不是 EmoRepo 固定生产证书"
}

android {
    namespace = "top.e404.emorepo"

    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "top.e404.emorepo"
        minSdk = 24
        targetSdk = 36
        versionCode = configuredVersionCode.get()
        versionName = configuredVersionName.get()
        buildConfigField(
            "String",
            "RELEASE_SIGNING_CERTIFICATE_SHA256",
            "\"$releaseSigningCertificateSha256\"",
        )
        buildConfigField(
            "String",
            "TELEMETRY_ENDPOINT",
            "\"${escapeBuildConfigString(telemetryEndpoint)}\"",
        )
        buildConfigField(
            "String",
            "TELEMETRY_INGEST_KEY",
            "\"${escapeBuildConfigString(telemetryIngestKey)}\"",
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("production") {
            storeFile = signingKeystoreFile
            storePassword = requireNotNull(signingStorePassword)
            keyAlias = requireNotNull(signingKeyAlias)
            keyPassword = requireNotNull(signingKeyPassword)
        }
    }

    buildTypes {
        getByName("debug") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("production")
        }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("production")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    packaging {
        // 独立 ClassLoader 需要真实 nativeLibraryDir，不能只依赖 APK 内的未解压库。
        jniLibs.useLegacyPackaging = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.06.01")

    compileOnly("de.robv.android.xposed:api:82")
    implementation("net.bytebuddy:byte-buddy:1.18.12-jdk5")
    implementation("net.bytebuddy:byte-buddy-android:1.18.12") {
        exclude(group = "net.bytebuddy", module = "byte-buddy")
    }
    implementation("org.luckypray:dexkit:2.2.0")
    implementation("org.eclipse.jgit:org.eclipse.jgit:7.7.1.202607240634-r")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core:1.17.0")
    implementation("androidx.emoji2:emoji2-bundled:1.7.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.work:work-runtime:2.11.2")
    implementation("me.saket.telephoto:zoomable:0.19.0")
    implementation("io.coil-kt.coil3:coil-compose:3.4.0")
    implementation("io.coil-kt.coil3:coil-gif:3.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("sh.calvin.reorderable:reorderable:3.1.0")
    implementation("io.github.biezhi:TinyPinyin:2.0.3.RELEASE")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
