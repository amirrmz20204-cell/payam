plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.payam.mesh"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.payam.mesh"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        // Release keystore is supplied through environment variables and never stored in the repo.
        create("release") {
            val storePath = System.getenv("PAYAM_KEYSTORE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("PAYAM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PAYAM_KEY_ALIAS") ?: "payam"
                keyPassword = System.getenv("PAYAM_KEY_PASSWORD")
            }
        }
    }

    // Universal APK (all ABIs) plus one smaller APK per ABI.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val releaseSigning = signingConfigs.findByName("release")
            if (releaseSigning?.storeFile != null) {
                signingConfig = releaseSigning
            }
        }
    }

    compileOptions {
        // libsignal-android uses java.time and other newer APIs on minSdk 24.
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        // The libsignal AAR bundles test JNI libraries and desktop (macOS/Windows) binaries.
        // None of them are used on Android; keeping them would double the APK size.
        jniLibs {
            excludes += setOf(
                "**/libsignal_jni_testing.so",
                "**/*.dylib",
                "**/*.dll"
            )
        }
        resources {
            excludes += setOf(
                "**/libsignal_jni_testing.so",
                "**/*.dylib",
                "**/*.dll",
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/versions/9/previous-compilation-data.bin",
                // BouncyCastle jars ship this file twice (plain and multi-release).
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES"
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.navigation:navigation-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Encrypted local storage: Room on top of SQLCipher.
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")
    implementation("net.zetetic:sqlcipher-android:4.6.1")
    implementation("androidx.sqlite:sqlite-ktx:2.5.0")

    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.datastore:datastore-preferences:1.1.7")

    // Signal protocol (X3DH, Double Ratchet, sender keys, safety numbers).
    implementation("org.signal:libsignal-android:0.86.5")
    // Noise Protocol Framework (XX handshake, X25519 + ChaCha20-Poly1305).
    implementation("org.signal.forks:noise-java:0.1.1")
    // secp256k1 for Nostr event signatures (BIP-340) and NIP-44 key agreement.
    implementation("fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.21.0")
    // Ed25519, Argon2id, HKDF and ChaCha20-Poly1305 primitives.
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
