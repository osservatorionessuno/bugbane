
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.junit5)
}

android {
    namespace = "org.osservatorionessuno.bugbane"
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "org.osservatorionessuno.bugbane"
        minSdk = 30
        targetSdk = 36
        versionCode = 10
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "CRASH_REPORT_EMAIL", "\"bugbane@osservatorionessuno.org\"")
    }

    flavorDimensions += "version"
    productFlavors {
        create("beta") {
            dimension = "version"
            applicationIdSuffix = ".beta"
        }
        create("production") {
            dimension = "version"
        }
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "CRASH_REPORTING_ENABLED", "false")
        }
        // Release stays unsigned: F-Droid builds it as-is, and releases are
        // signed out-of-band with apksigner-pkcs11.sh.
        release {
            buildConfigField("boolean", "CRASH_REPORTING_ENABLED", "true")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    dependenciesInfo {
        // Google's dependency-info block is an opaque blob in the signing block;
        // drop it so signature transplants verify cleanly.
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // Translations lag behind source strings; don't fail the build on them
        warning += "MissingTranslation"
        // Compose 1.13 flags context.getString inside composables; the existing call sites stay a warning.
        warning += "LocalContextGetResourceValueCall"
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }

    packaging {
        jniLibs {
            // The app never invokes PathIterator (only standard Material/Compose components, which
            // render via the platform canvas), so the .so is useless.
            excludes += "**/libandroidx.graphics.path.so"
        }
        resources {
            // BouncyCastle ships large data files as java resources for the Picnic post-quantum
            // signature scheme and other stuff
            excludes += setOf(
                "org/bouncycastle/pqc/**",
                "org/bouncycastle/x509/CertPathReviewerMessages*.properties",
                "org/bouncycastle/pkix/CertPathReviewerMessages*.properties",
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Offline IOC snapshot bundled into the APK (issue #47).
//
// Committed under src/main/assets/bundled-indicators/ (raw indicators.json + update.json). The
// build packages it as a plain asset, keeping builds reproducible and F-Droid-buildable.
// BundledIndicators.seedIfStale adopts it at runtime as a cold-start seed.
//
// The "Refresh bundled indicators" workflow updates it from a bugbane-updater release and opens
// a PR; it is never fetched during a build.
// checkBundledIndicators fails the build if it is missing (-Pbugbane.allowMissingIndicators skips).
// ---------------------------------------------------------------------------------------------

val bundledIndicatorsAssets = layout.projectDirectory.dir("src/main/assets/bundled-indicators")
val allowMissingIndicators = (findProperty("bugbane.allowMissingIndicators") as String?).toBoolean()

// Fail the build if the committed snapshot is missing.
val checkBundledIndicators by tasks.registering {
    description = "Verify the committed bundled IOC snapshot is present (#47)"
    group = "bugbane"
    val meta = bundledIndicatorsAssets.file("update.json").asFile
    val bundle = bundledIndicatorsAssets.file("indicators.json").asFile
    val allowMissing = allowMissingIndicators
    doLast {
        if (allowMissing) return@doLast
        if (!meta.exists() || !bundle.exists() || bundle.length() == 0L) {
            throw GradleException(
                "Committed bundled indicators missing under src/main/assets/bundled-indicators/. " +
                    "Run the 'Refresh bundled indicators' workflow and merge its PR, or pass " +
                    "-Pbugbane.allowMissingIndicators=true to build without them.",
            )
        }
    }
}
tasks.named("preBuild") { dependsOn(checkBundledIndicators) }

// The ACRA modules leak the auto-service annotation processor onto the
// runtime classpath; their service files are pre-generated, so drop it.
configurations.all {
    exclude(group = "com.google.auto.service", module = "auto-service")
}

// The compiled ART profile flips startup flags between identical builds, so
// assets/dexopt/baseline.prof is not reproducible; drop it (F-Droid's documented workaround).
tasks.configureEach {
    if (name.contains("ArtProfile")) {
        enabled = false
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.foundation)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.google.accompanist.permissions)

    // external libMVT
    implementation(libs.libmvt)
    // Streaming JSON for validating imported indicator files (libmvt already ships it at runtime)
    implementation(libs.gson)

    // OHTTP update transport (Oblivious HTTP, RFC 9458 + 9292 + 9180)
    implementation(libs.libohttp)
    implementation(libs.libbhttp)
    implementation(libs.libohttp.hpke.bc)

    // libadb-android (BouncyCastle fork, with the USB transport)
    implementation(libs.libadb.android)
    // QR codes shown to the device being scanned (hotspot + ADB pairing)
    implementation(libs.zxing.core)
    // X.509 certificate generation for ADB pairing (BouncyCastle)
    implementation(libs.bouncycastle.pkix)
    // libadb pulls bctls; every BouncyCastle jar stays on one version.
    implementation(libs.bouncycastle.tls)

    // Streaming encrypted+compressed acquisition archive (age + ZIP) engine.
    implementation(project(":crypto"))
    lintChecks(project(":lint-rules"))

    // Crash reporting (ACRA: mail sender + status-bar notification)
    implementation(libs.acra.core)
    implementation(libs.acra.mail)
    implementation(libs.acra.notification)

    // --- Unit test (JUnit 5) ---
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)

    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)

    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped", "standardOut", "standardError")
        showStandardStreams = true
    }
}
