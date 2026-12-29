import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The Play upload key lives outside git. keystore.properties (git-ignored, next to this repo's
// settings.gradle.kts) names the keystore and its passwords:
//   storeFile=C:/path/to/folio-upload.jks
//   storePassword=...
//   keyAlias=folio-upload
//   keyPassword=...
// Without that file, release builds fall back to the debug key (fine for sideloading, refused by Play).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasUploadKey = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "com.folio.reader"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.folio.reader"
        minSdk = 35
        targetSdk = 36
        versionCode = 43
        versionName = "1.9.12"
    }

    signingConfigs {
        if (hasUploadKey) {
            create("upload") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasUploadKey) "upload" else "debug")
        }
    }
    androidResources {
        // Builds the per-app language list (Settings > Apps > Folio > Language) from res/values-*.
        generateLocaleConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
}
