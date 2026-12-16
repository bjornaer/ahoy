plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// -PversionName=1.2.3 from the release job; "dev" locally. versionCode = major*1_000_000 + minor*1_000 + patch.
val appVersion = (findProperty("versionName") as String?) ?: "dev"
val appVersionCode = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(appVersion)
    ?.destructured?.let { (a, b, c) -> a.toInt() * 1_000_000 + b.toInt() * 1_000 + c.toInt() } ?: 1

android {
    // Lists English, Spanish, German and Brazilian Portuguese under the system's App languages (Android 13+).
    androidResources { generateLocaleConfig = true }
    namespace = "in.schlk.ahoy"
    compileSdk { version = release(37) { minorApiLevel = 2 } } // Compose BOM 2026.12 needs 37.1+
    defaultConfig {
        applicationId = "in.schlk.ahoy"
        minSdk = 30
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersion
        ndk { abiFilters += setOf("arm64-v8a", "x86_64") }
    }
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        // ponytail: no minify yet; turn on with keep rules once taglib/Room are checked under R8.
        release { isMinifyEnabled = false }
    }
    buildFeatures { compose = true }
    packaging { jniLibs { useLegacyPackaging = true } }
}

dependencies {
    implementation(project(":library"))
    implementation(project(":player"))
    implementation(project(":import-streaming"))
    implementation(project(":import-free"))
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui-compose-material3:1.11.1")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("sh.calvin.reorderable:reorderable:3.1.0") // drag to reorder playlists (Apache-2.0)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")

    testImplementation("junit:junit:4.13.2") // same JUnit the other modules test with
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
