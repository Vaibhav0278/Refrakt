plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val ndk = "27.2.12479018"
val abis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
val rustLibs = layout.buildDirectory.dir("rustJniLibs")

android {
    namespace = "dev.facet.files"
    compileSdk = 35
    ndkVersion = ndk

    defaultConfig {
        applicationId = "dev.facet.files"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += abis }
    }
    // CI keeps this key in its cache so that each new APK can update the last one.
    val sharedKey = file("debug.keystore")
    if (sharedKey.exists()) {
        signingConfigs.getByName("debug") { storeFile = sharedKey }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    sourceSets["main"].jniLibs.srcDir(rustLibs.get().asFile)
}

// Needs `cargo install cargo-ndk` and the matching rustup targets (see README).
val cargoBuild by tasks.registering(Exec::class) {
    workingDir = rootProject.file("rust")
    val output = rustLibs.get().asFile
    environment("ANDROID_NDK_HOME", android.sdkDirectory.resolve("ndk/$ndk").absolutePath)
    commandLine(
        listOf("cargo", "ndk", "--platform", "26", "-o", output.absolutePath) +
            abis.flatMap { listOf("-t", it) } +
            listOf("build", "--release", "--locked"),
    )
}
tasks.named("preBuild") { dependsOn(cargoBuild) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    // The terminal's screen and pseudo-terminal, from Termux (Apache 2.0).
    implementation("com.github.termux.termux-app:terminal-view:v0.118.3")
    // Reads the text and outline of PDFs; Android's own PdfRenderer only draws them.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
