# Kotlin

Adds to `general.md`. Everything there applies.

## Tools

- **ktlint** owns layout, through the `org.jlleitschuh.gradle.ktlint` Gradle plugin.
  `./gradlew ktlintFormat` formats; `./gradlew ktlintCheck` is what CI runs.
- Before anything ships: `./gradlew ktlintFormat && ./gradlew test`.
- The JVM version is set once, in the root build file, not per module.

## Default tools

One tool per job, for every Kotlin project. A project that picks another says why in an owner's
rule.

- **Build:** Gradle with `.kts` build files and the Gradle wrapper committed. Library and plugin
  versions live in `gradle/libs.versions.toml`, which Dependabot watches, as for Java.
- **Tests:** JUnit 5, with `kotlin.test` assertions and its `@Test` annotation throughout.
- **Mocking:** mockk.
- **HTTP:** OkHttp. **JSON and YAML:** Jackson.
- **Web server:** Quarkus, with Thymeleaf for pages.

## Rules particular to Kotlin

- A one-letter name is fine in a one-line lambda: `.map { x -> x.id }`. `it` is fine in a lambda
  that fits on one line; past that, name the parameter.
- `catch (error: IOException)`, never `catch (e: ...)`.
- Prefer `val`. A `var` needs a reason the reader can see (a loop counter, a builder).
- A data-carrying type is a `data class` with named fields, not a `Pair` or `Triple` that travels
  beyond one function.
- No KDoc on a test whose name already says what it asserts, and none on a function whose name
  and signature already say it.
- Shared helpers live in one file per module (for example `Utils.kt`), listed in the repo's
  `docs/code-style.md`.
