plugins {
    alias(libs.plugins.stash.android.feature)
}

android {
    namespace = "io.stashapp.android.feature.connection"
}

dependencies {
    testImplementation(libs.kotlinx.coroutines.test)
}
