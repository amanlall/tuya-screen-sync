plugins {
    id("com.android.application")
}

android {
    namespace = "com.lightcamera.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lightcamera.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    testImplementation("junit:junit:4.13.2")
    // The real org.json: Android's own is only a stub in unit tests.
    testImplementation("org.json:json:20240303")
}
