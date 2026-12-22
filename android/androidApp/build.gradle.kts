import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.google.services)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
}

/**
 * One value, used twice and identically: it fills the `${webHost}` placeholder in the
 * `autoVerify` intent-filters (which decide what URLs this app may claim) and it is compiled
 * into `BuildConfig.WEB_HOST` (which is what `DeepLinks` checks an incoming https URL against).
 */
val webHost: String = providers.gradleProperty("skein.webHost").getOrElse("skein.example")

val apiBaseUrl: String = providers.gradleProperty("skein.apiBaseUrl").getOrElse("http://10.0.2.2:8000")
val wsScheme: String = providers.gradleProperty("skein.wsScheme").getOrElse("ws")
val wsHost: String = providers.gradleProperty("skein.wsHost").getOrElse("10.0.2.2")
val wsPort: String = providers.gradleProperty("skein.wsPort").getOrElse("8080")
val appKey: String = providers.gradleProperty("skein.appKey").getOrElse("skein-local-key")

/*
 * The version, as a build input rather than a literal.
 *
 * It was `versionCode = 1` and `versionName = "1.0"`, hardcoded, and read by nothing. That is
 * survivable while there is one build; it stops being survivable the moment the app can be
 * updated, because both update paths decide entirely on versionCode. Play orders its releases
 * by it and refuses an upload that does not increase it, and the server-driven floor compares
 * against it. Two builds sharing a number are two builds neither mechanism can tell apart.
 */
val versionCodeValue: Int = providers.gradleProperty("skein.versionCode").getOrElse("1").toInt()
val versionNameValue: String = providers.gradleProperty("skein.versionName").getOrElse("1.0")

/*
 * Does THIS machine hold the upload key? The signing config below reads the same file, and it
 * is the only honest test of whether a build is a real release artefact or a rehearsal of one.
 * CI and a fresh clone hold no key, so both stay on the rehearsal side of it.
 */
val hasUploadKey: Boolean = rootProject.file("keystore.properties").exists()

android {
    namespace = "chat.skein.android"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()

    defaultConfig {
        // Both consumers of the host above. The manifest one is a string substitution AGP
        // performs at merge time; the BuildConfig one is what the resolver compares against.
        manifestPlaceholders["webHost"] = webHost
        buildConfigField("String", "WEB_HOST", "\"$webHost\"")

        // The endpoint, from the properties above. See their docblock for why these stopped
        // being `const val`s in `BuildConfigDefaults`.
        buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
        buildConfigField("String", "WS_SCHEME", "\"$wsScheme\"")
        buildConfigField("String", "WS_HOST", "\"$wsHost\"")
        buildConfigField("int", "WS_PORT", wsPort)
        buildConfigField("String", "APP_KEY", "\"$appKey\"")

        applicationId = "chat.skein.app"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = libs.versions.androidTargetSdk.get().toInt()
        versionCode = versionCodeValue
        versionName = versionNameValue
    }

    // `buildConfig` is on for `WEB_HOST` and for the five endpoint fields above. See their
    // docblocks for why the App Link host cannot come from the server at runtime, and why the
    // endpoint cannot be a compiled-in constant.
    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Robolectric reads the merged manifest (the media FileProvider) only with this on.
    testOptions.unitTests.isIncludeAndroidResources = true

    val keystoreProperties = rootProject.file("keystore.properties")

    signingConfigs {
        if (hasUploadKey) {
            create("upload") {
                val props = Properties()
                keystoreProperties.inputStream().use { props.load(it) }
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // The upload key when this machine holds it, and otherwise NOTHING — an unsigned
            // release is a loud failure at install time, which is the right outcome. Silently
            // falling back to the debug key is how a debug-signed build reaches a store
            // listing.
            signingConfig = signingConfigs.findByName("upload")
        }
        create("benchmark") {
            initWith(getByName("release"))
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            // <profileable android:shell="true"/> lives in src/benchmark/AndroidManifest.xml —
            // it is what lets Macrobenchmark's Perfetto tracing and `adb shell` inspect this
            // non-debuggable APK at all.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets["main"].java.srcDir("src/main/kotlin")
    sourceSets["test"].java.srcDir("src/test/kotlin")

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/previous-compilation-data.bin")
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // :shared re-exports the Compose Multiplatform runtime/foundation/material3/ui and
    // navigation as `api`, so this module needs no Compose coordinates of its own.
    implementation(project(":shared"))
    // Consumes the generated profile so release builds ship it.
    baselineProfile(project(":baselineprofile"))

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    // QR pairing. Here and not in :shared because GMS is an :androidApp-only platform — the
    // scanner runs out of process in Play Services, which is what keeps `CAMERA` out of the
    // manifest entirely.
    implementation(libs.play.services.code.scanner)
    implementation(libs.zxing.core)
    // The emoji picker: `AndroidEmojiPickerUi` wraps its `EmojiPickerView`.
    implementation(libs.androidx.emoji2.emojipicker)
    implementation(libs.stream.webrtc.android)
    implementation(libs.androidx.work)
    implementation(libs.androidx.splashscreen)
    implementation(libs.androidx.activity.compose)
    // Chat lock: the device's own credential prompt, nothing else.
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // Play In-App Updates, for the half of the installs Play performed. The other
    // half is served by the server-driven floor in :shared, which both channels share — see
    // PlayUpdates.kt for why one mechanism could never cover both.
    implementation(libs.play.app.update)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqldelight.runtime)
    implementation(libs.sqldelight.driver.android)
    implementation(libs.sqlite.android.bundled)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.coil.gif)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)

    constraints {
        // Nothing here uses fragments. GMS play-services-basement transitively pins
        // androidx.fragment:1.1.0, and androidx.activity's lint rule
        // (InvalidFragmentVersionForActivityResult) fails lintDebug whenever a
        // registerForActivityResult call site coexists with fragment < 1.3.0 on the classpath —
        // ActivityMediaPickers has three such sites. A constraint (not a dependency) lifts the
        // transitive to a version the rule accepts without declaring a library this app never
        // calls.
        implementation("androidx.fragment:fragment:1.8.9") {
            because("GMS pins 1.1.0 transitively; activity lint requires >= 1.3.0 at registerForActivityResult call sites")
        }
    }
}

