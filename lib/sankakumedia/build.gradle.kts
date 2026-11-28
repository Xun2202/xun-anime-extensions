plugins {
    alias(kei.plugins.library)
}

android {
    sourceSets.named("test") {
        kotlin.directories.clear()
        kotlin.directories.add("test")
    }
}

dependencies {
    testImplementation(libs.bundles.common)
    testImplementation(libs.junit)
}
