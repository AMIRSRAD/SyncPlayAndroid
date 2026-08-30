import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvmToolchain(17)

    compilerOptions {
        // Compile against the Java 8 *API surface*, not just Java 8 bytecode.
        //
        // This module is shared with the Android app (minSdk 26), but it is a plain
        // Kotlin/JVM module, so Android Lint never inspects it and the whole JDK 17 API is
        // visible here. A JDK 9+ call therefore compiles cleanly and then throws
        // NoSuchMethodError on any device that predates it — which is exactly how
        // `ByteArrayOutputStream.toString(Charset)` (Java 10, Android API 33) shipped and
        // crashed the app on paste.
        //
        // Android's baseline library is Java 8, so pinning the release makes that class of
        // mistake a compile error in the one module with no other safety net.
        // The bytecode level has to match the pinned API surface; the toolchain above is
        // only the JDK doing the compiling.
        jvmTarget.set(JvmTarget.JVM_1_8)
        freeCompilerArgs.add("-Xjdk-release=1.8")
    }
}

// Kept in step with the Kotlin jvmTarget above; Gradle rejects a mismatch between the two.
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation("org.jetbrains.kotlin:kotlin-test")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
    }
}
