// Pure-JVM module: the CH9329 codec, the link state machines and the input
// coordinator, with zero Android dependencies. That keeps them unit-testable in
// seconds and makes "protocol code stays out of the UI" a compile-time guarantee.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Target 17 like the app module, but compile with whatever JDK runs Gradle
// (for example, JDK 21) — no separate toolchain to install.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // The pilotator plan/request contract (mirrors pilotator/schema.py).
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

// Track the planner asset and optional service exports in Gradle's test cache.
tasks.test {
    inputs.file(rootProject.file("app/src/main/assets/pilotator/planner_parts.json"))
    val exports = providers.environmentVariable("PILOTATOR_TESTDATA").orNull
        ?.let { file(it) }
        ?: generateSequence(rootDir) { it.parentFile }
            .map { it.resolve("pilotator/testdata") }
            .firstOrNull { it.isDirectory }
    if (exports != null) {
        environment("PILOTATOR_TESTDATA", exports.absolutePath)
        inputs.dir(exports)
    }
}
