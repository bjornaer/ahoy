plugins { id("com.android.library") }

android {
    namespace = "in.schlk.ahoy.downloader"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
