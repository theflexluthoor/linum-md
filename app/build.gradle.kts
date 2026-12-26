import java.io.StringReader
import java.util.Locale
import java.util.Properties
import org.gradle.api.GradleException
import org.gradle.api.tasks.bundling.AbstractArchiveTask

plugins {
    alias(libs.plugins.linum.android.application)
}

data class ReleaseSigning(
    val storeFilePath: String,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String
)

fun resolveSigningGroup(sourceName: String, fields: Map<String, String?>): ReleaseSigning? {
    val nonBlank = fields.filterValues { !it.isNullOrBlank() }
    if (nonBlank.isEmpty()) return null
    val missing = fields.filterValues { it.isNullOrBlank() }.keys
    if (missing.isNotEmpty()) {
        throw GradleException(
            "Incomplete release signing configuration in $sourceName – missing: ${missing.joinToString(", ")}"
        )
    }
    return ReleaseSigning(
        storeFilePath = nonBlank.getValue("storeFile")!!,
        storePassword = nonBlank.getValue("storePassword")!!,
        keyAlias = nonBlank.getValue("keyAlias")!!,
        keyPassword = nonBlank.getValue("keyPassword")!!
    )
}

val releaseSigning: ReleaseSigning? = run {
    val envSigning = resolveSigningGroup(
        sourceName = "environment variables",
        fields = mapOf(
            "storeFile" to providers.environmentVariable("LINUM_KEYSTORE_FILE").orNull,
            "storePassword" to providers.environmentVariable("LINUM_KEYSTORE_PASSWORD").orNull,
            "keyAlias" to providers.environmentVariable("LINUM_KEY_ALIAS").orNull,
            "keyPassword" to providers.environmentVariable("LINUM_KEY_PASSWORD").orNull
        )
    )
    if (envSigning != null) return@run envSigning

    val propsContent = providers.fileContents(
        rootProject.layout.projectDirectory.file("keystore.properties")
    ).asText.orNull
    if (propsContent.isNullOrBlank()) return@run null

    val props = Properties().apply { load(StringReader(propsContent)) }
    resolveSigningGroup(
        sourceName = "keystore.properties",
        fields = mapOf(
            "storeFile" to props.getProperty("storeFile"),
            "storePassword" to props.getProperty("storePassword"),
            "keyAlias" to props.getProperty("keyAlias"),
            "keyPassword" to props.getProperty("keyPassword")
        )
    )
}

val enableAbiSplits = providers.gradleProperty("linum.splits.abi")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

val configuredVersionCode = providers.gradleProperty("linum.versionCode")
    .map { raw ->
        val parsed = raw.trim().toIntOrNull()
            ?: throw GradleException("Invalid linum.versionCode: '$raw' (expected positive integer)")
        if (parsed < 1) {
            throw GradleException("Invalid linum.versionCode: $parsed (must be >= 1)")
        }
        parsed
    }
    .getOrElse(2)

val configuredVersionName = providers.gradleProperty("linum.versionName")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .getOrElse("1.0.0")

val configuredSupportUrl = providers.gradleProperty("linum.supportUrl")
    .map { raw ->
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return@map ""
        val forbiddenChars = "\"\\<>{}|^`"
        if (!trimmed.startsWith("https://", ignoreCase = true) ||
            !trimmed.all { ch -> ch in '\u0021'..'\u007E' && ch !in forbiddenChars }
        ) {
            throw GradleException(
                "Invalid linum.supportUrl: must be a printable ASCII https:// URL without quotes, backslashes, or spaces"
            )
        }
        var idx = 0
        while (idx + 2 < trimmed.length) {
            if (trimmed[idx] == '%') {
                val decoded = trimmed.substring(idx + 1, idx + 3).toIntOrNull(16)
                if (decoded != null && (decoded <= 0x1F || decoded == 0x7F)) {
                    throw GradleException("Invalid linum.supportUrl: percent-encoded control bytes are forbidden")
                }
            }
            idx += 1
        }
        val afterScheme = trimmed.substring(8)
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#'))
            .let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd)
        val rest = afterScheme.substring(authorityEnd)
        if (authority.isEmpty() || '@' in authority) {
            throw GradleException("Invalid linum.supportUrl: authority must be non-empty and must not contain '@'")
        }
        val firstColon = authority.indexOf(':')
        val hostPart: String
        val portSuffix: String
        if (firstColon >= 0) {
            if (authority.indexOf(':', firstColon + 1) >= 0) {
                throw GradleException("Invalid linum.supportUrl: malformed authority")
            }
            hostPart = authority.substring(0, firstColon)
            val portStr = authority.substring(firstColon + 1)
            val port = if (portStr.length in 1..5 && portStr.all { it in '0'..'9' }) portStr.toIntOrNull() else null
            if (port == null || port !in 1..65535) {
                throw GradleException("Invalid linum.supportUrl: port must be in 1..65535")
            }
            portSuffix = ":$port"
        } else {
            hostPart = authority
            portSuffix = ""
        }
        val labels = hostPart.split('.')
        val validLabels = hostPart.length in 1..253 &&
            labels.size >= 2 &&
            labels.all { label ->
                label.length in 1..63 &&
                    label.first().let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } &&
                    label.last().let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }
            } &&
            labels.last().let { tld -> tld.length >= 2 && !tld.all { it in '0'..'9' } }
        if (!validLabels) {
            throw GradleException("Invalid linum.supportUrl: missing valid public DNS host")
        }
        "https://${hostPart.lowercase(Locale.ROOT)}$portSuffix$rest"
    }
    .getOrElse("")

val configuredRustAbis = providers.gradleProperty("linum.rust.targets")
    .orElse("arm64-v8a,armeabi-v7a,x86_64")
    .map { raw -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    .get()

android {
    namespace = "app.linum.android"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "io.github.theflexluthoor.linum"
        versionCode = configuredVersionCode
        versionName = configuredVersionName
        buildConfigField("String", "SUPPORT_URL", "\"$configuredSupportUrl\"")
    }

    // Required for F-Droid reproducible builds: omit Google's encrypted dependency metadata blob.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    if (enableAbiSplits) {
        splits {
            abi {
                isEnable = true
                reset()
                include(*configuredRustAbis.toTypedArray())
                isUniversalApk = true
            }
        }
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = rootProject.file(releaseSigning.storeFilePath)
                storePassword = releaseSigning.storePassword
                keyAlias = releaseSigning.keyAlias
                keyPassword = releaseSigning.keyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigning != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.designsystem)
    implementation(projects.core.nativeBridge)
    implementation(projects.core.storage)

    implementation(projects.feature.workspace)
    implementation(projects.feature.reader)
    implementation(projects.feature.editor)
    implementation(projects.feature.settings)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
