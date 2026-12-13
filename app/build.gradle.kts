plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing comes from the environment (CI secrets or a local shell); the keystore is never committed.
// Without GMH_KEYSTORE_FILE, assembleRelease produces an unsigned APK.
val releaseKeystore: String? = System.getenv("GMH_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }

android {
    namespace = "com.geminid.hunter"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.geminid.hunter"
        // Android 10+: MediaStore RELATIVE_PATH / IS_PENDING and PowerManager thermal status.
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.1"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("GMH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GMH_KEY_ALIAS")
                keyPassword = System.getenv("GMH_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Pre-existing warnings (dependency bumps, style) are recorded in lint-baseline.xml; new errors fail CI.
        baseline = file("lint-baseline.xml")
        abortOnError = true
        checkDependencies = false
        // Version-update checks depend on the network and say nothing about this app's correctness.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.exifinterface)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
