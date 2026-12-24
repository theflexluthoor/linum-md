plugins {
    `kotlin-dsl`
}

group = "app.linum.buildlogic"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("linumAndroidApplication") {
            id = "linum.android.application"
            implementationClass = "app.linum.buildlogic.LinumAndroidApplicationConventionPlugin"
        }
        register("linumAndroidLibrary") {
            id = "linum.android.library"
            implementationClass = "app.linum.buildlogic.LinumAndroidLibraryConventionPlugin"
        }
        register("linumKotlinJvm") {
            id = "linum.kotlin.jvm"
            implementationClass = "app.linum.buildlogic.LinumKotlinJvmConventionPlugin"
        }
        register("linumRustAndroid") {
            id = "linum.rust.android"
            implementationClass = "app.linum.buildlogic.LinumRustAndroidConventionPlugin"
        }
    }
}
