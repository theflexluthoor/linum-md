plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.spotless)
}

spotless {
    kotlin {
        target("**/*.kt")
        targetExclude("**/build/**/*.kt")
        ktlint()
            .setEditorConfigPath(rootProject.file(".editorconfig"))
    }
    kotlinGradle {
        target("**/*.gradle.kts")
        targetExclude("**/build/**/*.gradle.kts")
        ktlint()
            .setEditorConfigPath(rootProject.file(".editorconfig"))
    }
    format("xml") {
        target("**/*.xml")
        targetExclude("**/build/**/*.xml", ".idea/**/*.xml")
        trimTrailingWhitespace()
        endWithNewline()
    }
}
