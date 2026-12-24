package app.linum.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Enterprise Android application convention plugin for Linum MD.
 * Applies strict Java 17 / Kotlin compilation, SDK pinning, and lean build defaults.
 */
class LinumAndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.application")

            extensions.configure<ApplicationExtension> {
                compileSdk = libs.versionInt("compileSdk")
                buildToolsVersion = libs.versionString("buildTools")
                ndkVersion = libs.versionString("ndk")

                defaultConfig {
                    minSdk = libs.versionInt("minSdk")
                    targetSdk = libs.versionInt("targetSdk")
                    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
                }

                compileOptions {
                    sourceCompatibility = JavaVersion.VERSION_17
                    targetCompatibility = JavaVersion.VERSION_17
                }

                buildFeatures {
                    viewBinding = true
                }

                lint {
                    abortOnError = true
                    checkDependencies = true
                    checkReleaseBuilds = true
                    disable.add("GradleDependency")
                }

                packaging {
                    resources {
                        excludes += setOf(
                            "/META-INF/{AL2.0,LGPL2.1}",
                            "/META-INF/LICENSE*",
                            "/META-INF/NOTICE*"
                        )
                    }
                }
            }

            configureLinumKotlinCompile()
        }
    }
}
