plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.syncplay.android"
    compileSdk = 35

    // Pinned deliberately: AGP 8.7 still defaults to build-tools 34.0.0, and on a network
    // where the SDK manager cannot reach Google's servers an implicit version is not
    // something the build can go and fetch for itself.
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.syncplay.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "2.1.1"

        // Required for the instrumented tests in src/androidTest to be runnable at all.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Kept off for v1 so the shipped APK stacktraces are readable. Turning this
            // on later needs keep rules for the Media3 and OkHttp reflection paths.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Debuggable signing so `assembleRelease` produces an installable APK without
            // a keystore. Replace with a real signing config before any public release.
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    testOptions {
        // Robolectric needs the merged manifest and resources.
        unitTests.isIncludeAndroidResources = true
        // It would otherwise fetch the Android runtime with its own downloader, which knows
        // nothing of the mirrors above. Point it at a folder that already has the jar.
        providers.gradleProperty("robolectric.deps").orNull?.let { dir ->
            unitTests.all {
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty("robolectric.dependency.dir", dir)
            }
        }
    }

    compileOptions {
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
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "META-INF/DEPENDENCIES",
            "META-INF/INDEX.LIST",
        )
    }
}

dependencies {
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Media3. HLS and DASH are pulled in so a shared stream URL from the PC host plays
    // without a second release.
    val media3 = "1.5.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Hosting. The CIO engine is pure Kotlin/coroutines with no servlet container, which
    // is what makes running a WebSocket server inside an Android process reasonable.
    // Rolling the RFC 6455 framing by hand was the alternative; a subtle masking or
    // fragmentation bug would only show up against the real desktop client, which cannot
    // be tested from here.
    // Run on this machine: the relay over real sockets, and ExoPlayer under Robolectric.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")

    // Instrumented tests. These need a device or emulator to run; `assembleDebugAndroidTest`
    // at least proves they compile.
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    val ktor = "2.3.12"
    implementation("io.ktor:ktor-server-core:$ktor")
    implementation("io.ktor:ktor-server-cio:$ktor")
    implementation("io.ktor:ktor-server-websockets:$ktor")

    // The relay builds and inspects JSON directly. :core keeps this as `implementation`,
    // so it is deliberately not visible transitively.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}

/**
 * Publish the release APK under the same name shape the Windows build uses
 * (`SyncPlay-Setup-1.3.0.exe` → `SyncPlay-2.0.0.apk`), into a top-level `dist/`
 * mirroring `packaging/dist` on the desktop side.
 *
 * Done as a copy rather than by renaming the variant output, which needs an AGP internal
 * class — this only touches public API, so an AGP upgrade cannot quietly break it.
 */
val distApk by tasks.registering(Copy::class) {
    description = "Copies the release APK to dist/ under its release name."
    from(layout.buildDirectory.dir("outputs/apk/release")) { include("*.apk") }
    into(rootProject.layout.projectDirectory.dir("dist"))
    rename { "SyncPlay-${android.defaultConfig.versionName}.apk" }
}

tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(distApk) }
