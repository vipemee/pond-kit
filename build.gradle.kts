plugins {
    id("com.android.library") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.24"
}

group = "io.github.vipemee"
version = "0.7.0"

android {
    namespace = "io.github.vipemee.pond"
    compileSdk = 37 // required by mls-kmp, as in HopMap
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests { isIncludeAndroidResources = true } }
    kotlinOptions {
        jvmTarget = "17"
        // mls-kmp 1.3.0 is built with a newer Kotlin; its classes remain usable.
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
}

dependencies {
    api("com.vitorpamplona.mls:mls:1.3.0")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    api("androidx.appcompat:appcompat:1.7.0")
    api("com.google.android.material:material:1.12.0")
    api("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}
