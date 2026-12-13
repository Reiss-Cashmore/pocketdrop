plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Beta builds (`-Pbeta`, from the beta branch in CI) install beside the normal app: their own
// package, name and data, so testing them can't disturb the app you rely on.
val beta = providers.gradleProperty("beta").isPresent

android {
    namespace = "dev.dropspike"
    compileSdk = 37
    // Unit tests (app/src/test) run against the release build CI ships.
    testBuildType = "release"

    defaultConfig {
        applicationId = "dev.dropspike"
        minSdk = 29
        targetSdk = 37
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = if (beta) "0.2.${versionCode}-beta" else "0.1.${versionCode}"
        if (beta) applicationIdSuffix = ".beta"
        manifestPlaceholders["appLabel"] = if (beta) "PocketDrop Beta" else "PocketDrop"
        buildConfigField("boolean", "BETA", beta.toString())
    }

    signingConfigs {
        // A fixed, throwaway key committed to the repo so every build (local or CI)
        // is signed identically and installs as an update over the previous one.
        create("spike") {
            storeFile = rootProject.file("keystore/spike.jks")
            storePassword = "dropspike"
            keyAlias = "spike"
            keyPassword = "dropspike"
        }
        // Your private key, when the build provides one (CI decodes the SIGNING_KEYSTORE_B64
        // secret to a file; see README "Signing"). Falls back to the throwaway key otherwise.
        val privateStore = System.getenv("SIGNING_STORE_FILE")?.let { file(it) }?.takeIf { it.exists() }
        if (privateStore != null) {
            create("private") {
                storeFile = privateStore
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: System.getenv("SIGNING_STORE_PASSWORD")
            }
        }
    }
    val releaseSigning = signingConfigs.findByName("private") ?: signingConfigs.getByName("spike")

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("spike")
        }
        release {
            isMinifyEnabled = false
            signingConfig = releaseSigning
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
    lint {
        // Sideloaded spike: don't let Play-Store policy checks (e.g. ExpiredTargetSdkVersion) fail CI.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

// Lets CI write app/gradle.lockfile (the full resolved tree) for the vulnerability scan.
dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.navigation.suite)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// AGP 9.4's bundled lint depends on libraries with published advisories (found by the OSV scan
// in CI). They never reach the APK and lint only runs on demand, but lift them to patched
// versions so the build tooling isn't vulnerable either. Drop once AGP ships newer ones.
dependencies {
    constraints {
        listOf(
            libs.bouncycastle.bcprov,
            libs.bouncycastle.bcpkix,
            libs.bouncycastle.bcutil,
            libs.apache.httpclient,
            libs.commons.lang3,
            libs.guava,
        ).forEach { add("androidLintTool", it) }
    }
}
