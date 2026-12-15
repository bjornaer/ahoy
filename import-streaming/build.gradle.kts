plugins { id("com.android.library") }

android {
    namespace = "in.schlk.ahoy.importer.streaming"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
