plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "gg.neighbor.musedive"
    compileSdk = 36

    defaultConfig {
        applicationId = "gg.neighbor.musedive"
        // 26: notification channels, startForegroundService and continued gestures (DESIGN.md "SDK levels").
        minSdk = 26
        targetSdk = 36
        versionCode = providers.environmentVariable("MUSEDIVE_VERSION_CODE").orNull
            ?.toIntOrNull()?.coerceAtLeast(108) ?: 108
        versionName = providers.environmentVariable("MUSEDIVE_VERSION_NAME").orNull
            ?.takeIf { it.isNotBlank() } ?: "0.3.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val ksPath = providers.environmentVariable("MUSEDIVE_KEYSTORE_FILE").orNull?.takeIf { it.isNotBlank() }
        if (ksPath != null) {
            getByName("debug") {
                storeFile = file(ksPath)
                storeType = "PKCS12"
                storePassword = providers.environmentVariable("MUSEDIVE_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("MUSEDIVE_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("MUSEDIVE_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            pickFirsts += setOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
        }
    }

    testOptions {
        // Robolectric screenshot tests need the merged resources.
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation(libs.bouncycastle.prov)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.conscrypt.android)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

configurations.configureEach {
    // Robolectric runs on the host JVM and loads Conscrypt during sandbox init;
    // conscrypt-android only bundles Android .so binaries and throws UnsatisfiedLinkError on Linux/macOS/Windows.
    if (name.endsWith("UnitTestRuntimeClasspath") || name == "testRuntimeClasspath") {
        exclude(group = "org.conscrypt", module = "conscrypt-android")
    }
}

