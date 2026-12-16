plugins { id("com.android.library") }

android {
    namespace = "in.schlk.ahoy.importer.streaming"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation(project(":downloader"))
    implementation(project(":library"))
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
