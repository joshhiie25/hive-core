plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hive.core" // provisional until the final applicationId is chosen
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.hive.core"
        minSdk = 26 // AAudio
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }
    buildTypes {
        // where Hive looks for index.json + index.json.sig; debug uses `adb reverse tcp:8765 tcp:8765`
        // ROOT_KEY is the only public key Hive trusts (see Trust.kt): the dev key for debug, the production key for release
        debug {
            buildConfigField("String", "CELL_SERVER", "\"http://127.0.0.1:8765/\"")
            buildConfigField("String", "ROOT_KEY", "\"ZegQ3WrwotW6VEP/Mxug6RifnWRQaEjKC8654WZojRk=\"")
        }
        // the release tree is published to GitHub Pages by hive-cells' CI
        release {
            buildConfigField("String", "CELL_SERVER", "\"https://joshhiie25.github.io/hive-cells/\"")
            buildConfigField("String", "ROOT_KEY", "\"qGVDZMtglEXVRDRVPVZmxN4pQ3JIpbOBEf8W8iSnKMg=\"")
        }
    }
    sourceSets {
        // the contract lives in ../abi (it used to be the hive-abi repository)
        getByName("main") { aidl.srcDir("../abi/aidl") }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.79") // Ed25519 verification, see Trust.kt
    testImplementation("junit:junit:4.13.2")
}
