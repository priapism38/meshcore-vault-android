import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

/**
 * Derive `(versionName, versionCode)` from the git tag when HEAD sits
 * exactly on an `android-v*` tag (same scheme as reticulum-mobile-app):
 * `android-v1.2.3` → ("1.2.3", 10203). CI `-PversionName`/`-PversionCode`
 * always win; otherwise a local build gets `0.0.0-dev`.
 */
fun gitDerivedVersion(): Pair<String, Int>? {
    val tag = runCatching {
        val proc = ProcessBuilder(
            "git", "describe", "--tags", "--exact-match", "--match", "android-v*",
        ).directory(rootDir).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() == 0) out else null
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null

    val m = Regex("""android-v(\d+)\.(\d+)\.(\d+)""").matchEntire(tag) ?: return null
    val (maj, min, pat) = m.destructured
    return "$maj.$min.$pat" to (maj.toInt() * 10_000 + min.toInt() * 100 + pat.toInt())
}

android {
    namespace = "io.github.thatsfguy.meshcore.android"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "io.github.thatsfguy.meshcore.native"
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val gitVersion = gitDerivedVersion()
        versionName = (project.findProperty("versionName") as? String)
            ?: gitVersion?.first
            ?: "0.0.0-dev"
        versionCode = (project.findProperty("versionCode") as? String)?.toInt()
            ?: gitVersion?.second
            ?: 1
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    val releaseKeystore = System.getenv("RELEASE_KEYSTORE")
    if (releaseKeystore != null) {
        val storePass = System.getenv("RELEASE_STORE_PASSWORD")
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = storePass
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
                    ?.takeIf { it.isNotEmpty() }
                    ?: storePass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
            // Keep release size bounded: SQLCipher bundles SQLite and OpenSSL per ABI.
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
        // Distinct applicationId so a debug build installs side-by-side
        // with a release install.
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Include the x86_64 emulator for on-device Compose and native DB tests.
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
    }

    // Reproducible-build hygiene (see root build.gradle.kts).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        buildConfig = true
    }

    // Export Room schemas for diffing across migrations.
    ksp {
        arg("room.schemaLocation", "$projectDir/schemas")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui:1.7.6")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.compose.material:material-icons-core:1.7.6")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.6")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")

    // QR code generation + scanner Activity (contact/channel/community QR).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")

    // Node map (SCOPE.md): osmdroid renders OSM tiles without Google Play
    // Services. The only outbound-HTTP feature in the app — tiles are
    // lazy-loaded and cached on disk by osmdroid itself.
    implementation("org.osmdroid:osmdroid-android:6.1.18")

    // SQLCipher — the Room DB is encrypted at rest with a key sealed in
    // the Android Keystore (2026-07-31 security review, accepted-risk
    // item #1). Adds ~4 MB of native libs; the tradeoff is deliberate:
    // message history, contacts and GPS were previously cleartext SQLite
    // protected only by file-based encryption.
    implementation("net.zetetic:sqlcipher-android:4.20.0")
    implementation("androidx.sqlite:sqlite-ktx:2.7.1")

    // Room
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Already inside the APK via :shared, which declares it as an
    // implementation dependency and so does not expose the types. The
    // conversation's date headings are decided in shared and need to
    // name a TimeZone at the call site; this puts the type on the
    // compile classpath without adding an artifact.
    implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.1")

    debugImplementation("androidx.compose.ui:ui-tooling:1.7.6")

    // On-device Compose tests. The conversation list's rules live in
    // layout, and layout is the one thing a local unit test cannot see:
    // every source pin guarding it passed through five separate reports
    // of a thread opening in the wrong place. See ThreadListScrollTest.
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.7.6")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.7.6")

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.room:room-testing:2.8.5")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
