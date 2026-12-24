plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    application
}

group = "ufpe"
version = "0.1.0"

repositories { mavenCentral() }

dependencies {
    implementation("com.github.ajalt.clikt:clikt:5.2.1")
    implementation("io.ktor:ktor-client-core:3.6.3")
    implementation("io.ktor:ktor-client-java:3.6.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jdbi:jdbi3-core:3.56.0")
    implementation("org.flywaydb:flyway-core:13.15.0")
    runtimeOnly("org.flywaydb:flyway-database-postgresql:13.15.0")
    implementation("org.postgresql:postgresql:42.7.15")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.20")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-client-mock:3.6.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
}

kotlin { jvmToolchain(21) }

application { mainClass = "ufpe.MainKt" }

tasks.test { useJUnitPlatform() }

// The version is written to the run table, so each result can be traced to the code that produced it.
tasks.processResources {
    val version = project.version.toString()
    inputs.property("version", version)
    filesMatching("version.txt") { expand("version" to version) }
}
