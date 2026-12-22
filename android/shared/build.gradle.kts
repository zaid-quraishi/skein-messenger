import org.jetbrains.compose.ExperimentalComposeLibrary
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.spotless)
    alias(libs.plugins.detekt)
}

kotlin {
    // Exactly two targets. No iosArm64()/iosSimulatorArm64(): the dev machine is Windows and a
    // target that never builds is decorative. The jvm() target is what lets the spine —
    // outbox, sync, transport, SQL — compile and run headless.
    androidTarget {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)

            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.serialization.json)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)

            api(compose.runtime)
            api(compose.foundation)
            api(compose.material3)
            // Task: string externalisation. CMP resources (stringResource, Res.string.*) for
            // every user-facing UI literal — the accessor package is pinned below rather than
            // left to the module-derived default, so call sites can import a stable
            // `chat.skein.resources.Res` regardless of how the module is later renamed.
            implementation(compose.components.resources)
            // The core icon set only (~50 glyphs): search, settings, add, back. Pinned to the
            // last published version — Compose MP dropped the `compose.materialIconsCore`
            // accessor in 1.8, but the artifact is plain ImageVector data with no runtime
            // coupling, so the 1.7.3 build renders identically under any newer Compose. The
            // extended artifact is ~11k icons and is deliberately absent.
            api("org.jetbrains.compose.material:material-icons-core:1.7.3")
            api("org.jetbrains.compose.material:material-icons-extended:1.7.3")
            api(compose.ui)
            api("org.jetbrains.compose.ui:ui-backhandler:${libs.versions.composeMultiplatform.get()}")
            api(libs.navigation.compose)
            api(libs.lifecycle.viewmodel.compose)

            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.kotest.property)
            implementation(libs.turbine)
        }

        androidMain.dependencies {
            implementation(libs.sqldelight.driver.android)
            implementation(libs.sqlite.android.bundled)
            implementation(libs.ktor.client.okhttp)
        }

        jvmMain.dependencies {
            implementation(libs.sqldelight.driver.jdbc)
            implementation(libs.ktor.client.cio)
        }

        jvmTest.dependencies {
            implementation(libs.sqldelight.driver.jdbc)
            // Compose UI testing on desktop/JVM: `runComposeUiTest` is JUnit-free
            // (ExperimentalTestApi) and needs only this artifact plus a real Skiko renderer
            // for the host OS, which `compose.desktop.currentOs` supplies.
            @OptIn(ExperimentalComposeLibrary::class)
            implementation(compose.uiTest)
            implementation(compose.desktop.currentOs)
            // `AuthBackHandlerTest` drives `androidx.compose.ui.backhandler.BackHandler` at
            // the dispatcher level — the `androidx.navigationevent` types it needs are
            // `ui-backhandler`'s own transitive `implementation` dependency, invisible outside
            // that artifact without this.
            implementation("androidx.navigationevent:navigationevent:1.0.1")
        }

        androidUnitTest.dependencies {
            implementation(libs.junit)
            implementation(libs.androidx.test.junit)
            implementation(libs.robolectric)
            implementation(libs.sqldelight.driver.android)
        }

        all {
            languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
            languageSettings.optIn("kotlinx.coroutines.ExperimentalCoroutinesApi")
            languageSettings.optIn("kotlin.time.ExperimentalTime")
        }
    }
}

// String externalisation. `publicResClass = false` keeps the generated `Res` internal to this
// module — nothing outside `:shared` needs to address a string by id. The package is pinned
// explicitly rather than left to derive from the module path, so `chat.skein.resources.Res` is
// stable regardless of how the Gradle module is later renamed or relocated.
compose.resources {
    publicResClass = false
    packageOfResClass = "chat.skein.resources"
}

android {
    namespace = "chat.skein.shared"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()
    defaultConfig { minSdk = libs.versions.androidMinSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
}

sqldelight {
    databases {
        create("SkeinDb") {
            packageName.set("chat.skein.db")
            // In from day one: a schema change without a .sqm is a build failure rather than a
            // "wipe the DB on upgrade" that destroys queued outbox rows.
            verifyMigrations.set(true)
            generateAsync.set(false)
            srcDirs.setFrom("src/commonMain/sqldelight")
            // The whole merge model is UPSERT (ON CONFLICT … DO UPDATE); the default SQLite
            // 3.18 dialect cannot even parse it. Bundled SQLite on device and sqlite-jdbc on
            // the JVM both far exceed 3.38.
            dialect(libs.sqldelight.dialect.sqlite)
        }
    }
}

val sharedFixtures = rootProject.file("../tests/fixtures")

tasks.withType<Test>().configureEach {
    workingDir = projectDir
    systemProperty("skein.fixtures", sharedFixtures.relativeTo(projectDir).invariantSeparatorsPath)
    inputs.dir(sharedFixtures)
        .withPropertyName("sharedFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // CI keeps only the console log: without this a failure there is a class name and a line,
    // not the assertion's message.
    testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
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
    source.setFrom("src/commonMain/kotlin", "src/androidMain/kotlin", "src/jvmMain/kotlin")
}