spotless {
    // `target("src//*.kt")` + `targetExclude("/build/")` still raced under `--rerun-tasks
    // -Dorg.gradle.parallel=true`: Gradle's walker only PRUNES a subtree when an include
    // pattern's leading segment is a literal (non-wildcard) name, and the `` at the START of
    // `/build/` has none, so satisfying that exclude means walking into build/ on every run —
    // exactly where a concurrent mergeDebugResources/resourceGenerator task is creating and
    // deleting directories, producing "Could not read path" TOCTOU failures. Rooting each
    // FileTree AT its source directory (rather than the project directory) means the walk never
    // reaches build/ at all, so no exclude pattern is needed to keep it out.
    kotlin {
        target(fileTree("src") { include("**/*.kt") })
        ktlint(libs.versions.ktlint.get())
    }
    kotlinGradle {
        // Only one .gradle.kts file lives in this module (verified: no nested build scripts),
        // so it is named directly rather than globbed — the same race applies to any pattern
        // without a literal prefix, and a bare ".gradle.kts" is Ant-style shorthand for
        // "/*.gradle.kts".
        target(file("build.gradle.kts"))
        ktlint(libs.versions.ktlint.get())
    }
}

detekt {
    parallel = true
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = file("detekt-baseline.xml")
    source.setFrom("src/main/kotlin")
}

/*
 * Making the endpoint configurable does not by itself stop anybody shipping the unconfigured
 * one: a release build with no `-Pskein.apiBaseUrl` is a perfectly valid artefact aimed at
 * `http://10.0.2.2:8000` — a loopback address on the build machine — over cleartext a release
 * build has no permit for. That is the exact silent failure the endpoint change exists to kill,
 * and without something here it survives it.
 *
 * `bundleRelease` produces the Play Store artefact. Nobody runs it to see whether the code
 * compiles; running it means intending to ship, so an unconfigured endpoint there is an error.
 */
run {
    val guardEnabled = hasUploadKey
    val guardApiBaseUrl = apiBaseUrl
    val guardWsHost = wsHost
    val guardVersionCode = versionCodeValue

    /*
     * ASCII only in these two messages, deliberately. They are the one part of this file a
     * developer reads in a terminal rather than an editor, and the Windows console's default
     * code page renders an em dash and a horizontal ellipsis as replacement characters — an
     * error message about a misconfiguration should not itself look misconfigured.
     */
    fun complaints(): List<String> = buildList {
        if (guardApiBaseUrl.startsWith("http://")) {
            add(
                "the API endpoint is cleartext ($guardApiBaseUrl) and a release build carries no " +
                    "cleartext permit (that lives in src/debug), so it could not reach its server " +
                    "at all. Pass -Pskein.apiBaseUrl=https://<your host>",
            )
        }
        if (guardWsHost == "10.0.2.2") {
            add(
                "the socket host is 10.0.2.2, the emulator alias, which is a loopback address on " +
                    "whichever machine compiled this. Pass -Pskein.wsHost=<your host> and the " +
                    "matching -Pskein.wsScheme, -Pskein.wsPort and -Pskein.appKey",
            )
        }
        if (guardVersionCode <= 1) {
            add(
                "the versionCode is still the default ($guardVersionCode). Play refuses an " +
                    "upload that does not increase it, and both update paths compare against " +
                    "it, so a release carrying the default can never be superseded. Pass " +
                    "-Pskein.versionCode=<n> and the matching -Pskein.versionName",
            )
        }
    }

    tasks.matching { it.name == "bundleRelease" }.configureEach {
        doFirst {
            if (guardEnabled) {
                val found = complaints()
                check(found.isEmpty()) {
                    "This AAB is the Play Store artefact and it is not configured: " +
                        found.joinToString("; ") +
                        ". See the docblock in androidApp/build.gradle.kts."
                }
            }
        }
    }

    tasks.matching { it.name == "assembleRelease" }.configureEach {
        doFirst {
            if (guardEnabled) {
                complaints().forEach { logger.warn("w: unconfigured release endpoint - $it") }
            }
        }
    }
}
