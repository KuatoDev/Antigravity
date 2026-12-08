import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

android {
    namespace = "id.vern.antigravity"
    compileSdk = 36
    // Pinned NDK for the Claude core's native launcher + shims
    // (app/src/main/cpp). CI installs exactly this version; bump
    // deliberately together with the workflow step.
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "id.vern.antigravity"
        minSdk = 26
        targetSdk = 28
        versionCode = 4
        versionName = "1.0.4"

        vectorDrawables {
            useSupportLibrary = true
        }

        // arm64 only: every core binary the app runs (agy, Codex,
        // Claude) is aarch64, and the Claude shims bake in the
        // aarch64 syscall convention. Building the native helpers
        // for other ABIs would ship objects that cannot work.
        ndk {
            abiFilters += "arm64-v8a"
        }

        buildConfigField("int", "GATEWAY_PORT", "45161")
        buildConfigField("int", "CORE_PORT", "45158")
        buildConfigField("String", "OAUTH_CLIENT_SECRET", "\"${System.getenv("AGY_OAUTH_CLIENT_SECRET") ?: ""}\"")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Claude core native helpers: launcher ELF + LD_PRELOAD shims
    // (see app/src/main/cpp/CMakeLists.txt). No CMake version pin:
    // AGP resolves its default, and CI installs cmake;3.22.1.
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    androidResources {
        noCompress += listOf("zip", "gz", "tar")
    }

    val localProperties = Properties().apply {
        val propFile = rootProject.file("local.properties")
        if (propFile.exists()) {
            propFile.inputStream().use { load(it) }
        }
    }

    val keystorePath = localProperties.getProperty("signing.storeFile")
        ?: (project.findProperty("storeFile") as String?)
        ?: "KuatoDev.jks"
    val resolvedKeystore = file(keystorePath)

    signingConfigs {
        create("release") {
            if (resolvedKeystore.exists()) {
                storeFile = resolvedKeystore
                storePassword = localProperties.getProperty("signing.storePassword")
                    ?: (project.findProperty("storePassword") as String?)
                    ?: System.getenv("SIGNING_STORE_PASSWORD")
                    ?: ""
                keyAlias = localProperties.getProperty("signing.keyAlias")
                    ?: (project.findProperty("alias") as String?)
                    ?: System.getenv("SIGNING_KEY_ALIAS")
                    ?: ""
                keyPassword = localProperties.getProperty("signing.keyPassword")
                    ?: (project.findProperty("keyPassword") as String?)
                    ?: System.getenv("SIGNING_KEY_PASSWORD")
                    ?: ""
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSigning = signingConfigs.getByName("release")
            if (releaseSigning.storeFile != null && releaseSigning.storeFile!!.exists()) {
                signingConfig = releaseSigning
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
            // Debug builds use the default debug keystore. Never sign them
            // with the release keystore: a debug build would then overwrite
            // the production install (UI-S2).
        }
    }

    // UI-S2 + UI-R3: fail the release build loudly instead of silently
    // producing an unsigned APK (keystore/passwords missing) or an APK whose
    // OAuth login cannot work (empty client secret in CI). The check runs
    // only when a release packaging task is in the task graph, so debug
    // builds and other tasks are unaffected. CI always supplies the
    // keystore, its passwords and the OAuth secret (verified 7 Des 2026:
    // the CI artifact is signed with the KuatoDev keystore), so a normal
    // CI build keeps passing.
    gradle.taskGraph.whenReady {
        if (hasTask(":app:assembleRelease") || hasTask(":app:bundleRelease")) {
            val releaseSigning = signingConfigs.getByName("release")
            val storeFile = releaseSigning.storeFile
            if (storeFile == null || !storeFile.exists()) {
                throw GradleException(
                    "Release signing keystore not found (${storeFile?.absolutePath ?: keystorePath}). " +
                    "Provide it via local.properties (signing.storeFile) or place the keystore in the app module."
                )
            }
            if (releaseSigning.storePassword.isNullOrBlank() ||
                releaseSigning.keyAlias.isNullOrBlank() ||
                releaseSigning.keyPassword.isNullOrBlank()
            ) {
                throw GradleException(
                    "Release signing passwords/alias are missing. Set signing.storePassword, " +
                    "signing.keyAlias and signing.keyPassword in local.properties or via " +
                    "SIGNING_STORE_PASSWORD / SIGNING_KEY_ALIAS / SIGNING_KEY_PASSWORD."
                )
            }
            if (System.getenv("CI") == "true" &&
                System.getenv("AGY_OAUTH_CLIENT_SECRET").isNullOrBlank()
            ) {
                throw GradleException(
                    "AGY_OAUTH_CLIENT_SECRET is empty in CI; OAuth login would fail at runtime with a vague error."
                )
            }
        }
    }

    lint {
        // Lint runs on release builds again (UI-R4). abortOnError stays
        // false: the codebase still has pre-existing lint findings that
        // would fail the build; flip it to true after they are cleaned up.
        abortOnError = false
        checkReleaseBuilds = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.google.material)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.coil.compose)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.kotlinx.serialization.json)

    // SEC-S-3: EncryptedSharedPreferences (Android Keystore) for the Gemini
    // API key in AuthModeStore. Not in the version catalog (gradle/
    // libs.versions.toml is untouched by this change), hence the direct
    // coordinate. 1.1.0 is the latest stable (Jul 2025); 1.0.0 lacks
    // MasterKey (added in 1.1.0-alpha01). The APIs are deprecated in 1.1.0
    // but still functional; it needs minSdk 23, the app targets minSdk 26.
    implementation("androidx.security:security-crypto:1.1.0")
}
