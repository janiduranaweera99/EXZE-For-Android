plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "com.exze.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.exze.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "1.1.0"
    }
    // one APK per CPU type (smaller) plus a universal one that runs everywhere
    splits { abi { isEnable = true; reset(); include("arm64-v8a", "armeabi-v7a", "x86_64"); isUniversalApk = true } }
    packaging { jniLibs { useLegacyPackaging = true } }   // required by the bundled python/ffmpeg
    sourceSets["main"].assets.srcDirs("../../web")        // same React UI as the desktop app
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // yt-dlp + python + ffmpeg packaged for Android. If Gradle cannot find this version, bump it to the newest release.
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.2")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.2")
}
