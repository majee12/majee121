plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.example.imgmounter"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.imgmounter"
        minSdk = 24
        targetSdk = 34
        // Each GitHub build gets a higher number, so Android sees it as an update.
        val build = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = build
        versionName = "1.0.$build"
        buildConfigField("String", "REPO", "\"${System.getenv("GITHUB_REPOSITORY") ?: ""}\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    // The permanent signing key. Without the same key every time, a new APK can't install over the old one.
    val keystore = System.getenv("KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.isFile }
    if (keystore != null) signingConfigs.create("stable") {
        storeFile = keystore
        storePassword = System.getenv("KEYSTORE_PASSWORD")
        keyAlias = "imgmounter"
        keyPassword = System.getenv("KEYSTORE_PASSWORD")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (keystore != null) "stable" else "debug")
        }
    }
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.21")
}
