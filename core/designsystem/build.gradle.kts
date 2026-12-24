plugins {
    alias(libs.plugins.linum.android.library)
}

android {
    namespace = "app.linum.core.designsystem"
}

dependencies {
    api(libs.material)
}
