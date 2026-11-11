plugins {
    id("com.android.application")
}

// Robot-direct BAZE key for debug APKs only, read from the Git-ignored backend .env.
// The value is never committed; release builds get an empty key.
val debugBazeApiKey: String = rootProject.file("ai-guide-backend/.env")
    .takeIf { it.isFile }
    ?.readLines()
    ?.firstNotNullOfOrNull { line ->
        line.trim().takeIf { it.startsWith("BAZE_API_KEY=") }?.substringAfter('=')?.trim()?.trim('"', '\'')
    }
    .orEmpty()

android {
    namespace = "kr.hs.gwangyang.temidelivery"
    compileSdk = 37

    defaultConfig {
        applicationId = "kr.hs.gwangyang.temidelivery"
        minSdk = 24
        // The target robot runs Android 11 (API 30). Keeping targetSdk at 30 avoids
        // introducing newer platform behavior changes on this sideloaded robot app.
        targetSdk = 30
        versionCode = 13
        versionName = "0.6.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "BAZE_API_KEY", "\"\"")
    }

    buildTypes {
        debug {
            val escaped = debugBazeApiKey.replace("\\", "\\\\").replace("\"", "\\\"")
            buildConfigField("String", "BAZE_API_KEY", "\"$escaped\"")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        // This is an Android 11 temi appliance app distributed by ADB, not Google Play.
        disable += "ExpiredTargetSdkVersion"
    }
}

// The Windows test worker cannot load JVM test classes from this workspace's
// Korean parent path. Keep an opt-in ASCII build root for local unit tests while
// preserving app/build as the normal APK output directory.
if (providers.gradleProperty("asciiBuild").isPresent) {
    layout.buildDirectory.set(
        file("${System.getProperty("user.home")}/.gradle/temi-classroom-delivery/app"),
    )
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":ai-guide-client"))
    implementation(project(":basket-client"))
    implementation("com.robotemi:sdk:1.138.0")
    implementation("com.google.mediapipe:tasks-vision:0.10.32")

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}
