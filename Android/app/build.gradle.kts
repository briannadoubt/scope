plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val standardMailbox = "https://scope-hub.fly.dev/mailbox"

android {
    namespace = "com.briannadoubt.scope"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.briannadoubt.scope"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.11.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Another mailbox to try things with, such as -PscopeMailbox=http://localhost:4330.
            val mailbox = providers.gradleProperty("scopeMailbox").getOrElse(standardMailbox)
            buildConfigField("String", "MAILBOX", "\"$mailbox\"")
        }
        release {
            buildConfigField("String", "MAILBOX", "\"$standardMailbox\"")
            // Unsigned on purpose: no signing key lives in this repository.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions.unitTests.isReturnDefaultValues = true
    sourceSets.getByName("androidTest").assets.srcDir(rootDir.resolve("../test/locked-sync"))
    // The examples shared with the command line and the iOS app.
    testOptions.unitTests.all { it.inputs.files(rootDir.resolve("../test/convergence"), rootDir.resolve("../test/locked-sync")) }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.compose)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.navigation.suite)
    implementation(libs.compose.icons)
    implementation(libs.adaptive)
    implementation(libs.adaptive.layout)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.markdown)
    implementation(libs.okhttp)
    implementation(libs.camera.compose)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.camera2)
    implementation(libs.zxing)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
