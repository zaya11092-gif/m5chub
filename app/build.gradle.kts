import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.chaquopy)
}

android {
    namespace = "com.zaya.m5chub"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zaya.m5chub"
        minSdk = 29
        targetSdk = 35
        versionCode = 13
        versionName = "1.3.9"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    chaquopy {
    }

    signingConfigs {
        // fixed debug key committed to the repo — keeps updates installable
        // across local AND CI builds (a fresh CI debug key would be rejected)
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "META-INF/{AL2.0,LGPL2.1}"
        // extract native libs so the CuraEngine executable can be run
        // from nativeLibraryDir (exec from inside the APK is not possible)
        jniLibs {
            useLegacyPackaging = true
        }
    }

    chaquopy {
        defaultConfig {
            // local Windows python when present, otherwise whatever is on PATH (CI)
            val localPy = "C:/Users/user/AppData/Local/Programs/Python/Python312/python.exe"
            buildPython(if (File(localPy).exists()) localPy else "python3")
            version = "3.11"
            pip {
                install("flask==2.3.2")
                install("flask-sock==0.6.0")
                install("simple-websocket==1.0.0")
                install("paho-mqtt==1.6.1")
                install("requests==2.32.4")
                install("click==8.1.3")
                install("platformdirs==3.5.1")
                install("rich==13.3.5")
                install("tqdm==4.67.1")
                install("user-agents==2.2.0")
                install("tinyec==0.4.0")
                install("pyaes==1.6.1")
            }
        }
        sourceSets {
            getByName("main") {
                srcDir("src/main/python/backend")
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.navigation)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.okhttp)
    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.tflite)
    implementation(libs.coil.compose)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}

