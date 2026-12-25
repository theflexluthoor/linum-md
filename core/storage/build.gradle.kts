plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.core.storage"
}

dependencies {
    api(projects.core.model)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
