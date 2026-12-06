import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.android.lint)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

// The library targets JVM 11 for the app; JUnit 6 needs JVM 17 on the test classpath.
configurations.matching { it.name.startsWith("test") }.configureEach {
    attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
}

dependencies {
    // BouncyCastle: the single crypto backend for our from-scratch age impl.
    implementation(libs.bouncycastle.prov)
    // Pure Java ZIP64-aware reader over the decrypting SeekableByteChannel.
    implementation("org.apache.commons:commons-compress:1.28.0")

    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    // The platform launcher matches Jupiter; Gradle bundles an older one.
    testRuntimeOnly(libs.junit.platform.launcher)

    lintChecks(project(":lint-rules"))
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
    System.getProperty("bugbane.dumpExport")?.let { systemProperty("bugbane.dumpExport", it) }
}
