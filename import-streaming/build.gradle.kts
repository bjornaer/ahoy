plugins { id("com.android.library") }

val buildSpotifyNative by tasks.registering(Exec::class) {
    workingDir = rootDir
    commandLine("$rootDir/scripts/build-spotify-native.sh")
    inputs.files(fileTree("rust/spotify") { include("**/*.rs", "**/Cargo.toml", "**/Cargo.lock") })
    inputs.file("$rootDir/scripts/build-spotify-native.sh")
    outputs.dirs("$buildDir/spotify-jni")
}

android {
    namespace = "in.schlk.ahoy.importer.streaming"
    compileSdk = 37
    defaultConfig { minSdk = 30 }
    testOptions.unitTests.isIncludeAndroidResources = true
    sourceSets { getByName("main").jniLibs.srcDir("$buildDir/spotify-jni") }
}

tasks.named("preBuild") { dependsOn(buildSpotifyNative) }

dependencies {
    implementation(project(":downloader"))
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core-ktx:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
