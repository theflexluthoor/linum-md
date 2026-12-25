import java.io.StringReader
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
    .getOrElse(1)

val configuredVersionName = providers.gradleProperty("linum.versionName")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .getOrElse("0.1.0")

val configuredRustAbis = providers.gradleProperty("linum.rust.targets")
    .orElse("arm64-v8a,armeabi-v7a,x86_64")
    .map { raw -> raw.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    .get()

android {
    namespace = "app.linum.android"

    defaultConfig {
        applicationId = "io.github.theflexluthoor.linum"
        versionCode = configuredVersionCode
        versionName = configuredVersionName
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
