import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Google Maps Platform key: đọc từ local.properties (GOOGLE_MAPS_API_KEY) hoặc biến môi trường
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val googleMapsApiKey: String = localProps.getProperty("GOOGLE_MAPS_API_KEY")
    ?: System.getenv("GOOGLE_MAPS_API_KEY")
    ?: ""

android {
    namespace = "com.osm.miband9"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.osm.miband9"
        minSdk = 26
        targetSdk = 34
        versionCode = 27
        versionName = "2.0.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "GOOGLE_MAPS_API_KEY", "\"$googleMapsApiKey\"")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../../signing/shared-signing.p12")
            storePassword = "osmmiband9"
            keyAlias = "osmmiband9"
            keyPassword = "osmmiband9"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/rpkAssets"))
}

// Đóng gói sẵn file .rpk mới nhất của vela-quickapp vào APK (assets/osm_map.rpk)
val copyRpkAsset by tasks.registering(Copy::class) {
    from("../../vela-quickapp/dist") {
        include("com.osm.miband9.release.*.rpk")
        rename { "osm_map.rpk" }
    }
    into(layout.buildDirectory.dir("generated/rpkAssets"))
}
tasks.named("preBuild") { dependsOn(copyRpkAsset) }

dependencies {
    // Xiaomi Wearable Interconnect SDK (.aar / .jar placed in app/libs/)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
