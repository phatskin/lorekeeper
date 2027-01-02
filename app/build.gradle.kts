val feedbackApiBaseUrl = providers.gradleProperty("feedbackApiBaseUrl").orNull.orEmpty()
val publicDistributionApplicationId = "com.phatskin.lorekeeper"
val configuredDistributionApplicationId = providers.gradleProperty("distributionApplicationId").orNull
val isPublicDistributionBuild = configuredDistributionApplicationId == publicDistributionApplicationId

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.play.publisher)
    id("kotlin-parcelize")
    id("kotlin-kapt") // Still needed for data binding
    id("com.google.android.gms.oss-licenses-plugin")
}

android {
    namespace = "local.oss.chronicle"
    compileSdk = 36

    lint {
        abortOnError = false
        baseline = file("lint-baseline.xml")
        checkReleaseBuilds = true
        checkAllWarnings = true
    }

    defaultConfig {
        // Keep the development namespace stable unless a distributable build explicitly
        // opts into the approved public identity.
        applicationId = configuredDistributionApplicationId ?: "local.oss.chronicle"
        minSdk = 30
        targetSdk = 36
        versionCode = 68
        versionName = "0.1.1"

        // Public endpoint only; no shared secret or credential is ever embedded in the APK.
        buildConfigField("String", "FEEDBACK_API_BASE_URL", "\"${feedbackApiBaseUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")

        // User-facing diagnostics are enabled per build type. Beta keeps the audio-stutter
        // marker/export tools without enabling debug logging or making the APK debuggable.
        buildConfigField("boolean", "DIAGNOSTICS_ENABLED", "false")

        testInstrumentationRunner = "local.oss.chronicle.application.ChronicleTestRunner"
    }

    signingConfigs {
        create("release") {
            // Owner-side local builds use environment variables supplied by the signing
            // script. GitHub never receives the key, and passwords are never read from files.
            val keystorePath = System.getenv("KEYSTORE_FILE")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = System.getenv("KEYSTORE_TYPE")?.takeIf { it.isNotBlank() } ?: "PKCS12"
            }
            // The task-graph guard below rejects release-like builds when any value is missing.
        }
    }

    buildTypes {
        debug {
            // Keep the debug build installable alongside the Play Store application.
            applicationIdSuffix = ".dev"
            buildConfigField("boolean", "DIAGNOSTICS_ENABLED", "true")
        }

        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )

            // Use release signing config if available
            val releaseSigningConfig = signingConfigs.findByName("release")
            if (releaseSigningConfig?.storeFile != null) {
                signingConfig = releaseSigningConfig
            }
            buildConfigField("boolean", "DIAGNOSTICS_ENABLED", "false")
        }

        // Public beta distribution. It uses the permanent public package when explicitly
        // configured; the legacy suffix remains only for non-distribution configuration.
        create("beta") {
            initWith(getByName("release"))
            // Public beta and future stable releases share one permanent package identity.
            // The suffix is retained only for legacy, non-distribution configuration.
            applicationIdSuffix = if (isPublicDistributionBuild) "" else ".beta"
            versionNameSuffix = ""
            isDebuggable = false
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "DIAGNOSTICS_ENABLED", "true")

            val releaseSigningConfig = signingConfigs.findByName("release")
            if (releaseSigningConfig?.storeFile != null) {
                signingConfig = releaseSigningConfig
            }
        }

        // Isolated instrumentation target. This package has its own application data and
        // must never be used as a substitute for the normal .dev or .beta installation.
        create("instrumentation") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".instrumentation"
            versionNameSuffix = "-instrumentation"
            isDebuggable = true
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"

        freeCompilerArgs +=
            listOf(
                "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
                // Enable Kotlin 2.0+ support for KAPT
                "-Xallow-unstable-dependencies",
            )
    }
    buildFeatures {
        dataBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    packaging {
        resources {
            excludes +=
                setOf(
                    "META-INF/LICENSE.md",
                    "META-INF/LICENSE-notice.md",
                )
        }
    }

    sourceSets {
        // Share test utilities between unit tests and instrumented tests
        getByName("test") {
            java.srcDir("src/testShared/java")
        }
        getByName("androidTest") {
            java.srcDir("src/testShared/java")
        }
    }

    // A beta build must never silently fall back to the Android debug certificate. The local
    // build script validates this before invoking Gradle; this task-graph guard also protects
    // direct beta assemble/bundle/package invocations.
    gradle.taskGraph.whenReady {
        val connectedInstrumentationTasks = allTasks.filter { task ->
            task.name.startsWith("connected") && task.name.endsWith("AndroidTest")
        }
        if (connectedInstrumentationTasks.isNotEmpty()) {
            val isolatedTask = connectedInstrumentationTasks.all { it.name == "connectedInstrumentationAndroidTest" }
            val explicitlyAllowed = providers.gradleProperty("allowIsolatedInstrumentation").orNull == "true"
            val emulatorTarget = providers.gradleProperty("lorekeeperInstrumentationTarget").orNull == "emulator"
            if (!isolatedTask || !explicitlyAllowed || !emulatorTarget) {
                throw GradleException(
                    "Connected instrumentation is fail-closed. " +
                        "Never run connectedDebugAndroidTest, connectedBetaAndroidTest, or any normal " +
                        "connected Android test against a personal device. Use an emulator and invoke " +
                        "scripts/run-isolated-instrumentation.sh instead.",
                )
            }
        }

        val betaRequested = allTasks.any { task ->
            task.name.contains("Beta", ignoreCase = true) &&
                task.name in setOf("assembleBeta", "bundleBeta", "packageBeta")
        }
        val releaseRequested = allTasks.any { task ->
            task.name in setOf("assembleRelease", "bundleRelease", "packageRelease", "publishBundle")
        }
        if ((betaRequested || releaseRequested) && !isPublicDistributionBuild) {
            throw GradleException(
                "Distributable builds require -PdistributionApplicationId=$publicDistributionApplicationId.",
            )
        }
        if (betaRequested || releaseRequested) {
            val signingConfig = signingConfigs.getByName("release")
            val missingSigningProperties = buildList {
                if (signingConfig.storeFile == null) add("KEYSTORE_FILE")
                if (signingConfig.storePassword.isNullOrBlank()) add("KEYSTORE_PASSWORD")
                if (signingConfig.keyAlias.isNullOrBlank()) add("KEY_ALIAS")
                if (signingConfig.keyPassword.isNullOrBlank()) add("KEY_PASSWORD")
                if (signingConfig.storeType.isNullOrBlank()) add("KEYSTORE_TYPE")
            }
            if (missingSigningProperties.isNotEmpty()) {
                throw GradleException(
                    "Distributable signing configuration is incomplete. Missing: " +
                        missingSigningProperties.joinToString(", "),
                )
            }
        }
        if ((betaRequested || releaseRequested) && feedbackApiBaseUrl.isBlank()) {
            throw GradleException(
                "A public HTTPS feedbackApiBaseUrl is required for distributable builds. " +
                    "Pass -PfeedbackApiBaseUrl=<approved endpoint>.",
            )
        }
        if ((betaRequested || releaseRequested) && !feedbackApiBaseUrl.startsWith("https://", ignoreCase = true)) {
            throw GradleException("feedbackApiBaseUrl must use HTTPS for distributable builds.")
        }
    }
}

