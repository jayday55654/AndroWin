plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The release tag sets the app version, so the installed app shows the same
// version as the release. CI passes -PappVersionName=<tag>. A local build has no
// tag, so it keeps the fallback below.
val rawVersionName: String = (findProperty("appVersionName") as String?)?.trim().orEmpty()
val appVersionName: String =
    if (rawVersionName.isNotEmpty()) rawVersionName.removePrefix("v") else "1.0.0"
val versionParts: List<Int> = appVersionName.split(".").map { it.toIntOrNull() ?: 0 }
// Android needs a higher versionCode for each update: 1.0.2 -> 10002, 1.0.3 -> 10003.
val appVersionCode: Int =
    versionParts.getOrElse(0) { 0 } * 10000 +
        versionParts.getOrElse(1) { 0 } * 100 +
        versionParts.getOrElse(2) { 0 }

android {
    namespace = "com.jayday.androwin"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jayday.androwin"
        minSdk = 26
        // targetSdk 28 keeps the "untrusted_app" SELinux domain rules of Android 10-16
        // that let us execve() the staged QEMU binaries from nativeLibraryDir.
        targetSdk = 28
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xjvm-default=all")
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        jniLibs {
            // Legacy packaging = every lib*.so is extracted to applicationInfo.nativeLibraryDir,
            // which is one of the few places Android 10+ allows us to execute code from.
            useLegacyPackaging = true
            // Prebuilt QEMU binaries must never be re-stripped.
            keepDebugSymbols += "**/*.so"
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.5")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
