plugins {
    id("com.android.library")
    id("com.google.devtools.ksp")
}

android {
    namespace = "in.schlk.ahoy.library"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
    testOptions.unitTests.isIncludeAndroidResources = true
    sourceSets { getByName("test").assets.srcDir("$projectDir/schemas") }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
    api("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    api("androidx.work:work-runtime:2.12.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("io.github.kyant0:taglib:1.0.6")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("androidx.room:room-testing:2.8.5")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
