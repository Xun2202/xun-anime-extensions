import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "MissAV Xun"
    versionCode = 38
    contentWarning = ContentWarning.NSFW
    libVersion = "16"

    source {
        name = "MissAV"
        id = 168969881246615628L
        lang = "all"
        baseUrl {
            mirrors(
                "https://missav.live",
                "https://missav.ai",
                "https://missav.ws",
            )
        }
    }
}

dependencies {
    implementation(project(":lib:unpacker"))
    implementation(project(":lib:playlistutils"))
    implementation(project(":lib:javcoverfetcher"))
    implementation(project(":lib:m3u8server"))
}

android {
    testOptions.unitTests.isReturnDefaultValues = true
    sourceSets.named("test") {
        java.directories.clear()
        kotlin.directories.clear()
        kotlin.directories.add("test")
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.nanohttpd.fork)
    testImplementation(libs.bundles.common)
    testImplementation(project(":extensions-lib"))
}

// The upstream source processor expects @Source in every compilation. Unit tests
// consume the generated main class and must not generate another extension.
tasks.matching { it.name.startsWith("ksp") && it.name.endsWith("UnitTestKotlin") }.configureEach {
    enabled = false
}