afterEvaluate {
    tasks.matching { it.name.endsWith("OssLicensesCleanUp") }.configureEach {
        val dependencyTaskName = name.replace("LicensesCleanUp", "DependencyTask")
        tasks.findByName(dependencyTaskName)?.let { dependencyTask ->
            dependsOn(dependencyTask)
        }
    }
}

// Play Publisher configuration
play {
    // Service account from environment variable (CI) or file (local)
    val credentialsFile = file("play-store-credentials.json")
    if (System.getenv("PLAY_STORE_SERVICE_ACCOUNT_JSON") != null) {
        serviceAccountCredentials.set(
            file(System.getenv("PLAY_CREDENTIALS_FILE") ?: "play-credentials.json"),
        )
    } else if (credentialsFile.exists()) {
        serviceAccountCredentials.set(credentialsFile)
    }

    track.set("internal") // Default track
    defaultToAppBundles.set(true) // Use AAB by default

    // For apps not yet published to production, releases must be drafts
    // Change to COMPLETED once the app is live on Play Store
    releaseStatus.set(com.github.triplet.gradle.androidpublisher.ReleaseStatus.DRAFT)
}

// KSP configuration for Room
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.expandProjection", "true")
}

// KAPT still needed for data binding (doesn't fully support KSP yet)
kapt {
    correctErrorTypes = true
}

dependencies {

    implementation(libs.material)
    implementation(libs.glide)
    implementation(libs.timber)
    implementation(libs.fetch)
    implementation(libs.work)
    implementation(libs.result)
    implementation(libs.swiperefresh)
    implementation(libs.seismic)
    implementation(libs.security.crypto)
    implementation(libs.billing.ktx)
    implementation(libs.browserx)
    implementation(libs.oss)
    implementation(libs.appcompat)
    implementation(libs.annotation)
    implementation(libs.coroutines)
    implementation(libs.lifecycle.livedata.ktx)
    implementation(libs.lifecycle.viewmodel.ktx)
    compileOnly(libs.facebook.infer.annotation)

    implementation(libs.retrofit)
    implementation(libs.retrofit.converter)

    implementation(libs.okhttp3)
    implementation(libs.okhttp3.logging)

    implementation(libs.moshi)
    // Removed moshi-codegen KAPT processor - deprecated for Kotlin 2.x
    // Moshi will use reflection-based adapters instead

    implementation(libs.fresco)
    implementation(libs.fresco.imagepipeline)

    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.room.ktx)

    implementation(libs.dagger)
    ksp(libs.dagger.compiler)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.session)
    implementation(libs.media3.datasource)
    implementation(libs.media3.cast)

    /*
     * Local Tests
     */
    testImplementation(libs.dagger)
    kspTest(libs.dagger.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.hamcrest)
    testImplementation(libs.truth)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.androidx.arch.core.testing)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.robolectric)
    testImplementation(libs.room.testing)

    /*
     * Instrumented Tests
     */
    androidTestImplementation(libs.dagger)
    kspAndroidTest(libs.dagger.compiler)

    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.mockk.android)
    androidTestImplementation(libs.coroutines.test)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.espresso.contrib)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.screengrab)
}

// tasks.matching { it.name.contains("DebugAndroidTest") && !it.name.contains("Lint") }.configureEach {
//     enabled = false
// }
