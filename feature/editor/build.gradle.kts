plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.feature.editor"
}

dependencies {
    implementation(projects.core.model)
    implementation(projects.core.designsystem)
    implementation(projects.core.nativeBridge)
}
