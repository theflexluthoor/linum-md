plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.core.storage"
}

dependencies {
    api(projects.core.model)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
