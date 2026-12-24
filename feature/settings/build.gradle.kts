plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.feature.settings"
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.designsystem)
}
