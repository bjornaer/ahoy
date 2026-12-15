// Throwaway app for build step 1 (storage check). Delete once STATUS.json records the results.
plugins { id("com.android.application") }

android {
    namespace = "in.schlk.ahoy.probe"
    compileSdk = 37
    defaultConfig {
        applicationId = "in.schlk.ahoy.probe"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "probe"
    }
}

dependencies {
    implementation("io.github.kyant0:taglib:1.0.6")
}
