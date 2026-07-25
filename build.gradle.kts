// Root build file — shared configuration lives in convention plugins in buildSrc/:
//   paperplane.java            — base JVM config (toolchain, JUnit, mavenCentral)
//   paperplane.kotlin          — adds Kotlin, ktfmt, detekt
//   paperplane.minecraft-plugin — adds shadow + PaperMC repo for server plugins
//   paperplane.gradle-scripts  — ktfmt over a project's own top-level *.gradle.kts
//
// Applied here so the root's own scripts — this file and settings.gradle.kts — are format-checked
// like every module's. Without it they are the only build scripts no gate ever reads.
plugins { id("paperplane.gradle-scripts") }

// buildSrc is not addressable as an included build (`gradle.includedBuild("buildSrc")` fails), and
// Gradle only ever runs it as far as `jar` — its own `check` never runs, so applying ktfmt there
// would gate nothing. Fold its scripts into the root's script tasks instead, so the convention
// plugins are held to the same formatting as everything they configure. `source(...)` appends to
// the set paperplane.gradle-scripts installed above.
tasks
    .withType<SourceTask>()
    .matching { it.name == "ktfmtCheckScripts" || it.name == "ktfmtFormatScripts" }
    .configureEach {
      source(
          fileTree(layout.projectDirectory.dir("buildSrc")) {
            include("*.kts", "src/main/kotlin/**/*.kts")
          }
      )
    }
