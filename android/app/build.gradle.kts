plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "net.jwalter.lotsofmedia"
    compileSdk = 35

    defaultConfig {
        applicationId = "net.jwalter.lotsofmedia"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.2"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release keystore, read from ~/.gradle/gradle.properties so no key or password is in
    // this repository:
    //   lotsofmedia.releaseStoreFile=/path/to/lotsofmedia-release.jks
    //   lotsofmedia.releaseStorePassword=...
    //   lotsofmedia.releaseKeyAlias=lotsofmedia
    //   lotsofmedia.releaseKeyPassword=...
    // Without them a release build is unsigned rather than failing.
    val releaseStore = providers.gradleProperty("lotsofmedia.releaseStoreFile").orNull
        ?.let(::File)?.takeIf(File::exists)

    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = providers.gradleProperty("lotsofmedia.releaseStorePassword").orNull
                keyAlias = providers.gradleProperty("lotsofmedia.releaseKeyAlias").getOrElse("lotsofmedia")
                keyPassword = providers.gradleProperty("lotsofmedia.releaseKeyPassword").orNull
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    implementation(libs.core.ktx)
    implementation(libs.datastore.preferences)
    implementation(libs.coil.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.security.crypto)
    implementation(libs.browser)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.ui)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource.okhttp)

    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    debugImplementation(libs.kotlinx.coroutines.guava)
    testImplementation(libs.kotlinx.coroutines.test)
}
