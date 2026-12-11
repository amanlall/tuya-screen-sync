plugins {
    id("com.android.application")
}

// The release key lives outside the repository. CI decodes it from GitHub
// Secrets; without it (a local build), the release build uses the debug key.
val keyFile: String? = System.getenv("LC_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.lightcamera.app"
    // Google Play requires Android 16 (API 36) for new apps and updates.
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lightcamera.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 4
        versionName = "1.3"
    }

    signingConfigs {
        if (keyFile != null) {
            create("release") {
                storeFile = file(keyFile)
                storeType = "pkcs12"
                storePassword = System.getenv("LC_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("LC_KEY_ALIAS")
                keyPassword = System.getenv("LC_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (keyFile != null) "release" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.18.0")
    testImplementation("junit:junit:4.13.2")
    // The real org.json: Android's own is only a stub in unit tests.
    testImplementation("org.json:json:20240303")
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
