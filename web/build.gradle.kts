plugins {
    // Applied in this order so that the Quarkus plugin sees kotlin("jvm") already
    // present and can configure kotlin-allopen / kotlin-noarg cleanly.
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.quarkus)
}

dependencies {
    // Quarkus BOM — manages all io.quarkus:* artifact versions.
    // platform() (not enforced) lets the Kotlin version pinned by the root
    // build take precedence over whatever the BOM declares.
    implementation(platform(libs.quarkus.bom))

    implementation("io.quarkus:quarkus-kotlin")
    implementation("io.quarkus:quarkus-arc")
    // quarkus-resteasy-reactive was renamed to quarkus-rest in Quarkus 3.9+
    implementation("io.quarkus:quarkus-rest")
    // JSON serialisation for /api/*. quarkus-rest alone has no body writer for
    // anything but text, so without this the API routes return 500.
    implementation("io.quarkus:quarkus-rest-jackson")

    // Thymeleaf — no official Quarkiverse extension exists; used as a plain
    // library with a hand-rolled CDI producer (see TemplateEngineProducer.kt).
    implementation(libs.thymeleaf)

    // SQLite JDBC — not in Quarkus BOM; used directly without Agroal
    implementation(libs.sqlite.jdbc)

    // Episode summaries are third-party RSS content rendered as raw HTML, so
    // they are sanitised against an allow-list before reaching the template.
    implementation(libs.html.sanitizer)

    testImplementation(kotlin("test"))
    testImplementation("io.quarkus:quarkus-junit5")
    // Exercises /episode/{id}/words over HTTP: @Context injection, the gzip
    // headers and the 304 only exist above the method boundary.
    testImplementation("io.rest-assured:rest-assured")
    testImplementation(libs.mockk)
}
