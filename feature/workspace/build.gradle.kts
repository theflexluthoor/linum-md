plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.feature.workspace"
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.designsystem)
    implementation(projects.core.storage)
    implementation(libs.androidx.recyclerview)
}
