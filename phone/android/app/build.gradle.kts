plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.autocall.phone"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.autocall.phone"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    // Release signing comes only from the environment (the CI secrets ANDROID_KEYSTORE_B64 and
    // ANDROID_KEYSTORE_PASS, decoded by the workflow). No key or password is ever in this file.
    // Without them, the release build is signed with the debug key so it still installs.
    val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH").orEmpty()
    val keystorePass = System.getenv("ANDROID_KEYSTORE_PASS").orEmpty()
    signingConfigs {
        if (keystorePath.isNotBlank() && keystorePass.isNotBlank() && file(keystorePath).exists()) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePass
                keyAlias = System.getenv("ANDROID_KEY_ALIAS").orEmpty().ifBlank { "autocall" }
                keyPassword = System.getenv("ANDROID_KEY_PASS").orEmpty().ifBlank { keystorePass }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
    testOptions {
        // Lets plain unit tests run code that logs through android.util.Log.
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            // The scripted-caller tests talk to Claude for real; they only run when a key is passed in.
            it.environment("AUTOCALL_ANTHROPIC_KEY", System.getenv("AUTOCALL_ANTHROPIC_KEY") ?: "")
            it.environment("AUTOCALL_SCENARIO_OUT", System.getenv("AUTOCALL_SCENARIO_OUT") ?: "")
            it.environment("AUTOCALL_SCENARIOS", System.getenv("AUTOCALL_SCENARIOS") ?: "")
            it.environment("AUTOCALL_VOICE_SAMPLES", System.getenv("AUTOCALL_VOICE_SAMPLES") ?: "")
        }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Claude (official Anthropic Java SDK; Kotlin uses the same artifact)
    implementation("com.anthropic:anthropic-java:3.3.0")
    // Android's own Material 3 components for the screens
    implementation("com.google.android.material:material:1.12.0")
    // HTTP for the speech service and the POS webhook
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
    testImplementation("junit:junit:4.13.2")
    // A real org.json for unit tests (the Android one is only a stub off the phone).
    testImplementation("org.json:json:20240303")
}
