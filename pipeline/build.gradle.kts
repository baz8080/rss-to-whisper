plugins {
    application
}

application {
    mainClass.set("com.rsstowhisper.MainKt")
    applicationDefaultJvmArgs = listOf("-Xmx4g")
}

dependencies {
    // RSS parsing
    implementation(libs.rome)
    implementation(libs.rome.modules)

    // HTTP client
    implementation(libs.okhttp)

    // JSON & YAML config (Jackson)
    implementation(libs.jackson.databind)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.dataformat.yaml)

    // Logging
    implementation(libs.logback.classic)
    implementation(libs.slf4j.api)

    // Testing
    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter.params)
}

// Recorded in every transcript's whisper_run, so a pair can be traced to the code that wrote it.
val gitVersion =
    providers
        .exec {
            commandLine("git", "describe", "--always", "--dirty")
            isIgnoreExitValue = true
        }.standardOutput.asText
        .map { it.trim() }

tasks.jar {
    manifest { attributes("Implementation-Version" to gitVersion.getOrElse("")) }
}
