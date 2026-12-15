plugins {
    // Lets Gradle auto-download the Java 21 toolchain if it isn't installed locally.
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "payment-gateway"
