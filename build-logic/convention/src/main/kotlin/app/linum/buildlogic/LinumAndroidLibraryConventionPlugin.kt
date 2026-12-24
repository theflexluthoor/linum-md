package app.linum.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Enterprise Android library convention plugin for `core:*` and `feature:*` modules.
 */
class LinumAndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.library")

            extensions.configure<LibraryExtension> {
                compileSdk = libs.versionInt("compileSdk")
                buildToolsVersion = libs.versionString("buildTools")
                ndkVersion = libs.versionString("ndk")

                defaultConfig {
                    minSdk = libs.versionInt("minSdk")
                    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
                    consumerProguardFiles(rootProject.file("config/proguard/consumer-rules.pro"))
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
                    disable.add("GradleDependency")
                }
            }

            configureLinumKotlinCompile()
        }
    }
}
