plugins {
    alias(libs.plugins.linum.android.library)
    alias(libs.plugins.linum.rust.android)
}

android {
    namespace = "app.linum.core.nativebridge"

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    api(projects.core.model)
    testImplementation(libs.junit)
}
